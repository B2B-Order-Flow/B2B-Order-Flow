package com.b2borderflow.core.request;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Задача 7 недели 3: повторная ТВ (T15/T15b, EC-22), претензия до приёмки
 * (T17, EC-24) и изменение условий договора (T12)
 * (docs/system/status-model.md, 6.1, 6.1.2; sla.md, 6 и 8).
 */
class RecheckDefectContractIntegrationTest extends WeekThreeApiSupport {

    @Test
    void connectionImpossibleStartsRecheckAndReturnsToSameExecutionStage() {
        Flow flow = toExecution();
        UUID installationId = stageId(flow, "INSTALLATION");
        long installationVersion = claimAs(installationId, flow.engineerToken(), Role.ENGINEER);

        ApiResponse problem = post("/internal/v1/stages/" + installationId + "/problem",
                flow.engineerToken(), Role.ENGINEER,
                Map.of("problem", "CONNECTION_IMPOSSIBLE",
                        "comment", "Кабель не проходит, нужна повторная проверка",
                        "version", installationVersion));
        assertStatus(problem, 200);

        ApiResponse card = card(flow);
        assertThat(card.body().get("status")).isEqualTo("TECH_CHECK");
        assertThat(card.body().get("commitmentLevel")).isEqualTo(2);
        assertThat(stageOf(card, "RECHECK_TECH").get("status")).isEqualTo("QUEUED");
        assertThat(stageOf(card, "INSTALLATION").get("id")).isEqualTo(installationId.toString());
        assertThat(activePauseReasons(installationId)).containsExactly("RECHECK_TECH");
        assertThat(notificationTypes(flow.requestId())).contains("TECH_RECHECK_REQUIRED");

        UUID recheckId = stageId(flow, "RECHECK_TECH");
        long recheckVersion = claimAs(recheckId, flow.techToken(), Role.TECH_SPECIALIST);
        assertStatus(post("/internal/v1/stages/" + recheckId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", recheckVersion)), 200);

        ApiResponse back = card(flow);
        assertThat(back.body().get("status")).isEqualTo("IN_EXECUTION");
        // Условия не изменились: тот же этап исполнения, пауза снята, уровень сохранён.
        assertThat(stageOf(back, "INSTALLATION").get("id")).isEqualTo(installationId.toString());
        assertThat(stageOf(back, "INSTALLATION").get("status")).isEqualTo("IN_PROGRESS");
        assertThat(activePauseReasons(installationId)).isEmpty();
        assertThat(back.body().get("commitmentLevel")).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "select norm_minutes from sla_timer where stage_id = ? and kind = 'STAGE_SLA' "
                        + "order by created_at limit 1", Integer.class, installationId)).isNotNull();
    }

    @Test
    void recheckNoneStaysInTechCheckAndStoresValidatedReason() {
        Flow flow = toExecution();
        UUID installationId = stageId(flow, "INSTALLATION");
        long installationVersion = claimAs(installationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + installationId + "/problem",
                flow.engineerToken(), Role.ENGINEER,
                Map.of("problem", "CONNECTION_IMPOSSIBLE",
                        "comment", "Кабель не проходит", "version", installationVersion)), 200);

        UUID recheckId = stageId(flow, "RECHECK_TECH");
        long recheckVersion = claimAs(recheckId, flow.techToken(), Role.TECH_SPECIALIST);

