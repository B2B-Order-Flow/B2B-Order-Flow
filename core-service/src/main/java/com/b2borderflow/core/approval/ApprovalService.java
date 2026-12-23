package com.b2borderflow.core.approval;

import com.b2borderflow.core.api.model.StageDecisionPayload;
import com.b2borderflow.core.api.model.StageReturnPayload;
import com.b2borderflow.core.api.model.StageView;
import com.b2borderflow.core.audit.AuditAction;
import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.error.Violation;
import com.b2borderflow.core.notification.NotificationEvent;
import com.b2borderflow.core.notification.NotificationService;
import com.b2borderflow.core.request.Request;
import com.b2borderflow.core.request.RequestRepository;
import com.b2borderflow.core.request.RequestStage;
import com.b2borderflow.core.request.RequestStageRepository;
import com.b2borderflow.core.request.RequestStageStatus;
import com.b2borderflow.core.request.RequestStageType;
import com.b2borderflow.core.request.RequestStatus;
import com.b2borderflow.core.request.RejectionReason;
import com.b2borderflow.core.request.RejectionReasonRepository;
import com.b2borderflow.core.request.ServiceOffer;
import com.b2borderflow.core.request.ServiceOfferRepository;
import com.b2borderflow.core.request.StageService;
import com.b2borderflow.core.request.StageViewMapper;
import com.b2borderflow.core.routing.ApprovalType;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import com.b2borderflow.core.sla.PauseReasonCode;
import com.b2borderflow.core.sla.SlaTimerService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Решения согласующих (T08, T09, T11) и возврат с проверки ТВ (T09b)
 * (docs/system/status-model.md, 6.1; routing-rules.md, 6.3 и 7).
 *
 * <p>Каждое решение — отдельная транзакция: этап, {@code approval_decision},
 * аудит, уведомление и переход волны коммитятся вместе. Область решения
 * фиксируется снимком и хэшем, чтобы пересборка маршрута могла сохранить
 * решение, если влияющие параметры не изменились.</p>
 */
@Service
public class ApprovalService {

    private static final Set<ApprovalType> PROFILE_TYPES =
            EnumSet.of(ApprovalType.LEGAL, ApprovalType.FINANCE, ApprovalType.PROCUREMENT);

    private static final Set<RequestStageStatus> DECIDABLE_STATUSES = EnumSet.of(
            RequestStageStatus.QUEUED,
            RequestStageStatus.IN_PROGRESS);

    private final RequestStageRepository stageRepository;
    private final RequestRepository requestRepository;
    private final ServiceOfferRepository offerRepository;
    private final ApprovalDecisionRepository decisionRepository;
    private final RejectionReasonRepository rejectionReasonRepository;
    private final ApprovalScope approvalScope;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final SlaTimerService slaTimerService;
    private final StageService stageService;
    private final StageViewMapper stageViewMapper;
    private final Clock clock;

    public ApprovalService(RequestStageRepository stageRepository,
                           RequestRepository requestRepository,
                           ServiceOfferRepository offerRepository,
                           ApprovalDecisionRepository decisionRepository,
                           RejectionReasonRepository rejectionReasonRepository,
                           ApprovalScope approvalScope,
                           CurrentUserProvider currentUserProvider,
                           AuditService auditService,
                           NotificationService notificationService,
                           SlaTimerService slaTimerService,
                           StageService stageService,
                           StageViewMapper stageViewMapper,
                           Clock clock) {
        this.stageRepository = stageRepository;
        this.requestRepository = requestRepository;
        this.offerRepository = offerRepository;
        this.decisionRepository = decisionRepository;
        this.rejectionReasonRepository = rejectionReasonRepository;
        this.approvalScope = approvalScope;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.slaTimerService = slaTimerService;
        this.stageService = stageService;
        this.stageViewMapper = stageViewMapper;
        this.clock = clock;
    }

