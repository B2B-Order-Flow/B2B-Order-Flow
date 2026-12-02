package com.b2borderflow.core.cancellation;

import com.b2borderflow.core.api.model.CancellationCostItem;
import com.b2borderflow.core.api.model.CancellationCostsPayload;
import com.b2borderflow.core.api.model.CancellationReasonPayload;
import com.b2borderflow.core.api.model.CancellationRejectPayload;
import com.b2borderflow.core.api.model.CancellationRequestPage;
import com.b2borderflow.core.api.model.CancellationRequestView;
import com.b2borderflow.core.api.model.ConfirmCostsPayload;
import com.b2borderflow.core.api.model.PageInfo;
import com.b2borderflow.core.api.model.RequestView;
import com.b2borderflow.core.api.model.VersionedAction;
import com.b2borderflow.core.api.support.ApiEnums;
import com.b2borderflow.core.audit.AuditAction;
import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.error.Violation;
import com.b2borderflow.core.idempotency.IdempotencyService;
import com.b2borderflow.core.notification.NotificationEvent;
import com.b2borderflow.core.notification.NotificationService;
import com.b2borderflow.core.request.Request;
import com.b2borderflow.core.request.RequestAccessPolicy;
import com.b2borderflow.core.request.RequestRepository;
import com.b2borderflow.core.request.RequestStage;
import com.b2borderflow.core.request.RequestStageRepository;
import com.b2borderflow.core.request.RequestStageStatus;
import com.b2borderflow.core.request.RequestStatus;
import com.b2borderflow.core.request.RequestViewFactory;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import com.b2borderflow.core.sla.PauseReasonCode;
import com.b2borderflow.core.sla.SlaTimerKind;
import com.b2borderflow.core.sla.SlaTimerService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Отмена по уровням обязательств (docs/system/status-model.md, 6.2–6.3):
 * односторонняя T19, запрос по соглашению T20, затраты и их подтверждение,
 * T21, T21b, T22 (принятие, отклонение, отзыв, истечение). После активации
 * отмена запрещена (EC-09); способ отмены определяется уровнем обязательств.
 */
@Service
public class CancellationService {

    private static final Pattern MONEY = Pattern.compile("^[0-9]+\\.[0-9]{2}$");
    /** Верхняя граница {@code numeric(14,2)}: 12 цифр целой части и 2 знака. */
    private static final BigDecimal MAX_MONEY = new BigDecimal("999999999999.99");
    private static final Set<RequestStageStatus> OPEN_STAGE_STATUSES = EnumSet.of(
            RequestStageStatus.QUEUED,
            RequestStageStatus.IN_PROGRESS,
            RequestStageStatus.RETURNED);
    private static final String CREATE_ENDPOINT = "POST /internal/v1/requests/{requestId}/cancellation-requests";

    private final CancellationRequestRepository cancellationRepository;
    private final CancelReasonRepository cancelReasonRepository;
    private final RequestRepository requestRepository;
    private final RequestStageRepository stageRepository;
    private final RequestAccessPolicy accessPolicy;
    private final RequestViewFactory requestViewFactory;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final SlaTimerService slaTimerService;
    private final IdempotencyService idempotencyService;
    private final Clock clock;

    public CancellationService(CancellationRequestRepository cancellationRepository,
                               CancelReasonRepository cancelReasonRepository,
                               RequestRepository requestRepository,
                               RequestStageRepository stageRepository,
                               RequestAccessPolicy accessPolicy,
                               RequestViewFactory requestViewFactory,
                               CurrentUserProvider currentUserProvider,
                               AuditService auditService,
                               NotificationService notificationService,
                               SlaTimerService slaTimerService,
                               IdempotencyService idempotencyService,
                               Clock clock) {
        this.cancellationRepository = cancellationRepository;
        this.cancelReasonRepository = cancelReasonRepository;
        this.requestRepository = requestRepository;
        this.stageRepository = stageRepository;
        this.accessPolicy = accessPolicy;
        this.requestViewFactory = requestViewFactory;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.slaTimerService = slaTimerService;
        this.idempotencyService = idempotencyService;
        this.clock = clock;
    }

    // --- T19 ---

    /** T19: односторонняя отмена по матрице уровней обязательств. */
    @Transactional
    public RequestView cancelUnilateral(UUID requestId, CancellationReasonPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        Role role = actor.effectiveActiveRole();
        if (role.isClientRole()) {
            // EC-08: у клиента отменяет владелец или инициатор заявки; одной
            // административной роли компании для этого недостаточно.
            actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_REQUESTER);
        }
        Request request = loadRequest(requestId);
        accessPolicy.assertCanView(request, actor);
        requireVersion(request, payload.getVersion());
        requireNotActivated(request);
        if (request.getStatus().isTerminal()) {
            throw ApiException.illegalTransition("Заявка уже завершена");
        }
        if (request.getStatus() == RequestStatus.DRAFT) {
            // Черновик не отправлялся оператору: его удаляют, а не отменяют.
            throw ApiException.illegalTransition("Черновик нельзя отменить: удалите его");
        }
        if (cancellationRepository.existsByRequestIdAndStatus(requestId, CancellationStatus.OPEN)) {
            throw new ApiException(ErrorCode.CANCEL_REQUEST_EXISTS,
                    "Уже есть открытый запрос на отмену");
        }

        short level = request.getCommitmentLevel();
        CancellationInitiator initiator = unilateralInitiator(actor, request, level);
        checkUnilateralAllowed(request, actor, level);
        String reasonCode = requireReason(payload.getReasonCode(), payload.getComment(), initiator);

