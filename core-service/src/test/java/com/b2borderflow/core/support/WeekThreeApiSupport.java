package com.b2borderflow.core.support;

import com.b2borderflow.core.company.OperatorRole;
import com.b2borderflow.core.company.OperatorRoleId;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.user.AppUser;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Общие помощники недели 3: согласующие всех видов и решения по этапам.
 */
public abstract class WeekThreeApiSupport extends WeekTwoApiSupport {

    protected Approvers createApprovers() {
        AppUser lawyer = createUser("lawyer", "Юрист", Role.LAWYER);
        AppUser finance = createUser("finance", "Финансовый контролёр", Role.FINANCE_CONTROLLER);
        AppUser procurement = createUser("procurement", "Специалист по закупкам",
                Role.PROCUREMENT_SPECIALIST);
        return new Approvers(lawyer.getId(), login("lawyer"),
                finance.getId(), login("finance"),
                procurement.getId(), login("procurement"));
    }

    /** Выдать менеджеру дополнительную роль, чтобы проверить EC-18 на управленческом этапе. */
    protected void grantOperatorRole(UUID userId, Role role) {
        operatorRoleRepository.save(new OperatorRole(new OperatorRoleId(userId, role)));
    }

    protected ApiResponse decide(UUID stageId, String token, Role role, String decision,
                                 long version, String comment, String reasonCode) {        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("decision", decision);
        body.put("version", version);
        if (comment != null) {
            body.put("comment", comment);
        }
        if (reasonCode != null) {
            body.put("reasonCode", reasonCode);
        }
        return post("/internal/v1/stages/" + stageId + "/decision", token, role, body);
    }

    protected ApiResponse approve(UUID stageId, String token, Role role, long version) {
        return decide(stageId, token, role, "APPROVE", version, null, null);
    }

    protected ApiResponse patch(String path, String token, Role role, Object body) {
        return request(org.springframework.http.HttpMethod.PATCH, path,
                authorizedHeaders(token, role), body);
    }

    protected long requestVersion(Flow flow) {
        return number(card(flow).body().get("version"));
    }

    protected long stageVersion(UUID stageId) {
        return jdbc.queryForObject("select version from request_stage where id = ?", Long.class, stageId);
    }

    /** Взять этап из очереди под активной ролью; версия читается из БД. */
    protected long claimAs(UUID stageId, String token, Role role) {
        ApiResponse claimed = post("/internal/v1/stages/" + stageId + "/claim", token, role,
                Map.of("version", stageVersion(stageId)));
        assertStatus(claimed, 200);
        return number(claimed.body().get("version"));
    }

    protected UUID stageId(Flow flow, String type) {
        return jdbc.queryForObject(
                "select id from request_stage where request_id = ? and type = ? "
                        + "and status in ('QUEUED', 'IN_PROGRESS', 'RETURNED') "
                        + "order by created_at desc limit 1",
                UUID.class, flow.requestId(), type);
    }

    protected ApiResponse card(Flow flow) {
        return get("/internal/v1/requests/" + flow.requestId(), flow.managerToken(), Role.SALES_MANAGER);
    }

    @SuppressWarnings("unchecked")
    protected static List<Map<String, Object>> stagesOf(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("stages");
    }

    protected static Map<String, Object> stageOf(ApiResponse response, String type) {
        return stagesOf(response).stream()
                .filter(stage -> type.equals(stage.get("type")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("В карточке нет этапа " + type));
    }

    protected static long idVersion(Map<String, Object> stage) {
        return number(stage.get("version"));
    }

    protected record Approvers(UUID lawyerId, String lawyerToken,
                               UUID financeId, String financeToken,
                               UUID procurementId, String procurementToken) {
    }
}
