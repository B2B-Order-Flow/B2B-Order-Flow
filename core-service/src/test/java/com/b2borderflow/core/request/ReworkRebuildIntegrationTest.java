package com.b2borderflow.core.request;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Задача 4 недели 3: доработка и пересборка (T09b, T10, T12, EC-13) —
 * правка данных, новая ревизия, сохранение принятых решений по scope_hash,
 * повторная отправка возобновляет тот же этап ТВ и его таймер
 * (docs/system/status-model.md, 6.1; routing-rules.md, 6.1 и 7).
 */
class ReworkRebuildIntegrationTest extends WeekThreeApiSupport {

    @Test
    void techReturnThenPatchAndResubmitResumesSameTechCheckAndRebuildsRoute() {
        Flow flow = bootstrapWithManager("LARGE");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());

        ApiResponse returned = post("/internal/v1/stages/" + techStageId + "/return",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("comment", "Уточните скорость и уберите скидку", "version", techVersion));
        assertStatus(returned, 200);
        assertThat(returned.body().get("status")).isEqualTo("RETURNED");
        ApiResponse rework = card(flow);
        assertThat(rework.body().get("status")).isEqualTo("REWORK");
        assertThat(activePauseReasons(techStageId)).contains("REWORK");

        // Merge-patch: скорость меняется, скидка очищается явным null.
        tools.jackson.databind.node.ObjectNode changes = objectMapper.createObjectNode();
        changes.put("speedMbps", 500);
        changes.putNull("discountPercent");
        changes.put("version", requestVersion(flow));
        ApiResponse patched = patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER, changes);
        assertStatus(patched, 200);
        assertThat(patched.body().get("requestedSpeedMbps")).isEqualTo(100);
        Map<String, Object> offer = ((List<Map<String, Object>>) patched.body().get("offers")).get(0);
        assertThat(offer.get("speedMbps")).isEqualTo(500);
        assertThat(offer.get("discountPercent")).isNull();

        ApiResponse resubmitted = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(resubmitted, 200);
        assertThat(resubmitted.body().get("status")).isEqualTo("TECH_CHECK");
        assertThat(resubmitted.body().get("routeVersion")).isEqualTo(2);

        Map<String, Object> techStage = stageOf(card(flow), "TECH_CHECK");
        assertThat(techStage.get("id")).isEqualTo(techStageId.toString());
        assertThat(techStage.get("status")).isEqualTo("IN_PROGRESS");
        assertThat(techStage.get("routeVersion")).isEqualTo(2);
        // Автопауза REWORK снята: таймер снова идёт с прежним stageId.
        assertThat(activePauseReasons(techStageId)).isEmpty();
        assertThat(jdbc.queryForObject(
                "select status from sla_timer where stage_id = ? and kind = 'STAGE_SLA'",
                String.class, techStageId)).isEqualTo("RUNNING");

        // Ревизии: отправка, доработка и пересборка маршрута.
        ApiResponse revisions = get("/internal/v1/requests/" + flow.requestId() + "/revisions",
                flow.managerToken(), Role.SALES_MANAGER);
        assertStatus(revisions, 200);
        List<Map<String, Object>> content = (List<Map<String, Object>>) revisions.body().get("content");
        assertThat(content).extracting(revision -> revision.get("reason"))
                .containsExactly("RECALC", "REWORK", "SUBMIT");
        Map<String, Object> reworkRevision = content.get(1);
        assertThat((List<Map<String, Object>>) reworkRevision.get("changes"))
                .extracting(change -> change.get("field"))
                .contains("speedMbps", "contractType");

        // План маршрута показывает и ещё не созданное согласование по новой версии.
        ApiResponse route = get("/internal/v1/requests/" + flow.requestId() + "/route",
                flow.managerToken(), Role.SALES_MANAGER);
        assertStatus(route, 200);
        assertThat((List<Map<String, Object>>) route.body().get("stages"))
                .extracting(stage -> stage.get("type"))
                .contains("TECH_CHECK", "LEGAL_APPROVAL")
                .doesNotContain("FINANCE_APPROVAL");

        // T06 после доработки: финансовое согласование исчезло, осталось юридическое.
        Map<String, Object> tech = stageOf(card(flow), "TECH_CHECK");
        ApiResponse result = post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", idVersion(tech)));
        assertStatus(result, 200);
        ApiResponse inApproval = card(flow);
        assertThat(inApproval.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(stagesOf(inApproval)).extracting(stage -> stage.get("type"))
                .contains("LEGAL_APPROVAL")
                .doesNotContain("FINANCE_APPROVAL");
    }

    @Test
    void addingLegalApprovalReopensManagementDecision() {
        Approvers approvers = createApprovers();
        Flow flow = bootstrapWithManager("STRATEGIC");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD",
                "contractType", "OFFER",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);

        // Договор-оферта: у стратегической заявки есть только управленческое.
        ApiResponse beforeRework = card(flow);
        assertThat(beforeRework.body().get("status")).isEqualTo("IN_APPROVAL");
        Map<String, Object> management = stageOf(beforeRework, "MGMT_APPROVAL");
        UUID managementId = UUID.fromString((String) management.get("id"));
        assertStatus(approve(managementId, flow.b2bHeadToken(), Role.B2B_HEAD,
                idVersion(management)), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");

        // Клиент просит изменить условия; договор клиента добавляет юридическое.
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/change-request",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("comment", "Нужен договор по форме клиента", "version", requestVersion(flow))), 200);
        assertStatus(patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("contractType", "CLIENT_FORM", "version", requestVersion(flow))), 200);

        ApiResponse resubmitted = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(resubmitted, 200);
        assertThat(resubmitted.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(resubmitted.body().get("routeVersion")).isEqualTo(2);

        // Новое профильное согласование пересматривает управленческое решение:
        // старое решение устарело, новый управленческий этап ждёт юриста.
        assertThat(jdbc.queryForObject(
                "select count(*) from approval_decision where stage_id = ? and superseded_at is not null",
                Integer.class, managementId)).isEqualTo(1);
        ApiResponse afterRebuild = card(flow);
        assertThat(stageOf(afterRebuild, "LEGAL_APPROVAL").get("status")).isEqualTo("QUEUED");
        assertThat(stagesOf(afterRebuild)).extracting(stage -> stage.get("type"))
                .doesNotContain("MGMT_APPROVAL");

        Map<String, Object> legal = stageOf(afterRebuild, "LEGAL_APPROVAL");
        assertStatus(approve(UUID.fromString((String) legal.get("id")),
                approvers.lawyerToken(), Role.LAWYER, idVersion(legal)), 200);

        ApiResponse withManagement = card(flow);
        assertThat(withManagement.body().get("status")).isEqualTo("IN_APPROVAL");
        Map<String, Object> newManagement = stageOf(withManagement, "MGMT_APPROVAL");
        assertThat(newManagement.get("status")).isEqualTo("QUEUED");
        assertThat(newManagement.get("id")).isNotEqualTo(managementId.toString());
        assertStatus(approve(UUID.fromString((String) newManagement.get("id")),
                flow.b2bHeadToken(), Role.B2B_HEAD, idVersion(newManagement)), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
    }

    @Test
    void removingLegalApprovalReopensManagementDecision() {
        Approvers approvers = createApprovers();
        Flow flow = bootstrapWithManager("STRATEGIC");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD",
                "contractType", "CLIENT_FORM",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "AVAILABLE", "version", techVersion)), 200);

        // Договор клиента у стратегической заявки: юридическое и управленческое.
        ApiResponse inApproval = card(flow);
        assertThat(inApproval.body().get("status")).isEqualTo("IN_APPROVAL");
        Map<String, Object> legal = stageOf(inApproval, "LEGAL_APPROVAL");
        assertStatus(approve(UUID.fromString((String) legal.get("id")),
                approvers.lawyerToken(), Role.LAWYER, idVersion(legal)), 200);

        ApiResponse withManagement = card(flow);
        Map<String, Object> management = stageOf(withManagement, "MGMT_APPROVAL");
        UUID managementId = UUID.fromString((String) management.get("id"));
        assertStatus(approve(managementId, flow.b2bHeadToken(), Role.B2B_HEAD,
                idVersion(management)), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");

        // Клиент просит изменить условия; оферта исключает юридическое согласование.
        assertStatus(post("/internal/v1/requests/" + flow.requestId() + "/contract/change-request",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("comment", "Переходим на оферту", "version", requestVersion(flow))), 200);
        assertStatus(patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("contractType", "OFFER", "version", requestVersion(flow))), 200);

        ApiResponse resubmitted = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(resubmitted, 200);
        // Управленческое остаётся обязательным; юридическое из маршрута ушло,
        // поэтому его прежнее решение не должно удерживать управленческое.
        assertThat(resubmitted.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(resubmitted.body().get("routeVersion")).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "select count(*) from approval_decision where stage_id = ? and superseded_at is not null",
                Integer.class, managementId)).isEqualTo(1);

        ApiResponse afterRebuild = card(flow);
        assertThat(stagesOf(afterRebuild)).extracting(stage -> stage.get("type"))
                .doesNotContain("LEGAL_APPROVAL");
        Map<String, Object> newManagement = stageOf(afterRebuild, "MGMT_APPROVAL");
        assertThat(newManagement.get("status")).isEqualTo("QUEUED");
        assertThat(newManagement.get("id")).isNotEqualTo(managementId.toString());

        assertStatus(approve(UUID.fromString((String) newManagement.get("id")),
                flow.b2bHeadToken(), Role.B2B_HEAD, idVersion(newManagement)), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
    }

    @Test
    void rebuildKeepsApprovalsWithUnchangedScopeAndSupersedesChangedOnes() {
        Flow flow = bootstrapWithManager("STRATEGIC");
        Approvers approvers = createApprovers();
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "INDIVIDUAL",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/tech-result",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("result", "WITH_CONSTRUCTION", "capex", "1200000.00",
                        "constructionDays", 10, "version", techVersion)), 200);

        ApiResponse card = card(flow);
        UUID legalId = UUID.fromString((String) stageOf(card, "LEGAL_APPROVAL").get("id"));
        UUID financeId = UUID.fromString((String) stageOf(card, "FINANCE_APPROVAL").get("id"));
        UUID procurementId = UUID.fromString((String) stageOf(card, "PROCUREMENT_APPROVAL").get("id"));

        assertStatus(approve(legalId, approvers.lawyerToken(), Role.LAWYER,
                idVersion(stageOf(card, "LEGAL_APPROVAL"))), 200);
        assertStatus(approve(financeId, approvers.financeToken(), Role.FINANCE_CONTROLLER,
                idVersion(stageOf(card(flow), "FINANCE_APPROVAL"))), 200);
        ApiResponse procurementReturned = decide(procurementId, approvers.procurementToken(),
                Role.PROCUREMENT_SPECIALIST, "RETURN",
                idVersion(stageOf(card(flow), "PROCUREMENT_APPROVAL")),
                "Уточните сроки поставки", null);
        assertStatus(procurementReturned, 200);
        assertThat(card(flow).body().get("status")).isEqualTo("REWORK");

        // Скорость входит в область решения финансового, но не юридического и закупочного.
        assertStatus(patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("speedMbps", 600, "version", requestVersion(flow))), 200);

        ApiResponse resubmitted = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(resubmitted, 200);
        assertThat(resubmitted.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(resubmitted.body().get("routeVersion")).isEqualTo(2);

        ApiResponse afterRebuild = card(flow);
        // Юридическое решение сохранено: тот же этап, статус DONE, решение активно.
        Map<String, Object> legal = stageOf(afterRebuild, "LEGAL_APPROVAL");
        assertThat(legal.get("id")).isEqualTo(legalId.toString());
        assertThat(legal.get("status")).isEqualTo("DONE");
        assertThat(jdbc.queryForObject(
                "select count(*) from approval_decision where stage_id = ? and superseded_at is null",
                Integer.class, legalId)).isEqualTo(1);

        // Финансовое решение потеряло силу: новое решение и новый этап.
        assertThat(jdbc.queryForObject(
                "select count(*) from approval_decision where stage_id = ? and superseded_at is not null",
                Integer.class, financeId)).isEqualTo(1);
        Map<String, Object> finance = stageOf(afterRebuild, "FINANCE_APPROVAL");
        assertThat(finance.get("id")).isNotEqualTo(financeId.toString());
        assertThat(finance.get("status")).isEqualTo("QUEUED");

        // Возвращённое закупочное возобновлено на том же этапе тому же согласующему.
        Map<String, Object> procurement = stageOf(afterRebuild, "PROCUREMENT_APPROVAL");
        assertThat(procurement.get("id")).isEqualTo(procurementId.toString());
        assertThat(procurement.get("status")).isEqualTo("IN_PROGRESS");

        // Дальше волна завершается, создаётся управленческое, затем T11.
        assertStatus(approve(UUID.fromString((String) finance.get("id")),
                approvers.financeToken(), Role.FINANCE_CONTROLLER, idVersion(finance)), 200);
        assertStatus(approve(UUID.fromString((String) procurement.get("id")),
                approvers.procurementToken(), Role.PROCUREMENT_SPECIALIST,
                idVersion(procurement)), 200);
        ApiResponse withManagement = card(flow);
        assertThat(withManagement.body().get("status")).isEqualTo("IN_APPROVAL");
        assertThat(stageOf(withManagement, "MGMT_APPROVAL").get("status")).isEqualTo("QUEUED");
        assertStatus(approve(UUID.fromString((String) stageOf(withManagement, "MGMT_APPROVAL").get("id")),
                flow.b2bHeadToken(), Role.B2B_HEAD,
                idVersion(stageOf(withManagement, "MGMT_APPROVAL"))), 200);
        assertThat(card(flow).body().get("status")).isEqualTo("CONTRACT_SIGNING");
    }

    @Test
    void resubmitAfterRemovingReturnedLastApprovalGoesToContractSigning() {
        Flow flow = bootstrapWithManager("LARGE");
        Approvers approvers = createApprovers();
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

        ApiResponse card = card(flow);
        assertThat(card.body().get("status")).isEqualTo("IN_APPROVAL");
        UUID legalId = UUID.fromString((String) stageOf(card, "LEGAL_APPROVAL").get("id"));
        UUID financeId = UUID.fromString((String) stageOf(card, "FINANCE_APPROVAL").get("id"));
        assertStatus(approve(legalId, approvers.lawyerToken(), Role.LAWYER,
                idVersion(stageOf(card, "LEGAL_APPROVAL"))), 200);
        ApiResponse returned = decide(financeId, approvers.financeToken(), Role.FINANCE_CONTROLLER,
                "RETURN", idVersion(stageOf(card(flow), "FINANCE_APPROVAL")),
                "Скидка не согласована", null);
        assertStatus(returned, 200);
        assertThat(card(flow).body().get("status")).isEqualTo("REWORK");

        // Скидка убрана: правило R-03 больше не применяется, финансовое согласование снимается.
        tools.jackson.databind.node.ObjectNode patch = objectMapper.createObjectNode();
        patch.putNull("discountPercent");
        patch.put("version", requestVersion(flow));
        assertStatus(patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER, patch), 200);

        ApiResponse resubmitted = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(resubmitted, 200);
        // Возвращённый этап снят, других открытых согласований нет — сразу договор.
        assertThat(resubmitted.body().get("status")).isEqualTo("CONTRACT_SIGNING");
        assertThat(resubmitted.body().get("routeVersion")).isEqualTo(2);

        ApiResponse after = card(flow);
        assertThat(stageOf(after, "LEGAL_APPROVAL").get("status")).isEqualTo("DONE");
        // Снятый этап остаётся в истории старой версии маршрута.
        assertThat(jdbc.queryForObject(
                "select status from request_stage where id = ?", String.class, financeId))
                .isEqualTo("CANCELLED");
        assertThat(stageOf(after, "CONTRACT_SIGNING").get("status")).isEqualTo("IN_PROGRESS");
    }

    @Test
    void patchOfferOnlyFieldsBumpsRequestVersionAndRejectsStaleWrite() {
        Flow flow = bootstrapWithManager("LARGE");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        assertStatus(post("/internal/v1/stages/" + techStageId + "/return",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("comment", "Уточните скорость", "version", techVersion)), 200);

        long before = requestVersion(flow);
        ApiResponse patched = patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("speedMbps", 500, "version", before));
        assertStatus(patched, 200);
        // Изменилось только поле предложения, но версия заявки обязана вырасти.
        assertThat(number(patched.body().get("version"))).isGreaterThan(before);

        ApiResponse stale = patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("speedMbps", 600, "version", before));
        assertStatus(stale, 409);
        assertThat(stale.body().get("code")).isEqualTo("VERSION_CONFLICT");
    }

    @Test
    void reworkRulesRejectIllegalActions() {
        Flow flow = bootstrapWithManager("LARGE");
        // Resubmit вне REWORK.
        ApiResponse illegal = post("/internal/v1/requests/" + flow.requestId() + "/resubmit",
                flow.managerToken(), Role.SALES_MANAGER, Map.of("version", requestVersion(flow)));
        assertStatus(illegal, 409);
        assertThat(illegal.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");

        // PATCH вне REWORK.
        ApiResponse patchIllegal = patch("/internal/v1/requests/" + flow.requestId() + "/data",
                flow.managerToken(), Role.SALES_MANAGER,
                Map.of("address", "Новый адрес", "version", requestVersion(flow)));
        assertStatus(patchIllegal, 409);
    }

    @Test
    void techReturnNotifiesAuthorWithoutInternalComment() {
        Flow flow = bootstrapWithManager("LARGE");
        ApiResponse terms = setCommercialTerms(flow, Map.of(
                "tariffType", "STANDARD",
                "contractType", "CLIENT_FORM",
                "discountPercent", "15.00",
                "version", flow.requestVersion()));
        assertStatus(terms, 200);
        UUID techStageId = UUID.fromString((String) firstStage(terms).get("id"));
        long techVersion = claimStage(techStageId, flow.techToken());
        String comment = "Уточните скорость и уберите скидку";
        assertStatus(post("/internal/v1/stages/" + techStageId + "/return",
                flow.techToken(), Role.TECH_SPECIALIST,
                Map.of("comment", comment, "version", techVersion)), 200);

        UUID clientId = jdbc.queryForObject(
                "select created_by from request where id = ?", UUID.class, flow.requestId());
        String reworkAuthor = "select %s from notification where request_id = ? "
                + "and recipient_user_id = ? and event_type = 'STATUS_CHANGED' "
                + "and payload->>'status' = 'REWORK'";
        assertThat(jdbc.queryForObject("select count(*) from notification where request_id = ? "
                        + "and recipient_user_id = ? and event_type = 'STATUS_CHANGED' "
                        + "and payload->>'status' = 'REWORK'",
                Integer.class, flow.requestId(), clientId)).isEqualTo(1);
        String authorPayload = jdbc.queryForObject(
                reworkAuthor.formatted("payload::text"), String.class, flow.requestId(), clientId);
        assertThat(authorPayload).contains("\"status\"").doesNotContain("comment", comment);

        // Менеджер получает своё событие с комментарием; STATUS_CHANGED ему не дублируется.
        assertThat(jdbc.queryForObject(
                reworkAuthor.formatted("count(*)"), Integer.class, flow.requestId(), flow.managerId()))
                .isZero();
        assertThat(jdbc.queryForObject(
                "select payload->>'comment' from notification where request_id = ? "
                        + "and recipient_user_id = ? and event_type = 'TECH_RETURNED'",
                String.class, flow.requestId(), flow.managerId())).isEqualTo(comment);
    }

    // --- помощники ---

    private List<String> activePauseReasons(UUID stageId) {
        return jdbc.queryForList(
                "select p.reason_code from sla_pause p join sla_timer t on t.id = p.timer_id "
                        + "where t.stage_id = ? and p.ended_at is null",
                String.class, stageId);
    }
}
