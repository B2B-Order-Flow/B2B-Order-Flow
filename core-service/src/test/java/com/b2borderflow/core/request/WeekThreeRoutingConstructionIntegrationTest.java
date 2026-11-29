package com.b2borderflow.core.request;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.routing.RoutingRule;
import com.b2borderflow.core.support.WeekTwoApiSupport;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Неделя 3, задачи 2 и 5: окончательный маршрут на T06 (параллельная волна
 * профильных согласований, управленческое после них), T11 и цепочка
 * {@code CONSTRUCTION → INSTALLATION} для ТВ «со стройкой»
 * (docs/system/status-model.md, 6.1, 6.1.2, 6.2; routing-rules.md, 5–6).
 *
 * <p>Решения согласующих (задача 3) на этом шаге ещё не имеют HTTP-эндпоинта,
 * поэтому тест завершает этапы через {@link StageService#finishStage}; именно
 * этот вызов в дальнейшем делает обработчик решения.</p>
 */
class WeekThreeRoutingConstructionIntegrationTest extends WeekTwoApiSupport {

    @Autowired
    private StageService stageService;

    @Autowired
    private RequestStageRepository stageRepository;

    @Test
    void techResultAvailableStartsProfileWaveInParallelAndManagementAfterIt() {
        Flow flow = bootstrapWithManager("STRATEGIC");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long stageVersion = claimStage(techStageId, flow.techToken());

        ApiResponse result = post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", stageVersion));
        assertStatus(result, 200);
        assertThat(result.body().get("status")).isEqualTo("DONE");

        ApiResponse card = get("/internal/v1/requests/" + flow.requestId(),
                flow.managerToken(), Role.SALES_MANAGER);
        assertThat(card.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(card.body().get("requestClass")).isEqualTo("LARGE");
        assertThat(card.body().get("routeVersion")).isEqualTo(1);

        Map<String, Object> legal = stageOfType(card, "LEGAL_APPROVAL");
        Map<String, Object> finance = stageOfType(card, "FINANCE_APPROVAL");
        assertThat(legal.get("status")).isEqualTo("QUEUED");
        assertThat(legal.get("queueRole")).isEqualTo("LAWYER");
        assertThat(legal.get("requiredByRules")).isEqualTo(List.of(RoutingRule.R01.code()));
        assertThat(finance.get("status")).isEqualTo("QUEUED");
        assertThat(finance.get("queueRole")).isEqualTo("FINANCE_CONTROLLER");
        assertThat(finance.get("requiredByRules"))
                .isEqualTo(List.of(RoutingRule.R03.code()));
        assertThat(stages(card))
                .extracting(stage -> stage.get("type"))
                .doesNotContain("MGMT_APPROVAL", "CONTRACT_SIGNING");

        // Волна 1 ещё не завершена: управленческое не создаётся.
        finishApproval(flow.requestId(), RequestStageType.LEGAL_APPROVAL);
        ApiResponse afterLegal = card(flow);
        assertThat(afterLegal.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(stages(afterLegal))
                .extracting(stage -> stage.get("type"))
                .doesNotContain("MGMT_APPROVAL");

        // Последнее профильное согласование завершает волну 1 и открывает волну 2.
        finishApproval(flow.requestId(), RequestStageType.FINANCE_APPROVAL);
        ApiResponse afterProfiles = card(flow);
        assertThat(afterProfiles.body().get("status")).isEqualTo("IN_APPROVAL");
        Map<String, Object> management = stageOfType(afterProfiles, "MGMT_APPROVAL");
        assertThat(management.get("status")).isEqualTo("QUEUED");
        assertThat(management.get("queueRole")).isEqualTo("B2B_HEAD");
        assertThat(management.get("requiredByRules"))
                .isEqualTo(List.of(RoutingRule.R07.code()));

        // T11: после управленческого заявка уходит на подписание договора.
        finishApproval(flow.requestId(), RequestStageType.MGMT_APPROVAL);
        ApiResponse signed = card(flow);
        assertThat(signed.body().get("status")).isEqualTo("CONTRACT_SIGNING");
        Map<String, Object> contract = stageOfType(signed, "CONTRACT_SIGNING");
        assertThat(contract.get("status")).isEqualTo("IN_PROGRESS");
        assertThat(contract.get("assigneeId")).isEqualTo(flow.managerId().toString());
        assertThat(notificationTypes(flow.requestId())).contains("CONTRACT_READY");
    }

    @Test
    void managementOnlyRouteStartsManagementWaveWithoutProfiles() {
        Flow flow = bootstrapWithManager("STRATEGIC");
        UUID techStageId = techCheckStage(flow);
        long stageVersion = claimStage(techStageId, flow.techToken());

        ApiResponse result = post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", stageVersion));
        assertStatus(result, 200);

        ApiResponse card = card(flow);
        assertThat(card.body().get("status")).isEqualTo("IN_APPROVAL");
        Map<String, Object> management = stageOfType(card, "MGMT_APPROVAL");
        assertThat(management.get("status")).isEqualTo("QUEUED");
        assertThat(stages(card))
                .extracting(stage -> stage.get("type"))
                .doesNotContain("LEGAL_APPROVAL", "FINANCE_APPROVAL", "PROCUREMENT_APPROVAL");

        finishApproval(flow.requestId(), RequestStageType.MGMT_APPROVAL);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
    }

    @Test
    void managementApprovalStaysPlannedWhenCapexThresholdChangesBetweenWaves() {
        Flow flow = bootstrapWithManager("SMB");
        UUID techStageId = techCheckStage(flow);
        long stageVersion = claimStage(techStageId, flow.techToken());

        ApiResponse result = post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "WITH_CONSTRUCTION", "capex", "800000.00",
                        "constructionDays", 10, "version", stageVersion));
        assertStatus(result, 200);

        ApiResponse card = card(flow);
        assertThat(card.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(stages(card))
                .extracting(stage -> stage.get("type"))
                .doesNotContain("MGMT_APPROVAL");

        // Порог поднят после T06: управленческое уже запланировано и не исчезает.
        setCapexManagementThreshold("1000000");
        finishApproval(flow.requestId(), RequestStageType.FINANCE_APPROVAL);
        finishApproval(flow.requestId(), RequestStageType.PROCUREMENT_APPROVAL);

        ApiResponse afterProfiles = card(flow);
        assertThat(afterProfiles.body().get("status")).isEqualTo("IN_APPROVAL");
        Map<String, Object> management = stageOfType(afterProfiles, "MGMT_APPROVAL");
        assertThat(management.get("status")).isEqualTo("QUEUED");
        assertThat(management.get("requiredByRules"))
                .isEqualTo(List.of(RoutingRule.R08.code()));

        finishApproval(flow.requestId(), RequestStageType.MGMT_APPROVAL);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
    }

    @Test
    void managementApprovalIsNotAddedWhenCapexThresholdChangesBetweenWaves() {
        Flow flow = bootstrapWithManager("SMB");
        UUID techStageId = techCheckStage(flow);
        long stageVersion = claimStage(techStageId, flow.techToken());

        ApiResponse result = post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "WITH_CONSTRUCTION", "capex", "300000.00",
                        "constructionDays", 10, "version", stageVersion));
        assertStatus(result, 200);

        ApiResponse card = card(flow);
        assertThat(card.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(stages(card))
                .extracting(stage -> stage.get("type"))
                .doesNotContain("MGMT_APPROVAL");

        // Порог снижен после T06: в зафиксированном маршруте управленческого нет.
        setCapexManagementThreshold("100000");
        finishApproval(flow.requestId(), RequestStageType.FINANCE_APPROVAL);
        finishApproval(flow.requestId(), RequestStageType.PROCUREMENT_APPROVAL);

        ApiResponse afterProfiles = card(flow);
        assertThat(afterProfiles.body().get("status")).isEqualTo("CONTRACT_SIGNING");
        assertThat(stages(afterProfiles))
                .extracting(stage -> stage.get("type"))
                .doesNotContain("MGMT_APPROVAL");
    }

    @Test
    void withConstructionRequiresCapexAndTerm() {
        Flow flow = bootstrapWithManager("SMB");
        UUID techStageId = techCheckStage(flow);
        long stageVersion = claimStage(techStageId, flow.techToken());

        Map<String, Object> withoutCapex = Map.of(
                "result", "WITH_CONSTRUCTION", "constructionDays", 10,
                "version", stageVersion);
        assertValidationFailed(flow, techStageId, withoutCapex, "capex");

        Map<String, Object> withoutTerm = Map.of(
                "result", "WITH_CONSTRUCTION", "capex", "300000.00",
                "version", stageVersion);
        assertValidationFailed(flow, techStageId, withoutTerm, "constructionDays");

        Map<String, Object> zeroCapex = Map.of(
                "result", "WITH_CONSTRUCTION", "capex", "0.00", "constructionDays", 10,
                "version", stageVersion);
        assertValidationFailed(flow, techStageId, zeroCapex, "capex");

        Map<String, Object> wrongMoneyFormat = Map.of(
                "result", "WITH_CONSTRUCTION", "capex", "300000", "constructionDays", 10,
                "version", stageVersion);
        assertValidationFailed(flow, techStageId, wrongMoneyFormat, "capex");

        Map<String, Object> zeroDays = Map.of(
                "result", "WITH_CONSTRUCTION", "capex", "300000.00", "constructionDays", 0,
                "version", stageVersion);
        assertValidationFailed(flow, techStageId, zeroDays, "constructionDays");

        ApiResponse accepted = post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "WITH_CONSTRUCTION", "capex", "300000.00",
                        "constructionDays", 10, "version", stageVersion));
        assertStatus(accepted, 200);

        ApiResponse card = card(flow);
        assertThat(card.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(card.body().get("techResult")).isEqualTo("WITH_CONSTRUCTION");
        assertThat(card.body().get("capex")).isEqualTo("300000.00");
        assertThat(card.body().get("constructionDays")).isEqualTo(10);
    }

    @Test
    void constructionChainStartsAfterContractAndUsesTermAsSlaNorm() {
        Flow flow = bootstrapWithManager("STRATEGIC");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "INDIVIDUAL",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long stageVersion = claimStage(techStageId, flow.techToken());

        ApiResponse result = post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "WITH_CONSTRUCTION", "capex", "1200000.00",
                        "constructionDays", 10, "version", stageVersion));
        assertStatus(result, 200);

        ApiResponse card = card(flow);
        assertThat(card.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(card.body().get("capex")).isEqualTo("1200000.00");
        assertThat(card.body().get("constructionDays")).isEqualTo(10);
        assertThat(stages(card))
                .extracting(stage -> stage.get("type"))
                .contains("LEGAL_APPROVAL", "FINANCE_APPROVAL", "PROCUREMENT_APPROVAL")
                .doesNotContain("MGMT_APPROVAL", "CONSTRUCTION");

        assertThat(stageOfType(card, "FINANCE_APPROVAL").get("requiredByRules"))
                .isEqualTo(List.of(RoutingRule.R03.code(), RoutingRule.R05.code()));
        assertThat(stageOfType(card, "PROCUREMENT_APPROVAL").get("requiredByRules"))
                .isEqualTo(List.of(RoutingRule.R06.code()));

        finishApproval(flow.requestId(), RequestStageType.LEGAL_APPROVAL);
        finishApproval(flow.requestId(), RequestStageType.FINANCE_APPROVAL);
        finishApproval(flow.requestId(), RequestStageType.PROCUREMENT_APPROVAL);

        ApiResponse afterProfiles = card(flow);
        assertThat(afterProfiles.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(stageOfType(afterProfiles, "MGMT_APPROVAL").get("status")).isEqualTo("QUEUED");

        finishApproval(flow.requestId(), RequestStageType.MGMT_APPROVAL);
        ApiResponse afterApprovals = card(flow);
        assertThat(afterApprovals.body().get("status")).isEqualTo("CONTRACT_SIGNING");

        ApiResponse concluded = post("/internal/v1/requests/" + flow.requestId() + "/contract/concluded",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("contractNumber", "Д-2026/77",
                        "concludedAt", "2026-11-01",
                        "version", number(afterApprovals.body().get("version"))));
        assertStatus(concluded, 200);
        assertThat(concluded.body().get("status")).isEqualTo("IN_EXECUTION");

        Map<String, Object> construction = stageOfType(concluded, "CONSTRUCTION");
        assertThat(construction.get("status")).isEqualTo("QUEUED");
        assertThat(construction.get("queueRole")).isEqualTo("ENGINEER");

        UUID constructionId = UUID.fromString((String) construction.get("id"));
        assertThat(jdbc.queryForObject(
                "select norm_minutes from sla_timer where stage_id = ? "
                        + "and kind = 'STAGE_SLA' and status = 'RUNNING'",
                Integer.class, constructionId)).isEqualTo(10 * 24 * 60);

        String engineerToken = login("engineer");
        ApiResponse claimed = post("/internal/v1/stages/" + constructionId + "/claim",
                engineerToken, Role.ENGINEER, Map.of("version", 0));
        assertStatus(claimed, 200);
        assertThat(card(flow).body().get("commitmentLevel")).isEqualTo(2);

        ApiResponse constructionDone = post("/internal/v1/stages/" + constructionId + "/complete",
                engineerToken, Role.ENGINEER,
                Map.of("version", number(claimed.body().get("version"))));
        assertStatus(constructionDone, 200);

        ApiResponse afterConstruction = card(flow);
        assertThat(afterConstruction.body().get("status")).isEqualTo("IN_EXECUTION");
        Map<String, Object> installation = stageOfType(afterConstruction, "INSTALLATION");
        assertThat(installation.get("status")).isEqualTo("QUEUED");
        assertThat(installation.get("queueRole")).isEqualTo("ENGINEER");
        assertThat(stageOfType(afterConstruction, "CONSTRUCTION").get("status")).isEqualTo("DONE");
    }

    // --- помощники ---

    @AfterEach
    void restoreRoutingThresholds() {
        setCapexManagementThreshold("500000");
    }

    private void setCapexManagementThreshold(String value) {
        jdbc.update("update routing_config set config_value = ?::jsonb where config_key = ?",
                value, "capex_mgmt_threshold_rub");
    }

    private void assertValidationFailed(Flow flow, UUID stageId, Map<String, Object> body,
                                        String field) {
        ApiResponse response = post("/internal/v1/stages/" + stageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST, body);
        assertThat(response.status()).isEqualTo(422);
        assertThat(response.body().get("code")).isEqualTo("VALIDATION_FAILED");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> violations =
                (List<Map<String, Object>>) response.body().get("violations");
        assertThat(violations).extracting(violation -> violation.get("field")).contains(field);
    }

    private void finishApproval(UUID requestId, RequestStageType type) {
        RequestStage stage = stageRepository
                .findByRequestIdAndRouteVersionOrderByCreatedAtAsc(requestId, 1)
                .stream()
                .filter(candidate -> candidate.getType() == type)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет этапа " + type));
        stageService.finishStage(stage, RequestStageStatus.DONE, OffsetDateTime.now());
    }

    private ApiResponse card(Flow flow) {
        return get("/internal/v1/requests/" + flow.requestId(),
                flow.managerToken(), Role.SALES_MANAGER);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> stages(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("stages");
    }

    private static Map<String, Object> stageOfType(ApiResponse response, String type) {
        return stages(response).stream()
                .filter(stage -> type.equals(stage.get("type")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("В карточке нет этапа " + type));
    }

    private List<String> notificationTypes(UUID requestId) {
        return jdbc.queryForList(
                "select event_type from notification where request_id = ? order by created_at",
                String.class, requestId);
    }
}
