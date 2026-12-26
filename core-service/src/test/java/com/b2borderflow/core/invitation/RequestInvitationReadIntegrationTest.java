package com.b2borderflow.core.invitation;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import com.b2borderflow.core.user.AppUser;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * Границы чтения наблюдателя после принятия приглашения: клиентский маршрут, история без
 * служебных полей и очередь менеджера, которая не должна пополняться приглашениями.
 */
class RequestInvitationReadIntegrationTest extends WeekThreeApiSupport {

    private static final Set<String> CLIENT_AUDIT_FIELDS = Set.of(
            "id", "createdAt", "actorId", "actorRole", "action",
            "fromStatus", "toStatus", "comment");

    @Test
    void acceptedInvitationOpensClientRouteAndSanitizedHistoryUntilRevoke() {
        Flow flow = bootstrapWithManager("LARGE");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("IN_APPROVAL");
        // Поля UI-08, доступные только оператору: значения заданы, чтобы проверить их отсутствие у клиента.
        jdbc.update("update request set capex = 800000.00, construction_days = 20, "
                + "is_gov_customer = true where id = ?", flow.requestId());

        AppUser observer = createUser("observer", "Наблюдатель");
        ApiResponse invitation = post(invitationPathForRequest(flow.requestId()),
                flow.clientToken(), Role.CLIENT_OWNER, Map.of("login", "observer"));
        assertStatus(invitation, 201);
        UUID invitationId = UUID.fromString((String) invitation.body().get("id"));
        String observerToken = login("observer");

        // План с волнами согласований: у оператора есть правила и роли очередей.
        ApiResponse managerRoute = get(routePath(flow.requestId()), flow.managerToken(), Role.SALES_MANAGER);
        assertStatus(managerRoute, 200);
        List<Map<String, Object>> managerStages = listOfMaps(managerRoute.body().get("stages"));
        List<Object> planTypes = managerStages.stream().map(stage -> stage.get("type")).toList();
        assertThat(planTypes).contains("LEGAL_APPROVAL", "FINANCE_APPROVAL");
        assertThat(managerStages).anySatisfy(stage ->
                assertThat(listOf(stage.get("requiredByRules"))).isNotEmpty());

        // До принятия маршрут и история закрыты.
        assertThat(get(routePath(flow.requestId()), observerToken, null).status()).isEqualTo(404);
        assertThat(get(historyPath(flow.requestId()), observerToken, null).status()).isEqualTo(404);

        assertStatus(request(HttpMethod.POST, acceptPath(invitationId),
                authorizedHeaders(observerToken, null), null), 200);

        // Оператор видит segment/isGovCustomer/capex/constructionDays; клиент и наблюдатель — нет.
        ApiResponse managerCard = card(flow);
        assertStatus(managerCard, 200);
        assertThat(managerCard.body())
                .containsEntry("segment", "LARGE")
                .containsEntry("isGovCustomer", true)
                .containsEntry("capex", "800000.00")
                .containsEntry("constructionDays", 20);
        ApiResponse observerCard = get("/internal/v1/requests/" + flow.requestId(), observerToken, null);
        assertStatus(observerCard, 200);
        assertThat(observerCard.body()).doesNotContainKeys(
                "segment", "isGovCustomer", "capex", "constructionDays");
        ApiResponse roleClientCard = get("/internal/v1/requests/" + flow.requestId(),
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(roleClientCard, 200);
        assertThat(roleClientCard.body()).doesNotContainKeys(
                "segment", "isGovCustomer", "capex", "constructionDays");
        ApiResponse observerList = get("/internal/v1/requests?status=IN_APPROVAL&size=100",
                observerToken, null);
        assertStatus(observerList, 200);
        assertThat(content(observerList))
                .filteredOn(row -> flow.requestId().toString().equals(row.get("id")))
                .singleElement().satisfies(row -> assertThat(row).doesNotContainKeys(
                        "segment", "isGovCustomer", "capex", "constructionDays"));
        ApiResponse roleClientList = get("/internal/v1/requests?status=IN_APPROVAL&size=100",
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(roleClientList, 200);
        assertThat(content(roleClientList))
                .filteredOn(row -> flow.requestId().toString().equals(row.get("id")))
                .singleElement().satisfies(row -> assertThat(row).doesNotContainKeys(
                        "segment", "isGovCustomer", "capex", "constructionDays"));

        // После принятия наблюдателю отдаётся клиентский план: те же этапы без служебных полей.
        ApiResponse clientRoute = get(routePath(flow.requestId()), observerToken, null);
        assertStatus(clientRoute, 200);
        assertThat(clientRoute.body()).containsEntry("requestId", flow.requestId().toString());
        List<Map<String, Object>> clientStages = listOfMaps(clientRoute.body().get("stages"));
        assertThat(clientStages.stream().map(stage -> stage.get("type")).toList())
                .containsExactlyElementsOf(planTypes);
        assertThat(clientStages).allSatisfy(stage -> assertThat(stage)
                .doesNotContainKeys("queueRole", "requiredByRules", "assigneeId", "assigneeName", "sla"));
        assertThat(clientStages).allSatisfy(stage -> assertThat(stage).containsKeys("type", "wave"));

        // Клиентская история: только поля интерфейса, без details и правил маршрутизации.
        ApiResponse clientHistory = get(historyPath(flow.requestId()), observerToken, null);
        assertStatus(clientHistory, 200);
        List<Map<String, Object>> history = content(clientHistory);
        assertThat(history).extracting(entry -> entry.get("action"))
                .contains("REQUEST_SUBMITTED", "REQUEST_COMMERCIAL_TERMS_SET");
        for (Map<String, Object> entry : history) {
            assertThat(entry.keySet()).isSubsetOf(CLIENT_AUDIT_FIELDS);
            assertThat(entry).doesNotContainKeys("details", "correlationId", "companyId",
                    "requestId", "entityType", "entityId");
        }
        Map<String, Object> clientTermsEntry = history.stream()
                .filter(entry -> "REQUEST_COMMERCIAL_TERMS_SET".equals(entry.get("action")))
                .findFirst()
                .orElseThrow();
        assertThat(clientTermsEntry.keySet()).isSubsetOf(CLIENT_AUDIT_FIELDS);
        assertThat(clientTermsEntry).doesNotContainKeys("details", "actorId", "actorRole");

        // Событие клиента сохраняет автора; событие сотрудника оператора — нет.
        Map<String, Object> clientSubmittedEntry = history.stream()
                .filter(entry -> "REQUEST_SUBMITTED".equals(entry.get("action")))
                .findFirst()
                .orElseThrow();
        assertThat(clientSubmittedEntry).containsEntry("actorRole", "CLIENT_OWNER");
        assertThat(clientSubmittedEntry.get("actorId")).isNotNull();

        // Оператор по-прежнему получает полную служебную запись с requiredByRules.
        ApiResponse managerHistory = get(historyPath(flow.requestId()), flow.managerToken(), Role.SALES_MANAGER);
        assertStatus(managerHistory, 200);
        Map<String, Object> managerTermsEntry = content(managerHistory).stream()
                .filter(entry -> "REQUEST_COMMERCIAL_TERMS_SET".equals(entry.get("action")))
                .findFirst()
                .orElseThrow();
        assertThat(managerTermsEntry).containsKey("details");
        assertThat(managerTermsEntry).containsEntry("actorRole", "SALES_MANAGER");
        assertThat(managerTermsEntry.get("actorId")).isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> managerDetails = (Map<String, Object>) managerTermsEntry.get("details");
        assertThat(listOf(managerDetails.get("requiredByRules"))).isNotEmpty();

        // После отзыва закрыты карточка, маршрут и история.
        ApiResponse revoked = request(HttpMethod.POST, revokePath(invitationId),
                authorizedHeaders(flow.clientToken(), Role.CLIENT_OWNER), null);
        assertStatus(revoked, 200);
        assertThat(revoked.body().get("state")).isEqualTo("REVOKED");
        assertThat(get(routePath(flow.requestId()), observerToken, null).status()).isEqualTo(404);
        assertThat(get(historyPath(flow.requestId()), observerToken, null).status()).isEqualTo(404);
        assertThat(get("/internal/v1/requests/" + flow.requestId(), observerToken, null).status())
                .isEqualTo(404);
    }

    @Test
    void invitedRequestStaysInNormalListButDoesNotEnterManagerQueueBeforeChecks() {
        Flow flow = bootstrapWithManager("SMB");
        ApiResponse created = post("/internal/v1/requests", flow.clientToken(), Role.CLIENT_OWNER,
                requestPayload());
        assertStatus(created, 201);
        UUID requestId = UUID.fromString((String) created.body().get("id"));

        ApiResponse invitation = post(invitationPathForRequest(requestId),
                flow.clientToken(), Role.CLIENT_OWNER, Map.of("login", "sales.manager"));
        assertStatus(invitation, 201);
        UUID invitationId = UUID.fromString((String) invitation.body().get("id"));
        assertStatus(request(HttpMethod.POST, acceptPath(invitationId),
                authorizedHeaders(flow.managerToken(), Role.SALES_MANAGER), null), 200);

        // Заявка в DATA_CHECK, но обязательные проверки ещё не выполнены.
        jdbc.update("update request set status = 'DATA_CHECK', status_changed_at = now(), "
                        + "submitted_at = now(), debt_amount = 99.00 where id = ?", requestId);

        // В обычном списке вместе с приглашённой заявкой — клиентская версия без сумм.
        ApiResponse normalList = get("/internal/v1/requests?status=DATA_CHECK&size=100",
                flow.managerToken(), Role.SALES_MANAGER);
        assertStatus(normalList, 200);
        List<Map<String, Object>> normalRows = content(normalList);
        assertThat(normalRows).extracting(row -> row.get("id")).contains(requestId.toString());
        assertThat(normalRows).filteredOn(row -> requestId.toString().equals(row.get("id")))
                .singleElement().satisfies(row -> assertThat(row)
                        .doesNotContainKeys("managerId", "debtAmount", "crmManagerId"));

        // В очередь менеджера приглашение не добавляет: старые правила требуют три проверки.
        ApiResponse queueBeforeChecks = get(
                "/internal/v1/requests?status=DATA_CHECK&unassigned=true&size=100",
                flow.managerToken(), Role.SALES_MANAGER);
        assertStatus(queueBeforeChecks, 200);
        assertThat(content(queueBeforeChecks)).extracting(row -> row.get("id"))
                .doesNotContain(requestId.toString());

        for (String system : List.of("CRM", "BILLING", "REGISTRY")) {
            jdbc.update("insert into external_check (request_id, system, status, attempts, checked_at) "
                    + "values (?, ?, 'OK', 1, now())", requestId, system);
        }
        ApiResponse queueAfterChecks = get(
                "/internal/v1/requests?status=DATA_CHECK&unassigned=true&size=100",
                flow.managerToken(), Role.SALES_MANAGER);
        assertStatus(queueAfterChecks, 200);
        List<Map<String, Object>> queueRows = content(queueAfterChecks);
        assertThat(queueRows).extracting(row -> row.get("id")).contains(requestId.toString());
        assertThat(queueRows).filteredOn(row -> requestId.toString().equals(row.get("id")))
                .singleElement().satisfies(row -> assertThat(row).containsEntry("debtAmount", "99.00"));
    }

    private static String invitationPathForRequest(UUID requestId) {
        return "/internal/v1/requests/" + requestId + "/invitations";
    }

    private static String acceptPath(UUID invitationId) {
        return "/internal/v1/invitations/" + invitationId + "/accept";
    }

    private static String revokePath(UUID invitationId) {
        return "/internal/v1/invitations/" + invitationId + "/revoke";
    }

    private static String routePath(UUID requestId) {
        return "/internal/v1/requests/" + requestId + "/route";
    }

    private static String historyPath(UUID requestId) {
        return "/internal/v1/requests/" + requestId + "/history";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> content(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("content");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> listOf(Object value) {
        return value == null ? List.of() : (List<Object>) value;
    }
}
