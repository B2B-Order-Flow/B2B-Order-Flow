package com.b2borderflow.core.request;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.archive.ExportProcessor;
import com.b2borderflow.core.archive.ExportService;
import com.b2borderflow.core.company.Company;
import com.b2borderflow.core.company.CompanyStatus;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import com.b2borderflow.core.user.AppUser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * П2 недели 3: архив, экспорт CSV/PDF и новая заявка на основе отклонённой
 * (docs/plan-week3.md, задачи 9–10; archive-export.md, 4–6).
 */
class ArchiveExportIntegrationTest extends WeekThreeApiSupport {

    @Autowired
    private ExportProcessor exportProcessor;

    @Autowired
    private ExportService exportService;

    @Autowired
    private DataSource dataSource;

    @Test
    void createsNewDraftFromRejectedRequestWithParentLink() {
        Flow flow = bootstrapWithManager("SMB");
        UUID techStage = techCheckStage(flow);
        long techVersion = claimStage(techStage, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStage + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "NONE", "reasonCode", "OTHER",
                        "comment", "Нет технической возможности", "version", techVersion)), 200);

        ApiResponse source = get("/internal/v1/requests/" + flow.requestId(),
                flow.clientToken(), Role.CLIENT_OWNER);
        assertThat(source.body().get("status")).isEqualTo("REJECTED");
        long sourceVersion = number(source.body().get("version"));

        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/from-rejected",
                flow.clientToken(), Role.CLIENT_OWNER, Map.of("version", sourceVersion));
        assertStatus(created, 201);
        assertThat(created.body().get("status")).isEqualTo("DRAFT");
        assertThat(created.body().get("parentRequestId")).isEqualTo(flow.requestId().toString());
        assertThat(created.body().get("address")).isEqualTo(source.body().get("address"));
        assertThat(created.body().get("contactName")).isEqualTo(source.body().get("contactName"));
        assertThat(created.body().get("selectedOfferId")).isNotNull();
        UUID newRequestId = UUID.fromString((String) created.body().get("id"));
        assertThat(jdbc.queryForObject("select parent_request_id from request where id = ?",
                UUID.class, newRequestId)).isEqualTo(flow.requestId());
        assertThat(jdbc.queryForObject("select status from request where id = ?",
                String.class, newRequestId)).isEqualTo("DRAFT");
        assertThat(jdbc.queryForList("select action from audit_log where request_id = ? "
                        + "and action = 'REQUEST_FROM_REJECTED_CREATED'", String.class, newRequestId))
                .isNotEmpty();

        // Неотклонённая заявка — 409, чужая компания — 404.
        ApiResponse draft = post("/internal/v1/requests/" + newRequestId + "/from-rejected",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("version", number(created.body().get("version"))));
        assertStatus(draft, 409);
        assertThat(draft.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");

        AppUser other = createUser("other.owner", "Другой владелец");
        createCompany("ООО Другая", "7725012342", CompanyStatus.ACTIVE, other);
        ApiResponse foreign = post("/internal/v1/requests/" + flow.requestId() + "/from-rejected",
                login("other.owner"), Role.CLIENT_OWNER, Map.of("version", sourceVersion));
        assertStatus(foreign, 404);
    }

    @Test
    void archiveSearchesClosedRequestsAndKeepsCompanyScope() {
        Flow flow = bootstrapWithManager("LARGE");
        UUID companyId = jdbc.queryForObject("select company_id from request where id = ?",
                UUID.class, flow.requestId());
        UUID clientId = jdbc.queryForObject("select created_by from request where id = ?",
                UUID.class, flow.requestId());
        UUID ownClosed = insertClosedRequest(companyId, "REQ-2026-900101", clientId,
                "LARGE", "2026-11-15");

        AppUser other = createUser("other.owner", "Другой владелец");
        Company otherCompany = createCompany("ООО Другая", "7725012342",
                CompanyStatus.ACTIVE, other);
        UUID foreignClosed = insertClosedRequest(otherCompany.getId(), "REQ-2026-900102",
                other.getId(), "SMB", "2026-11-20");

        ApiResponse clientArchive = get("/internal/v1/archive/requests?size=100",
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(clientArchive, 200);
        assertThat(numbers(content(clientArchive)))
                .contains("REQ-2026-900101")
                .doesNotContain("REQ-2026-900102");

        ApiResponse filtered = get("/internal/v1/archive/requests?status=CLOSED"
                        + "&closedFrom=2026-11-01&closedTo=2026-11-30&segment=LARGE"
                        + "&size=100&sort=duration,desc",
                flow.coordinatorToken(), Role.COORDINATOR);
        assertStatus(filtered, 200);
        assertThat(numbers(content(filtered)))
                .containsExactly("REQ-2026-900101");

        ApiResponse badSegment = get("/internal/v1/archive/requests?segment=HUGE",
                flow.coordinatorToken(), Role.COORDINATOR);
        assertStatus(badSegment, 422);
        assertThat(badSegment.body().get("code")).isEqualTo("VALIDATION_FAILED");

        ApiResponse admin = get("/internal/v1/archive/requests",
                flow.coordinatorToken(), Role.ADMIN);
        assertStatus(admin, 403);

        assertThat(jdbc.queryForObject("select id from request where id = ?",
                UUID.class, ownClosed)).isEqualTo(ownClosed);
        assertThat(jdbc.queryForObject("select id from request where id = ?",
                UUID.class, foreignClosed)).isEqualTo(foreignClosed);
    }

    @Test
    void archiveDateFilterUsesUserTimeZoneAndExportsSameSelection() {
        Flow flow = bootstrapWithManager("LARGE");
        UUID companyId = jdbc.queryForObject("select company_id from request where id = ?",
                UUID.class, flow.requestId());
        UUID clientId = jdbc.queryForObject("select created_by from request where id = ?",
                UUID.class, flow.requestId());
        // 23.12.2026 00:00–23:59 в Asia/Yekaterinburg (UTC+5) — это 22.12 19:00–23.12 19:00 UTC.
        insertClosedAt(companyId, "REQ-2026-900110", clientId, "2026-12-22T18:59:59Z");
        insertClosedAt(companyId, "REQ-2026-900111", clientId, "2026-12-22T19:00:00Z");
        insertClosedAt(companyId, "REQ-2026-900112", clientId, "2026-12-22T20:30:00Z");
        insertClosedAt(companyId, "REQ-2026-900113", clientId, "2026-12-23T19:00:00Z");

        ApiResponse local23 = get("/internal/v1/archive/requests?status=CLOSED"
                        + "&closedFrom=2026-12-23&closedTo=2026-12-23"
                        + "&timezone=Asia/Yekaterinburg&size=100",
                flow.coordinatorToken(), Role.COORDINATOR);
        assertStatus(local23, 200);
        assertThat(numbers(content(local23)))
                .containsExactlyInAnyOrder("REQ-2026-900111", "REQ-2026-900112");

        ApiResponse local22 = get("/internal/v1/archive/requests?status=CLOSED"
                        + "&closedFrom=2026-12-22&closedTo=2026-12-22"
                        + "&timezone=Asia/Yekaterinburg&size=100",
                flow.coordinatorToken(), Role.COORDINATOR);
        assertStatus(local22, 200);
        assertThat(numbers(content(local22))).containsExactly("REQ-2026-900110");

        ApiResponse local24 = get("/internal/v1/archive/requests?status=CLOSED"
                        + "&closedFrom=2026-12-24&closedTo=2026-12-24"
                        + "&timezone=Asia/Yekaterinburg&size=100",
                flow.coordinatorToken(), Role.COORDINATOR);
        assertStatus(local24, 200);
        assertThat(numbers(content(local24))).containsExactly("REQ-2026-900113");

        // Без timezone сохраняется прежняя семантика UTC.
        ApiResponse utc22 = get("/internal/v1/archive/requests?status=CLOSED"
                        + "&closedFrom=2026-12-22&closedTo=2026-12-22&size=100",
                flow.coordinatorToken(), Role.COORDINATOR);
        assertStatus(utc22, 200);
        assertThat(numbers(content(utc22)))
                .containsExactlyInAnyOrder("REQ-2026-900110", "REQ-2026-900111", "REQ-2026-900112");

        ApiResponse badTimezone = get("/internal/v1/archive/requests?status=CLOSED"
                        + "&closedFrom=2026-12-23&closedTo=2026-12-23&timezone=Mars/Olympus",
                flow.coordinatorToken(), Role.COORDINATOR);
        assertStatus(badTimezone, 422);
        assertThat(badTimezone.body().get("code")).isEqualTo("VALIDATION_FAILED");

        ApiResponse created = post("/internal/v1/exports/requests",
                flow.coordinatorToken(), Role.COORDINATOR,
                Map.of("format", "CSV", "filters", Map.of(
                        "status", List.of("CLOSED"),
                        "closedFrom", "2026-12-23",
                        "closedTo", "2026-12-23",
                        "timezone", "Asia/Yekaterinburg")));
        assertStatus(created, 202);
        UUID exportId = UUID.fromString((String) created.body().get("id"));
        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + exportId,
                flow.coordinatorToken(), Role.COORDINATOR);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
        assertThat(number(ready.body().get("rowCount"))).isEqualTo(2);
        RawResponse file = download((String) ready.body().get("downloadUrl"),
                flow.coordinatorToken(), Role.COORDINATOR);
        assertThat(file.status()).isEqualTo(200);
        String csv = new String(file.body(), StandardCharsets.UTF_8);
        assertThat(csv).contains("REQ-2026-900111", "REQ-2026-900112")
                .doesNotContain("REQ-2026-900110", "REQ-2026-900113");
    }

    @Test
    void csvExportRespectsAccessLimitsAndOneTimeLink() {
        Flow flow = bootstrapWithManager("LARGE");
        UUID companyId = jdbc.queryForObject("select company_id from request where id = ?",
                UUID.class, flow.requestId());
        UUID clientId = jdbc.queryForObject("select created_by from request where id = ?",
                UUID.class, flow.requestId());
        insertClosedRequest(companyId, "REQ-2026-900201", clientId, "LARGE", "2026-11-15");

        AppUser other = createUser("other.owner", "Другой владелец");
        Company otherCompany = createCompany("ООО Другая", "7725012342",
                CompanyStatus.ACTIVE, other);
        insertClosedRequest(otherCompany.getId(), "REQ-2026-900202", other.getId(),
                "SMB", "2026-11-20");

        ApiResponse created = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", Map.of("status", List.of("CLOSED"))));
        assertStatus(created, 202);
        assertThat(created.body().get("status")).isEqualTo("QUEUED");
        UUID exportId = UUID.fromString((String) created.body().get("id"));

        ApiResponse concurrent = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", Map.of()));
        assertStatus(concurrent, 429);
        assertThat(concurrent.body().get("code")).isEqualTo("EXPORT_IN_PROGRESS");

        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + exportId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
        assertThat(number(ready.body().get("rowCount"))).isEqualTo(1);
        String downloadUrl = (String) ready.body().get("downloadUrl");
        assertThat(downloadUrl).contains("/internal/v1/exports/" + exportId + "/download");

        RawResponse file = download(downloadUrl, flow.clientToken(), Role.CLIENT_OWNER);
        assertThat(file.status()).isEqualTo(200);
        String csv = new String(file.body(), StandardCharsets.UTF_8);
        assertThat(csv).startsWith("\uFEFF");
        assertThat(csv).contains("REQ-2026-900201");
        assertThat(csv).doesNotContain("REQ-2026-900202");

        RawResponse secondDownload = download(downloadUrl, flow.clientToken(), Role.CLIENT_OWNER);
        assertThat(secondDownload.status()).isEqualTo(404);

        ApiResponse afterDownload = get("/internal/v1/exports/" + exportId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(afterDownload, 200);
        assertThat(afterDownload.body().get("status")).isEqualTo("READY");
        assertThat(afterDownload.body().get("downloadUrl")).isNull();

        assertThat(jdbc.queryForList("select action from audit_log "
                        + "where entity_type = 'EXPORT' and entity_id = ?", String.class, exportId))
                .contains("EXPORT_REQUESTED", "EXPORT_COMPLETED", "EXPORT_DOWNLOADED");
    }

    @Test
    void archiveAndCsvWithoutStatusFilterIncludeOnlyCompletedRequests() {
        Flow flow = bootstrapWithManager("LARGE");
        String activeNumber = (String) card(flow).body().get("number");
        UUID companyId = jdbc.queryForObject("select company_id from request where id = ?",
                UUID.class, flow.requestId());
        UUID clientId = jdbc.queryForObject("select created_by from request where id = ?",
                UUID.class, flow.requestId());
        insertClosedRequest(companyId, "REQ-2026-900301", clientId, "LARGE", "2026-11-15");
        UUID rejectedId = insertClosedRequest(companyId, "REQ-2026-900302", clientId,
                "LARGE", "2026-11-16");
        UUID cancelledId = insertClosedRequest(companyId, "REQ-2026-900303", clientId,
                "LARGE", "2026-11-17");
        jdbc.update("update request set status = 'REJECTED' where id = ?", rejectedId);
        jdbc.update("update request set status = 'CANCELLED' where id = ?", cancelledId);

        ApiResponse archive = get("/internal/v1/archive/requests?size=100",
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(archive, 200);
        assertThat(numbers(content(archive)))
                .contains("REQ-2026-900301", "REQ-2026-900302", "REQ-2026-900303")
                .doesNotContain(activeNumber);

        ApiResponse created = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", Map.of()));
        assertStatus(created, 202);
        UUID exportId = UUID.fromString((String) created.body().get("id"));
        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + exportId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
        assertThat(number(ready.body().get("rowCount"))).isEqualTo(3);
        RawResponse file = download((String) ready.body().get("downloadUrl"),
                flow.clientToken(), Role.CLIENT_OWNER);
        assertThat(file.status()).isEqualTo(200);
        String csv = new String(file.body(), StandardCharsets.UTF_8);
        List<String> csvNumbers = csv.substring(1).lines().skip(1)
                .map(line -> line.split(";", 2)[0])
                .toList();
        assertThat(csvNumbers).containsExactlyInAnyOrder(
                        "REQ-2026-900301", "REQ-2026-900302", "REQ-2026-900303")
                .doesNotContain(activeNumber);
    }

    @Test
    void csvEscapesFormulaLikeUserFieldsAsText() {
        Flow flow = bootstrapWithManager("LARGE");
        UUID companyId = jdbc.queryForObject("select company_id from request where id = ?",
                UUID.class, flow.requestId());
        UUID clientId = jdbc.queryForObject("select created_by from request where id = ?",
                UUID.class, flow.requestId());
        UUID requestId = insertClosedRequest(companyId, "REQ-2026-900401", clientId,
                "LARGE", "2026-11-15");
        jdbc.update("update request set address = ? where id = ?", "=1+1", requestId);

        ApiResponse created = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", Map.of("status", List.of("CLOSED"))));
        assertStatus(created, 202);
        UUID exportId = UUID.fromString((String) created.body().get("id"));
        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + exportId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
        RawResponse file = download((String) ready.body().get("downloadUrl"),
                flow.clientToken(), Role.CLIENT_OWNER);
        assertThat(file.status()).isEqualTo(200);
        String csv = new String(file.body(), StandardCharsets.UTF_8);
        List<String> lines = csv.substring(1).lines().toList();
        assertThat(lines).hasSize(2);
        String[] cells = lines.get(1).split(";", -1);
        assertThat(cells[3]).isEqualTo("'=1+1");
    }

    @Test
    void pdfExportBuildsDossierWithCyrillicText() throws Exception {
        Flow flow = bootstrapWithManager("LARGE");
        String number = (String) card(flow).body().get("number");

        ApiResponse created = post("/internal/v1/exports/requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("format", "PDF", "requestId", flow.requestId().toString()));
        assertStatus(created, 202);
        UUID exportId = UUID.fromString((String) created.body().get("id"));
        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + exportId,
                flow.managerToken(), Role.SALES_MANAGER);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
        RawResponse file = download((String) ready.body().get("downloadUrl"),
                flow.managerToken(), Role.SALES_MANAGER);
        assertThat(file.status()).isEqualTo(200);
        assertThat(file.contentType()).contains("application/pdf");

        try (PDDocument document = Loader.loadPDF(file.body())) {
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("Досье заявки");
            assertThat(text).contains(number);
            assertThat(text).contains("ИП Соколов");
        }
    }

    @Test
    void exportValidatesFiltersAndPdfTarget() {
        Flow flow = bootstrapWithManager("LARGE");

        ApiResponse jsonbFilter = post("/internal/v1/exports/requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("format", "CSV", "filters", Map.of("managerId", flow.managerId().toString())));
        assertStatus(jsonbFilter, 422);
        assertThat(jsonbFilter.body().get("code")).isEqualTo("VALIDATION_FAILED");

        ApiResponse withoutRequest = post("/internal/v1/exports/requests",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("format", "PDF"));
        assertStatus(withoutRequest, 422);

        AppUser other = createUser("other.owner", "Другой владелец");
        Company otherCompany = createCompany("ООО Другая", "7725012342",
                CompanyStatus.ACTIVE, other);
        UUID foreignRequest = insertClosedRequest(otherCompany.getId(), "REQ-2026-900301",
                other.getId(), "SMB", "2026-11-20");
        ApiResponse foreignPdf = post("/internal/v1/exports/requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("format", "PDF", "requestId", foreignRequest.toString()));
        assertStatus(foreignPdf, 404);
    }

    @Test
    void interruptedRunningJobIsFailedAndDoesNotBlockNewExport() {
        Flow flow = bootstrapWithManager("LARGE");
        ApiResponse created = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", Map.of()));
        assertStatus(created, 202);
        UUID interruptedId = UUID.fromString((String) created.body().get("id"));
        jdbc.update("update export_job set status = 'RUNNING', started_at = now() where id = ?",
                interruptedId);

        int recovered = exportService.failInterruptedJobs();
        assertThat(recovered).isGreaterThanOrEqualTo(1);

        ApiResponse failed = get("/internal/v1/exports/" + interruptedId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(failed, 200);
        assertThat(failed.body().get("status")).isEqualTo("FAILED");
        assertThat(failed.body().get("errorCode")).isEqualTo(ExportService.ERROR_INTERRUPTED);

        ApiResponse next = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", Map.of()));
        assertStatus(next, 202);
        UUID staleId = UUID.fromString((String) next.body().get("id"));
        jdbc.update("update export_job set status = 'RUNNING', "
                + "started_at = now() - interval '2 hours' where id = ?", staleId);

        assertThat(exportService.failStaleRunningJobs()).isGreaterThanOrEqualTo(1);
        ApiResponse staleFailed = get("/internal/v1/exports/" + staleId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(staleFailed, 200);
        assertThat(staleFailed.body().get("status")).isEqualTo("FAILED");
        assertThat(staleFailed.body().get("errorCode")).isEqualTo(ExportService.ERROR_INTERRUPTED);
    }

    @Test
    void parallelExportRequestsReturn429InsteadOf409() throws Exception {
        Flow flow = bootstrapWithManager("LARGE");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try (Connection lock = dataSource.getConnection()) {
            lock.setAutoCommit(false);
            try (Statement statement = lock.createStatement()) {
                statement.execute("lock table export_job in share mode");
            }
            Callable<ApiResponse> request = () -> {
                start.await(10, TimeUnit.SECONDS);
                return post("/internal/v1/exports/requests", flow.clientToken(), Role.CLIENT_OWNER,
                        Map.of("format", "CSV", "filters", Map.of()));
            };
            Future<ApiResponse> first = pool.submit(request);
            Future<ApiResponse> second = pool.submit(request);
            start.countDown();
            // Оба запроса проходят existsBy и упираются в INSERT под ShareLock.
            waitForBlockedInserts();
            lock.rollback();

            List<ApiResponse> responses = List.of(
                    first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            assertThat(responses).extracting(ApiResponse::status)
                    .containsExactlyInAnyOrder(202, 429);
            ApiResponse inProgress = responses.stream()
                    .filter(response -> response.status() == 429)
                    .findFirst().orElseThrow();
            assertThat(inProgress.body().get("code")).isEqualTo("EXPORT_IN_PROGRESS");
            assertThat(jdbc.queryForObject("select count(*) from export_job", Integer.class))
                    .isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private void waitForBlockedInserts() throws Exception {
        String sql = """
                select count(*) from pg_stat_activity
                where datname = current_database()
                  and wait_event_type = 'Lock'
                  and query ilike '%insert into export_job%'
                """;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer blocked = jdbc.queryForObject(sql, Integer.class);
            if (blocked != null && blocked >= 2) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Оба запроса не дошли до вставки задания экспорта");
    }

    @Test
    void archiveListAndCsvReturnSameFilteredSelectionAcrossPages() {
        Flow flow = bootstrapWithManager("LARGE");
        UUID companyId = jdbc.queryForObject("select company_id from request where id = ?",
                UUID.class, flow.requestId());
        UUID clientId = jdbc.queryForObject("select created_by from request where id = ?",
                UUID.class, flow.requestId());
        int total = 520;
        List<String> expected = new ArrayList<>();
        for (int index = 0; index < total; index++) {
            String number = String.format("REQ-2026-%06d", 910000 + index);
            insertClosedRequest(companyId, number, clientId, "LARGE", "2026-11-15");
            expected.add(number);
        }

        List<String> listNumbers = new ArrayList<>();
        for (int page = 0; page < (total + 99) / 100; page++) {
            ApiResponse list = get("/internal/v1/archive/requests?status=CLOSED&segment=LARGE"
                            + "&closedFrom=2026-11-01&closedTo=2026-11-30&page=" + page
                            + "&size=100&sort=createdAt,desc",
                    flow.clientToken(), Role.CLIENT_OWNER);
            assertStatus(list, 200);
            assertThat(number(((Map<?, ?>) list.body().get("page")).get("totalElements")))
                    .isEqualTo(total);
            listNumbers.addAll(numbers(content(list)));
        }
        assertThat(listNumbers).hasSize(total).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(expected);

        Map<String, Object> filters = Map.of(
                "status", List.of("CLOSED"),
                "segment", List.of("LARGE"),
                "closedFrom", "2026-11-01",
                "closedTo", "2026-11-30");
        ApiResponse created = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", filters));
        assertStatus(created, 202);
        UUID exportId = UUID.fromString((String) created.body().get("id"));
        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + exportId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
        assertThat(number(ready.body().get("rowCount"))).isEqualTo(total);
        RawResponse file = download((String) ready.body().get("downloadUrl"),
                flow.clientToken(), Role.CLIENT_OWNER);
        assertThat(file.status()).isEqualTo(200);
        String csv = new String(file.body(), StandardCharsets.UTF_8);
        assertThat(csv).startsWith("\uFEFF");
        List<String> csvNumbers = csv.substring(1).lines().skip(1)
                .map(line -> line.split(";", 2)[0])
                .toList();
        assertThat(csvNumbers).hasSize(total).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void clientPdfIncludesVisibleHistoryWithoutInternalData() throws Exception {
        Flow flow = bootstrapWithManager("LARGE");
        UUID companyId = jdbc.queryForObject("select company_id from request where id = ?",
                UUID.class, flow.requestId());
        String secret = "Секретный внутренний комментарий";

        // Видимое клиенту событие заявки: в досье должен попасть только код события.
        jdbc.update("""
                insert into audit_log (action, entity_type, entity_id, request_id, company_id,
                    from_status, to_status, comment, actor_id)
                values ('REQUEST_STATUS_CHANGED', 'REQUEST', ?, ?, ?,
                    'WITH_MANAGER', 'TECH_CHECK', ?, ?)
                """, flow.requestId(), flow.requestId(), companyId, secret, flow.managerId());
        // Внутренние события: SLA и согласование не должны попасть в клиентское досье.
        jdbc.update("""
                insert into audit_log (action, entity_type, entity_id, request_id, company_id,
                    to_status)
                values ('SLA_WARNING_SENT', 'SLA_TIMER', ?, ?, ?, 'RUNNING')
                """, UUID.randomUUID(), flow.requestId(), companyId);
        jdbc.update("""
                insert into audit_log (action, entity_type, entity_id, request_id, company_id,
                    to_status)
                values ('APPROVAL_DECIDED', 'STAGE', ?, ?, ?, 'DONE')
                """, UUID.randomUUID(), flow.requestId(), companyId);
        // Служебные действия тоже пишутся с entityType = REQUEST, но клиенту не видны.
        jdbc.update("""
                insert into audit_log (action, entity_type, entity_id, request_id, company_id)
                values ('ROUTE_REBUILT', 'REQUEST', ?, ?, ?)
                """, flow.requestId(), flow.requestId(), companyId);
        jdbc.update("""
                insert into audit_log (action, entity_type, entity_id, request_id, company_id)
                values ('ACCESS_DENIED', 'REQUEST', ?, ?, ?)
                """, flow.requestId(), flow.requestId(), companyId);

        ApiResponse created = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "PDF", "requestId", flow.requestId().toString()));
        assertStatus(created, 202);
        UUID exportId = UUID.fromString((String) created.body().get("id"));
        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + exportId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
        RawResponse file = download((String) ready.body().get("downloadUrl"),
                flow.clientToken(), Role.CLIENT_OWNER);
        assertThat(file.status()).isEqualTo(200);
        try (PDDocument document = Loader.loadPDF(file.body())) {
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("История");
            assertThat(text).contains("REQUEST_CREATED", "REQUEST_SUBMITTED",
                    "REQUEST_STATUS_CHANGED");
            assertThat(text).doesNotContain("SLA_WARNING_SENT", "APPROVAL_DECIDED",
                    "ROUTE_REBUILT", "ACCESS_DENIED");
            assertThat(text).doesNotContain(secret);
            assertThat(text).doesNotContain("Анна Смирнова");
            assertThat(text).doesNotContain("SLA");
        }
    }

    @Test
    void clientPdfHidesCapexAndSegmentWhileOperatorPdfKeepsThem() throws Exception {
        Flow flow = bootstrapWithManager("LARGE");
        jdbc.update("update request set segment = 'STRATEGIC', capex = 1200000.00 where id = ?",
                flow.requestId());

        String clientPdf = exportPdfText(flow.clientToken(), Role.CLIENT_OWNER, flow.requestId());
        assertThat(clientPdf).contains("Досье заявки", "Основное");
        assertThat(clientPdf).doesNotContain("CAPEX", "Сегмент", "STRATEGIC", "1200000.00");

        String operatorPdf = exportPdfText(flow.managerToken(), Role.SALES_MANAGER, flow.requestId());
        assertThat(operatorPdf).contains("Сегмент: STRATEGIC", "CAPEX: 1200000.00");
    }

    @Test
    void pdfHistoryShowsStatusTransitionArrowForClientAndOperator() throws Exception {
        Flow flow = bootstrapWithManager("LARGE");
        UUID companyId = jdbc.queryForObject("select company_id from request where id = ?",
                UUID.class, flow.requestId());
        jdbc.update("""
                insert into audit_log (action, entity_type, entity_id, request_id, company_id,
                    from_status, to_status, actor_id)
                values ('REQUEST_STATUS_CHANGED', 'REQUEST', ?, ?, ?,
                    'WITH_MANAGER', 'TECH_CHECK', ?)
                """, flow.requestId(), flow.requestId(), companyId, flow.managerId());

        for (Map.Entry<String, Role> viewer : List.of(
                Map.entry(flow.clientToken(), Role.CLIENT_OWNER),
                Map.entry(flow.managerToken(), Role.SALES_MANAGER))) {
            String text = exportPdfText(viewer.getKey(), viewer.getValue(), flow.requestId());
            assertThat(text).contains("Досье заявки", "Основное");
            assertThat(text.replaceAll("\\s+", " ")).contains("WITH_MANAGER → TECH_CHECK");
            assertThat(text).doesNotContain("WITH_MANAGER ? TECH_CHECK");
        }
    }

    private String exportPdfText(String token, Role role, UUID requestId) throws Exception {
        ApiResponse created = post("/internal/v1/exports/requests",
                token, role,
                Map.of("format", "PDF", "requestId", requestId.toString()));
        assertStatus(created, 202);
        UUID exportId = UUID.fromString((String) created.body().get("id"));
        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + exportId, token, role);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
        RawResponse file = download((String) ready.body().get("downloadUrl"), token, role);
        assertThat(file.status()).isEqualTo(200);
        assertThat(file.contentType()).contains("application/pdf");
        try (PDDocument document = Loader.loadPDF(file.body())) {
            return new PDFTextStripper().getText(document);
        }
    }

    private UUID insertClosedRequest(UUID companyId, String number, UUID createdBy,
                                     String segment, String closedDate) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into request (id, number, company_id, created_by, status, status_changed_at,
                    integration_error, commitment_level, route_version, address, segment,
                    request_class, submitted_at, closed_at, created_at, updated_at,
                    accepted_by_default)
                values (?, ?, ?, ?, 'CLOSED', now(), false, 0, 1,
                    'Архивный адрес', ?, 'LARGE',
                    timestamptz '2026-11-01 10:00:00+00',
                    (?::date + time '10:00')::timestamptz,
                    timestamptz '2026-11-01 10:00:00+00',
                    timestamptz '2026-11-15 10:00:00+00', false)
                """, id, number, companyId, createdBy, segment, closedDate);
        return id;
    }

    private UUID insertClosedAt(UUID companyId, String number, UUID createdBy, String closedAtUtc) {
        UUID id = insertClosedRequest(companyId, number, createdBy, "LARGE", "2026-12-22");
        jdbc.update("update request set closed_at = ? where id = ?",
                java.time.OffsetDateTime.parse(closedAtUtc), id);
        return id;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> content(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("content");
    }

    private static List<String> numbers(List<Map<String, Object>> content) {
        return content.stream().map(row -> (String) row.get("number")).toList();
    }

    private RawResponse download(String path, String token, Role role) {
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://localhost:" + port + path))
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Internal-Token", internalToken)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Active-Role", role.name())
                    .GET()
                    .build();
            HttpResponse<byte[]> response = HttpClient.newHttpClient()
                    .send(request, HttpResponse.BodyHandlers.ofByteArray());
            return new RawResponse(response.statusCode(), response.body(),
                    response.headers().firstValue("Content-Type").orElse(""));
        } catch (Exception ex) {
            throw new AssertionError("Скачивание " + path + " не выполнено", ex);
        }
    }

    private record RawResponse(int status, byte[] body, String contentType) {
    }
}
