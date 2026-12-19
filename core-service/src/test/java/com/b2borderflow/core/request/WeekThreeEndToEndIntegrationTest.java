package com.b2borderflow.core.request;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Сквозные сценарии недели 3: SC-02 (поток A1 — возврат юристом и повторная
 * отправка) и SC-03 (стройка, три профильных согласования и управленческое)
 * от подачи до закрытия, плюс запрещённые переходы
 * (docs/plan-week3.md, раздел 8; status-model.md, 6.4).
 */
class WeekThreeEndToEndIntegrationTest extends WeekThreeApiSupport {

    @Test
    void sc02WithLegalReturnPassesFromSubmissionToClosing() {
        Flow flow = bootstrapWithManager("LARGE");
        Approvers approvers = createApprovers();

        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "speedMbps", 500,
                "version", flow.requestVersion()));
        assertStatus(terms, 200);

        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);

        ApiResponse inApproval = card(flow);
        assertThat(inApproval.body().get("status")).isEqualTo("IN_APPROVAL");
        UUID legalId = UUID.fromString((String) stageOf(inApproval, "LEGAL_APPROVAL").get("id"));
        UUID financeId = UUID.fromString((String) stageOf(inApproval, "FINANCE_APPROVAL").get("id"));

        // A1: юрист возвращает, финансовое согласование доводит решение до конца.
        assertStatus(decide(legalId, approvers.lawyerToken(), Role.LAWYER, "RETURN",
                idVersion(stageOf(inApproval, "LEGAL_APPROVAL")),
                "Уточните условия договора", null), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("IN_APPROVAL");
        assertStatus(approve(financeId, approvers.financeToken(), Role.FINANCE_CONTROLLER,
                idVersion(stageOf(card(flow), "FINANCE_APPROVAL"))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("REWORK");

        // Менеджер убирает скидку: финансовое согласование больше не требуется.
        tools.jackson.databind.node.ObjectNode patch = objectMapper.createObjectNode();
        patch.putNull("discountPercent");
        patch.put("version", requestVersion(flow));
        assertStatus(patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER, patch), 200);
        ApiResponse resubmitted = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(resubmitted, 200);
        assertThat(resubmitted.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(resubmitted.body().get("routeVersion")).isEqualTo(2);
        // Возвращённое юридическое возобновлено на том же этапе.
        assertThat(stageOf(card(flow), "LEGAL_APPROVAL").get("id")).isEqualTo(legalId.toString());
        assertThat(stageOf(card(flow), "LEGAL_APPROVAL").get("status")).isEqualTo("IN_PROGRESS");

        assertStatus(approve(legalId, approvers.lawyerToken(), Role.LAWYER,
                idVersion(stageOf(card(flow), "LEGAL_APPROVAL"))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");

        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/concluded",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("contractNumber", "Д-2026/501", "concludedAt", "2026-11-10",
                        "version", requestVersion(flow))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("IN_EXECUTION");

        // T13 → монтаж → активация → акт → закрытие.
        UUID installationId = UUID.fromString((String) stageOf(card(flow), "INSTALLATION").get("id"));
        claimAs(installationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + installationId + "/complete",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(installationId))), 200);
        UUID activationId = UUID.fromString((String) stageOf(card(flow), "ACTIVATION").get("id"));
        claimAs(activationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + activationId + "/activate",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(activationId))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("ACTIVATED");

        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/sent",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/signed",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CLOSED");

        assertThat(auditActions(flow.requestId())).contains(
                "REQUEST_SUBMITTED",
                "REQUEST_COMMERCIAL_TERMS_SET",
                "REQUEST_TECH_RESULT_SET",
                "APPROVAL_RETURNED",
                "REQUEST_REWORK_RESUBMITTED",
                "ROUTE_REBUILT",
                "APPROVAL_DECIDED",
                "REQUEST_CONTRACT_CONCLUDED",
                "STAGE_ACTIVATED",
                "REQUEST_ACT_SENT",
                "REQUEST_ACT_SIGNED");
        assertThat(notificationTypes(flow.requestId())).contains(
                "REQUEST_SUBMITTED", "APPROVAL_RETURNED", "CONTRACT_READY",
                "SERVICE_ACTIVATED", "ACT_SENT", "REQUEST_CLOSED");
        assertThat(jdbc.queryForObject(
                "select count(*) from approval_decision where stage_id = ?",
                Integer.class, legalId)).isEqualTo(2);
    }

    @Test
    void sc03WithConstructionPassesFromSubmissionToClosing() {
        Flow flow = bootstrapWithManager("STRATEGIC");
        Approvers approvers = createApprovers();

        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "INDIVIDUAL",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "speedMbps", 1000,
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "WITH_CONSTRUCTION", "capex", "1200000.00",
                        "constructionDays", 10, "version", techVersion)), 200);

        ApiResponse inApproval = card(flow);
        assertThat(inApproval.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(inApproval.body().get("requestClass")).isEqualTo("LARGE");
        assertThat(stagesOf(inApproval)).extracting(stage -> stage.get("type"))
                .contains("LEGAL_APPROVAL", "FINANCE_APPROVAL", "PROCUREMENT_APPROVAL")
                .doesNotContain("MGMT_APPROVAL");

        assertStatus(approve(UUID.fromString((String) stageOf(inApproval, "LEGAL_APPROVAL").get("id")),
                approvers.lawyerToken(), Role.LAWYER,
                idVersion(stageOf(inApproval, "LEGAL_APPROVAL"))), 200);
        assertStatus(approve(UUID.fromString((String) stageOf(card(flow), "FINANCE_APPROVAL").get("id")),
                approvers.financeToken(), Role.FINANCE_CONTROLLER,
                idVersion(stageOf(card(flow), "FINANCE_APPROVAL"))), 200);
        assertStatus(approve(UUID.fromString((String) stageOf(card(flow), "PROCUREMENT_APPROVAL").get("id")),
                approvers.procurementToken(), Role.PROCUREMENT_SPECIALIST,
                idVersion(stageOf(card(flow), "PROCUREMENT_APPROVAL"))), 200);

        ApiResponse withManagement = card(flow);
        assertThat(withManagement.body().get("status")).isEqualTo("IN_APPROVAL");
        UUID managementId = UUID.fromString((String) stageOf(withManagement, "MGMT_APPROVAL").get("id"));
        // Очередь роли B2B_HEAD: enum-параметр не должен давать 400 MALFORMED_REQUEST.
        ApiResponse queue = get("/internal/v1/stages?queueRole=B2B_HEAD&status=QUEUED&size=100",
                flow.b2bHeadToken(), Role.B2B_HEAD);
        assertStatus(queue, 200);
        assertThat((List<Map<String, Object>>) queue.body().get("content"))
                .extracting(stage -> stage.get("id"))
                .contains(managementId.toString());
        assertStatus(approve(managementId, flow.b2bHeadToken(), Role.B2B_HEAD,
                idVersion(stageOf(withManagement, "MGMT_APPROVAL"))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");

        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/concluded",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("contractNumber", "Д-2026/503", "concludedAt", "2026-11-11",
                        "version", requestVersion(flow))), 200);
        ApiResponse execution = card(flow);
        assertThat(execution.body().get("status")).isEqualTo("IN_EXECUTION");
        UUID constructionId = UUID.fromString((String) stageOf(execution, "CONSTRUCTION").get("id"));
        assertThat(jdbc.queryForObject(
                "select norm_minutes from sla_timer where stage_id = ? and kind = 'STAGE_SLA'",
                Integer.class, constructionId)).isEqualTo(10 * 24 * 60);

        claimAs(constructionId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + constructionId + "/complete",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(constructionId))), 200);
        UUID installationId = UUID.fromString((String) stageOf(card(flow), "INSTALLATION").get("id"));
        claimAs(installationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + installationId + "/complete",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(installationId))), 200);
        UUID activationId = UUID.fromString((String) stageOf(card(flow), "ACTIVATION").get("id"));
        claimAs(activationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + activationId + "/activate",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(activationId))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("ACTIVATED");

        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/sent",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/signed",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CLOSED");

        assertThat(jdbc.queryForList(
                "select type from request_stage where request_id = ? and status = 'DONE' "
                        + "order by created_at", String.class, flow.requestId()))
                .contains("LEGAL_APPROVAL", "FINANCE_APPROVAL", "PROCUREMENT_APPROVAL",
                        "MGMT_APPROVAL", "CONTRACT_SIGNING", "CONSTRUCTION",
                        "INSTALLATION", "ACTIVATION", "CLOSING");
        assertThat(notificationTypes(flow.requestId())).contains(
                "CONTRACT_READY", "SERVICE_ACTIVATED", "REQUEST_CLOSED");
    }

    @Test
    void forbiddenTransitionsAreRejected() {
        Flow flow = bootstrapWithManager("SMB");
        UUID techStageId = techCheckStage(flow);

        // ТВ до взятия этапа и не техническим специалистом.
        ApiResponse byManager = post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("result", "AVAILABLE", "version", stageVersion(techStageId)));
        assertStatus(byManager, 403);

        // Решение согласующего по этапу ТВ — недопустимый переход.
        ApiResponse decisionOnTech = decide(techStageId, flow.b2bHeadToken(), Role.B2B_HEAD,
                "APPROVE", stageVersion(techStageId), null, null);
        assertStatus(decisionOnTech, 409);
        assertThat(decisionOnTech.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");

        // Возврат T09b не с этапа TECH_CHECK запрещён, а решение — только согласующим.
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);
        UUID signingId = stageId(flow, "CONTRACT_SIGNING");
        ApiResponse returnSigning = post("/internal/v1/stages/" + signingId + "/return",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("comment", "Не сюда", "version", stageVersion(signingId)));
        assertStatus(returnSigning, 409);

        // Действие из терминального статуса.
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/accept-offer",
                flow.clientToken(), Role.CLIENT_OWNER, Map.of("version", requestVersion(flow))), 200);
        UUID installationId = stageId(flow, "INSTALLATION");
        claimAs(installationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + installationId + "/complete",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(installationId))), 200);
        UUID activationId = stageId(flow, "ACTIVATION");
        claimAs(activationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + activationId + "/activate",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(activationId))), 200);
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/sent",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/signed",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CLOSED");

        ApiResponse cancelClosed = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "DUPLICATE", "version", requestVersion(flow)));
        assertStatus(cancelClosed, 409);
        assertThat(cancelClosed.body().get("code")).isEqualTo("CANCEL_AFTER_ACTIVATION");
    }

    // --- помощники ---

    private List<String> auditActions(UUID requestId) {
        return jdbc.queryForList("select action from audit_log where request_id = ?",
                String.class, requestId);
    }

    private List<String> notificationTypes(UUID requestId) {
        return jdbc.queryForList(
                "select event_type from notification where request_id = ? order by created_at",
                String.class, requestId);
    }
}