        OffsetDateTime now = OffsetDateTime.now(clock);
        String previousStatus = request.getStatus().name();
        CancellationRequest cancellation = new CancellationRequest();
        cancellation.setRequestId(requestId);
        cancellation.setInitiator(initiator);
        cancellation.setMethod(CancellationMethod.UNILATERAL);
        cancellation.setLevelAtRequest(level);
        cancellation.setStatus(CancellationStatus.ACCEPTED);
        cancellation.setReasonCode(reasonCode);
        cancellation.setReasonComment(normalize(payload.getComment()));
        cancellation.setPreviousStatus(request.getStatus());
        cancellation.setRequestedBy(actor.id());
        cancellation.setRequestedAt(now);
        cancellation.setResolvedAt(now);
        cancellationRepository.saveAndFlush(cancellation);

        cancelRequest(request, now);

        Map<String, Object> details = new HashMap<>();
        details.put("transition", "T19");
        details.put("initiator", initiator.name());
        details.put("actorRole", actor.effectiveActiveRole().name());
        details.put("level", level);
        details.put("reasonCode", reasonCode);
        details.put("cancellationId", cancellation.getId().toString());
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_CANCELLED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.CANCELLED.name(), null, details);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.CANCELLED.name(), null, Map.of("transition", "T19"));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.CANCEL_RESOLVED,
                Map.of("outcome", "CANCELLED", "reasonCode", reasonCode));
        return requestViewFactory.toView(request, actor, List.of());
    }

    // --- T20 ---

    /** T20: запрос на отмену по соглашению. */
    @Transactional
    public CancellationRequestView createAgreement(UUID requestId, CancellationReasonPayload payload,
                                                   UUID idempotencyKey) {
        CurrentUser actor = currentUserProvider.current();
        Role actorRole = actor.effectiveActiveRole();
        if (actorRole.isClientRole()) {
            actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_REQUESTER);
        }
        Request request = loadRequest(requestId);
        accessPolicy.assertCanView(request, actor);

        var stored = idempotencyService.find(actor.id(), idempotencyKey, CREATE_ENDPOINT, payload);
        if (stored.isPresent()) {
            return idempotencyService.convert(stored.get(), CancellationRequestView.class);
        }

        requireVersion(request, payload.getVersion());
        requireNotActivated(request);
        if (request.getStatus().isTerminal()) {
            throw ApiException.illegalTransition("Заявка уже завершена");
        }
        if (cancellationRepository.existsByRequestIdAndStatus(requestId, CancellationStatus.OPEN)
                || request.getStatus() == RequestStatus.CANCEL_REQUESTED) {
            throw new ApiException(ErrorCode.CANCEL_REQUEST_EXISTS,
                    "Уже есть открытый запрос на отмену");
        }

        CancellationInitiator initiator = initiator(actor);
        short level = request.getCommitmentLevel();
        checkAgreementAllowed(request, actor, initiator, level);
        String reasonCode = requireReason(payload.getReasonCode(), payload.getComment(), initiator);

        OffsetDateTime now = OffsetDateTime.now(clock);
        CancellationRequest cancellation = new CancellationRequest();
        cancellation.setRequestId(requestId);
        cancellation.setInitiator(initiator);
        cancellation.setMethod(CancellationMethod.AGREEMENT);
        cancellation.setLevelAtRequest(level);
        cancellation.setStatus(CancellationStatus.OPEN);
        cancellation.setReasonCode(reasonCode);
        cancellation.setReasonComment(normalize(payload.getComment()));
        cancellation.setPreviousStatus(request.getStatus());
        cancellation.setRequestedBy(actor.id());
        cancellation.setRequestedAt(now);
        cancellationRepository.saveAndFlush(cancellation);

        String previousStatus = request.getStatus().name();
        request.setPreviousStatus(request.getStatus());
        request.setStatus(RequestStatus.CANCEL_REQUESTED);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);

        // Этапы замораживаются: таймеры на паузе «Рассмотрение запроса на отмену».
        for (RequestStage stage : stageRepository.findByRequestIdOrderByCreatedAtAsc(requestId)) {
            if (OPEN_STAGE_STATUSES.contains(stage.getStatus())) {
                slaTimerService.pauseStage(stage, PauseReasonCode.CANCEL_REVIEW,
                        "Рассмотрение запроса на отмену");
            }
        }
        slaTimerService.startControlTimer(request, SlaTimerKind.CANCEL_RESPONSE);

        Map<String, Object> details = new HashMap<>();
        details.put("transition", "T20");
        details.put("cancellationId", cancellation.getId().toString());
        details.put("initiator", initiator.name());
        details.put("level", level);
        details.put("reasonCode", reasonCode);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.CANCELLATION_REQUESTED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.CANCEL_REQUESTED.name(), null, details);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.CANCEL_REQUESTED.name(), null,
                Map.of("transition", "T20"));
        notifyCancelRequested(request, cancellation, reasonCode);
        CancellationRequestView view = toView(cancellation, request, actor);
        idempotencyService.store(actor.id(), idempotencyKey, CREATE_ENDPOINT, payload, 201, view);
        return view;
    }

    @Transactional(readOnly = true)
    public CancellationRequestPage list(UUID requestId, int page, int size) {
        CurrentUser actor = currentUserProvider.current();
        Request request = loadRequest(requestId);
        accessPolicy.assertCanView(request, actor);
        if (page < 0 || size < 1 || size > 100) {
            throw ApiException.validation("Некорректная пагинация",
                    List.of(new Violation("page", "INVALID", "page >= 0, size от 1 до 100")));
        }
        Page<CancellationRequest> result = cancellationRepository.findByRequestIdOrderByRequestedAtDesc(
                requestId, PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "requestedAt")));
        boolean clientView = actor.effectiveActiveRole().isClientRole();
        return new CancellationRequestPage()
                .content(result.getContent().stream()
                        .map(cancellation -> toView(cancellation, request, actor, clientView))
                        .toList())
                .page(new PageInfo()
                        .number(result.getNumber())
                        .size(result.getSize())
                        .totalElements(result.getTotalElements())
                        .totalPages(result.getTotalPages()));
    }

    // --- затраты ---

    @Transactional
    public CancellationRequestView setCosts(UUID cancellationId, CancellationCostsPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.SALES_MANAGER);
        CancellationRequest cancellation = loadCancellation(cancellationId);
        Request request = loadRequest(cancellation.getRequestId());
        requireOwnerManager(request, actor);
        requireOpen(cancellation);
        requireVersion(cancellation, payload.getVersion());
        if (cancellation.getInitiator() != CancellationInitiator.CLIENT
                || cancellation.getLevelAtRequest() != 2) {
            throw ApiException.illegalTransition(
                    "Затраты выставляются только при отмене по инициативе клиента на уровне 2");
        }
        if (payload.getAmount() == null || payload.getBreakdown() == null
                || payload.getBreakdown().isEmpty()) {
            throw ApiException.validation("Укажите сумму и расшифровку затрат",
                    List.of(new Violation("amount", "REQUIRED", "Сумма и позиции обязательны")));
        }
        BigDecimal amount = money(payload.getAmount(), "amount");
        BigDecimal positionsTotal = BigDecimal.ZERO;
        List<Map<String, Object>> breakdown = new ArrayList<>();
        for (int index = 0; index < payload.getBreakdown().size(); index++) {
            CancellationCostItem item = payload.getBreakdown().get(index);
            String field = "breakdown[" + index + "].amount";
            if (item.getDescription() == null || item.getDescription().isBlank()) {
                throw ApiException.validation("Опишите позицию затрат",
                        List.of(new Violation("breakdown[" + index + "].description",
                                "INVALID", "Описание обязательно")));
            }
            BigDecimal positionAmount = money(item.getAmount(), field);
            positionsTotal = positionsTotal.add(positionAmount);
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("description", item.getDescription().trim());
            line.put("amount", positionAmount.toPlainString());
            breakdown.add(line);
        }
        if (positionsTotal.compareTo(amount) != 0) {
            // Итог и позиции приходят раздельно: ядро не должно сохранять
            // несогласованные данные, иначе компенсация не сойдётся с расшифровкой.
            throw ApiException.validation("Итог затрат не равен сумме позиций",
                    List.of(new Violation("amount", "INVALID",
                            "Итог " + amount.toPlainString() + " не равен сумме позиций "
                                    + positionsTotal.toPlainString())));
        }
        cancellation.setCostAmount(amount);
        cancellation.setCostBreakdown(breakdown);
        cancellation.setCostFixedBy(actor.id());
        // Повторный расчёт сбрасывает подтверждение: клиент не примет неподтверждённые условия.
        cancellation.setCostConfirmedBy(null);
        cancellationRepository.saveAndFlush(cancellation);

        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.CANCELLATION_COSTS_SET, "CANCELLATION_REQUEST", cancellation.getId(),
                null, null, payload.getComment(),
                Map.of("amount", amount.toPlainString(), "positions", breakdown.size()));
        notificationService.notifyRoles(Set.of(Role.FINANCE_CONTROLLER), request,
                NotificationEvent.STATUS_CHANGED,
                Map.of("cancellationId", cancellation.getId().toString(),
                        "status", request.getStatus().name()));
        return toView(cancellation, request, actor);
    }

    @Transactional
    public CancellationRequestView confirmCosts(UUID cancellationId, ConfirmCostsPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.FINANCE_CONTROLLER);
        CancellationRequest cancellation = loadCancellation(cancellationId);
        Request request = loadRequest(cancellation.getRequestId());
        accessPolicy.assertCanView(request, actor);
        requireOpen(cancellation);
        requireVersion(cancellation, payload.getVersion());
        if (cancellation.getInitiator() != CancellationInitiator.CLIENT
                || cancellation.getLevelAtRequest() != 2) {
            throw ApiException.illegalTransition(
                    "Подтверждение затрат доступно только для отмены клиента на уровне 2");
        }
        if (cancellation.getCostAmount() == null) {
            throw ApiException.illegalTransition("Менеджер ещё не зафиксировал затраты");
        }
        String comment = normalize(payload.getComment());
        if (!Boolean.TRUE.equals(payload.getConfirmed()) && comment == null) {
            throw ApiException.validation("Комментарий обязателен",
                    List.of(new Violation("comment", "REQUIRED",
                            "Объясните, что вернуть менеджеру")));
        }
        if (Boolean.TRUE.equals(payload.getConfirmed())) {
            cancellation.setCostConfirmedBy(actor.id());
            auditService.record(actor, request.getCompanyId(), request.getId(),
                    AuditAction.CANCELLATION_TERMS_READY, "CANCELLATION_REQUEST", cancellation.getId(),
                    null, null, null, Map.of("amount", cancellation.getCostAmount().toPlainString()));
            notificationService.notifyAuthor(request, NotificationEvent.CANCEL_TERMS_READY,
                    Map.of("cancellationId", cancellation.getId().toString()));
        } else {
            cancellation.setCostConfirmedBy(null);
            auditService.record(actor, request.getCompanyId(), request.getId(),
                    AuditAction.CANCELLATION_COSTS_RETURNED, "CANCELLATION_REQUEST",
                    cancellation.getId(), null, null, comment, Map.of());
            notificationService.notifyManager(request, NotificationEvent.STATUS_CHANGED,
                    Map.of("cancellationId", cancellation.getId().toString(),
                            "comment", comment, "status", request.getStatus().name()));
        }
        cancellationRepository.saveAndFlush(cancellation);
        return toView(cancellation, request, actor);
    }

    // --- утверждение, принятие, отклонение, отзыв ---

    @Transactional
    public CancellationRequestView approve(UUID cancellationId, VersionedAction action) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.B2B_HEAD);
        CancellationRequest cancellation = loadCancellation(cancellationId);
        Request request = loadRequest(cancellation.getRequestId());
        requireOpen(cancellation);
        requireVersion(cancellation, action.getVersion());
        if (cancellation.getInitiator() != CancellationInitiator.OPERATOR) {
            throw ApiException.illegalTransition("Условия отмены клиента принимает клиент");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);

        if (unilateralAvailable(cancellation)) {
            // T21b: только после отказа клиента от утверждённых условий или
            // истечения CANCEL_RESPONSE (docs/system/status-model.md, 6.2).
            // Первое подтверждение лишь выставляет условия готовыми и оставляет
            // заявку в CANCEL_REQUESTED; повторный approve до этого недопустим.
            cancellation.setMethod(CancellationMethod.UNILATERAL);
            cancellation.setApprovedBy(actor.id());
            cancellation.setStatus(CancellationStatus.ACCEPTED);
            cancellation.setResolvedAt(now);
            cancellationRepository.saveAndFlush(cancellation);
            cancelRequest(request, now);
            auditService.record(actor, request.getCompanyId(), request.getId(),
                    AuditAction.CANCELLATION_APPROVED, "CANCELLATION_REQUEST", cancellation.getId(),
                    null, null, null, Map.of("transition", "T21b", "reasonCode",
                            cancellation.getReasonCode()));
            notificationService.notifyAuthorAndManager(request, NotificationEvent.CANCEL_RESOLVED,
                    Map.of("outcome", "CANCELLED", "transition", "T21b"));
            return toView(cancellation, request, actor);
        }

        if (cancellation.getApprovedBy() != null) {
            throw ApiException.illegalTransition(
                    "Условия уже утверждены; односторонняя отмена станет доступна "
                            + "после отказа клиента или истечения срока ответа");
        }

        cancellation.setApprovedBy(actor.id());
        cancellationRepository.saveAndFlush(cancellation);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.CANCELLATION_APPROVED, "CANCELLATION_REQUEST", cancellation.getId(),
                null, null, null, Map.of("transition", "T21", "termsReady", true));
        notificationService.notifyAuthor(request, NotificationEvent.CANCEL_TERMS_READY,
                Map.of("cancellationId", cancellation.getId().toString()));
        return toView(cancellation, request, actor);
    }

    @Transactional
    public CancellationRequestView accept(UUID cancellationId, VersionedAction action) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_REQUESTER);
        CancellationRequest cancellation = loadCancellation(cancellationId);
        Request request = loadRequest(cancellation.getRequestId());
        accessPolicy.assertCanView(request, actor);
        requireOpen(cancellation);
        requireVersion(cancellation, action.getVersion());

        if (cancellation.getMethod() == CancellationMethod.UNILATERAL) {
            throw ApiException.illegalTransition(
                    "Запрос переведён в одностороннюю отмену; условия клиентом не принимаются");
        }
        if (cancellation.getInitiator() == CancellationInitiator.OPERATOR) {
            if (cancellation.getApprovedBy() == null) {
                throw ApiException.illegalTransition(
                        "Условия отмены ещё не утверждены руководителем B2B");
            }
        } else if (cancellation.getLevelAtRequest() == 2) {
            if (cancellation.getCostAmount() == null || cancellation.getCostConfirmedBy() == null) {
                throw ApiException.illegalTransition(
                        "Затраты ещё не подтверждены: условия отмены не готовы");
            }
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        cancellation.setStatus(CancellationStatus.ACCEPTED);
        cancellation.setResolvedAt(now);
        cancellationRepository.saveAndFlush(cancellation);
        cancelRequest(request, now);

        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.CANCELLATION_ACCEPTED, "CANCELLATION_REQUEST", cancellation.getId(),
                null, null, null, Map.of("transition", "T21"));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.CANCEL_RESOLVED,
                Map.of("outcome", "CANCELLED", "transition", "T21"));
        return toView(cancellation, request, actor);
    }

    @Transactional
    public CancellationRequestView reject(UUID cancellationId, CancellationRejectPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        CancellationRequest cancellation = loadCancellation(cancellationId);
        Request request = loadRequest(cancellation.getRequestId());
        accessPolicy.assertCanView(request, actor);
        requireOpen(cancellation);
        requireVersion(cancellation, payload.getVersion());
        String comment = normalize(payload.getComment());
        if (comment == null) {
            throw ApiException.validation("Комментарий обязателен",
                    List.of(new Violation("comment", "REQUIRED", "Причина отклонения обязательна")));
        }
        Role role = actor.effectiveActiveRole();
        boolean client = role.isClientRole();
        if (client) {
            // Условия отклоняет владелец или инициатор заявки, но не один
            // администратор компании (EC-08/EC-20).
            actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_REQUESTER);
        }
        boolean head = role == Role.B2B_HEAD;
        if (!client && !head) {
            throw ApiException.accessDenied("Отклонить запрос может клиент или руководитель B2B");
        }
        if (client && cancellation.getInitiator() != CancellationInitiator.OPERATOR) {
            throw ApiException.illegalTransition("Клиент может отозвать свой запрос, а не отклонять его");
        }
        if (head && cancellation.getInitiator() != CancellationInitiator.OPERATOR) {
            throw ApiException.illegalTransition("Руководитель B2B решает только инициативу оператора");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        if (client) {
            if (cancellation.getApprovedBy() == null) {
                // EC-22: до утверждения условий клиент ещё не получил предложение отмены.
                throw ApiException.illegalTransition(
                        "Условия отмены ещё не утверждены руководителем B2B");
            }
            if ("CONNECTION_IMPOSSIBLE".equals(cancellation.getReasonCode())) {
                // EC-22: объективная причина — отказ клиента не возвращает заявку.
                // Запрос переходит в новое состояние «доступна односторонняя отмена»;
                // версия растёт, чтобы подтверждение из старого окна получило конфликт.
                cancellation.setMethod(CancellationMethod.UNILATERAL);
                cancellationRepository.saveAndFlush(cancellation);
                auditService.record(actor, request.getCompanyId(), request.getId(),
                        AuditAction.CANCELLATION_REJECTED, "CANCELLATION_REQUEST", cancellation.getId(),
                        null, null, comment, Map.of(
                                "transition", "T22",
                                "decision", "AWAITING_HEAD",
                                "unilateralAvailable", true));
                notificationService.notifyRoles(Set.of(Role.B2B_HEAD, Role.COORDINATOR), request,
                        NotificationEvent.STATUS_CHANGED,
                        Map.of("cancellationId", cancellation.getId().toString(),
                                "comment", comment,
                                "unilateralAvailable", true,
                                "status", request.getStatus().name()));
                return toView(cancellation, request, actor);
            }
        }

        cancellation.setStatus(CancellationStatus.REJECTED);
        cancellation.setResolvedAt(now);
        cancellationRepository.saveAndFlush(cancellation);
        restorePreviousStatus(request, cancellation, now);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.CANCELLATION_REJECTED, "CANCELLATION_REQUEST", cancellation.getId(),
                null, null, comment, Map.of("transition", "T22"));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.CANCEL_RESOLVED,
                Map.of("outcome", "REJECTED", "comment", comment));
        return toView(cancellation, request, actor);
    }

    @Transactional
    public CancellationRequestView withdraw(UUID cancellationId, VersionedAction action) {
        CurrentUser actor = currentUserProvider.current();
        CancellationRequest cancellation = loadCancellation(cancellationId);
        Request request = loadRequest(cancellation.getRequestId());
        accessPolicy.assertCanView(request, actor);
        requireOpen(cancellation);
        requireVersion(cancellation, action.getVersion());
        Role role = actor.effectiveActiveRole();
        if (cancellation.getInitiator() == CancellationInitiator.CLIENT) {
            if (!role.isClientRole()) {
                throw ApiException.accessDenied("Отозвать запрос клиента может только клиент");
            }
            actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_REQUESTER);
        } else {
            requireOwnerManager(request, actor);
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        cancellation.setStatus(CancellationStatus.WITHDRAWN);
        cancellation.setResolvedAt(now);
        cancellationRepository.saveAndFlush(cancellation);
        restorePreviousStatus(request, cancellation, now);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.CANCELLATION_WITHDRAWN, "CANCELLATION_REQUEST", cancellation.getId(),
                null, null, null, Map.of("transition", "T22"));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.CANCEL_RESOLVED,
                Map.of("outcome", "WITHDRAWN"));
        return toView(cancellation, request, actor);
    }

    /**
     * Предупреждение о сроке ответа на запрос об отмене: получает сторона,
     * которая должна ответить (sla.md, 8; notifications.md, 4.5).
     */
    @Transactional
    public void handleResponseWarning(UUID requestId) {
        CancellationRequest cancellation = cancellationRepository
                .findFirstByRequestIdAndStatusOrderByRequestedAtDesc(requestId, CancellationStatus.OPEN)
                .orElse(null);
        if (cancellation == null) {
            return;
        }
        Request request = loadRequest(requestId);
        Map<String, Object> payload = Map.of(
                "deadlineKind", SlaTimerKind.CANCEL_RESPONSE.name(),
                "cancellationId", cancellation.getId().toString());
        if (cancellation.getInitiator() == CancellationInitiator.CLIENT) {
            notificationService.notifyManager(request, NotificationEvent.CONTROL_DEADLINE_WARNING, payload);
        } else {
            notificationService.notifyAuthor(request, NotificationEvent.CONTROL_DEADLINE_WARNING, payload);
            notificationService.notifyRoles(Set.of(Role.B2B_HEAD), request,
                    NotificationEvent.CONTROL_DEADLINE_WARNING, payload);
        }
        auditService.recordSystem(request.getCompanyId(), requestId,
                AuditAction.CONTROL_DEADLINE_WARNING_SENT, "CANCELLATION_REQUEST",
                cancellation.getId(), null, null, null,
                Map.of("deadlineKind", SlaTimerKind.CANCEL_RESPONSE.name()));
    }

    /**
     * Истечение контрольного срока CANCEL_RESPONSE. Запрос клиента снимается
     * переходом T22 «истёк»; запрос оператора эскалируется руководителю B2B
     * (docs/system/status-model.md, 6.2; sla.md, 8).
     */
    @Transactional
    public void handleResponseDeadline(UUID requestId) {
        CancellationRequest cancellation = cancellationRepository
                .findFirstByRequestIdAndStatusOrderByRequestedAtDesc(requestId, CancellationStatus.OPEN)
                .orElse(null);
        if (cancellation == null) {
            return;
        }
        Request request = loadRequest(requestId);
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (cancellation.getInitiator() == CancellationInitiator.CLIENT) {
            cancellation.setStatus(CancellationStatus.EXPIRED);
            cancellation.setResolvedAt(now);
            cancellationRepository.saveAndFlush(cancellation);
            restorePreviousStatus(request, cancellation, now);
            auditService.recordSystem(request.getCompanyId(), requestId,
                    AuditAction.CANCELLATION_EXPIRED, "CANCELLATION_REQUEST", cancellation.getId(),
                    RequestStatus.CANCEL_REQUESTED.name(), request.getStatus().name(), null,
                    Map.of("transition", "T22"));
            notificationService.notifyAuthorAndManager(request, NotificationEvent.CANCEL_RESOLVED,
                    Map.of("outcome", "EXPIRED"));
            notificationService.notifyCoordinators(request, NotificationEvent.CANCEL_RESOLVED,
                    Map.of("outcome", "EXPIRED"));
            return;
        }
        // Инициатива оператора: не снимаем запрос, а эскалируем руководителю B2B.
        boolean objective = "CONNECTION_IMPOSSIBLE".equals(cancellation.getReasonCode());
        if (objective) {
            // EC-22/T21b: клиент не ответил в срок — руководитель B2B может закрыть
            // заявку односторонне. Новое состояние и версия фиксируются здесь,
            // чтобы подтверждение из старого окна получило VERSION_CONFLICT.
            cancellation.setMethod(CancellationMethod.UNILATERAL);
            cancellationRepository.saveAndFlush(cancellation);
            auditService.recordSystem(request.getCompanyId(), requestId,
                    AuditAction.CANCELLATION_EXPIRED, "CANCELLATION_REQUEST", cancellation.getId(),
                    RequestStatus.CANCEL_REQUESTED.name(), request.getStatus().name(), null,
                    Map.of("transition", "T22",
                            "decision", "AWAITING_HEAD",
                            "unilateralAvailable", true));
        }
        notificationService.notifyRoles(Set.of(Role.B2B_HEAD, Role.COORDINATOR), request,
                NotificationEvent.CONTROL_DEADLINE_BREACH,
                Map.of("deadlineKind", SlaTimerKind.CANCEL_RESPONSE.name(),
                        "cancellationId", cancellation.getId().toString(),
                        "unilateralAvailable", objective,
                        "status", request.getStatus().name()));
        auditService.recordSystem(request.getCompanyId(), requestId,
                AuditAction.CONTROL_DEADLINE_BREACH_RECORDED, "CANCELLATION_REQUEST",
                cancellation.getId(), null, null, null, Map.of("deadlineKind",
                        SlaTimerKind.CANCEL_RESPONSE.name()));
    }

    // --- внутренняя логика ---

    private void checkUnilateralAllowed(Request request, CurrentUser actor, short level) {
        Role role = actor.effectiveActiveRole();
        if (role.isClientRole()) {
            if (level <= 1) {
                return;
            }
            throw new ApiException(ErrorCode.CANCEL_METHOD_NOT_ALLOWED,
                    "После начала работ отмена возможна только по соглашению сторон");
        }
        boolean manager = role == Role.SALES_MANAGER && actor.id().equals(request.getManagerId());
        boolean coordinator = role == Role.COORDINATOR;
        if (coordinator && level == 0) {
            return;
        }
        if (manager && level <= 1) {
            // EC-08: на уровнях 0–1 менеджер отменяет заявку по просьбе клиента.
            // На уровне 2 действует T20 — запрос на отмену по соглашению
            // (docs/system/status-model.md, 6.3).
            return;
        }
        throw new ApiException(ErrorCode.CANCEL_METHOD_NOT_ALLOWED,
                "Способ отмены не соответствует уровню обязательств");
    }

    /**
     * Сторона, от имени которой сохраняется отмена. Менеджер на уровнях 0–1
     * действует по просьбе клиента: берётся клиентская причина, а автором
     * действия в аудите остаётся менеджер (EC-08).
     */
    private CancellationInitiator unilateralInitiator(CurrentUser actor, Request request, short level) {
        Role role = actor.effectiveActiveRole();
        boolean managerForClient = role == Role.SALES_MANAGER
                && actor.id().equals(request.getManagerId())
                && level <= 1;
        return role.isClientRole() || managerForClient
                ? CancellationInitiator.CLIENT
                : CancellationInitiator.OPERATOR;
    }

    private void checkAgreementAllowed(Request request, CurrentUser actor,
                                       CancellationInitiator initiator, short level) {
        if (level == 0 || level > 2) {
            throw new ApiException(ErrorCode.CANCEL_METHOD_NOT_ALLOWED,
                    "Отмена по соглашению возможна только на уровнях 1–2");
        }
        if (initiator == CancellationInitiator.CLIENT) {
            if (level == 2) {
                return;
            }
            throw new ApiException(ErrorCode.CANCEL_METHOD_NOT_ALLOWED,
                    "До начала работ клиент отменяет заявку односторонне");
        }
        Role role = actor.effectiveActiveRole();
        if (role == Role.SALES_MANAGER && actor.id().equals(request.getManagerId())) {
            return;
        }
        throw ApiException.accessDenied("Запрос отмены от оператора создаёт менеджер заявки");
    }

    private String requireReason(String code, String comment, CancellationInitiator initiator) {
        if (code == null || code.isBlank()) {
            throw ApiException.validation("Укажите причину отмены",
                    List.of(new Violation("reasonCode", "REQUIRED", "Причина обязательна")));
        }
        CancelReason reason = cancelReasonRepository.findByCodeAndActiveTrue(code.trim())
                .orElseThrow(() -> ApiException.validation("Неизвестная причина отмены",
                        List.of(new Violation("reasonCode", "INVALID",
                                "Код отсутствует в справочнике"))));
        if (!reason.getParty().equals(initiator.name())) {
            throw ApiException.validation("Причина не соответствует стороне инициатора",
                    List.of(new Violation("reasonCode", "INVALID",
                            "Код относится к другой стороне")));
        }
        if (reason.isRequiresComment() && normalize(comment) == null) {
            throw ApiException.validation("Для этой причины нужен комментарий",
                    List.of(new Violation("comment", "REQUIRED", "Комментарий обязателен")));
        }
        return reason.getCode();
    }

    private void requireNotActivated(Request request) {
        if (request.getActivatedAt() != null) {
            throw new ApiException(ErrorCode.CANCEL_AFTER_ACTIVATION,
                    "После активации услуги отмена запрещена");
        }
    }

    private CancellationInitiator initiator(CurrentUser actor) {
        return actor.effectiveActiveRole().isClientRole()
                ? CancellationInitiator.CLIENT
                : CancellationInitiator.OPERATOR;
    }

    private void cancelRequest(Request request, OffsetDateTime now) {
        String previousStatus = request.getStatus().name();
        request.setStatus(RequestStatus.CANCELLED);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);
        for (RequestStage stage : stageRepository.findByRequestIdOrderByCreatedAtAsc(request.getId())) {
            if (OPEN_STAGE_STATUSES.contains(stage.getStatus())) {
                stage.setStatus(RequestStageStatus.CANCELLED);
                stage.setFinishedAt(now);
                stageRepository.save(stage);
                slaTimerService.stopStageTimer(stage);
            }
        }
        slaTimerService.stopControlTimer(request.getId(), SlaTimerKind.CANCEL_RESPONSE);
        slaTimerService.stopRequestTimers(request.getId());
        if (!RequestStatus.CANCELLED.name().equals(previousStatus)) {
            auditService.recordSystem(request.getCompanyId(), request.getId(),
                    AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                    previousStatus, RequestStatus.CANCELLED.name(), null, Map.of("transition", "T19/T21"));
        }
    }

    private void restorePreviousStatus(Request request, CancellationRequest cancellation,
                                       OffsetDateTime now) {
        RequestStatus target = cancellation.getPreviousStatus() == null
                ? RequestStatus.IN_EXECUTION
                : cancellation.getPreviousStatus();
        String previousStatus = request.getStatus().name();
        request.setPreviousStatus(null);
        request.setStatus(target);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);
        slaTimerService.stopControlTimer(request.getId(), SlaTimerKind.CANCEL_RESPONSE);
        // Этапы и SLA возобновляются: время запроса учтено как пауза CANCEL_REVIEW.
        slaTimerService.resumePauses(request.getId(), PauseReasonCode.CANCEL_REVIEW);
        auditService.recordSystem(request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, target.name(), null, Map.of("transition", "T22"));
    }

    private void notifyCancelRequested(Request request, CancellationRequest cancellation, String reasonCode) {
        Set<UUID> recipients = new LinkedHashSet<>(notificationService.authorAndManager(request));
        if (request.getManagerId() != null) {
            recipients.add(request.getManagerId());
        }
        notificationService.notifyUsers(recipients, request, NotificationEvent.CANCEL_REQUESTED,
                Map.of("cancellationId", cancellation.getId().toString(),
                        "initiator", cancellation.getInitiator().name(),
                        "reasonCode", reasonCode));
        notificationService.notifyCoordinators(request, NotificationEvent.CANCEL_REQUESTED,
                Map.of("cancellationId", cancellation.getId().toString(),
                        "reasonCode", reasonCode));
        if (cancellation.getInitiator() == CancellationInitiator.OPERATOR) {
            notificationService.notifyRoles(Set.of(Role.B2B_HEAD, Role.COORDINATOR), request,
                    NotificationEvent.CANCEL_REQUESTED,
                    Map.of("cancellationId", cancellation.getId().toString(),
                            "reasonCode", reasonCode));
        } else if (cancellation.getLevelAtRequest() == 2) {
            notificationService.notifyRoles(Set.of(Role.FINANCE_CONTROLLER), request,
                    NotificationEvent.CANCEL_REQUESTED,
                    Map.of("cancellationId", cancellation.getId().toString(),
                            "reasonCode", reasonCode));
        }
    }

    // --- представление ---

    private CancellationRequestView toView(CancellationRequest cancellation, Request request,
                                           CurrentUser actor) {
        return toView(cancellation, request, actor, actor.effectiveActiveRole().isClientRole());
    }

    private CancellationRequestView toView(CancellationRequest cancellation, Request request,
                                           CurrentUser actor, boolean clientView) {
        List<CancellationCostItem> breakdown = cancellation.getCostBreakdown() == null
                ? List.of()
                : cancellation.getCostBreakdown().stream()
                        .map(line -> new CancellationCostItem()
                                .description(String.valueOf(line.get("description")))
                                .amount(String.valueOf(line.get("amount"))))
                        .toList();
        CancellationRequestView view = new CancellationRequestView()
                .id(cancellation.getId())
                .requestId(cancellation.getRequestId())
                .requestStatus(ApiEnums.requestStatus(request.getStatus()))
                .initiator(com.b2borderflow.core.api.model.CancellationInitiator.fromValue(
                        cancellation.getInitiator().name()))
                .method(publicMethod(cancellation))
                .levelAtRequest((int) cancellation.getLevelAtRequest())
                .status(com.b2borderflow.core.api.model.CancellationStatus.fromValue(
                        cancellation.getStatus().name()))
                .reasonCode(cancellation.getReasonCode())
                .reasonComment(cancellation.getReasonComment())
                .previousStatus(ApiEnums.requestStatus(cancellation.getPreviousStatus()))
                .costAmount(cancellation.getCostAmount() == null
                        ? null : cancellation.getCostAmount().toPlainString())
                .costBreakdown(breakdown)
                .requestedBy(cancellation.getRequestedBy())
                .requestedAt(cancellation.getRequestedAt())
                .resolvedAt(cancellation.getResolvedAt())
                .termsReady(termsReady(cancellation))
                .unilateralAvailable(unilateralAvailable(cancellation))
                .version(cancellation.getVersion());
        if (!clientView) {
            view.costFixedBy(cancellation.getCostFixedBy())
                    .costConfirmedBy(cancellation.getCostConfirmedBy())
                    .approvedBy(cancellation.getApprovedBy());
        }
        return view;
    }

    /**
     * Способ отмены, который видит API. Внутри {@code method = UNILATERAL} —
     * технический признак готовности T21b после отказа клиента или истечения
     * срока; односторонним способ показывается только у принятой отмены,
     * то есть после решения руководителя B2B.
     */
    private static com.b2borderflow.core.api.model.CancellationMethod publicMethod(
            CancellationRequest cancellation) {
        if (cancellation.getStatus() != CancellationStatus.ACCEPTED
                && cancellation.getMethod() == CancellationMethod.UNILATERAL) {
            return com.b2borderflow.core.api.model.CancellationMethod.AGREEMENT;
        }
        return com.b2borderflow.core.api.model.CancellationMethod.fromValue(
                cancellation.getMethod().name());
    }

    private static boolean termsReady(CancellationRequest cancellation) {
        if (cancellation.getStatus() != CancellationStatus.OPEN
                || cancellation.getMethod() == CancellationMethod.UNILATERAL) {
            return false;
        }
        if (cancellation.getInitiator() == CancellationInitiator.OPERATOR) {
            return cancellation.getApprovedBy() != null;
        }
        return cancellation.getLevelAtRequest() < 2 || cancellation.getCostConfirmedBy() != null;
    }

    /**
     * EC-22/T21b: после отказа клиента или истечения CANCEL_RESPONSE запрос
     * остаётся OPEN, но переходит в односторонний способ; руководитель B2B
     * завершает его отдельным подтверждением с актуальной версией.
     */
    private static boolean unilateralAvailable(CancellationRequest cancellation) {
        return cancellation.getStatus() == CancellationStatus.OPEN
                && cancellation.getMethod() == CancellationMethod.UNILATERAL
                && cancellation.getInitiator() == CancellationInitiator.OPERATOR
                && "CONNECTION_IMPOSSIBLE".equals(cancellation.getReasonCode());
    }

    // --- загрузка и проверки ---

    private Request loadRequest(UUID requestId) {
        return requestRepository.findByIdAndDeletedAtIsNull(requestId)
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
    }

    private CancellationRequest loadCancellation(UUID cancellationId) {
        return cancellationRepository.findById(cancellationId)
                .orElseThrow(() -> ApiException.notFound("Запрос на отмену не найден"));
    }

    private static void requireOpen(CancellationRequest cancellation) {
        if (cancellation.getStatus() != CancellationStatus.OPEN) {
            throw ApiException.illegalTransition("Запрос на отмену уже разрешён");
        }
    }

    private static void requireVersion(Request request, Long expectedVersion) {
        if (expectedVersion == null || request.getVersion() != expectedVersion) {
            throw ApiException.versionConflict(
                    "Версия заявки устарела: актуальная версия " + request.getVersion());
        }
    }

    private static void requireVersion(CancellationRequest cancellation, Long expectedVersion) {
        if (expectedVersion == null || cancellation.getVersion() != expectedVersion) {
            throw ApiException.versionConflict(
                    "Версия запроса на отмену устарела: актуальная версия " + cancellation.getVersion());
        }
    }

    private static void requireOwnerManager(Request request, CurrentUser actor) {
        if (request.getManagerId() == null || !request.getManagerId().equals(actor.id())) {
            throw ApiException.accessDenied("Действие выполняет менеджер заявки");
        }
    }

    private static BigDecimal money(String raw, String field) {
        if (raw == null || !MONEY.matcher(raw).matches()) {
            throw ApiException.validation("Сумма должна быть деньгами с двумя знаками",
                    List.of(new Violation(field, "INVALID", "Формат: 45000.00")));
        }
        BigDecimal value = new BigDecimal(raw);
        if (value.compareTo(MAX_MONEY) > 0) {
            // numeric(14,2): 12 цифр целой части и 2 знака после точки.
            throw ApiException.validation("Сумма превышает допустимый предел",
                    List.of(new Violation(field, "INVALID",
                            "Максимум " + MAX_MONEY.toPlainString())));
        }
        return value;
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
