package com.b2borderflow.core.request;

import com.b2borderflow.core.api.model.ContractChangeRequestPayload;
import com.b2borderflow.core.api.model.DefectClaimPayload;
import com.b2borderflow.core.api.model.RequestView;
import com.b2borderflow.core.audit.AuditAction;
import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.error.Violation;
import com.b2borderflow.core.notification.NotificationEvent;
import com.b2borderflow.core.notification.NotificationService;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import com.b2borderflow.core.sla.PauseReasonCode;
import com.b2borderflow.core.sla.SlaTimerKind;
import com.b2borderflow.core.sla.SlaTimerService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Договор и приёмка недели 3: просьба клиента изменить условия (T12) и
 * претензия до приёмки (T17). Каждый переход — одна транзакция со статусом,
 * этапами, аудитом, уведомлениями и таймерами (status-model.md, 6.1).
 */
@Service
public class ContractService {

    private final RequestRepository requestRepository;
    private final RequestStageRepository stageRepository;
    private final RequestAccessPolicy accessPolicy;
    private final RequestViewFactory viewFactory;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final StageService stageService;
    private final SlaTimerService slaTimerService;
    private final Clock clock;

    public ContractService(RequestRepository requestRepository,
                           RequestStageRepository stageRepository,
                           RequestAccessPolicy accessPolicy,
                           RequestViewFactory viewFactory,
                           CurrentUserProvider currentUserProvider,
                           AuditService auditService,
                           NotificationService notificationService,
                           StageService stageService,
                           SlaTimerService slaTimerService,
                           Clock clock) {
        this.requestRepository = requestRepository;
        this.stageRepository = stageRepository;
        this.accessPolicy = accessPolicy;
        this.viewFactory = viewFactory;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.stageService = stageService;
        this.slaTimerService = slaTimerService;
        this.clock = clock;
    }

    /** T12: клиент просит изменить условия договора до подписания. */
    @Transactional
    public RequestView requestContractChange(UUID requestId, ContractChangeRequestPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.SALES_MANAGER);
        Request request = loadRequest(requestId);
        accessPolicy.assertCanView(request, actor);
        requireOwnerManager(request, actor);
        requireVersion(request, payload.getVersion());
        if (request.getStatus() != RequestStatus.CONTRACT_SIGNING) {
            throw ApiException.illegalTransition(
                    "Изменение условий доступно только при подписании договора");
        }
        String comment = normalize(payload.getComment());
        if (comment == null) {
            throw ApiException.validation("Комментарий обязателен",
                    List.of(new Violation("comment", "REQUIRED",
                            "Опишите, что просит изменить клиент")));
        }

        String previousStatus = request.getStatus().name();
        OffsetDateTime now = OffsetDateTime.now(clock);
        // Изменение условий снимает прежнюю отправку договора и паузу ожидания
        // подписи. Иначе после T10 нельзя отправить новый договор: UI скрывает
        // кнопку, а ядро отклоняет повторную отметку.
        request.setContractSentAt(null);
        slaTimerService.resumePauses(requestId, PauseReasonCode.AWAIT_CLIENT_SIGNATURE);
        stageService.findActiveStage(requestId, RequestStageType.CONTRACT_SIGNING)
                .ifPresent(stage -> slaTimerService.pauseStage(stage, PauseReasonCode.REWORK,
                        "Изменение условий договора"));

        request.setStatus(RequestStatus.REWORK);
        request.setStatusChangedAt(now);
        Request saved = requestRepository.saveAndFlush(request);

        Map<String, Object> details = new HashMap<>();
        details.put("transition", "T12");
        details.put("comment", comment);
        auditService.record(actor, saved.getCompanyId(), saved.getId(),
                AuditAction.REQUEST_CONTRACT_CHANGE_REQUESTED, "REQUEST", saved.getId(),
                previousStatus, RequestStatus.REWORK.name(), comment, details);
        auditService.record(actor, saved.getCompanyId(), saved.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", saved.getId(),
                previousStatus, RequestStatus.REWORK.name(), null, Map.of("transition", "T12"));
        notificationService.notifyManager(saved, NotificationEvent.CONTRACT_CHANGE_REQUESTED,
                Map.of("comment", comment, "status", RequestStatus.REWORK.name()));
        return viewFactory.toView(saved, actor, List.of());
    }

    /** T17: клиент заявляет претензию до приёмки — этап устранения замечаний. */
    @Transactional
    public RequestView fileDefectClaim(UUID requestId, DefectClaimPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_REQUESTER);
        Request request = loadRequest(requestId);
        accessPolicy.assertCanView(request, actor);
        requireVersion(request, payload.getVersion());
        if (request.getStatus() != RequestStatus.ACTIVATED) {
            throw ApiException.illegalTransition("Претензия заявляется после активации и до закрытия");
        }
        if (request.getActivatedAt() == null) {
            throw ApiException.illegalTransition("Услуга ещё не активирована");
        }
        String reason = normalize(payload.getReason());
        if (reason == null) {
            throw ApiException.validation("Опишите претензию",
                    List.of(new Violation("reason", "REQUIRED", "Причина претензии обязательна")));
        }
        if (stageService.findActiveStage(requestId, RequestStageType.REMEDIATION).isPresent()) {
            throw ApiException.illegalTransition("Устранение замечаний уже идёт");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        RequestStage remediation = stageService.createStage(request, RequestStageType.REMEDIATION,
                Role.ENGINEER, null, RequestStageStatus.QUEUED, List.of());
        // T17: срок приёмки останавливается; новый запустит отметка «Акт отправлен»
        // после закрытия этапа устранения замечаний (sla.md, 8).
        slaTimerService.stopControlTimer(requestId, SlaTimerKind.ACCEPTANCE);

        Map<String, Object> details = new HashMap<>();
        details.put("transition", "T17");
        details.put("reason", reason);
        details.put("remediationStageId", remediation.getId().toString());
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_DEFECT_CLAIMED, "REQUEST", request.getId(),
                request.getStatus().name(), request.getStatus().name(), reason, details);
        notificationService.notifyManager(request, NotificationEvent.DEFECT_CLAIMED,
                Map.of("reason", reason, "stageId", remediation.getId().toString()));
        notificationService.notifyCoordinators(request, NotificationEvent.DEFECT_CLAIMED,
                Map.of("reason", reason, "stageId", remediation.getId().toString()));
        return viewFactory.toView(request, actor, List.of());
    }

    private Request loadRequest(UUID requestId) {
        return requestRepository.findByIdAndDeletedAtIsNull(requestId)
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
    }

    private static void requireOwnerManager(Request request, CurrentUser actor) {
        if (request.getManagerId() == null || !request.getManagerId().equals(actor.id())) {
            throw ApiException.accessDenied("Действие выполняет менеджер заявки");
        }
    }

    private static void requireVersion(Request request, Long expectedVersion) {
        if (expectedVersion == null || request.getVersion() != expectedVersion) {
            throw ApiException.versionConflict(
                    "Версия заявки устарела: актуальная версия " + request.getVersion());
        }
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
