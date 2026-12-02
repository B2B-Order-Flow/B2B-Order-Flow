package com.b2borderflow.core.request;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Задача 3 недели 3: решения согласующих (T08, T09, T11) — параллельные
 * согласования одной волны, возврат с ожиданием остальных решений, отклонение,
 * запрет самосогласования (docs/system/status-model.md, 6.1, 6.4; EC-05, EC-18).
 */
class ApprovalDecisionIntegrationTest extends WeekThreeApiSupport {

    @Test
    void twoParallelApprovalsOpenContractOnlyWhenWaveIsComplete() {
        Flow flow = inApprovalWithProfileWave("LARGE");
        Approvers approvers = createApprovers();

        ApiResponse card = card(flow);
        UUID legalId = UUID.fromString((String) stageOf(card, "LEGAL_APPROVAL").get("id"));
        UUID financeId = UUID.fromString((String) stageOf(card, "FINANCE_APPROVAL").get("id"));

        // Чужой этап: юрист не решает финансовое согласование.
        ApiResponse foreign = decide(financeId, approvers.lawyerToken(), Role.LAWYER,
                "APPROVE", idVersion(stageOf(card, "FINANCE_APPROVAL")), null, null);
        assertStatus(foreign, 403);
        assertThat(foreign.body().get("code")).isEqualTo("STAGE_NOT_IN_YOUR_QUEUE");

        ApiResponse legal = approve(legalId, approvers.lawyerToken(), Role.LAWYER,
                idVersion(stageOf(card, "LEGAL_APPROVAL")));
        assertStatus(legal, 200);
        assertThat(legal.body().get("status")).isEqualTo("DONE");
        // Второе согласование волны ещё не решено — заявка остаётся в IN_APPROVAL.
        assertThat(card(flow).body().get("status")).isEqualTo("IN_APPROVAL");

        // Повторное решение по закрытому этапу — 409 STAGE_ALREADY_DECIDED.
        ApiResponse again = approve(legalId, approvers.lawyerToken(), Role.LAWYER,
                number(legal.body().get("version")));
        assertStatus(again, 409);
        assertThat(again.body().get("code")).isEqualTo("STAGE_ALREADY_DECIDED");

        ApiResponse finance = approve(financeId, approvers.financeToken(), Role.FINANCE_CONTROLLER,
                idVersion(stageOf(card(flow), "FINANCE_APPROVAL")));
        assertStatus(finance, 200);
        assertThat(finance.body().get("status")).isEqualTo("DONE");

        ApiResponse signed = card(flow);
        assertThat(signed.body().get("status")).isEqualTo("CONTRACT_SIGNING");
        assertThat(stageOf(signed, "CONTRACT_SIGNING").get("status")).isEqualTo("IN_PROGRESS");
        assertThat(notificationTypes(flow.requestId())).contains("CONTRACT_READY");
    }

    @Test
    void returnWaitsForOtherDecisionsInWaveAndThenMovesToRework() {
        Flow flow = inApprovalWithProfileWave("LARGE");
        Approvers approvers = createApprovers();
        ApiResponse card = card(flow);
        UUID legalId = UUID.fromString((String) stageOf(card, "LEGAL_APPROVAL").get("id"));
        UUID financeId = UUID.fromString((String) stageOf(card, "FINANCE_APPROVAL").get("id"));

        ApiResponse returned = decide(legalId, approvers.lawyerToken(), Role.LAWYER,
                "RETURN", idVersion(stageOf(card, "LEGAL_APPROVAL")),
                "Уточните формулировку условий", null);
        assertStatus(returned, 200);
        assertThat(returned.body().get("status")).isEqualTo("RETURNED");
        // Волна ещё не завершена: заявка ждёт решения финансового контролёра.
        assertThat(card(flow).body().get("status")).isEqualTo("IN_APPROVAL");

        ApiResponse finance = approve(financeId, approvers.financeToken(), Role.FINANCE_CONTROLLER,
                idVersion(stageOf(card(flow), "FINANCE_APPROVAL")));
        assertStatus(finance, 200);

        ApiResponse rework = card(flow);
        assertThat(rework.body().get("status")).isEqualTo("REWORK");
        assertThat(stageOf(rework, "LEGAL_APPROVAL").get("status")).isEqualTo("RETURNED");
        assertThat(notificationTypes(flow.requestId())).contains("APPROVAL_RETURNED", "STATUS_CHANGED");
        assertThat(activePauseReasons(legalId)).contains("REWORK");
    }

