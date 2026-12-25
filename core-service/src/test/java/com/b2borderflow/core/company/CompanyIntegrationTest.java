package com.b2borderflow.core.company;

import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.AbstractIntegrationTest;
import com.b2borderflow.core.user.AppUser;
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
import org.junit.jupiter.api.Test;

/** SC-00: регистрация компании, проверка ИНН и подтверждение администратором. */
class CompanyIntegrationTest extends AbstractIntegrationTest {

    private static final String VALID_INN = "770112345127";

    @Test
    void guestRegistersCompanyAndAdminConfirmsIt() {
        AppUser guest = createUser("guest", "Глеб Тихонов");
        stubRegistry(VALID_INN, false);
        String guestToken = login("guest");

        ApiResponse registered = post("/internal/v1/companies", guestToken, null, Map.of(
                "name", "ИП Соколов А. В.",
                "inn", VALID_INN,
                "legalAddress", "г. Екатеринбург, ул. Мира, 10"));

        assertThat(registered.status()).isEqualTo(201);
        assertThat(registered.body().get("status")).isEqualTo("PENDING");
        UUID companyId = UUID.fromString((String) registered.body().get("id"));

        assertThat(jdbc.queryForObject(
                "select count(*) from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.company_id = ? and cm.user_id = ? and mr.role = 'CLIENT_OWNER'",
                Integer.class, companyId, guest.getId())).isEqualTo(1);

        AppUser admin = createUser("admin", "Администратор", Role.ADMIN);
        String adminToken = login("admin");

        ApiResponse pending = get("/internal/v1/admin/companies?status=PENDING", adminToken, Role.ADMIN);
        assertThat(pending.status()).isEqualTo(200);
        assertThat((List<?>) pending.body().get("content")).hasSize(1);

        ApiResponse confirmed = post("/internal/v1/admin/companies/" + companyId + "/confirm",
                adminToken, Role.ADMIN, Map.of("comment", "Реквизиты сверены"));
        assertThat(confirmed.status()).isEqualTo(200);
        assertThat(confirmed.body().get("status")).isEqualTo("ACTIVE");
        assertThat(confirmed.body().get("confirmedAt")).isNotNull();

        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where entity_id = ? and action = 'COMPANY_CONFIRMED'",
                Integer.class, companyId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from notification where recipient_user_id = ? "
                        + "and event_type = 'COMPANY_CONFIRMED' and payload->>'companyId' = ?",
                Integer.class, guest.getId(), companyId.toString())).isEqualTo(1);
    }

    @Test
    void invalidInnIsRejectedWithoutRegistryCall() {
        createUser("guest", "Глеб Тихонов");
        String token = login("guest");

        ApiResponse response = post("/internal/v1/companies", token, null, Map.of(
                "name", "Плохая компания",
                "inn", "1234567890",
                "legalAddress", "Адрес"));

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.body().get("code")).isEqualTo("VALIDATION_FAILED");
        EXTERNAL_MOCKS.verify(0, getRequestedFor(urlPathEqualTo("/registry/v1/organizations")));
    }

    @Test
    void duplicateActiveInnIsRejectedWithoutRegistryCall() {
        AppUser owner = createUser("owner", "Владелец");
        createCompany("ООО «Логистик Плюс»", "7725012341", CompanyStatus.ACTIVE, owner);
        createUser("guest", "Глеб Тихонов");
        String token = login("guest");

        ApiResponse response = post("/internal/v1/companies", token, null, Map.of(
                "name", "Дубль",
                "inn", "7725012341",
                "legalAddress", "Адрес"));

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.body().get("code")).isEqualTo("COMPANY_INN_EXISTS");
        EXTERNAL_MOCKS.verify(0, getRequestedFor(urlPathEqualTo("/registry/v1/organizations")));
    }

    @Test
    void adminRejectsCompanyOnlyWithReason() {
        AppUser owner = createUser("owner", "Владелец");
        Company company = createCompany("ООО «Вектор»", "7811001128", CompanyStatus.PENDING, owner);
        createUser("admin", "Администратор", Role.ADMIN);
        String adminToken = login("admin");

        ApiResponse withoutReason = post("/internal/v1/admin/companies/" + company.getId() + "/reject",
                adminToken, Role.ADMIN, Map.of());
        assertThat(withoutReason.status()).isEqualTo(422);
        assertThat(withoutReason.body().get("code")).isEqualTo("VALIDATION_FAILED");

        ApiResponse rejected = post("/internal/v1/admin/companies/" + company.getId() + "/reject",
                adminToken, Role.ADMIN, Map.of("reason", "Документы не подтверждены"));
        assertThat(rejected.status()).isEqualTo(200);
        assertThat(rejected.body().get("status")).isEqualTo("REJECTED");
        assertThat(rejected.body().get("rejectReason")).isEqualTo("Документы не подтверждены");
        assertThat(jdbc.queryForObject(
                "select count(*) from notification where recipient_user_id = ? "
                        + "and event_type = 'COMPANY_REJECTED' and payload->>'companyId' = ?",
                Integer.class, owner.getId(), company.getId().toString())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select payload->>'reason' from notification where recipient_user_id = ? "
                        + "and event_type = 'COMPANY_REJECTED'",
                String.class, owner.getId())).isEqualTo("Документы не подтверждены");
    }

    @Test
    void ownerResubmitsRejectedCompanyWithCorrectedDataAndKeepsSingleMembership() {
        AppUser owner = createUser("tatyana", "Татьяна Морозова");
        createUser("admin", "Администратор", Role.ADMIN);
        stubRegistry(VALID_INN, false);
        String ownerToken = login("tatyana");
        String adminToken = login("admin");

        ApiResponse registered = post("/internal/v1/companies", ownerToken, null, Map.of(
                "name", "ООО «Ошибочное название»",
                "inn", VALID_INN,
                "legalAddress", "г. Екатеринбург, ул. Мира, 10"));
        assertThat(registered.status()).isEqualTo(201);
        UUID companyId = UUID.fromString((String) registered.body().get("id"));

        ApiResponse rejected = post("/internal/v1/admin/companies/" + companyId + "/reject",
                adminToken, Role.ADMIN, Map.of("reason", "ИНН не найден в справочнике клиентов"));
        assertThat(rejected.status()).isEqualTo(200);
        assertThat(rejected.body().get("status")).isEqualTo("REJECTED");

        // Владелец исправляет данные и подаёт ту же компанию повторно.
        Map<String, Object> corrected = Map.of(
                "name", "ООО «Верное название»",
                "inn", VALID_INN,
                "kpp", "772501001",
                "legalAddress", "г. Екатеринбург, ул. Ленина, 1");
        ApiResponse resubmitted = post("/internal/v1/companies", ownerToken, Role.CLIENT_OWNER,
                corrected);
        assertThat(resubmitted.status()).isEqualTo(201);
        assertThat(resubmitted.body())
                .containsEntry("id", companyId.toString())
                .containsEntry("name", "ООО «Верное название»")
                .containsEntry("legalAddress", "г. Екатеринбург, ул. Ленина, 1")
                .containsEntry("kpp", "772501001")
                .containsEntry("status", "PENDING");
        assertThat(resubmitted.body().get("rejectReason")).isNull();
        assertThat(resubmitted.body().get("confirmedAt")).isNull();

        assertThat(jdbc.queryForObject(
                "select count(*) from company where inn = ?", Integer.class, VALID_INN)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where user_id = ? and company_id = ? "
                        + "and removed_at is null",
                Integer.class, owner.getId(), companyId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where user_id = ?",
                Integer.class, owner.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from membership_role mr join company_membership cm "
                        + "on cm.id = mr.membership_id where cm.company_id = ? and cm.user_id = ? "
                        + "and mr.role = 'CLIENT_OWNER' and cm.removed_at is null",
                Integer.class, companyId, owner.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where entity_id = ? and action = 'COMPANY_REGISTERED'",
                Integer.class, companyId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where entity_id = ? and action = 'COMPANY_RESUBMITTED' "
                        + "and from_status = 'REJECTED' and to_status = 'PENDING'",
                Integer.class, companyId)).isEqualTo(1);
        Map<String, Object> resubmitAudit = jdbc.queryForMap(
                "select actor_id, company_id, details->>'previousRejectReason' as reason from audit_log "
                        + "where entity_id = ? and action = 'COMPANY_RESUBMITTED'", companyId);
        assertThat(resubmitAudit.get("actor_id")).isEqualTo(owner.getId());
        assertThat(resubmitAudit.get("company_id")).isEqualTo(companyId);
        assertThat(resubmitAudit.get("reason")).isEqualTo("ИНН не найден в справочнике клиентов");

        // Пока компания снова на подтверждении, второе членство не создаётся.
        ApiResponse whilePending = post("/internal/v1/companies", ownerToken, Role.CLIENT_OWNER,
                corrected);
        assertThat(whilePending.status()).isEqualTo(409);
        assertThat(whilePending.body().get("code")).isEqualTo("USER_ALREADY_IN_COMPANY");

        // Исправленную компанию можно снова подтвердить.
        ApiResponse confirmed = post("/internal/v1/admin/companies/" + companyId + "/confirm",
                adminToken, Role.ADMIN, Map.of("comment", "Данные исправлены"));
        assertThat(confirmed.status()).isEqualTo(200);
        assertThat(confirmed.body().get("status")).isEqualTo("ACTIVE");
    }

    @Test
    void concurrentAdminDecisionsDoNotOverwriteEachOther() throws Exception {
        AppUser owner = createUser("owner", "Владелец");
        Company company = createCompany("ООО «Вектор»", "7811001128", CompanyStatus.PENDING, owner);
        createUser("admin", "Администратор", Role.ADMIN);
        String adminToken = login("admin");

        List<Callable<ApiResponse>> calls = List.of(
                () -> post("/internal/v1/admin/companies/" + company.getId() + "/confirm",
                        adminToken, Role.ADMIN, Map.of("comment", "Подтверждено")),
                () -> post("/internal/v1/admin/companies/" + company.getId() + "/reject",
                        adminToken, Role.ADMIN, Map.of("reason", "Отклонено")));

        List<ApiResponse> responses = concurrently(calls);
        assertThat(responses).extracting(ApiResponse::status).containsExactlyInAnyOrder(200, 409);
        ApiResponse conflict = responses.stream()
                .filter(response -> response.status() == 409)
                .findFirst()
                .orElseThrow();
        assertThat(conflict.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");
        ApiResponse winner = responses.stream()
                .filter(response -> response.status() == 200)
                .findFirst()
                .orElseThrow();
        String expectedStatus = String.valueOf(winner.body().get("status"));
        assertThat(expectedStatus).isIn("ACTIVE", "REJECTED");
        assertThat(jdbc.queryForObject("select status from company where id = ?",
                String.class, company.getId())).isEqualTo(expectedStatus);
    }

    /** Запускает запросы одновременно, чтобы воспроизвести конкурентную запись. */
    private static List<ApiResponse> concurrently(List<Callable<ApiResponse>> calls) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch ready = new CountDownLatch(calls.size());
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ApiResponse>> futures = new ArrayList<>();
            for (Callable<ApiResponse> call : calls) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return call.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<ApiResponse> responses = new ArrayList<>();
            for (Future<ApiResponse> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            executor.shutdownNow();
        }
    }
}
