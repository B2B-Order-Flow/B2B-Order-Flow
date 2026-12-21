package com.b2borderflow.core.archive;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * После перезапуска ядра задания, оставшиеся в RUNNING, уже некому завершить:
 * переводим их в FAILED, чтобы они не блокировали новые выгрузки пользователя.
 * Запускается обработчиком очереди до первого {@code claimNext()}, поэтому
 * новая выгрузка не может попасть под завершение как прерванная.
 */
@Component
public class ExportStartupRecovery {

    private static final Logger log = LoggerFactory.getLogger(ExportStartupRecovery.class);

    private final ExportService exportService;
    private boolean recovered;

    public ExportStartupRecovery(ExportService exportService) {
        this.exportService = exportService;
    }

    /**
     * Вызывается перед первым взятием задания обработчиком очереди.
     * Синхронизация не даёт планировщику забрать новую выгрузку раньше, чем
     * старые RUNNING будут признаны прерванными.
     */
    public synchronized void recoverInterrupted() {
        if (recovered) {
            return;
        }
        int count = exportService.failInterruptedJobs();
        recovered = true;
        if (count > 0) {
            log.warn("Прервано незавершённых заданий экспорта: {}", count);
        }
    }
}
