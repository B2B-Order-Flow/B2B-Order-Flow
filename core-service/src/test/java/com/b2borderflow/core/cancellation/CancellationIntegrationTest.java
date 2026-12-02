package com.b2borderflow.core.cancellation;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.company.CompanyMembership;
import com.b2borderflow.core.company.MembershipRole;
import com.b2borderflow.core.company.MembershipRoleId;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.request.TechResult;
import com.b2borderflow.core.sla.SlaMonitor;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import com.b2borderflow.core.user.AppUser;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
    void costsMustMatchBreakdownAndFitNumeric14Scale2() {
        Flow flow = workStarted();
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_TERMS_UNACCEPTABLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID cancellationId = UUID.fromString((String) created.body().get("id"));
        long version = number(created.body().get("version"));

        // Итог не совпадает с суммой позиций.
        ApiResponse mismatch = post("/internal/v1/cancellation-requests/" + cancellationId + "/costs",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("amount", "45000.00",
                        "breakdown", List.of(Map.of("description", "Выезд", "amount", "40000.00")),
                        "version", version));
        assertStatus(mismatch, 422);
        assertThat(mismatch.body().get("code")).isEqualTo("VALIDATION_FAILED");

        // Позиция выходит за numeric(14,2).
        ApiResponse positionTooLarge = post(
                "/internal/v1/cancellation-requests/" + cancellationId + "/costs",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("amount", "999999999999.99",
                        "breakdown", List.of(Map.of("description", "Выезд",
                                "amount", "1000000000000.00")),
                        "version", version));
        assertStatus(positionTooLarge, 422);

        // Итог выходит за numeric(14,2).
        ApiResponse totalTooLarge = post(
                "/internal/v1/cancellation-requests/" + cancellationId + "/costs",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("amount", "1000000000000.00",
                        "breakdown", List.of(Map.of("description", "Выезд",
                                "amount", "1000000000000.00")),
                        "version", version));
        assertStatus(totalTooLarge, 422);

        assertThat(jdbc.queryForObject(
                "select cost_amount from cancellation_request where id = ?",
                java.math.BigDecimal.class, cancellationId)).isNull();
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
        // T21b недоступен, пока клиент не отказался и срок не истёк: повторный
        // approve с актуальной версией не должен молча отменять заявку.
        ApiResponse repeatedApprove = post(
                "/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD, Map.of("version", approvedVersion));
        assertStatus(repeatedApprove, 409);
        assertThat(repeatedApprove.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");

        ApiResponse rejected = post("/internal/v1/cancellation-requests/" + cancellationId + "/reject",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("comment", "Условия не принимаю", "version", approvedVersion));
        assertStatus(rejected, 200);
        // EC-22: при объективной причине отказ клиента не возвращает заявку.
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");
        assertThat(rejected.body().get("status")).isEqualTo("OPEN");
        // До решения руководителя способ остаётся соглашением, готовность
        // односторонней отмены видна отдельным флагом — в том числе клиенту.
        assertThat(rejected.body().get("method")).isEqualTo("AGREEMENT");
        assertThat(rejected.body().get("unilateralAvailable")).isEqualTo(true);
        long rejectedVersion = number(rejected.body().get("version"));
        assertThat(rejectedVersion).isGreaterThan(approvedVersion);
        assertThat(jdbc.queryForObject(
                "select version from cancellation_request where id = ?", Long.class, cancellationId))
                .isEqualTo(rejectedVersion);
        ApiResponse headList = get("/internal/v1/requests/" + flow.requestId()
                + "/cancellation-requests", flow.b2bHeadToken(), Role.B2B_HEAD);
        assertStatus(headList, 200);
        assertThat(firstCancellation(headList).get("unilateralAvailable")).isEqualTo(true);
        assertThat(number(firstCancellation(headList).get("version"))).isEqualTo(rejectedVersion);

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

        // До истечения срока повторное утверждение не переводит в T21b.
        ApiResponse repeatedApprove = post(
                "/internal/v1/cancellation-requests/" + cancellationId + "/approve",
                flow.b2bHeadToken(), Role.B2B_HEAD, Map.of("version", approvedVersion));
        assertStatus(repeatedApprove, 409);
        assertThat(repeatedApprove.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");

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
        ApiResponse headList = get("/internal/v1/requests/" + flow.requestId()
                + "/cancellation-requests", flow.b2bHeadToken(), Role.B2B_HEAD);
        assertStatus(headList, 200);
        Map<String, Object> headView = firstCancellation(headList);
        assertThat(headView.get("unilateralAvailable")).isEqualTo(true);
        assertThat(number(headView.get("version"))).isEqualTo(currentVersion);

        ApiResponse clientList = get("/internal/v1/requests/" + flow.requestId()
                + "/cancellation-requests", flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(clientList, 200);
        assertThat(firstCancellation(clientList).get("unilateralAvailable")).isEqualTo(true);
        assertThat(firstCancellation(clientList).get("method")).isEqualTo("AGREEMENT");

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
    void withdrawAfterRecheckRestoresTechCheckAndKeepsNonCancellationPauses() {
        Flow flow = workStarted();
        UUID installationId = stageId(flow, "INSTALLATION");
        assertStatus(post("/internal/v1/stages/" + installationId + "/problem",
                flow.engineerToken(), Role.ENGINEER,
                Map.of("problem", "CONNECTION_IMPOSSIBLE",
                        "comment", "Кабель не проходит", "version", stageVersion(installationId))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("TECH_CHECK");
        UUID recheckId = stageId(flow, "RECHECK_TECH");
        assertThat(activePauseReasons(installationId)).containsExactly("RECHECK_TECH");

        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID cancellationId = UUID.fromString((String) created.body().get("id"));
        assertThat(card(flow).body().get("status")).isEqualTo("CANCEL_REQUESTED");
        // Замороженный этап повторной ТВ получает паузу отмены, этап исполнения
        // остаётся на своей паузе RECHECK_TECH.
        assertThat(activePauseReasons(recheckId)).containsExactly("CANCEL_REVIEW");
        assertThat(activePauseReasons(installationId)).containsExactly("RECHECK_TECH");

        ApiResponse withdrawn = post("/internal/v1/cancellation-requests/" + cancellationId + "/withdraw",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("version", number(created.body().get("version"))));
        assertStatus(withdrawn, 200);
        assertThat(withdrawn.body().get("status")).isEqualTo("WITHDRAWN");

        ApiResponse restored = card(flow);
        assertThat(restored.body().get("status")).isEqualTo("TECH_CHECK");
        assertThat(restored.body().get("closedAt")).isNull();
        assertThat(restored.body().get("previousStatus")).isNull();
        // Снята только пауза CANCEL_REVIEW: пауза повторной ТВ остаётся.
        assertThat(activePauseReasons(recheckId)).isEmpty();
        assertThat(activePauseReasons(installationId)).containsExactly("RECHECK_TECH");
        assertThat(timerStatus(recheckId)).isEqualTo("RUNNING");
        assertThat(timerStatus(installationId)).isEqualTo("PAUSED");
        assertThat(jdbc.queryForObject(
                "select count(*) from sla_pause p join sla_timer t on t.id = p.timer_id "
                        + "where t.request_id = ? and p.reason_code = 'CANCEL_REVIEW' "
                        + "and p.ended_at is not null",
                Integer.class, flow.requestId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select status from sla_timer where request_id = ? and kind = 'CANCEL_RESPONSE'",
                String.class, flow.requestId())).isEqualTo("STOPPED");
    }

    @Test
    void headRejectRestoresPreviousStatusAndResumesTimers() {
        Flow flow = workStarted();
        UUID installationId = stageId(flow, "INSTALLATION");
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID cancellationId = UUID.fromString((String) created.body().get("id"));

        ApiResponse rejected = post("/internal/v1/cancellation-requests/" + cancellationId + "/reject",
                flow.b2bHeadToken(), Role.B2B_HEAD,
                Map.of("comment", "Отклоняю отмену", "version", number(created.body().get("version"))));
        assertStatus(rejected, 200);
        assertThat(rejected.body().get("status")).isEqualTo("REJECTED");

        ApiResponse restored = card(flow);
        assertThat(restored.body().get("status")).isEqualTo("IN_EXECUTION");
        assertThat(restored.body().get("closedAt")).isNull();
        assertThat(activePauseReasons(installationId)).isEmpty();
        assertThat(timerStatus(installationId)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject(
                "select count(*) from sla_pause p join sla_timer t on t.id = p.timer_id "
                        + "where t.request_id = ? and p.reason_code = 'CANCEL_REVIEW' "
                        + "and p.ended_at is not null",
                Integer.class, flow.requestId())).isEqualTo(1);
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
    void managerAtCommitmentLevelZeroCancelsForClientWithClientReason() {
        Flow flow = bootstrapWithManager("SMB");
        assertThat(card(flow).body().get("commitmentLevel")).isEqualTo(0);

        ApiResponse cancelled = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(cancelled, 200);
        assertThat(cancelled.body().get("status")).isEqualTo("CANCELLED");
        Map<String, Object> cancellation = jdbc.queryForMap(
                "select method, initiator, requested_by from cancellation_request where request_id = ?",
                flow.requestId());
        assertThat(cancellation.get("method")).isEqualTo("UNILATERAL");
        // Менеджер действует по просьбе клиента: сторона — CLIENT, причина клиентская,
        // а автором действия в аудите остаётся менеджер (EC-08).
        assertThat(cancellation.get("initiator")).isEqualTo("CLIENT");
        assertThat(cancellation.get("requested_by")).isEqualTo(flow.managerId());
        assertThat(jdbc.queryForObject(
                "select actor_id from audit_log where request_id = ? "
                        + "and action = 'REQUEST_CANCELLED' order by created_at desc limit 1",
                UUID.class, flow.requestId())).isEqualTo(flow.managerId());
        assertThat(jdbc.queryForObject(
                "select details->>'actorRole' from audit_log where request_id = ? "
                        + "and action = 'REQUEST_CANCELLED' order by created_at desc limit 1",
                String.class, flow.requestId())).isEqualTo("SALES_MANAGER");
    }

    @Test
    void managerAtCommitmentLevelOneCancelsUnilaterallyOnClientRequest() {
        Flow flow = contractConcludedNotStarted();
        assertThat(card(flow).body().get("commitmentLevel")).isEqualTo(1);

        ApiResponse cancelled = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(cancelled, 200);
        assertThat(cancelled.body().get("status")).isEqualTo("CANCELLED");
        Map<String, Object> cancellation = jdbc.queryForMap(
                "select method, initiator, requested_by from cancellation_request where request_id = ?",
                flow.requestId());
        assertThat(cancellation.get("method")).isEqualTo("UNILATERAL");
        assertThat(cancellation.get("initiator")).isEqualTo("CLIENT");
        assertThat(cancellation.get("requested_by")).isEqualTo(flow.managerId());
    }

    @Test
    void managerCannotCancelUnilaterallyAfterWorkStarted() {
        Flow flow = workStarted();
        ApiResponse unilateral = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(unilateral, 409);
        assertThat(unilateral.body().get("code")).isEqualTo("CANCEL_METHOD_NOT_ALLOWED");
    }

    @Test
    void clientAdminAloneCannotCancelRequest() {
        Flow flow = contractConcludedNotStarted();
        String adminToken = addClientAdmin(flow);

        ApiResponse denied = post("/internal/v1/requests/" + flow.requestId() + "/cancel",
                adminToken, Role.CLIENT_ADMIN,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(denied, 403);
        assertThat(denied.body().get("code")).isEqualTo("ACCESS_DENIED");
        assertThat(card(flow).body().get("status")).isEqualTo("IN_EXECUTION");
    }

    @Test
    void draftCannotBeCancelledWithT19() {
        Flow flow = bootstrapWithManager("SMB");
        ApiResponse created = post("/internal/v1/requests", flow.clientToken(), Role.CLIENT_OWNER,
                requestPayload());
        assertStatus(created, 201);
        UUID draftId = UUID.fromString((String) created.body().get("id"));

        ApiResponse cancelled = post("/internal/v1/requests/" + draftId + "/cancel",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND",
                        "version", number(created.body().get("version"))));
        assertStatus(cancelled, 409);
        assertThat(cancelled.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(get("/internal/v1/requests/" + draftId, flow.clientToken(), Role.CLIENT_OWNER)
                .body().get("status")).isEqualTo("DRAFT");
    }

    @Test
    void frozenStageIsHiddenFromQueueAndCannotBeClaimedOrAssigned() {
        Flow flow = contractConcludedNotStarted();
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(created, 201);
        UUID installationId = stageId(flow, "INSTALLATION");

        ApiResponse queue = get("/internal/v1/stages?status=QUEUED",
                flow.engineerToken(), Role.ENGINEER);
        assertStatus(queue, 200);
        assertThat((List<Map<String, Object>>) queue.body().get("content"))
                .extracting(stage -> stage.get("id"))
                .doesNotContain(installationId.toString());

        long version = stageVersion(installationId);
        ApiResponse claim = post("/internal/v1/stages/" + installationId + "/claim",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", version));
        assertStatus(claim, 409);
        ApiResponse assign = post("/internal/v1/stages/" + installationId + "/assign",
                flow.coordinatorToken(), Role.COORDINATOR,
                Map.of("assigneeId", flow.engineerId().toString(), "version", version));
        assertStatus(assign, 409);

        Map<String, Object> stage = jdbc.queryForMap(
                "select status, assignee_id from request_stage where id = ?", installationId);
        assertThat(stage.get("status")).isEqualTo("QUEUED");
        assertThat(stage.get("assignee_id")).isNull();
        Map<String, Object> request = jdbc.queryForMap(
                "select work_started_at, commitment_level from request where id = ?", flow.requestId());
        assertThat(request.get("work_started_at")).isNull();
        assertThat(number(request.get("commitment_level"))).isEqualTo(1);
    }

    @Test
    void clientResponseDeadlineExpiresRequest() {
        Flow flow = workStarted();
        UUID installationId = stageId(flow, "INSTALLATION");
        ApiResponse created = post("/internal/v1/requests/" + flow.requestId() + "/cancellation-requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reasonCode", "CLIENT_CHANGED_MIND", "version", requestVersion(flow)));
        assertStatus(created, 201);
        expireResponseTimer(flow);

        slaMonitor.processDueTimers();

        assertThat(jdbc.queryForObject(
                "select status from cancellation_request where request_id = ?",
                String.class, flow.requestId())).isEqualTo("EXPIRED");
        ApiResponse restored = card(flow);
        assertThat(restored.body().get("status")).isEqualTo("IN_EXECUTION");
        assertThat(restored.body().get("closedAt")).isNull();
        assertThat(activePauseReasons(installationId)).isEmpty();
        assertThat(timerStatus(installationId)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject(
                "select count(*) from sla_pause p join sla_timer t on t.id = p.timer_id "
                        + "where t.request_id = ? and p.reason_code = 'CANCEL_REVIEW' "
                        + "and p.ended_at is not null",
                Integer.class, flow.requestId())).isEqualTo(1);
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

    /** Администратор компании без ролей владельца и инициатора заявки. */
    private String addClientAdmin(Flow flow) {
        AppUser admin = createUser("client.admin", "Администратор клиента");
        UUID companyId = jdbc.queryForObject(
                "select company_id from request where id = ?", UUID.class, flow.requestId());
        CompanyMembership membership = new CompanyMembership();
        membership.setCompanyId(companyId);
        membership.setUserId(admin.getId());
        membership.setAddedAt(OffsetDateTime.now(ZoneOffset.UTC));
        CompanyMembership saved = membershipRepository.saveAndFlush(membership);
        membershipRoleRepository.save(new MembershipRole(
                new MembershipRoleId(saved.getId(), Role.CLIENT_ADMIN)));
        return login("client.admin");
    }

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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstCancellation(ApiResponse response) {
        return ((List<Map<String, Object>>) response.body().get("content")).get(0);
    }

    private String timerStatus(UUID stageId) {
        return jdbc.queryForObject(
                "select status from sla_timer where stage_id = ? and kind = 'STAGE_SLA' "
                        + "order by created_at desc limit 1",
                String.class, stageId);
    }

    private List<String> notificationTypes(UUID requestId) {
        return jdbc.queryForList(
                "select event_type from notification where request_id = ? order by created_at",
                String.class, requestId);
    }
}
