package com.b2borderflow.core.archive;

import com.b2borderflow.core.api.model.ExportJobView;
import com.b2borderflow.core.api.model.ExportRequestPayload;
import com.b2borderflow.core.audit.AuditAction;
import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.error.Violation;
import com.b2borderflow.core.notification.NotificationEvent;
import com.b2borderflow.core.notification.NotificationService;
import com.b2borderflow.core.request.Request;
import com.b2borderflow.core.request.RequestAccessPolicy;
import com.b2borderflow.core.request.RequestRepository;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Запуск, чтение и завершение заданий экспорта. Само формирование файла
 * вынесено в {@link ExportProcessor}, чтобы HTTP-запрос не держал транзакцию
 * на время выгрузки (docs/system/archive-export.md, 6).
 */
@Service
public class ExportService {

    private static final Logger log = LoggerFactory.getLogger(ExportService.class);

    private static final List<ExportStatus> ACTIVE_STATUSES =
            List.of(ExportStatus.QUEUED, ExportStatus.RUNNING);

    /** Машинный код задания, прерванного остановкой процесса. */
    public static final String ERROR_INTERRUPTED = "EXPORT_INTERRUPTED";

    private static final String ACTIVE_EXPORT_INDEX = "ux_export_job_active_user";

    private final ExportJobRepository jobRepository;
    private final RequestRepository requestRepository;
    private final RequestAccessPolicy accessPolicy;
    private final ArchiveService archiveService;
    private final ExportStorage storage;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final Clock clock;
    private final int maxRows;
    private final Duration retention;
    private final Duration runningTimeout;

    public ExportService(ExportJobRepository jobRepository,
                         RequestRepository requestRepository,
                         RequestAccessPolicy accessPolicy,
                         ArchiveService archiveService,
                         ExportStorage storage,
                         CurrentUserProvider currentUserProvider,
                         AuditService auditService,
                         NotificationService notificationService,
                         Clock clock,
                         @Value("${app.exports.max-rows:50000}") int maxRows,
                         @Value("${app.exports.retention:24h}") Duration retention,
                         @Value("${app.exports.running-timeout:30m}") Duration runningTimeout) {
        this.jobRepository = jobRepository;
        this.requestRepository = requestRepository;
        this.accessPolicy = accessPolicy;
        this.archiveService = archiveService;
        this.storage = storage;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.clock = clock;
        this.maxRows = maxRows;
        this.retention = retention;
        this.runningTimeout = runningTimeout;
    }

    @Transactional
    public ExportJobView create(ExportRequestPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        Role role = actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_REQUESTER,
                Role.SALES_MANAGER, Role.B2B_HEAD, Role.COORDINATOR);
        if (payload.getFormat() == null) {
            throw ApiException.validation("Укажите формат выгрузки",
                    List.of(new Violation("format", "REQUIRED", "CSV или PDF")));
        }

        if (jobRepository.existsByUserIdAndStatusIn(actor.id(), ACTIVE_STATUSES)) {
            throw new ApiException(ErrorCode.EXPORT_IN_PROGRESS,
                    "У пользователя уже выполняется экспорт");
        }

        UUID companyId = role.isClientRole() ? actor.requireActiveCompanyId() : null;
        ExportFormat format = ExportFormat.valueOf(payload.getFormat().name());
        ArchiveFilter filter;
        UUID requestId = null;
        int rowCount;
        if (format == ExportFormat.CSV) {
            if (payload.getRequestId() != null) {
                throw ApiException.validation("Для CSV requestId не передаётся",
                        List.of(new Violation("requestId", "UNEXPECTED", "Оставьте поле пустым")));
            }
            filter = ArchiveFilter.fromPayload(payload.getFilters());
            long count = archiveService.count(actor, filter);
            if (count > maxRows) {
                throw new ApiException(ErrorCode.EXPORT_TOO_LARGE,
                        "Фильтры слишком широкие: " + count + " строк больше лимита " + maxRows);
            }
            rowCount = (int) count;
        } else {
            if (payload.getRequestId() == null) {
                throw ApiException.validation("Для PDF укажите requestId",
                        List.of(new Violation("requestId", "REQUIRED", "Нужна одна заявка")));
            }
            Request request = requestRepository.findByIdAndDeletedAtIsNull(payload.getRequestId())
                    .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
            accessPolicy.assertCanView(request, actor);
            filter = ArchiveFilter.empty();
            requestId = request.getId();
            rowCount = 1;
        }