    @Test
    void rejectClosesRequestAndCancelsOtherOpenStages() {
        Flow flow = inApprovalWithProfileWave("LARGE");
        Approvers approvers = createApprovers();
        ApiResponse card = card(flow);
        UUID legalId = UUID.fromString((String) stageOf(card, "LEGAL_APPROVAL").get("id"));

        ApiResponse rejected = decide(legalId, approvers.lawyerToken(), Role.LAWYER,
                "REJECT", idVersion(stageOf(card, "LEGAL_APPROVAL")),
                "Условия неприемлемы", "LEGAL_TERMS_UNACCEPTABLE");
        assertStatus(rejected, 200);

        ApiResponse after = card(flow);
        assertThat(after.body().get("status")).isEqualTo("REJECTED");
        assertThat(stageOf(after, "LEGAL_APPROVAL").get("status")).isEqualTo("REJECTED");
        assertThat(stageOf(after, "FINANCE_APPROVAL").get("status")).isEqualTo("CANCELLED");
        assertThat(notificationTypes(flow.requestId())).contains("APPROVAL_REJECTED");
        assertThat(jdbc.queryForObject(
                "select count(*) from request_stage where request_id = ? "
                        + "and status in ('QUEUED', 'IN_PROGRESS', 'RETURNED')",
                Integer.class, flow.requestId())).isZero();
    }

    @Test
    void takenApprovalCanBeDecidedOnlyByAssignee() {
        Flow flow = inApprovalWithProfileWave("LARGE");
        Approvers approvers = createApprovers();
        createUser("lawyer.second", "Второй юрист", Role.LAWYER);
        String secondLawyerToken = login("lawyer.second");

        ApiResponse card = card(flow);
        UUID legalId = UUID.fromString((String) stageOf(card, "LEGAL_APPROVAL").get("id"));
        ApiResponse claimed = post("/internal/v1/stages/" + legalId + "/claim",
                approvers.lawyerToken(), Role.LAWYER,
                Map.of("version", idVersion(stageOf(card, "LEGAL_APPROVAL"))));
        assertStatus(claimed, 200);
        long claimedVersion = number(claimed.body().get("version"));

        ApiResponse foreign = approve(legalId, secondLawyerToken, Role.LAWYER, claimedVersion);
        assertStatus(foreign, 403);
        assertThat(foreign.body().get("code")).isEqualTo("STAGE_NOT_IN_YOUR_QUEUE");

        ApiResponse decided = approve(legalId, approvers.lawyerToken(), Role.LAWYER,
                stageVersion(legalId));
        assertStatus(decided, 200);
        assertThat(decided.body().get("status")).isEqualTo("DONE");
    }

    @Test
    void managerCannotApproveOwnRequestEvenWithApprovalRole() {
        Flow flow = bootstrapWithManager("STRATEGIC");
        grantOperatorRole(flow.managerId(), Role.B2B_HEAD);
        UUID techStageId = techCheckStage(flow);
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);

        ApiResponse card = card(flow);
        Map<String, Object> management = stageOf(card, "MGMT_APPROVAL");
        UUID managementId = UUID.fromString((String) management.get("id"));

        ApiResponse self = approve(managementId, flow.managerToken(), Role.B2B_HEAD,
                idVersion(management));
        assertStatus(self, 403);
        assertThat(self.body().get("code")).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        // Отказ не меняет этап и не пишет решение.
        assertThat(card(flow).body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(stageOf(card(flow), "MGMT_APPROVAL").get("status")).isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject(
                "select count(*) from approval_decision where stage_id = ?",
                Integer.class, managementId)).isZero();

        ApiResponse decided = approve(managementId, flow.b2bHeadToken(), Role.B2B_HEAD,
                idVersion(stageOf(card(flow), "MGMT_APPROVAL")));
        assertStatus(decided, 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
    }

    // --- помощники ---

    private Flow inApprovalWithProfileWave(String segment) {
        Flow flow = bootstrapWithManager(segment);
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
        return flow;
    }

    private List<String> activePauseReasons(UUID stageId) {
        return jdbc.queryForList(
                "select p.reason_code from sla_pause p join sla_timer t on t.id = p.timer_id "
                        + "where t.stage_id = ? and p.ended_at is null",
                String.class, stageId);
    }

    private List<String> notificationTypes(UUID requestId) {
        return jdbc.queryForList(
                "select event_type from notification where request_id = ? order by created_at",
                String.class, requestId);
    }
}