        // Причина из чужого шага и OTHER без комментария не принимаются.
        ApiResponse foreignReason = post("/internal/v1/stages/" + recheckId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "NONE", "reasonCode", "LEGAL_TERMS_UNACCEPTABLE",
                        "version", recheckVersion));
        assertStatus(foreignReason, 422);
        ApiResponse otherWithoutComment = post("/internal/v1/stages/" + recheckId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "NONE", "reasonCode", "OTHER", "version", recheckVersion));
        assertStatus(otherWithoutComment, 422);

        ApiResponse none = post("/internal/v1/stages/" + recheckId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "NONE", "reasonCode", "TECH_NO_NETWORK",
                        "comment", "Сети оператора по адресу нет", "version", recheckVersion));
        assertStatus(none, 200);

        ApiResponse card = card(flow);
        // «Нет» на повторной ТВ не отклоняет заявку: она ждёт запроса на отмену.
        assertThat(card.body().get("status")).isEqualTo("TECH_CHECK");
        assertThat(stageOf(card, "RECHECK_TECH").get("status")).isEqualTo("DONE");
        assertThat(jdbc.queryForMap(
                "select tech_result, tech_reject_reason_code, tech_reject_reason "
                        + "from request where id = ?", flow.requestId()))
                .containsEntry("tech_result", "NONE")
                .containsEntry("tech_reject_reason_code", "TECH_NO_NETWORK")
                .containsEntry("tech_reject_reason", "Сети оператора по адресу нет");
        assertThat(jdbc.queryForObject(
                "select details->>'reasonCode' from audit_log where request_id = ? "
                        + "and action = 'REQUEST_TECH_RECHECK_FINISHED' "
                        + "order by created_at desc limit 1",
                String.class, flow.requestId())).isEqualTo("TECH_NO_NETWORK");

        // T15b «нет» — не первичное отклонение T05: уведомление о статусе
        // содержит результат и переход, а TECH_RESULT_NONE не отправляется.
        assertThat(notificationTypes(flow.requestId())).doesNotContain("TECH_RESULT_NONE");
        assertThat(jdbc.queryForObject(
                "select payload->>'transition' from notification where request_id = ? "
                        + "and event_type = 'STATUS_CHANGED' "
                        + "and payload->>'transition' = 'T15b' order by created_at desc limit 1",
                String.class, flow.requestId())).isEqualTo("T15b");
        assertThat(jdbc.queryForObject(
                "select payload->>'result' from notification where request_id = ? "
                        + "and event_type = 'STATUS_CHANGED' "
                        + "and payload->>'transition' = 'T15b' order by created_at desc limit 1",
                String.class, flow.requestId())).isEqualTo("NONE");

        ApiResponse cancellation = post("/internal/v1/requests/" + flow.requestId()
                        + "/cancellation-requests",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("reasonCode", "CLIENT_UNAVAILABLE", "version", requestVersion(flow)));
        assertStatus(cancellation, 201);
    }

    @Test
    void defectClaimStopsAcceptanceAndAllowsNewActAfterRemediation() {
        Flow flow = toExecution();
        activateInstallation(flow);

        // Акт отправлен: срок приёмки запущен.
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/sent",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertThat(acceptanceStatus(flow)).isEqualTo("RUNNING");

        ApiResponse claim = post("/internal/v1/requests/" + flow.requestId() + "/defect-claim",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reason", "Скорость ниже согласованной", "version", requestVersion(flow)));
        assertStatus(claim, 200);
        assertThat(stageOf(card(flow), "REMEDIATION").get("status")).isEqualTo("QUEUED");
        // T17: срок приёмки остановлен, заявка осталась ACTIVATED.
        assertThat(card(flow).body().get("status")).isEqualTo("ACTIVATED");
        assertThat(acceptanceStatus(flow)).isEqualTo("STOPPED");
        assertThat(notificationTypes(flow.requestId())).contains("DEFECT_CLAIMED");

        // Второй претензии при открытом устранении быть не может.
        ApiResponse second = post("/internal/v1/requests/" + flow.requestId() + "/defect-claim",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("reason", "Повторно", "version", requestVersion(flow)));
        assertStatus(second, 409);

        UUID remediationId = stageId(flow, "REMEDIATION");
        claimAs(remediationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + remediationId + "/complete",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(remediationId))), 200);
        assertThat(stageOf(card(flow), "REMEDIATION").get("status")).isEqualTo("DONE");

        // Повторная отправка акта запускает новый срок приёмки на полный норматив.
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/sent",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertThat(acceptanceStatus(flow)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject(
                "select count(*) from sla_timer where request_id = ? and kind = 'ACCEPTANCE'",
                Integer.class, flow.requestId())).isEqualTo(2);

        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/act/signed",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CLOSED");
    }

    @Test
    void clientContractChangeMovesToReworkAndResubmitResumesSameSigning() {
        Flow flow = toContractSigning();
        UUID signingId = stageId(flow, "CONTRACT_SIGNING");

        ApiResponse change = post("/internal/v1/requests/" + flow.requestId() + "/contract/change-request",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("comment", "Клиент просит другой срок оплаты", "version", requestVersion(flow)));
        assertStatus(change, 200);
        assertThat(change.body().get("status")).isEqualTo("REWORK");
        assertThat(activePauseReasons(signingId)).contains("REWORK");
        assertThat(notificationTypes(flow.requestId())).contains("CONTRACT_CHANGE_REQUESTED");

        ApiResponse resubmitted = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(resubmitted, 200);
        assertThat(resubmitted.body().get("status")).isEqualTo("CONTRACT_SIGNING");
        assertThat(stageOf(card(flow), "CONTRACT_SIGNING").get("id")).isEqualTo(signingId.toString());
        assertThat(activePauseReasons(signingId)).isEmpty();
    }

    @Test
    void contractChangeAfterSendingAllowsSendingNewContract() {
        Flow flow = toContractSigningWithManagerContract();

        ApiResponse sent = post("/internal/v1/requests/" + flow.requestId() + "/contract/sent",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(sent, 200);
        assertThat(sent.body().get("contractSentAt")).isNotNull();

        ApiResponse change = post("/internal/v1/requests/" + flow.requestId() + "/contract/change-request",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("comment", "Клиент просит другой срок оплаты", "version", requestVersion(flow)));
        assertStatus(change, 200);
        assertThat(change.body().get("status")).isEqualTo("REWORK");
        // Старая отправка больше не действует: новый договор отправляется заново.
        assertThat(change.body().get("contractSentAt")).isNull();

        ApiResponse resubmitted = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(resubmitted, 200);
        assertThat(resubmitted.body().get("status")).isEqualTo("CONTRACT_SIGNING");
        assertThat(resubmitted.body().get("contractSentAt")).isNull();

        ApiResponse sentAgain = post("/internal/v1/requests/" + flow.requestId() + "/contract/sent",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(sentAgain, 200);
        assertThat(sentAgain.body().get("contractSentAt")).isNotNull();
    }

    @Test
    void changedRecheckConditionsRebuildRouteAndRequireNewSigning() {
        Approvers approvers = createApprovers();
        Flow flow = toConstructionExecution(approvers);
        UUID constructionId = stageId(flow, "CONSTRUCTION");
        long version = claimAs(constructionId, flow.engineerToken(), Role.ENGINEER);

        ApiResponse problem = post("/internal/v1/stages/" + constructionId + "/problem",
                flow.engineerToken(), Role.ENGINEER,
                Map.of("problem", "CONNECTION_IMPOSSIBLE",
                        "comment", "По факту требуется другой объём работ",
                        "version", version));
        assertStatus(problem, 200);

        UUID recheckId = stageId(flow, "RECHECK_TECH");
        long recheckVersion = claimAs(recheckId, flow.techToken(), Role.TECH_SPECIALIST);
        ApiResponse result = post("/internal/v1/stages/" + recheckId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "WITH_CONSTRUCTION", "capex", "800000.00",
                        "constructionDays", 20, "version", recheckVersion));
        assertStatus(result, 200);

        ApiResponse inApproval = card(flow);
        assertThat(inApproval.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(inApproval.body().get("routeVersion")).isEqualTo(2);
        assertThat(inApproval.body().get("capex")).isEqualTo("800000.00");
        assertThat(inApproval.body().get("constructionDays")).isEqualTo(20);
        // Юридическое решение сохранено, финансовое и закупочное пересмотрены.
        Map<String, Object> legal = stageOf(inApproval, "LEGAL_APPROVAL");
        assertThat(legal.get("status")).isEqualTo("DONE");
        assertThat(jdbc.queryForObject(
                "select count(*) from approval_decision where stage_id = ? and superseded_at is null",
                Integer.class, UUID.fromString((String) legal.get("id")))).isEqualTo(1);
        assertThat(stageOf(inApproval, "FINANCE_APPROVAL").get("status")).isEqualTo("QUEUED");
        assertThat(stageOf(inApproval, "PROCUREMENT_APPROVAL").get("status")).isEqualTo("QUEUED");
        // Управленческое не открывается одновременно с профильными этапами пересборки.
        assertThat(stagesOf(inApproval)).extracting(stage -> stage.get("type"))
                .doesNotContain("MGMT_APPROVAL");

        UUID financeId = UUID.fromString((String) stageOf(inApproval, "FINANCE_APPROVAL").get("id"));
        UUID procurementId = UUID.fromString(
                (String) stageOf(inApproval, "PROCUREMENT_APPROVAL").get("id"));
        long financeVersion = idVersion(stageOf(inApproval, "FINANCE_APPROVAL"));
        long procurementVersion = idVersion(stageOf(inApproval, "PROCUREMENT_APPROVAL"));
        // Решения принимаются одновременно: второе должно видеть первое и создать
        // управленческую волну, иначе заявка зависает в IN_APPROVAL.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Future<ApiResponse> financeFuture = pool.submit(() -> {
                start.await();
                return approve(financeId, approvers.financeToken(), Role.FINANCE_CONTROLLER,
                        financeVersion);
            });
            Future<ApiResponse> procurementFuture = pool.submit(() -> {
                start.await();
                return approve(procurementId, approvers.procurementToken(),
                        Role.PROCUREMENT_SPECIALIST, procurementVersion);
            });
            start.countDown();
            assertStatus(financeFuture.get(30, TimeUnit.SECONDS), 200);
            assertStatus(procurementFuture.get(30, TimeUnit.SECONDS), 200);
        } catch (Exception ex) {
            throw new AssertionError("Параллельные решения не завершились", ex);
        } finally {
            pool.shutdownNow();
        }

        ApiResponse withManagement = card(flow);
        assertThat(withManagement.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(stageOf(withManagement, "MGMT_APPROVAL").get("status")).isEqualTo("QUEUED");
        assertStatus(approve(UUID.fromString((String) stageOf(withManagement, "MGMT_APPROVAL").get("id")),
                flow.b2bHeadToken(), Role.B2B_HEAD,
                idVersion(stageOf(withManagement, "MGMT_APPROVAL"))), 200);

        ApiResponse signing = card(flow);
        assertThat(signing.body().get("status")).isEqualTo("CONTRACT_SIGNING");
        // Старое подписание заменено новым: в истории оно SUPERSEDED, актуальный этап IN_PROGRESS.
        assertThat(stagesOf(signing).stream()
                .filter(stage -> "CONTRACT_SIGNING".equals(stage.get("type")))
                .map(stage -> stage.get("status"))
                .toList()).contains("SUPERSEDED", "IN_PROGRESS");
        assertThat(signing.body().get("contractSentAt")).isNull();

        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/concluded",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("contractNumber", "Д-2026/99", "concludedAt", "2026-11-02",
                        "version", requestVersion(flow))), 200);
        ApiResponse execution = card(flow);
        assertThat(execution.body().get("status")).isEqualTo("IN_EXECUTION");
        // Этап стройки не дублируется и возобновляется после нового подписания.
        assertThat(stageOf(execution, "CONSTRUCTION").get("id")).isEqualTo(constructionId.toString());
        assertThat(stageOf(execution, "CONSTRUCTION").get("status")).isEqualTo("IN_PROGRESS");
        assertThat(activePauseReasons(constructionId)).isEmpty();
        assertThat(stagesOf(execution)).extracting(stage -> stage.get("type"))
                .doesNotContain("INSTALLATION");
    }

    // --- сценарии ---

    private Flow toContractSigning() {
        Flow flow = bootstrapWithManager("SMB");
        UUID techStageId = techCheckStage(flow);
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
        return flow;
    }

    /** Подписание договора не-оферты: менеджер может отметить отправку. */
    private Flow toContractSigningWithManagerContract() {
        Flow flow = bootstrapWithManager("SMB");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD", "contractType", "STANDARD",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
        return flow;
    }

    private Flow toExecution() {
        Flow flow = toContractSigning();
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/accept-offer",
                flow.clientToken(), Role.CLIENT_OWNER, Map.of("version", requestVersion(flow))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("IN_EXECUTION");
        return flow;
    }

    private void activateInstallation(Flow flow) {
        UUID installationId = stageId(flow, "INSTALLATION");
        claimAs(installationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + installationId + "/complete",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(installationId))), 200);
        UUID activationId = stageId(flow, "ACTIVATION");
        claimAs(activationId, flow.engineerToken(), Role.ENGINEER);
        assertStatus(post("/internal/v1/stages/" + activationId + "/activate",
                flow.engineerToken(), Role.ENGINEER, Map.of("version", stageVersion(activationId))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("ACTIVATED");
    }

    /** SC-03-подобный маршрут: стройка, три профильных согласования и управленческое. */
    private Flow toConstructionExecution(Approvers approvers) {
        Flow flow = bootstrapWithManager("STRATEGIC");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "INDIVIDUAL", "contractType", "CLIENT_FORM",
                "discountPercent", "15.00", "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "WITH_CONSTRUCTION", "capex", "1200000.00",
                        "constructionDays", 10, "version", techVersion)), 200);

        ApiResponse card = card(flow);
        for (String[] approval : new String[][]{
                {"LEGAL_APPROVAL", approvers.lawyerToken(), "LAWYER"},
                {"FINANCE_APPROVAL", approvers.financeToken(), "FINANCE_CONTROLLER"},
                {"PROCUREMENT_APPROVAL", approvers.procurementToken(), "PROCUREMENT_SPECIALIST"}}) {
            assertStatus(approve(UUID.fromString((String) stageOf(card, approval[0]).get("id")),
                    approval[1], Role.valueOf(approval[2]),
                    idVersion(stageOf(card, approval[0]))), 200);
            card = card(flow);
        }
        assertStatus(approve(UUID.fromString((String) stageOf(card, "MGMT_APPROVAL").get("id")),
                flow.b2bHeadToken(), Role.B2B_HEAD,
                idVersion(stageOf(card, "MGMT_APPROVAL"))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/concluded",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("contractNumber", "Д-2026/77", "concludedAt", "2026-11-01",
                        "version", requestVersion(flow))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("IN_EXECUTION");
        return flow;
    }

    // --- помощники ---

    private String acceptanceStatus(Flow flow) {
        return jdbc.queryForObject(
                "select status from sla_timer where request_id = ? and kind = 'ACCEPTANCE' "
                        + "order by created_at desc limit 1",
                String.class, flow.requestId());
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