    /** T08/T09/T11: решение согласующего по этапу. */
    @Transactional
    public StageView decide(UUID stageId, StageDecisionPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        Role role = actor.requireAnyRole(Role.LAWYER, Role.FINANCE_CONTROLLER,
                Role.PROCUREMENT_SPECIALIST, Role.B2B_HEAD);

        RequestStage stage = loadStage(stageId);
        Request request = loadRequest(stage);
        requireVersion(stage, payload.getVersion());
        if (request.getStatus() != RequestStatus.IN_APPROVAL) {
            throw ApiException.illegalTransition("Решения принимаются только в статусе IN_APPROVAL");
        }
        if (!stage.getType().isApproval()) {
            throw ApiException.illegalTransition(
                    "Решение согласующего принимается только по этапу согласования");
        }
        if (stage.getQueueRole() != role) {
            throw new ApiException(ErrorCode.STAGE_NOT_IN_YOUR_QUEUE,
                    "Этап не в очереди активной роли");
        }
        if (stage.getAssigneeId() != null && !actor.id().equals(stage.getAssigneeId())) {
            throw new ApiException(ErrorCode.STAGE_NOT_IN_YOUR_QUEUE,
                    "Этап уже взят другим исполнителем");
        }
        if (!DECIDABLE_STATUSES.contains(stage.getStatus())) {
            throw new ApiException(ErrorCode.STAGE_ALREADY_DECIDED,
                    "Этап " + stage.getType() + " уже закрыт или решение уже принято");
        }
        // EC-18: менеджер заявки не согласует свою заявку, даже если у него есть роль согласующего.
        if (actor.id().equals(request.getManagerId())) {
            throw new ApiException(ErrorCode.SELF_APPROVAL_FORBIDDEN,
                    "Менеджер заявки не может согласовать собственную заявку");
        }

        ApprovalDecisionValue decision = decisionValue(payload.getDecision());
        String comment = normalize(payload.getComment());
        String reasonCode = normalize(payload.getReasonCode());
        validateDecision(decision, comment, reasonCode, stage.getType());

        OffsetDateTime now = OffsetDateTime.now(clock);

        ApprovalDecision recorded = new ApprovalDecision();
        recorded.setStageId(stage.getId());
        recorded.setDecidedBy(actor.id());
        recorded.setDecision(decision);
        recorded.setComment(comment);
        recorded.setRejectReasonCode(decision == ApprovalDecisionValue.REJECT ? reasonCode : null);
        recorded.setDecidedAt(now);
        Map<String, Object> scope = approvalScope.snapshot(request, selectedOffer(request),
                approvalType(stage.getType()), profileDecisionIds(request));
        recorded.setScopeSnapshot(scope);
        recorded.setScopeHash(approvalScope.hash(scope));
        decisionRepository.saveAndFlush(recorded);

        switch (decision) {
            case APPROVE -> applyApprove(stage, request, actor, now, payload, recorded);
            case RETURN -> applyReturn(stage, request, actor, now, recorded);
            case REJECT -> applyReject(stage, request, actor, now, reasonCode, recorded);
            default -> throw ApiException.illegalTransition("Неизвестное решение");
        }
        return stageViewMapper.toView(stage, request.getNumber(), false);
    }

    /** T09b: технический специалист возвращает заявку менеджеру. */
    @Transactional
    public StageView returnToRework(UUID stageId, StageReturnPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.TECH_SPECIALIST);

        RequestStage stage = loadStage(stageId);
        Request request = loadRequest(stage);
        requireVersion(stage, payload.getVersion());
        if (stage.getType() != RequestStageType.TECH_CHECK) {
            throw ApiException.illegalTransition(
                    "Возврат T09b возможен только с этапа TECH_CHECK");
        }
        if (request.getStatus() != RequestStatus.TECH_CHECK) {
            throw ApiException.illegalTransition("Заявка не находится на проверке ТВ");
        }
        if (stage.getStatus() != RequestStageStatus.IN_PROGRESS
                || !actor.id().equals(stage.getAssigneeId())) {
            throw new ApiException(ErrorCode.STAGE_ALREADY_DECIDED,
                    "Этап не взят исполнителем или уже закрыт");
        }
        String comment = normalize(payload.getComment());
        if (comment == null) {
            throw ApiException.validation("Комментарий обязателен",
                    List.of(new Violation("comment", "REQUIRED", "Опишите, что исправить")));
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        String previousStatus = request.getStatus().name();
        stage.setStatus(RequestStageStatus.RETURNED);
        stage.setFinishedAt(now);
        stageRepository.saveAndFlush(stage);
        slaTimerService.pauseStage(stage, PauseReasonCode.REWORK,
                "Возврат на доработку техническим специалистом");

        request.setStatus(RequestStatus.REWORK);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);

