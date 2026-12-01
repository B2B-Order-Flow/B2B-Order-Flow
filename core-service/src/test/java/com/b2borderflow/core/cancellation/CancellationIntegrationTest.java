package com.b2borderflow.core.cancellation;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.request.TechResult;
import com.b2borderflow.core.sla.SlaMonitor;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Задача 6 недели 3: отмена по уровням обязательств — T19, T20, затраты и их
 * подтверждение, T21, T21b, T22 (принятие, отклонение, отзыв, истечение),
 * запрет отмены после активации (EC-08, EC-09, EC-20, EC-21, EC-22).
 */
class CancellationIntegrationTest extends WeekThreeApiSupport {

    @Autowired
    private SlaMonitor slaMonitor;

    @Test
    void unilateralCancellationClosesRequestAndOpenStages() {
        Flow flow = inApproval("LARGE");
        ApiResponse cancelled = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(cancelled, 200);
        assertThat(cancelled.body().get("status")).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject(
                "select count(*) from request_stage where request_id = ? "
                        + "and status in ('QUEUED', 'IN_PROGRESS', 'RETURNED')",
                Integer.class, flow.requestId())).isZero();
        Map<String, Object> cancellation = jdbc.queryForMap(
                "select method, status, initiator from cancellation_request where request_id = ?",
                flow.requestId());
        assertThat(cancellation.get("method")).isEqualTo("UNILATERAL");
        assertThat(cancellation.get("status")).isEqualTo("ACCEPTED");
        assertThat(cancellation.get("initiator")).isEqualTo("CLIENT");
        assertThat(notificationTypes(flow.requestId())).contains("CANCEL_RESOLVED");
    }

    @Test
    void cancellationIsForbiddenAfterActivation() {
        Flow flow = activated();
        ApiResponse unilateral = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(unilateral, 409);
        assertThat(unilateral.body().get("code")).isEqualTo("CANCEL_AFTER_ACTIVATION");

        ApiResponse agreement = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(agreement, 409);
        assertThat(agreement.body().get("code")).isEqualTo("CANCEL_AFTER_ACTIVATION");
    }

    @Test
    void clientAgreementWithCostsConfirmAndAccept() {
        Flow flow = workStarted();
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_TERMS_UNACCEPTABLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID cancellationId = UUID.fromString((String) created.body().get("id"));
        assertThat(created.body().get("status")).isEqualTo("OPEN");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");
        assertThat(created.body().get("termsReady")).isEqualTo(false);

        UUID installationId = stageId(flow, "INSTALLATION");
        assertThat(activePauseReasons(installationId)).contains("CANCEL_REVIEW");
        assertThat(jdbc.queryForObject(
                "select status from sla_timer where request_id = ? and kind = 'CANCEL_RESPONSE'",
                String.class, flow.requestId())).isEqualTo("RUNNING");

        // Второй открытый запрос запрещён.
        ApiResponse second = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(second, 409);
        assertThat(second.body().get("code")).isEqualTo("CANCEL_REQUEST_EXISTS");

        // Клиент не может принять условия до подтверждения затрат.
        ApiResponse earlyAccept = post("/internal/v1/cancellation-requests/" + cancellationId + "/accept",
                flow.clientToken(), Role.CLIENT_OWNER, Map.of("version", number(created.body().get("version"))));
        assertStatus(earlyAccept, 409);
        assertThat(earlyAccept.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");

        ApiResponse costs = post("/internal/v1/cancellation-requests/" + cancellationId + "/costs",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("amount", "45000.00",
                        "breakdown", List.of(Map.of("description", "Выезд и материалы",
                                "amount", "45000.00")),
                        "version", number(created.body().get("version"))));
        assertStatus(costs, 200);
        assertThat(costs.body().get("costAmount")).isEqualTo("45000.00");
        assertThat(costs.body().get("termsReady")).isEqualTo(false);

        ApiResponse confirmed = post("/internal/v1/cancellation-requests/" + cancellationId + "/confirm-costs",
                financeToken(), Role.FINANCE_CONTROLLER,
                Map.of("confirmed", true, "version", number(costs.body().get("version"))));
        assertStatus(confirmed, 200);
        assertThat(confirmed.body().get("termsReady")).isEqualTo(true);
        assertThat(notificationTypes(flow.requestId())).contains("CANCEL_TERMS_READY");

        ApiResponse accepted = post("/internal/v1/cancellation-requests/" + cancellationId + "/accept",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("version", number(confirmed.body().get("version"))));
        assertStatus(accepted, 200);
        assertThat(accepted.body().get("status")).isEqualTo("ACCEPTED");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject(
                "select status from sla_timer where request_id = ? and kind = 'CANCEL_RESPONSE'",
                String.class, flow.requestId())).isEqualTo("STOPPED");
    }

    @Test
    void operatorAgreementRequiresHeadApprovalBeforeClientAccepts() {
        Flow flow = contractConcludedNotStarted();
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID cancellationId = UUID.fromString((String) created.body().get("id"));
        assertThat(created.body().get("initiator")).isEqualTo("OPERATOR");
        assertThat(created.body().get("levelAtRequest")).isEqualTo(1);

        ApiResponse earlyAccept = post("/internal/v1/cancellation-requests/" + cancellationId + "/accept",
                flow.clientToken(), Role.CLIENT_OWNER, Map.of("version", number(created.body().get("version"))));
        assertStatus(earlyAccept, 409);

        ApiResponse approved = post("/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD,
                Map.of("version", number(created.body().get("version"))));
        assertStatus(approved, 200);
        assertThat(approved.body().get("approvedBy")).isEqualTo(flow.b2bHeadId().toString());
        // T21: руководитель подтверждает условия, заявка ждёт принятия клиентом.
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");

        ApiResponse accepted = post("/internal/v1/cancellation-requests/" + cancellationId + "/accept",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("version", number(approved.body().get("version"))));
        assertStatus(accepted, 200);
        assertThat(accepted.body().get("status")).isEqualTo("ACCEPTED");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCELLED");
    }

    @Test
    void objectiveReasonIsTwoStepAndClientRejectionOpensUnilateralCancellation() {
        Flow flow = contractConcludedNotStarted();
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CONNECTION_IMPOSSIBLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID cancellationId = UUID.fromString((String) created.body().get("id"));

        // До утверждения условий клиент ещё не может отклонить предложение.
        ApiResponse prematureReject = post("/internal/v1/cancellation-requests/" + cancellationId + "/reject",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("comment", "Условия не принимаю", "version", number(created.body().get("version"))));
        assertStatus(prematureReject, 409);
        assertThat(prematureReject.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");

        // Первое утверждение только готовит условия и не отменяет заявку.
        ApiResponse approved = post("/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD,
                Map.of("version", number(created.body().get("version"))));
        assertStatus(approved, 200);
        assertThat(approved.body().get("termsReady")).isEqualTo(true);
        assertThat(approved.body().get("method")).isEqualTo("AGREEMENT");
        assertThat(approved.body().get("unilateralAvailable")).isEqualTo(false);
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");

        long approvedVersion = number(approved.body().get("version"));
        ApiResponse rejected = post("/internal/v1/cancellation-requests/" + cancellationId + "/reject",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("comment", "Условия не принимаю", "version", approvedVersion));
        assertStatus(rejected, 200);
        // EC-22: при объективной причине отказ клиента не возвращает заявку.
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");
        assertThat(rejected.body().get("status")).isEqualTo("OPEN");
        assertThat(rejected.body().get("unilateralAvailable")).isEqualTo(true);
        long rejectedVersion = number(rejected.body().get("version"));
        assertThat(rejectedVersion).isGreaterThan(approvedVersion);
        assertThat(jdbc.queryForObject(
                "select version from cancellation_request where id = ?", Long.class, cancellationId))
                .isEqualTo(rejectedVersion);

        // Подтверждение из старого окна не отменяет заявку.
        ApiResponse staleApprove = post("/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD, Map.of("version", approvedVersion));
        assertStatus(staleApprove, 409);
        assertThat(staleApprove.body().get("code")).isEqualTo("VERSION_CONFLICT");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");

        // Окончательная отмена — отдельным подтверждением с актуальной версией.
        ApiResponse confirmed = post("/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD, Map.of("version", rejectedVersion));
        assertStatus(confirmed, 200);
        assertThat(confirmed.body().get("method")).isEqualTo("UNILATERAL");
        assertThat(confirmed.body().get("status")).isEqualTo("ACCEPTED");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCELLED");
    }

    @Test
    void objectiveReasonExpiryOpensUnilateralCancellationWithNewVersion() {
        Flow flow = contractConcludedNotStarted();
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CONNECTION_IMPOSSIBLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID cancellationId = UUID.fromString((String) created.body().get("id"));
        long createdVersion = number(created.body().get("version"));

        ApiResponse approved = post("/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD, Map.of("version", createdVersion));
        assertStatus(approved, 200);
        long approvedVersion = number(approved.body().get("version"));

        expireResponseTimer(flow);
        slaMonitor.processDueTimers();

        assertThat(jdbc.queryForObject(
                "select status from cancellation_request where id = ?", String.class, cancellationId))
                .isEqualTo("OPEN");
        assertThat(jdbc.queryForObject(
                "select version from cancellation_request where id = ?", Long.class, cancellationId))
                .isGreaterThan(approvedVersion);
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");

        ApiResponse staleApprove = post("/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD, Map.of("version", approvedVersion));
        assertStatus(staleApprove, 409);
        assertThat(staleApprove.body().get("code")).isEqualTo("VERSION_CONFLICT");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");

        long currentVersion = jdbc.queryForObject(
                "select version from cancellation_request where id = ?", Long.class, cancellationId);
        ApiResponse confirmed = post("/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD, Map.of("version", currentVersion));
        assertStatus(confirmed, 200);
        assertThat(confirmed.body().get("status")).isEqualTo("ACCEPTED");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCELLED");
    }

    @Test
    void withdrawReturnsRequestToPreviousStatusAndResumesTimers() {
        Flow flow = workStarted();
        UUID installationId = stageId(flow, "INSTALLATION");
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID cancellationId = UUID.fromString((String) created.body().get("id"));

        ApiResponse withdrawn = post("/internal/v1/cancellation-requests/" + cancellationId + "/withdraw",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("version", number(created.body().get("version"))));
        assertStatus(withdrawn, 200);
        assertThat(withdrawn.body().get("status")).isEqualTo("WITHDRAWN");
        assertThat(card(flow).body().get("status")).isEqualTo("IN_EXECUTION");
        assertThat(activePauseReasons(installationId)).isEmpty();
    }

    @Test
    void clientUnilateralAfterWorkStartedIsRejectedByMatrix() {
        Flow flow = workStarted();
        ApiResponse unilateral = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(unilateral, 409);
        assertThat(unilateral.body().get("code")).isEqualTo("CANCEL_METHOD_NOT_ALLOWED");

        ApiResponse managerUnilateral = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(managerUnilateral, 409);
        assertThat(managerUnilateral.body().get("code")).isEqualTo("CANCEL_METHOD_NOT_ALLOWED");
    }

    @Test
    void managerAtCommitmentLevelOneCannotCancelUnilaterallyAndCreatesAgreementRequest() {
        Flow flow = contractConcludedNotStarted();
        assertThat(card(flow).body().get("commitmentLevel")).isEqualTo(1);

        ApiResponse unilateral = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(unilateral, 409);
        assertThat(unilateral.body().get("code")).isEqualTo("CANCEL_METHOD_NOT_ALLOWED");

        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        assertThat(created.body().get("initiator")).isEqualTo("OPERATOR");
        assertThat(created.body().get("method")).isEqualTo("AGREEMENT");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");
    }

    @Test
    void clientResponseDeadlineExpiresRequest() {
        Flow flow = workStarted();
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(created, 201);
        expireResponseTimer(flow);

        slaMonitor.processDueTimers();

        assertThat(jdbc.queryForObject(
                "select status from cancellation_request where request_id = ?",
                String.class, flow.requestId())).isEqualTo("EXPIRED");
        assertThat(card(flow).body().get("status")).isEqualTo("IN_EXECUTION");
        assertThat(notificationTypes(flow.requestId())).contains("CANCEL_RESOLVED");
    }

    @Test
    void operatorResponseDeadlineEscalatesToHeadWithoutClosingRequest() {
        Flow flow = contractConcludedNotStarted();
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        expireResponseTimer(flow);

        slaMonitor.processDueTimers();

        assertThat(jdbc.queryForObject(
                "select status from cancellation_request where request_id = ?",
                String.class, flow.requestId())).isEqualTo("OPEN");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");
        assertThat(notificationTypes(flow.requestId())).contains("CONTROL_DEADLINE_BREACH");
    }

    // --- сценарии ---

    private Flow inApproval(String segment) {
        Flow flow = bootstrapWithManager(segment);
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD", "contractType", "CLIENT_FORM",
                "discountPercent", "15.00", "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("IN_APPROVAL");
        return flow;
    }

    private Flow contractConcludedNotStarted() {
        Flow flow = bootstrapWithManager("SMB");
        UUID techStageId = techCheckStage(flow);
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/accept-offer",
                flow.clientToken(), Role.CLIENT_OWNER, Map.of("version", requestVersion(flow))), 200);
        assertThat(card(flow).body().get("commitmentLevel")).isEqualTo(1);
        return flow;
    }

    private Flow workStarted() {
        Flow flow = contractConcludedNotStarted();
        UUID installationId = stageId(flow, "INSTALLATION");
        claimAs(installationId, flow.engineerToken(), Role.ENGINEER);
        assertThat(card(flow).body().get("commitmentLevel")).isEqualTo(2);
        return flow;
    }

    private Flow activated() {
        Flow flow = workStarted();
        UUID installationId = stageId(flow, "INSTALLATION");
        assertStatus(post("/internal/v1/stages/" + installationId + "/complete",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(installationId))), 200);
        UUID activationId = stageId(flow, "ACTIVATION");
        claimAs(activationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + activationId + "/activate",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(activationId))), 200);
        assertThat(card(flow).body().get("commitmentLevel")).isEqualTo(3);
        return flow;
    }

    // --- помощники ---

    private String financeToken() {
        if (jdbc.queryForObject("select count(*) from app_user where login = 'finance'",
                Integer.class) == 0) {
            createUser("finance", "Финансовый контролёр", Role.FINANCE_CONTROLLER);
        }
        return login("finance");
    }

    private void expireResponseTimer(Flow flow) {
        jdbc.update("update sla_timer set warn_at = now() - interval '2 minutes', "
                        + "due_at = now() - interval '1 minute', "
                        + "next_event_at = now() - interval '1 minute' "
                        + "where request_id = ? and kind = 'CANCEL_RESPONSE'",
                flow.requestId());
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
