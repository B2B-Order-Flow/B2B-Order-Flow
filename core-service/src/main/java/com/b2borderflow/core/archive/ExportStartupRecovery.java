package com.b2borderflow.core.archive;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * После перезапуска ядра задания, оставшиеся в RUNNING, уже некому завершить:
 * переводим их в FAILED, чтобы они не блокировали новые выгрузки пользователя.
 */
@Component
public class ExportStartupRecovery {

    private static final Logger log = LoggerFactory.getLogger(ExportStartupRecovery.class);

    private final ExportService exportService;

    public ExportStartupRecovery(ExportService exportService) {
        this.exportService = exportService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        int recovered = exportService.failInterruptedJobs();
        if (recovered > 0) {
            log.warn("Прервано незавершённых заданий экспорта: {}", recovered);
        }
    }
}