        Map<String, Object> details = new HashMap<>();
        details.put("stageId", stage.getId().toString());
        details.put("stageType", stage.getType().name());
        details.put("transition", "T09b");
        auditService.record(actor, request.getCompanyId(), request.getId(), AuditAction.STAGE_RETURNED,
                "STAGE", stage.getId(), previousStatus, RequestStatus.REWORK.name(), comment, details);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.REWORK.name(), null, Map.of("transition", "T09b"));
        notificationService.notifyManager(request, NotificationEvent.TECH_RETURNED,
                Map.of("comment", comment, "status", RequestStatus.REWORK.name()));
        // T09b: менеджер получает TECH_RETURNED с внутренним комментарием, а автор —
        // только общее STATUS_CHANGED без комментария (notifications.md, 3.2.3–3.2.4).
        // Если автор и менеджер — один пользователь, своё событие уже отправлено выше.
        if (request.getCreatedBy() != null && !request.getCreatedBy().equals(request.getManagerId())) {
            notificationService.notifyAuthor(request, NotificationEvent.STATUS_CHANGED,
                    Map.of("status", RequestStatus.REWORK.name()));
        }
        return stageViewMapper.toView(stage, request.getNumber(), false);
    }

    // --- решения ---

    private void applyApprove(RequestStage stage, Request request, CurrentUser actor,
                              OffsetDateTime now, StageDecisionPayload payload,
                              ApprovalDecision recorded) {
        assignIfNeeded(stage, actor, now);
        stage.setStatus(RequestStageStatus.DONE);
        stage.setFinishedAt(now);
        stageRepository.saveAndFlush(stage);
        slaTimerService.stopStageTimer(stage);

        Map<String, Object> details = new HashMap<>();
        details.put("decision", ApprovalDecisionValue.APPROVE.name());
        details.put("scopeHash", recorded.getScopeHash());
        auditStage(actor, request, stage, AuditAction.APPROVAL_DECIDED, payload.getComment(), details);
        stageService.resolveApprovalWave(request, now);
    }

    private void applyReturn(RequestStage stage, Request request, CurrentUser actor,
                             OffsetDateTime now, ApprovalDecision recorded) {
        assignIfNeeded(stage, actor, now);
        stage.setStatus(RequestStageStatus.RETURNED);
        stage.setFinishedAt(now);
        stageRepository.saveAndFlush(stage);
        slaTimerService.pauseStage(stage, PauseReasonCode.REWORK,
                "Возврат на доработку с этапа согласования");

        Map<String, Object> details = new HashMap<>();
        details.put("decision", ApprovalDecisionValue.RETURN.name());
        details.put("scopeHash", recorded.getScopeHash());
        auditStage(actor, request, stage, AuditAction.APPROVAL_RETURNED,
                recorded.getComment(), details);
        // Статус REWORK наступит, когда волна не оставит незавершённых этапов.
        stageService.resolveApprovalWave(request, now);
    }

    private void applyReject(RequestStage stage, Request request, CurrentUser actor,
                             OffsetDateTime now, String reasonCode, ApprovalDecision recorded) {
        assignIfNeeded(stage, actor, now);
        String previousStatus = request.getStatus().name();
        stage.setStatus(RequestStageStatus.REJECTED);
        stage.setFinishedAt(now);
        stageRepository.saveAndFlush(stage);
        slaTimerService.stopStageTimer(stage);

        List<RequestStage> cancelled = cancelOtherOpenStages(request, stage, now);
        request.setStatus(RequestStatus.REJECTED);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);
        slaTimerService.stopRequestTimers(request.getId());

        Map<String, Object> details = new HashMap<>();
        details.put("decision", ApprovalDecisionValue.REJECT.name());
        details.put("reasonCode", reasonCode);
        details.put("scopeHash", recorded.getScopeHash());
        details.put("cancelledStages", cancelled.stream().map(s -> s.getId().toString()).toList());
        details.put("transition", "T08");
        auditStage(actor, request, stage, AuditAction.APPROVAL_REJECTED,
                recorded.getComment(), details);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.REJECTED.name(), null, Map.of("transition", "T08"));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.APPROVAL_REJECTED,
                Map.of("reasonCode", reasonCode, "comment", recorded.getComment(),
                        "status", RequestStatus.REJECTED.name()));
    }

    private List<RequestStage> cancelOtherOpenStages(Request request, RequestStage decided,
                                                     OffsetDateTime now) {
        List<RequestStage> cancelled = new ArrayList<>();
        for (RequestStage other : stageRepository.findByRequestIdOrderByCreatedAtAsc(request.getId())) {
            if (other.getId().equals(decided.getId())
                    || !Set.of(RequestStageStatus.QUEUED, RequestStageStatus.IN_PROGRESS,
                    RequestStageStatus.RETURNED).contains(other.getStatus())) {
                continue;
            }
            other.setStatus(RequestStageStatus.CANCELLED);
            other.setFinishedAt(now);
            stageRepository.save(other);
            slaTimerService.stopStageTimer(other);
            cancelled.add(other);
        }
        return cancelled;
    }

    // --- проверки ---

    private void validateDecision(ApprovalDecisionValue decision, String comment,
                                  String reasonCode, RequestStageType stageType) {
        if (decision == ApprovalDecisionValue.APPROVE && reasonCode != null) {
            throw ApiException.validation("Код причины указывается только при отклонении",
                    List.of(new Violation("reasonCode", "INVALID", "Для APPROVE код причины не нужен")));
        }
        if (decision != ApprovalDecisionValue.APPROVE && comment == null) {
            throw ApiException.validation("Комментарий обязателен",
                    List.of(new Violation("comment", "REQUIRED",
                            "Для RETURN и REJECT комментарий обязателен")));
        }
        if (decision == ApprovalDecisionValue.REJECT) {
            if (reasonCode == null) {
                throw ApiException.validation("Укажите причину отклонения",
                        List.of(new Violation("reasonCode", "REQUIRED", "Причина обязательна")));
            }
            RejectionReason reason = rejectionReasonRepository.findByCodeAndActiveTrue(reasonCode)
                    .orElseThrow(() -> ApiException.validation("Неизвестная причина отклонения",
                            List.of(new Violation("reasonCode", "INVALID",
                                    "Код отсутствует в справочнике"))));
            boolean matchesStage = reason.getStageType() == null
                    || reason.getStageType().equals(stageType.name());
            if (!"OTHER".equals(reasonCode) && !matchesStage) {
                throw ApiException.validation("Причина не соответствует шагу",
                        List.of(new Violation("reasonCode", "INVALID",
                                "Код относится к другому шагу согласования")));
            }
            if ("OTHER".equals(reasonCode) && comment == null) {
                throw ApiException.validation("Для причины OTHER нужен комментарий",
                        List.of(new Violation("comment", "REQUIRED", "Комментарий обязателен")));
            }
        }
    }

    private ApprovalDecisionValue decisionValue(
            com.b2borderflow.core.api.model.ApprovalDecision payload) {
        if (payload == null) {
            throw ApiException.validation("Укажите решение",
                    List.of(new Violation("decision", "REQUIRED", "Решение обязательно")));
        }
        return ApprovalDecisionValue.valueOf(payload.name());
    }

    private List<UUID> profileDecisionIds(Request request) {
        List<RequestStage> profileStages = stageRepository
                .findByRequestIdAndRouteVersionOrderByCreatedAtAsc(request.getId(), request.getRouteVersion())
                .stream()
                .filter(stage -> stage.getType().isApproval())
                .filter(stage -> PROFILE_TYPES.contains(approvalType(stage.getType())))
                .toList();
        if (profileStages.isEmpty()) {
            return List.of();
        }
        List<UUID> decisionIds = new ArrayList<>();
        for (RequestStage stage : profileStages) {
            decisionRepository.findFirstByStageIdAndSupersededAtIsNullOrderByDecidedAtDesc(stage.getId())
                    .ifPresent(decision -> decisionIds.add(decision.getId()));
        }
        return decisionIds;
    }

    private ServiceOffer selectedOffer(Request request) {
        return request.getSelectedOfferId() == null
                ? null
                : offerRepository.findById(request.getSelectedOfferId()).orElse(null);
    }

    private static ApprovalType approvalType(RequestStageType type) {
        return switch (type) {
            case LEGAL_APPROVAL -> ApprovalType.LEGAL;
            case FINANCE_APPROVAL -> ApprovalType.FINANCE;
            case PROCUREMENT_APPROVAL -> ApprovalType.PROCUREMENT;
            case MGMT_APPROVAL -> ApprovalType.MANAGEMENT;
            default -> throw new IllegalArgumentException("Не согласование: " + type);
        };
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** Взятый этап: заполняем исполнителя только вместе со сменой статуса из QUEUED. */
    private static void assignIfNeeded(RequestStage stage, CurrentUser actor, OffsetDateTime now) {
        if (stage.getAssigneeId() == null) {
            stage.setAssigneeId(actor.id());
            stage.setTakenAt(now);
        }
    }

    private static void requireVersion(RequestStage stage, Long expectedVersion) {
        if (expectedVersion == null || stage.getVersion() != expectedVersion) {
            throw ApiException.versionConflict(
                    "Версия этапа устарела: актуальная версия " + stage.getVersion());
        }
    }

    private RequestStage loadStage(UUID stageId) {
        return stageRepository.findById(stageId)
                .orElseThrow(() -> ApiException.notFound("Этап не найден"));
    }

    private Request loadRequest(RequestStage stage) {
        // Блокировка сериализует решения одной волны: завершившееся решение
        // должно быть видно следующему, иначе управленческий этап/T11 теряются.
        return requestRepository.findForUpdate(stage.getRequestId())
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
    }

    private void auditStage(CurrentUser actor, Request request, RequestStage stage,
                            AuditAction action, String comment, Map<String, Object> details) {
        Map<String, Object> payload = details == null ? new HashMap<>() : new HashMap<>(details);
        payload.put("stageId", stage.getId().toString());
        payload.put("stageType", stage.getType().name());
        auditService.record(actor, request.getCompanyId(), request.getId(), action,
                "STAGE", stage.getId(), null, stage.getStatus().name(), comment, payload);
    }
}
