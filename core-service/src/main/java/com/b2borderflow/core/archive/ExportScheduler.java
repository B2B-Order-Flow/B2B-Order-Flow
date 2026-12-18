package com.b2borderflow.core.archive;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Периодический запуск выгрузок. В интеграционных тестах отключается свойством
 * {@code app.exports.scheduler-enabled=false}: тест вызывает процессор напрямую
 * и проверяет результат без ожидания таймера.
 */
@Component
@ConditionalOnProperty(name = "app.exports.scheduler-enabled", havingValue = "true",
        matchIfMissing = true)
public class ExportScheduler {

    private final ExportProcessor processor;
    private final ExportService exportService;

    public ExportScheduler(ExportProcessor processor, ExportService exportService) {
        this.processor = processor;
        this.exportService = exportService;
    }

    @Scheduled(scheduler = "exportTaskScheduler",
            fixedDelayString = "${app.exports.scheduler-delay-ms:1000}")
    public void process() {
        processor.processQueued();
    }

    @Scheduled(scheduler = "exportTaskScheduler",
            fixedDelayString = "${app.exports.cleanup-delay-ms:3600000}")
    public void cleanup() {
        exportService.expireOutdated();
    }

    @Scheduled(scheduler = "exportTaskScheduler",
            fixedDelayString = "${app.exports.recovery-delay-ms:60000}")
    public void recoverStaleRunning() {
        exportService.failStaleRunningJobs();
    }
}
