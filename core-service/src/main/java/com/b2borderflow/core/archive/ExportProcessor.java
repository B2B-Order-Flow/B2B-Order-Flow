package com.b2borderflow.core.archive;

import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserLoader;
import com.b2borderflow.core.user.AppUser;
import com.b2borderflow.core.user.AppUserRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Фоновая обработка очереди выгрузок. Забирает одно задание за раз, формирует
 * файл вне транзакции и атомарно переводит задание в {@code READY}/{@code FAILED}.
 * Запускается планировщиком или тестом напрямую.
 */
@Component
public class ExportProcessor {

    private static final Logger log = LoggerFactory.getLogger(ExportProcessor.class);

    private final ExportService exportService;
    private final ExportStorage storage;
    private final CsvExportWriter csvWriter;
    private final PdfDossierWriter pdfWriter;
    private final AppUserRepository userRepository;
    private final CurrentUserLoader currentUserLoader;
    private final ExportStartupRecovery startupRecovery;

    public ExportProcessor(ExportService exportService,
                           ExportStorage storage,
                           CsvExportWriter csvWriter,
                           PdfDossierWriter pdfWriter,
                           AppUserRepository userRepository,
                           CurrentUserLoader currentUserLoader,
                           ExportStartupRecovery startupRecovery) {
        this.exportService = exportService;
        this.storage = storage;
        this.csvWriter = csvWriter;
        this.pdfWriter = pdfWriter;
        this.userRepository = userRepository;
        this.currentUserLoader = currentUserLoader;
        this.startupRecovery = startupRecovery;
    }

    /** Обрабатывает все задания, стоящие в очереди на момент вызова. */
    public void processQueued() {
        // До первого claim: иначе планировщик может забрать новую выгрузку и
        // восстановление ошибочно переведёт её из RUNNING в FAILED.
        startupRecovery.recoverInterrupted();
        ExportJob job;
        while ((job = exportService.claimNext()) != null) {
            process(job);
        }
    }

    private void process(ExportJob job) {
        Path file = null;
        try {
            AppUser author = userRepository.findById(job.getUserId())
                    .filter(AppUser::isActive)
                    .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED,
                            "Автор выгрузки деактивирован или не найден"));
            CurrentUser user = currentUserLoader.load(author, job.getCompanyId(), job.getRole());
            file = storage.newFile(job.getId(), job.getFormat());
            int rows = job.getFormat() == ExportFormat.CSV
                    ? csvWriter.write(job, user, file)
                    : pdfWriter.write(job, user, file);
            exportService.complete(job.getId(), rows, file.toString());
        } catch (ApiException ex) {
            cleanup(file);
            exportService.fail(job.getId(), ex.getCode().name());
        } catch (Exception ex) {
            cleanup(file);
            log.error("Не удалось сформировать выгрузку {}", job.getId(), ex);
            exportService.fail(job.getId(), ErrorCode.INTERNAL_ERROR.name());
        }
    }

    private static void cleanup(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (Exception ignored) {
            // Ошибка удаления не должна скрывать исходную причину.
        }
    }
}
