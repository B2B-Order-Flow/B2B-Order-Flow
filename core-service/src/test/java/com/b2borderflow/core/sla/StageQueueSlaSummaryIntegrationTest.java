package com.b2borderflow.core.sla;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekTwoApiSupport;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * #97: очередь роли и «Мои задачи» отдают краткую сводку SLA по активному таймеру этапа
 * (core-api.yaml, StageView.sla и StageSlaSummary).
 */
class StageQueueSlaSummaryIntegrationTest extends WeekTwoApiSupport {

    @Test
    void queueAndMyTasksExposeStageSlaSummary() {
        Flow flow = bootstrapWithManager("SMB");
        UUID stageId = techCheckStage(flow);

        ApiResponse queue = get("/internal/v1/stages?queueRole=TECH_SPECIALIST&status=QUEUED&size=100",
                flow.techToken(), Role.TECH_SPECIALIST);
        assertStatus(queue, 200);
        Map<String, Object> queued = stageById(queue, stageId);
        Map<String, Object> queuedSla = slaOf(queued);
        Map<String, Object> timer = jdbc.queryForMap(
                "select due_at, norm_minutes from sla_timer where stage_id = ? and kind = 'STAGE_SLA'",
                stageId);
        int normMinutes = ((Number) timer.get("norm_minutes")).intValue();
        assertThat(queuedSla).containsEntry("status", "RUNNING")
                .containsEntry("overdue", false);
        assertThat(OffsetDateTime.parse((String) queuedSla.get("dueAt")).toInstant())
                .isEqualTo(((Timestamp) timer.get("due_at")).toInstant());
        assertThat(((Number) queuedSla.get("remainingMinutes")).intValue())
                .isBetween(1, normMinutes);

        assertStatus(post("/internal/v1/stages/" + stageId + "/claim",
                flow.techToken(), Role.TECH_SPECIALIST, Map.of("version", 0)), 200);
        ApiResponse mine = get("/internal/v1/stages/my?page=0&size=100",
                flow.techToken(), Role.TECH_SPECIALIST);
        assertStatus(mine, 200);
        Map<String, Object> mySla = slaOf(stageById(mine, stageId));
        assertThat(mySla).containsEntry("status", "RUNNING")
                .containsEntry("overdue", false);
        assertThat(OffsetDateTime.parse((String) mySla.get("dueAt")).toInstant())
                .isEqualTo(((Timestamp) timer.get("due_at")).toInstant());
        assertThat(((Number) mySla.get("remainingMinutes")).intValue())
                .isBetween(0, normMinutes);

        // Просроченный этап: норматив исчерпан, остаток отрицательный.
        jdbc.update("update sla_timer set due_at = now() - interval '1 minute', "
                + "elapsed_sla_seconds = norm_minutes * 60 + 60 "
                + "where stage_id = ? and kind = 'STAGE_SLA'", stageId);
        ApiResponse overdue = get("/internal/v1/stages/my?page=0&size=100",
                flow.techToken(), Role.TECH_SPECIALIST);
        assertStatus(overdue, 200);
        Map<String, Object> overdueSla = slaOf(stageById(overdue, stageId));
        assertThat(overdueSla).containsEntry("status", "BREACHED")
                .containsEntry("overdue", true);
        assertThat(((Number) overdueSla.get("remainingMinutes")).intValue()).isNegative();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stageById(ApiResponse response, UUID stageId) {
        List<Map<String, Object>> content = (List<Map<String, Object>>) response.body().get("content");
        return content.stream()
                .filter(stage -> stageId.toString().equals(stage.get("id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("В ответе нет этапа " + stageId));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> slaOf(Map<String, Object> stage) {
        Map<String, Object> sla = (Map<String, Object>) stage.get("sla");
        assertThat(sla).as("StageView.sla").isNotNull();
        return sla;
    }
}
