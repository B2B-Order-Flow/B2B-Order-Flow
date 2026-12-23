package com.b2borderflow.core.sla;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.support.WeekTwoApiSupport;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * #99: в DEMO короткие этапные нормативы предупреждают ровно на 75% срока (остаётся 25%),
 * а не за целое число минут до конца; эскалация — ровно через 50% норматива после due_at.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.sla.profile=DEMO")
class StageSlaWarningThresholdIntegrationTest extends WeekTwoApiSupport {

    @AfterEach
    void restoreDemoTechNorm() {
        jdbc.update("update sla_norm set norm_minutes = 5, warn_before_minutes = 1 "
                + "where profile = 'DEMO' and kind = 'STAGE_SLA' and stage_type = 'TECH_CHECK'");
    }

    @Test
    void twoMinuteStageWarnsAtOneMinuteThirtySeconds() {
        // Как у ACTIVATION: норматив 2 мин, warn_before_minutes = 1 — старое округление давало 1:00.
        jdbc.update("update sla_norm set norm_minutes = 2, warn_before_minutes = 1 "
                + "where profile = 'DEMO' and kind = 'STAGE_SLA' and stage_type = 'TECH_CHECK'");
        assertStageTimerDeltas(90.0, 120.0, 180.0);
    }

    @Test
    void threeMinuteStageWarnsAndEscalatesAtExactFractions() {
        jdbc.update("update sla_norm set norm_minutes = 3, warn_before_minutes = 1 "
                + "where profile = 'DEMO' and kind = 'STAGE_SLA' and stage_type = 'TECH_CHECK'");
        assertStageTimerDeltas(135.0, 180.0, 270.0);
    }

    private void assertStageTimerDeltas(double warnSeconds, double dueSeconds, double escalateSeconds) {
        Flow flow = bootstrapWithManager("SMB");
        UUID stageId = techCheckStage(flow);
        Map<String, Object> deltas = jdbc.queryForMap("""
                select extract(epoch from warn_at - started_at) as warn,
                       extract(epoch from due_at - started_at) as due,
                       extract(epoch from escalate_at - started_at) as escalate
                  from sla_timer where stage_id = ? and kind = 'STAGE_SLA'
                """, stageId);
        assertThat(((Number) deltas.get("warn")).doubleValue()).isEqualTo(warnSeconds);
        assertThat(((Number) deltas.get("due")).doubleValue()).isEqualTo(dueSeconds);
        assertThat(((Number) deltas.get("escalate")).doubleValue()).isEqualTo(escalateSeconds);
    }
}
