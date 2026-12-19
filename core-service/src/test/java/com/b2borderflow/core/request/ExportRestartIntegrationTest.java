package com.b2borderflow.core.request;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.archive.ExportProcessor;
import com.b2borderflow.core.archive.ExportService;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekThreeApiSupport;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Обработчик очереди сначала завершает старые RUNNING-задания, и только потом
 * берёт новые. Свежая выгрузка не должна попасть под восстановление.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
class ExportRestartIntegrationTest extends WeekThreeApiSupport {

    @Autowired
    private ExportProcessor exportProcessor;

    @Test
    void recoveryRunsBeforeQueueStartsAndAllowsFreshExport() {
        Flow flow = bootstrapWithManager("LARGE");
        ApiResponse first = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", Map.of()));
        assertStatus(first, 202);
        UUID interruptedId = UUID.fromString((String) first.body().get("id"));
        jdbc.update("update export_job set status = 'RUNNING', started_at = now() where id = ?",
                interruptedId);

        // Первый запуск обработчика после перезапуска: восстановление до claimNext.
        exportProcessor.processQueued();

        ApiResponse failed = get("/internal/v1/exports/" + interruptedId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(failed, 200);
        assertThat(failed.body().get("status")).isEqualTo("FAILED");
        assertThat(failed.body().get("errorCode")).isEqualTo(ExportService.ERROR_INTERRUPTED);

        ApiResponse fresh = post("/internal/v1/exports/requests",
                flow.clientToken(), Role.CLIENT_OWNER,
                Map.of("format", "CSV", "filters", Map.of()));
        assertStatus(fresh, 202);
        UUID freshId = UUID.fromString((String) fresh.body().get("id"));
        exportProcessor.processQueued();

        ApiResponse ready = get("/internal/v1/exports/" + freshId,
                flow.clientToken(), Role.CLIENT_OWNER);
        assertStatus(ready, 200);
        assertThat(ready.body().get("status")).isEqualTo("READY");
    }
}