        ExportJob job = new ExportJob();
        job.setUserId(actor.id());
        job.setRole(role);
        job.setCompanyId(companyId);
        job.setFormat(format);
        job.setStatus(ExportStatus.QUEUED);
        job.setRequestId(requestId);
        job.setFilters(filter.toMap());
        job.setRowCount(rowCount);
        job.setDownloadToken(UUID.randomUUID());
        ExportJob saved;
        try {
            saved = jobRepository.saveAndFlush(job);
        } catch (DataIntegrityViolationException ex) {
            // Два одновременных запроса прошли проверку exists до вставки. Гонку
            // ловит частичный уникальный индекс; для клиента это тот же 429.
            if (violatesActiveExportIndex(ex)) {
                throw new ApiException(ErrorCode.EXPORT_IN_PROGRESS,
                        "У пользователя уже выполняется экспорт");
            }
            throw ex;
        }

        auditService.record(actor, companyId, requestId, AuditAction.EXPORT_REQUESTED,
                "EXPORT", saved.getId(), null, null, null,
                Map.of("format", format.name(), "filters", filter.toMap(), "rowCount", rowCount));
        return view(saved);
    }

    @Transactional
    public ExportJobView get(UUID exportId) {
        CurrentUser actor = currentUserProvider.current();
        ExportJob job = jobRepository.findByIdAndUserId(exportId, actor.id())
                .orElseThrow(() -> ApiException.notFound("Задание экспорта не найдено"));
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (job.getStatus() == ExportStatus.READY
                && job.getExpiresAt() != null && !job.getExpiresAt().isAfter(now)) {
            expire(job);
        }
        return view(job);
    }

    @Transactional
    public ExportJob claimNext() {
        List<ExportJob> queued = jobRepository.lockNextQueued();
        if (queued.isEmpty()) {
            return null;
        }
        ExportJob job = queued.get(0);
        job.setStatus(ExportStatus.RUNNING);
        job.setStartedAt(OffsetDateTime.now(clock));
        return jobRepository.saveAndFlush(job);
    }

    @Transactional
    public void complete(UUID jobId, int rowCount, String filePath) {
        ExportJob job = jobRepository.findById(jobId)
                .orElseThrow(() -> new IllegalStateException("Задание экспорта не найдено"));
        if (job.getStatus() != ExportStatus.RUNNING) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        job.setStatus(ExportStatus.READY);
        job.setRowCount(rowCount);
        job.setFilePath(filePath);
        job.setFinishedAt(now);
        job.setExpiresAt(now.plus(retention));
        jobRepository.saveAndFlush(job);

        notificationService.notifyUser(job.getUserId(), job.getRequestId(),
                NotificationEvent.EXPORT_READY,
                Map.of("exportId", job.getId().toString(), "format", job.getFormat().name()));
        auditService.recordSystem(job.getCompanyId(), job.getRequestId(), AuditAction.EXPORT_COMPLETED,
                "EXPORT", job.getId(), null, null, null, Map.of("rowCount", rowCount));
    }

    @Transactional
    public void fail(UUID jobId, String errorCode) {
        ExportJob job = jobRepository.findById(jobId)
                .orElseThrow(() -> new IllegalStateException("Задание экспорта не найдено"));
        if (job.getStatus() != ExportStatus.RUNNING) {
            return;
        }
        job.setStatus(ExportStatus.FAILED);
        job.setErrorCode(errorCode);
        job.setFinishedAt(OffsetDateTime.now(clock));
        jobRepository.saveAndFlush(job);

        auditService.recordSystem(job.getCompanyId(), job.getRequestId(), AuditAction.EXPORT_FAILED,
                "EXPORT", job.getId(), null, null, null, Map.of("errorCode", errorCode));
    }

    /**
     * Задания RUNNING после остановки процесса некому завершать: переводим их
     * в FAILED, чтобы они не блокировали новые выгрузки пользователя.
     */
    @Transactional
    public int failInterruptedJobs() {
        return failRunningJobs(jobRepository.findByStatus(ExportStatus.RUNNING));
    }

    /** Страховка от зависшего задания без перезапуска: старше running-timeout. */
    @Transactional
    public int failStaleRunningJobs() {
        OffsetDateTime cutoff = OffsetDateTime.now(clock).minus(runningTimeout);
        return failRunningJobs(jobRepository.findStaleRunning(ExportStatus.RUNNING, cutoff));
    }

    private int failRunningJobs(List<ExportJob> jobs) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        for (ExportJob job : jobs) {
            job.setStatus(ExportStatus.FAILED);
            job.setErrorCode(ERROR_INTERRUPTED);
            job.setFinishedAt(now);
            try {
                storage.deleteExpected(job);
            } catch (RuntimeException ex) {
                log.warn("Не удалось удалить файл прерванной выгрузки {}", job.getId(), ex);
            }
            jobRepository.saveAndFlush(job);
            auditService.recordSystem(job.getCompanyId(), job.getRequestId(), AuditAction.EXPORT_FAILED,
                    "EXPORT", job.getId(), null, null, null,
                    Map.of("errorCode", ERROR_INTERRUPTED));
        }
        return jobs.size();
    }

    private static boolean violatesActiveExportIndex(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && message.contains(ACTIVE_EXPORT_INDEX)) {
                return true;
            }
        }
        return false;
    }

    @Transactional
    public Download download(UUID exportId, String token) {
        CurrentUser actor = currentUserProvider.current();
        ExportJob job = jobRepository.findByIdAndUserId(exportId, actor.id())
                .orElseThrow(() -> ApiException.notFound("Задание экспорта не найдено"));
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (job.getStatus() == ExportStatus.READY
                && job.getExpiresAt() != null && !job.getExpiresAt().isAfter(now)) {
            // Файл удаляет фоновое задание: в этой транзакции исключение откатило бы
            // отметку EXPIRED, но не вернуло бы уже удалённый файл.
            throw ApiException.notFound("Срок хранения файла истёк");
        }
        if (job.getStatus() != ExportStatus.READY || job.getDownloadedAt() != null
                || job.getDownloadToken() == null
                || !job.getDownloadToken().toString().equals(token)) {
            throw ApiException.notFound("Ссылка на файл недействительна");
        }
        Path path = storage.existingFile(job);
        if (path == null) {
            throw ApiException.notFound("Файл выгрузки не найден");
        }
        job.setDownloadedAt(now);
        jobRepository.saveAndFlush(job);
        auditService.record(actor, job.getCompanyId(), job.getRequestId(),
                AuditAction.EXPORT_DOWNLOADED, "EXPORT", job.getId(), null, null, null,
                Map.of("fileName", path.getFileName().toString()));
        String contentType = job.getFormat() == ExportFormat.CSV
                ? "text/csv; charset=UTF-8"
                : "application/pdf";
        return new Download(path, contentType, path.getFileName().toString());
    }

    @Transactional
    public void expireOutdated() {
        OffsetDateTime now = OffsetDateTime.now(clock);
        for (ExportJob job : jobRepository.findByStatusAndExpiresAtBefore(ExportStatus.READY, now)) {
            expire(job);
        }
    }

    private void expire(ExportJob job) {
        job.setStatus(ExportStatus.EXPIRED);
        storage.delete(job);
        jobRepository.saveAndFlush(job);
    }

    private ExportJobView view(ExportJob job) {
        URI downloadUrl = null;
        if (job.getStatus() == ExportStatus.READY
                && job.getDownloadedAt() == null && job.getDownloadToken() != null) {
            downloadUrl = URI.create("/internal/v1/exports/" + job.getId()
                    + "/download?token=" + job.getDownloadToken());
        }
        return new ExportJobView()
                .id(job.getId())
                .format(com.b2borderflow.core.api.model.ExportFormat.valueOf(job.getFormat().name()))
                .status(com.b2borderflow.core.api.model.ExportStatus.valueOf(job.getStatus().name()))
                .rowCount(job.getRowCount())
                .downloadUrl(downloadUrl)
                .expiresAt(job.getExpiresAt())
                .errorCode(job.getErrorCode())
                .createdAt(job.getCreatedAt())
                .finishedAt(job.getFinishedAt());
    }

    /** Файл, готовый к скачиванию: путь и HTTP-метаданные. */
    public record Download(Path path, String contentType, String fileName) {
    }
}
