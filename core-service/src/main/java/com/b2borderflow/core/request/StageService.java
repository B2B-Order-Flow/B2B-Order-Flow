package com.b2borderflow.core.request;

import com.b2borderflow.core.api.model.StageAssignPayload;
import com.b2borderflow.core.api.model.StagePage;
import com.b2borderflow.core.api.model.StageStatus;
import com.b2borderflow.core.api.model.StageView;
import com.b2borderflow.core.api.model.TechResultPayload;
import com.b2borderflow.core.audit.AuditAction;
import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.error.Violation;
import com.b2borderflow.core.notification.NotificationEvent;
import com.b2borderflow.core.notification.NotificationService;
import com.b2borderflow.core.routing.ApprovalType;
import com.b2borderflow.core.routing.RoutePlan;
import com.b2borderflow.core.routing.RoutingParametersFactory;
import com.b2borderflow.core.routing.RoutingRule;
import com.b2borderflow.core.routing.RoutingService;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import com.b2borderflow.core.sla.SlaTimer;
import com.b2borderflow.core.sla.SlaTimerService;
import com.b2borderflow.core.user.AppUser;
import com.b2borderflow.core.user.AppUserRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Этапы маршрута: очередь и «мои задачи», взятие и назначение, результат ТВ,
 * окончательный маршрут и волны согласований (T05–T07, T11), завершение
 * монтажа и активация (docs/system/status-model.md, 6.1, 6.1.2;
 * routing-rules.md, 6.2–6.3).
 *
 * <p>Каждый метод — одна транзакция: статус этапа/заявки, аудит, уведомления и
 * таймер SLA коммитятся вместе. Этапы очереди создаются в {@code QUEUED} без
 * исполнителя; {@code CONTRACT_SIGNING} и {@code CLOSING} сразу назначены менеджеру
 * и идут в {@code IN_PROGRESS}.</p>
 */
@Service
public class StageService {

    /** Роли, которые берут этапы из очереди; координатор назначает, но не берёт. */
    static final Set<Role> EXECUTOR_ROLES = EnumSet.of(
            Role.TECH_SPECIALIST,
            Role.LAWYER,
            Role.FINANCE_CONTROLLER,
            Role.PROCUREMENT_SPECIALIST,
            Role.B2B_HEAD,
            Role.ENGINEER);

    private static final Set<RequestStageStatus> ACTIVE_STAGE_STATUSES =
            EnumSet.of(RequestStageStatus.QUEUED, RequestStageStatus.IN_PROGRESS);
    private static final Set<RequestStageStatus> OPEN_STAGE_STATUSES = EnumSet.of(
            RequestStageStatus.QUEUED,
            RequestStageStatus.IN_PROGRESS,
            RequestStageStatus.RETURNED);

    /** Согласование удерживает волну, пока по нему не принято решение (RETURNED уже решён). */
    private static final Set<RequestStageStatus> PENDING_APPROVAL_STATUSES = EnumSet.of(
            RequestStageStatus.QUEUED,
            RequestStageStatus.IN_PROGRESS);

    /** Деньги приходят строкой: ровно два знака после точки (api-contract.md, 10.1). */
    private static final Pattern MONEY = Pattern.compile("^[0-9]+\\.[0-9]{2}$");

    private final RequestStageRepository stageRepository;
    private final RequestRepository requestRepository;
    private final AppUserRepository userRepository;
    private final com.b2borderflow.core.company.OperatorRoleRepository operatorRoleRepository;
    private final ServiceOfferRepository serviceOfferRepository;
    private final RejectionReasonRepository rejectionReasonRepository;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final SlaTimerService slaTimerService;
    private final RoutingService routingService;
    private final RoutingParametersFactory routingParametersFactory;
    private final StageViewMapper stageViewMapper;
    private final RouteRebuildService routeRebuildService;
    private final Clock clock;

    public StageService(RequestStageRepository stageRepository,
                        RequestRepository requestRepository,
                        AppUserRepository userRepository,
                        com.b2borderflow.core.company.OperatorRoleRepository operatorRoleRepository,
                        ServiceOfferRepository serviceOfferRepository,
                        RejectionReasonRepository rejectionReasonRepository,
                        CurrentUserProvider currentUserProvider,
                        AuditService auditService,
                        NotificationService notificationService,
                        SlaTimerService slaTimerService,
                        RoutingService routingService,
                        RoutingParametersFactory routingParametersFactory,
                        StageViewMapper stageViewMapper,
                        @org.springframework.context.annotation.Lazy RouteRebuildService routeRebuildService,
                        Clock clock) {
        this.stageRepository = stageRepository;
        this.requestRepository = requestRepository;
        this.userRepository = userRepository;
        this.operatorRoleRepository = operatorRoleRepository;
        this.serviceOfferRepository = serviceOfferRepository;
        this.rejectionReasonRepository = rejectionReasonRepository;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.slaTimerService = slaTimerService;
        this.routingService = routingService;
        this.routingParametersFactory = routingParametersFactory;
        this.stageViewMapper = stageViewMapper;
        this.routeRebuildService = routeRebuildService;
        this.clock = clock;
    }

    // --- чтение ---

    @Transactional(readOnly = true)
    public StagePage list(com.b2borderflow.core.api.model.Role queueRole, StageStatus status,
                          int page, int size, String sort) {
        CurrentUser actor = currentUserProvider.current();
        Role role = actor.requireAnyRole(
                Role.TECH_SPECIALIST, Role.LAWYER, Role.FINANCE_CONTROLLER,
                Role.PROCUREMENT_SPECIALIST, Role.B2B_HEAD, Role.ENGINEER, Role.COORDINATOR);

        Role filterRole = queueRole == null ? null : Role.valueOf(queueRole.name());
        if (role == Role.COORDINATOR) {
            // Координатор видит очереди всех ролей, фильтр необязателен.
        } else if (filterRole == null) {
            filterRole = role;
        } else if (filterRole != role) {
            throw ApiException.accessDenied("Исполнитель видит только очередь своей роли");
        }

        RequestStageStatus statusFilter = status == null
                ? RequestStageStatus.QUEUED
                : RequestStageStatus.valueOf(status.name());

        List<RequestStage> stages = filterRole == null
                ? stageRepository.findByStatusOrderByCreatedAtAsc(statusFilter)
                : stageRepository.findByQueueRoleAndStatusOrderByCreatedAtAsc(filterRole, statusFilter);

        return toPage(excludeFrozen(stages), actor, page, size, sort);
    }

    @Transactional(readOnly = true)
    public StagePage my(int page, int size) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(
                Role.TECH_SPECIALIST, Role.LAWYER, Role.FINANCE_CONTROLLER,
                Role.PROCUREMENT_SPECIALIST, Role.B2B_HEAD, Role.ENGINEER);

        List<RequestStage> stages = stageRepository
                .findByAssigneeIdAndStatusInOrderByCreatedAtAsc(actor.id(), ACTIVE_STAGE_STATUSES);
        return toPage(excludeFrozen(stages), actor, page, size, null);
    }

    // --- команды ---

    @Transactional
    public StageView claim(UUID stageId, long expectedVersion) {
        CurrentUser actor = currentUserProvider.current();
        Role role = actor.requireAnyRole(
                Role.TECH_SPECIALIST, Role.LAWYER, Role.FINANCE_CONTROLLER,
                Role.PROCUREMENT_SPECIALIST, Role.B2B_HEAD, Role.ENGINEER);

        RequestStage stage = loadStage(stageId);
        Request request = loadRequest(stage);
        requireNotFrozen(request);
        requireStageVersion(stage, expectedVersion);
        if (stage.getStatus() != RequestStageStatus.QUEUED) {
            throw stageAlreadyDecided(stage);
        }
        if (stage.getQueueRole() != role) {
            throw notInQueue();
        }
        if (stage.getAssigneeId() != null) {
            throw stageAlreadyDecided(stage);
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        stage.setAssigneeId(actor.id());
        stage.setStatus(RequestStageStatus.IN_PROGRESS);
        stage.setTakenAt(now);
        stage.setNeedsReassignment(false);
        RequestStage saved = stageRepository.saveAndFlush(stage);

        markWorkStartedIfNeeded(request, saved, actor, now);
        auditStage(actor, request, saved, AuditAction.STAGE_CLAIMED,
                "Этап взят из очереди", null);
        notificationService.notifyAssignee(saved, request);
        return stageViewMapper.toView(saved, request.getNumber(), false);
    }

    @Transactional
    public StageView assign(UUID stageId, StageAssignPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.COORDINATOR);

        RequestStage stage = loadStage(stageId);
        Request request = loadRequest(stage);
        requireNotFrozen(request);
        requireStageVersion(stage, payload.getVersion());
        if (!ACTIVE_STAGE_STATUSES.contains(stage.getStatus())) {
            throw stageAlreadyDecided(stage);
        }
        if (stage.getQueueRole() == null) {
            throw ApiException.illegalTransition(
                    "Этап " + stage.getType() + " назначается автоматически и не может быть переназначен");
        }

        AppUser assignee = userRepository.findById(payload.getAssigneeId())
                .filter(AppUser::isActive)
                .orElseThrow(() -> ApiException.validation("Исполнитель не найден или деактивирован",
                        List.of(new Violation("assigneeId", "INVALID", "Укажите активного пользователя"))));
        if (!operatorRoleRepository.existsByIdUserIdAndIdRole(assignee.getId(), stage.getQueueRole())) {
            throw ApiException.validation("У пользователя нет роли очереди этапа",
                    List.of(new Violation("assigneeId", "INVALID",
                            "Нужна роль " + stage.getQueueRole())));
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        stage.setAssigneeId(assignee.getId());
        stage.setStatus(RequestStageStatus.IN_PROGRESS);
        stage.setNeedsReassignment(false);
        if (stage.getTakenAt() == null) {
            stage.setTakenAt(now);
        }
        RequestStage saved = stageRepository.saveAndFlush(stage);

        markWorkStartedIfNeeded(request, saved, actor, now);
        auditStage(actor, request, saved, AuditAction.STAGE_ASSIGNED,
                "Этап назначен координатором", null);
        notificationService.notifyAssignee(saved, request);
        return stageViewMapper.toView(saved, request.getNumber(), false);
    }

    @Transactional
    public StageView techResult(UUID stageId, TechResultPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.TECH_SPECIALIST);

        RequestStage stage = loadStage(stageId);
        Request request = loadRequest(stage);
        requireStageVersion(stage, payload.getVersion());

        if (stage.getType() == RequestStageType.RECHECK_TECH) {
            return recheckResult(stage, request, actor, payload);
        }
        if (stage.getType() != RequestStageType.TECH_CHECK) {
            throw ApiException.illegalTransition(
                    "Результат ТВ вносится только на этапе TECH_CHECK или RECHECK_TECH");
        }
        if (stage.getStatus() != RequestStageStatus.IN_PROGRESS
                || !actor.id().equals(stage.getAssigneeId())) {
            throw stageAlreadyDecided(stage);
        }
        if (request.getStatus() != RequestStatus.TECH_CHECK) {
            throw ApiException.illegalTransition("Заявка не находится на проверке ТВ");
        }

        com.b2borderflow.core.api.model.TechResult requested = payload.getResult();
        if (requested == null) {
            throw ApiException.validation("Укажите результат ТВ",
                    List.of(new Violation("result", "REQUIRED", "Результат обязателен")));
        }
        com.b2borderflow.core.request.TechResult result =
                com.b2borderflow.core.request.TechResult.valueOf(requested.name());

        OffsetDateTime now = OffsetDateTime.now(clock);
        if (result == com.b2borderflow.core.request.TechResult.NONE) {
            rejectByTechResult(stage, request, actor, payload, now);
            return stageViewMapper.toView(stage, request.getNumber(), false);
        }
        ConstructionTerms construction = result == com.b2borderflow.core.request.TechResult.WITH_CONSTRUCTION
                ? requireConstructionTerms(payload)
                : null;
        return acceptByTechResult(stage, request, actor, result, construction, now);
    }

    /**
     * T15b: результат повторной ТВ. Без смены условий заявка возвращается в
     * {@code IN_EXECUTION} с тем же этапом исполнения и снятой паузой
     * {@code RECHECK_TECH}; при смене условий маршрут пересобирается, решения
     * согласующих сохраняются по scope_hash, а новое подписание создаётся заново.
     * «Нет» на повторной ТВ — не отклонение: заявка остаётся в {@code TECH_CHECK}
     * до запроса на отмену (docs/system/status-model.md, T15b).
     */
    private StageView recheckResult(RequestStage stage, Request request, CurrentUser actor,
                                    TechResultPayload payload) {
        if (stage.getStatus() != RequestStageStatus.IN_PROGRESS
                || !actor.id().equals(stage.getAssigneeId())) {
            throw stageAlreadyDecided(stage);
        }
        if (request.getStatus() != RequestStatus.TECH_CHECK) {
            throw ApiException.illegalTransition("Заявка не находится на проверке ТВ");
        }
        com.b2borderflow.core.api.model.TechResult requested = payload.getResult();
        if (requested == null) {
            throw ApiException.validation("Укажите результат ТВ",
                    List.of(new Violation("result", "REQUIRED", "Результат обязателен")));
        }
        com.b2borderflow.core.request.TechResult result =
                com.b2borderflow.core.request.TechResult.valueOf(requested.name());
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (result == com.b2borderflow.core.request.TechResult.NONE) {
            // Повторная ТВ «нет» — не отклонение: заявка остаётся в TECH_CHECK до
            // запроса на отмену. Причина обязательна и сохраняется в истории.
            String reasonCode = validateTechRejectReason(payload);
            request.setTechResult(com.b2borderflow.core.request.TechResult.NONE.name());
            request.setTechRejectReasonCode(reasonCode);
            request.setTechRejectReason(normalizeComment(payload.getComment()));
            requestRepository.saveAndFlush(request);
            finishStage(stage, RequestStageStatus.DONE, now);
            auditRecheck(actor, request, stage, "T15b", result, false, null,
                    reasonCode, payload.getComment());
            // T15b «нет» — не первичное отклонение T05: заявка остаётся в
            // TECH_CHECK, поэтому уходит общее STATUS_CHANGED с деталями перехода.
            notificationService.notifyAuthorAndManager(request, NotificationEvent.STATUS_CHANGED,
                    Map.of("transition", "T15b",
                            "result", result.name(),
                            "reasonCode", reasonCode,
                            "status", RequestStatus.TECH_CHECK.name()));
            return stageViewMapper.toView(stage, request.getNumber(), false);
        }

        ConstructionTerms construction = result == com.b2borderflow.core.request.TechResult.WITH_CONSTRUCTION
                ? requireConstructionTerms(payload)
                : null;
        ServiceOffer offer = request.getSelectedOfferId() == null
                ? null
                : serviceOfferRepository.findById(request.getSelectedOfferId()).orElse(null);
        java.util.Map<String, Object> snapshot = request.getRouteSnapshot();
        request.setTechResult(result.name());
        if (construction != null) {
            request.setCapex(construction.capex());
            request.setConstructionDays(construction.days());
        }
        RoutePlan newPlan = finalRoute(request);
        boolean changed = snapshot == null
                || !RoutePlan.fromSnapshot(snapshot).equals(newPlan)
                || RouteSnapshots.parametersChanged(snapshot, request, offer);
        if (!changed) {
            String previousStatus = request.getStatus().name();
            request.setStatus(RequestStatus.IN_EXECUTION);
            request.setStatusChangedAt(now);
            requestRepository.saveAndFlush(request);
            finishStage(stage, RequestStageStatus.DONE, now);
            slaTimerService.resumePauses(request.getId(),
                    com.b2borderflow.core.sla.PauseReasonCode.RECHECK_TECH);
            auditRecheck(actor, request, stage, "T15b", result, false, previousStatus, null, null);
            notificationService.notifyAuthorAndManager(request, NotificationEvent.STATUS_CHANGED,
                    Map.of("status", RequestStatus.IN_EXECUTION.name()));
            return stageViewMapper.toView(stage, request.getNumber(), false);
        }

        String previousStatus = request.getStatus().name();
        // Новые условия подписываются заново: отметка «договор отправлен» сбрасывается.
        request.setContractSentAt(null);
        RouteRebuildService.RebuildResult rebuilt =
                routeRebuildService.rebuild(request, offer, actor.id(), now);
        finishStage(stage, RequestStageStatus.DONE, now);
        supersedeSigningStage(request, now);

        request.setStatus(rebuilt.approvalsRequired() ? RequestStatus.IN_APPROVAL
                : RequestStatus.CONTRACT_SIGNING);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);
        if (request.getStatus() == RequestStatus.IN_APPROVAL) {
            resolveApprovalWave(request, now);
        }
        if (request.getStatus() == RequestStatus.CONTRACT_SIGNING
                && findActiveStage(request.getId(), RequestStageType.CONTRACT_SIGNING).isEmpty()) {
            createStage(request, RequestStageType.CONTRACT_SIGNING, null, request.getManagerId(),
                    RequestStageStatus.IN_PROGRESS, List.of());
        }

        auditRecheck(actor, request, stage, "T15b", result, true, previousStatus, null, null);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, request.getStatus().name(), null,
                Map.of("transition", "T15b",
                        "routeVersion", request.getRouteVersion(),
                        "rebuilt", true));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.STATUS_CHANGED,
                Map.of("status", request.getStatus().name()));
        return stageViewMapper.toView(stage, request.getNumber(), false);
    }

    private void supersedeSigningStage(Request request, OffsetDateTime now) {
        for (RequestStage candidate : stageRepository.findByRequestIdOrderByCreatedAtAsc(request.getId())) {
            if (candidate.getType() == RequestStageType.CONTRACT_SIGNING
                    && (candidate.getStatus() == RequestStageStatus.DONE
                    || candidate.getStatus() == RequestStageStatus.IN_PROGRESS
                    || candidate.getStatus() == RequestStageStatus.QUEUED)) {
                candidate.setStatus(RequestStageStatus.SUPERSEDED);
                candidate.setFinishedAt(now);
                stageRepository.saveAndFlush(candidate);
                slaTimerService.stopStageTimer(candidate);
            }
        }
    }

    private void auditRecheck(CurrentUser actor, Request request, RequestStage stage,
                              String transition, com.b2borderflow.core.request.TechResult result,
                              boolean rebuilt, String previousStatus,
                              String reasonCode, String comment) {
        Map<String, Object> details = new HashMap<>();
        details.put("transition", transition);
        details.put("result", result.name());
        details.put("rebuilt", rebuilt);
        details.put("stageId", stage.getId().toString());
        if (previousStatus != null) {
            details.put("previousStatus", previousStatus);
        }
        if (reasonCode != null) {
            details.put("reasonCode", reasonCode);
        }
        auditStage(actor, request, stage, AuditAction.REQUEST_TECH_RECHECK_FINISHED,
                normalizeComment(comment), details);
    }

    @Transactional
    public StageView complete(UUID stageId, long expectedVersion) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.ENGINEER);

        RequestStage stage = loadStage(stageId);
        Request request = loadRequest(stage);
        requireStageVersion(stage, expectedVersion);

        if (stage.getType() != RequestStageType.INSTALLATION
                && stage.getType() != RequestStageType.CONSTRUCTION
                && stage.getType() != RequestStageType.REMEDIATION) {
            throw ApiException.illegalTransition(
                    "Завершить командой complete можно этап монтажа, стройки или устранения замечаний");
        }
        if (stage.getStatus() != RequestStageStatus.IN_PROGRESS
                || !actor.id().equals(stage.getAssigneeId())) {
            throw stageAlreadyDecided(stage);
        }
        if (request.getStatus() != RequestStatus.IN_EXECUTION
                && !(stage.getType() == RequestStageType.REMEDIATION
                && request.getStatus() == RequestStatus.ACTIVATED)) {
            throw ApiException.illegalTransition("Заявка не находится в исполнении");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        RequestStage finished = finishStage(stage, RequestStageStatus.DONE, now);
        auditStage(actor, request, finished, AuditAction.STAGE_COMPLETED,
                "Этап исполнения завершён", null);

        if (stage.getType() == RequestStageType.REMEDIATION) {
            // T17: после устранения замечаний менеджер повторно отправляет акт,
            // и срок приёмки запускается заново (status-model.md, 6.1.2).
            return stageViewMapper.toView(finished, request.getNumber(), false);
        }

        RequestStageType next = stage.getType() == RequestStageType.CONSTRUCTION
                ? RequestStageType.INSTALLATION
                : RequestStageType.ACTIVATION;
        createStage(request, next, Role.ENGINEER, null, RequestStageStatus.QUEUED, List.of());
        return stageViewMapper.toView(finished, request.getNumber(), false);
    }

    @Transactional
    public StageView activate(UUID stageId, long expectedVersion) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.ENGINEER);

        RequestStage stage = loadStage(stageId);
        Request request = loadRequest(stage);
        requireStageVersion(stage, expectedVersion);

        if (stage.getType() != RequestStageType.ACTIVATION) {
            throw ApiException.illegalTransition("Активация выполняется с этапа ACTIVATION");
        }
        if (stage.getStatus() != RequestStageStatus.IN_PROGRESS
                || !actor.id().equals(stage.getAssigneeId())) {
            throw stageAlreadyDecided(stage);
        }
        if (request.getStatus() != RequestStatus.IN_EXECUTION) {
            throw ApiException.illegalTransition("Заявка не находится в исполнении");
        }
        if (!stageRepository.existsByRequestIdAndTypeAndStatus(
                request.getId(), RequestStageType.INSTALLATION, RequestStageStatus.DONE)) {
            throw ApiException.illegalTransition("Сначала завершите монтаж и настройку");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        RequestStage finished = finishStage(stage, RequestStageStatus.DONE, now);

        String previousStatus = request.getStatus().name();
        request.setStatus(RequestStatus.ACTIVATED);
        request.setStatusChangedAt(now);
        request.setActivatedAt(now);
        request.setCommitmentLevel((short) Math.max(request.getCommitmentLevel(), 3));
        requestRepository.saveAndFlush(request);

        RequestStage closing = createStage(request, RequestStageType.CLOSING,
                Role.SALES_MANAGER, request.getManagerId(), RequestStageStatus.IN_PROGRESS, List.of());

        auditStage(actor, request, finished, AuditAction.STAGE_ACTIVATED,
                "Услуга активирована", Map.of("closingStageId", closing.getId().toString()));
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.ACTIVATED.name(), null,
                Map.of("transition", "T16"));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.SERVICE_ACTIVATED);
        return stageViewMapper.toView(finished, request.getNumber(), false);
    }

    // --- создание и завершение этапов (используются переходами заявки) ---

    @Transactional
    public RequestStage createStage(Request request, RequestStageType type, Role queueRole,
                                    UUID assigneeId, RequestStageStatus status, List<String> requiredByRules) {
        RequestStage stage = new RequestStage();
        stage.setRequestId(request.getId());
        stage.setRouteVersion(request.getRouteVersion());
        stage.setType(type);
        stage.setStatus(status);
        stage.setQueueRole(queueRole);
        stage.setAssigneeId(assigneeId);
        stage.setRequiredByRules(new ArrayList<>(requiredByRules == null ? List.of() : requiredByRules));
        if (status == RequestStageStatus.IN_PROGRESS) {
            stage.setTakenAt(OffsetDateTime.now(clock));
        }
        RequestStage saved = stageRepository.saveAndFlush(stage);
        slaTimerService.startStageTimer(request, saved);

        if (status == RequestStageStatus.QUEUED) {
            notificationService.notifyQueue(saved, request);
        }
        return saved;
    }

    @Transactional
    public RequestStage finishStage(RequestStage stage, RequestStageStatus status, OffsetDateTime now) {
        stage.setStatus(status);
        stage.setFinishedAt(now);
        RequestStage saved = stageRepository.saveAndFlush(stage);
        slaTimerService.stopStageTimer(saved);
        // T11: завершённое согласование двигает волну маршрута. Решения
        // согласующих завершают этап через этот метод, поэтому продвижение
        // волны живёт рядом с завершением этапа.
        if (status == RequestStageStatus.DONE && saved.getType().isApproval()) {
            resolveApprovalWave(loadRequest(saved), now);
        }
        return saved;
    }

    @Transactional
    public java.util.Optional<RequestStage> findActiveStage(UUID requestId, RequestStageType type) {
        return stageRepository.findFirstByRequestIdAndTypeAndStatusInOrderByCreatedAtDesc(
                requestId, type, OPEN_STAGE_STATUSES);
    }

    // --- внутренняя логика ---

    private void rejectByTechResult(RequestStage stage, Request request, CurrentUser actor,
                                    TechResultPayload payload, OffsetDateTime now) {
        String reasonCode = validateTechRejectReason(payload);
        String comment = normalizeComment(payload.getComment());

        String previousStatus = request.getStatus().name();
        request.setTechResult(com.b2borderflow.core.request.TechResult.NONE.name());
        request.setTechRejectReasonCode(reasonCode);
        request.setTechRejectReason(comment);
        request.setStatus(RequestStatus.REJECTED);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);

        finishStage(stage, RequestStageStatus.DONE, now);
        cancelOtherOpenStages(request, stage, actor, now);
        slaTimerService.stopRequestTimers(request.getId());

        Map<String, Object> details = new HashMap<>();
        details.put("result", "NONE");
        details.put("reasonCode", reasonCode);
        auditStage(actor, request, stage, AuditAction.REQUEST_TECH_RESULT_SET,
                comment, details);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.REJECTED.name(), null, Map.of("transition", "T05"));
        notificationService.notifyUsers(notificationService.authorAndManager(request), request,
                NotificationEvent.TECH_RESULT_NONE,
                Map.of("reasonCode", reasonCode, "status", RequestStatus.REJECTED.name()));
    }

    private StageView acceptByTechResult(RequestStage stage, Request request, CurrentUser actor,
                                         com.b2borderflow.core.request.TechResult result,
                                         ConstructionTerms construction, OffsetDateTime now) {
        if (request.getManagerId() == null) {
            throw ApiException.illegalTransition("У заявки не назначен менеджер");
        }

        request.setTechResult(result.name());
        if (construction != null) {
            request.setCapex(construction.capex());
            request.setConstructionDays(construction.days());
        }
        RoutePlan finalRoute = finalRoute(request);
        // T06 фиксирует окончательный маршрут: вторая волна должна читать его снимок,
        // а не пересчитывать пороги из routing_config (routing-rules.md, 4 и 6.1).
        ServiceOffer offer = request.getSelectedOfferId() == null
                ? null
                : serviceOfferRepository.findById(request.getSelectedOfferId()).orElse(null);
        request.setRouteSnapshot(RouteSnapshots.withParameters(finalRoute, request, offer));
        boolean approvals = finalRoute.requiresApprovals();

        String previousStatus = request.getStatus().name();
        String newStatus = approvals
                ? RequestStatus.IN_APPROVAL.name()
                : RequestStatus.CONTRACT_SIGNING.name();
        request.setRequestClass(finalRoute.requestClass().name());
        request.setStatus(RequestStatus.valueOf(newStatus));
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);

        // Результат ТВ получен: контрольный срок ТВ остановлен. Окончательный
        // маршрут — не пересборка, поэтому route_version не растёт (routing-rules.md, 6.1).
        slaTimerService.stopControlTimer(request.getId(), com.b2borderflow.core.sla.SlaTimerKind.TECH_RESULT);
        finishStage(stage, RequestStageStatus.DONE, now);

        if (approvals) {
            // T06: волна 1 создаётся параллельно; если профильных нет, сразу
            // создаётся управленческое. Волна 2 появится после завершения волны 1.
            createFinalRouteStages(request, finalRoute);
        } else {
            // T07: согласований нет — сразу подписание договора.
            createStage(request, RequestStageType.CONTRACT_SIGNING, null,
                    request.getManagerId(), RequestStageStatus.IN_PROGRESS, finalRoute.requiredByRules());
        }

        Map<String, Object> details = new HashMap<>();
        details.put("result", result.name());
        if (construction != null) {
            details.put("capex", construction.capex().toPlainString());
            details.put("constructionDays", construction.days());
        }
        details.put("requiredByRules", finalRoute.requiredByRules());
        details.put("requestClass", finalRoute.requestClass().name());
        details.put("wave1", finalRoute.wave1().stream().map(Enum::name).toList());
        details.put("wave2", finalRoute.wave2().stream().map(Enum::name).toList());
        auditStage(actor, request, stage, AuditAction.REQUEST_TECH_RESULT_SET,
                null, details);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, newStatus, null,
                Map.of("transition", approvals ? "T06" : "T07"));

        if (approvals) {
            notificationService.notifyAuthorAndManager(request, NotificationEvent.STATUS_CHANGED,
                    Map.of("status", newStatus));
        } else {
            notificationService.notifyAuthorAndManager(request, NotificationEvent.CONTRACT_READY);
        }
        return stageViewMapper.toView(stage, request.getNumber(), false);
    }

    /**
     * T06: создаёт этапы согласований окончательного маршрута.
     * Профильные согласования волны 1 создаются все сразу — они выполняются
     * параллельно; управленческое создаётся в {@link #advanceApprovalRoute}
     * только после того, как в волне 1 не осталось незавершённых этапов
     * (routing-rules.md, 6.2–6.3).
     */
    private void createFinalRouteStages(Request request, RoutePlan route) {
        List<ApprovalType> wave1 = route.wave1();
        if (wave1.isEmpty()) {
            if (route.requires(ApprovalType.MANAGEMENT)) {
                createApprovalStage(request, ApprovalType.MANAGEMENT, route);
            }
            return;
        }
        wave1.forEach(type -> createApprovalStage(request, type, route));
    }

    private RequestStage createApprovalStage(Request request, ApprovalType type, RoutePlan route) {
        return createStage(request, approvalStageType(type), approvalQueueRole(type), null,
                RequestStageStatus.QUEUED,
                route.rulesFor(type).stream().map(RoutingRule::code).toList());
    }

    /**
     * T09/T11: волна согласований завершена, когда в ней не осталось этапов
     * в {@code QUEUED}/{@code IN_PROGRESS}. Если в завершённой волне есть
     * {@code RETURNED}, заявка уходит в доработку даже при последнем
     * «Согласовать»; следующая волна не создаётся и T11 не выполняется.
     * Иначе создаётся управленческое (волна 2) либо выполняется T11
     * (status-model.md, T09 и T11; routing-rules.md, 6.3).
     */
    @Transactional
    public void resolveApprovalWave(Request request, OffsetDateTime now) {
        if (request.getStatus() != RequestStatus.IN_APPROVAL) {
            return;
        }
        List<RequestStage> approvals = stageRepository
                .findByRequestIdAndRouteVersionOrderByCreatedAtAsc(request.getId(), request.getRouteVersion())
                .stream()
                .filter(stage -> stage.getType().isApproval())
                .toList();
        if (approvals.isEmpty()) {
            return;
        }
        if (approvals.stream().anyMatch(stage -> PENDING_APPROVAL_STATUSES.contains(stage.getStatus()))) {
            return;
        }

        List<RequestStage> returned = approvals.stream()
                .filter(stage -> stage.getStatus() == RequestStageStatus.RETURNED)
                .toList();
        if (!returned.isEmpty()) {
            startReworkAfterApprovals(request, returned, now);
            return;
        }

        RoutePlan route = fixedRoute(request);
        boolean managementExists = approvals.stream()
                .anyMatch(stage -> stage.getType() == RequestStageType.MGMT_APPROVAL);
        if (route.requires(ApprovalType.MANAGEMENT) && !managementExists) {
            createApprovalStage(request, ApprovalType.MANAGEMENT, route);
            return;
        }
        if (approvals.stream().allMatch(stage -> stage.getStatus() == RequestStageStatus.DONE)) {
            completeApprovals(request, now);
        }
    }

    /** T09: волна решена с возвратом — заявка на доработку, возвращённые этапы на паузе. */
    private void startReworkAfterApprovals(Request request, List<RequestStage> returned, OffsetDateTime now) {
        String previousStatus = request.getStatus().name();
        request.setStatus(RequestStatus.REWORK);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);

        for (RequestStage stage : returned) {
            stage.setFinishedAt(now);
            stageRepository.saveAndFlush(stage);
            slaTimerService.pauseStage(stage, com.b2borderflow.core.sla.PauseReasonCode.REWORK,
                    "Возврат на доработку с этапа согласования");
            notificationService.notifyManager(request, NotificationEvent.APPROVAL_RETURNED,
                    Map.of("stageType", stage.getType().name(), "status", RequestStatus.REWORK.name()));
        }

        auditService.recordSystem(request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.REWORK.name(), null,
                Map.of("transition", "T09",
                        "returnedStages", returned.stream().map(stage -> stage.getId().toString()).toList()));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.STATUS_CHANGED,
                Map.of("status", RequestStatus.REWORK.name()));
    }

    /**
     * Маршрут, зафиксированный на T06. {@code routing_config} читается только при
     * построении/пересборке маршрута; смена порога между волнами не должна ни
     * добавлять, ни убирать уже запланированное управленческое согласование
     * (routing-rules.md, 4 и 6.1). Для старых заявок без снимка — пересчёт.
     */
    private RoutePlan fixedRoute(Request request) {
        Map<String, Object> snapshot = request.getRouteSnapshot();
        if (snapshot == null || snapshot.isEmpty()) {
            return finalRoute(request);
        }
        return RoutePlan.fromSnapshot(snapshot);
    }

    /** T11: все согласования маршрута решены — этап подписания договора. */
    private void completeApprovals(Request request, OffsetDateTime now) {
        if (request.getManagerId() == null) {
            throw ApiException.illegalTransition("У заявки не назначен менеджер");
        }
        String previousStatus = request.getStatus().name();
        request.setStatus(RequestStatus.CONTRACT_SIGNING);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);

        createStage(request, RequestStageType.CONTRACT_SIGNING, null,
                request.getManagerId(), RequestStageStatus.IN_PROGRESS, List.of());

        auditService.recordSystem(request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.CONTRACT_SIGNING.name(), null,
                Map.of("transition", "T11", "actor", "SYSTEM"));
        notificationService.notifyAuthorAndManager(request, NotificationEvent.CONTRACT_READY);
    }

    private RoutePlan finalRoute(Request request) {
        ServiceOffer offer = request.getSelectedOfferId() == null
                ? null
                : serviceOfferRepository.findById(request.getSelectedOfferId()).orElse(null);
        return routingService.finalRoute(routingParametersFactory.from(request, offer));
    }

    private static RequestStageType approvalStageType(ApprovalType type) {
        return switch (type) {
            case LEGAL -> RequestStageType.LEGAL_APPROVAL;
            case FINANCE -> RequestStageType.FINANCE_APPROVAL;
            case PROCUREMENT -> RequestStageType.PROCUREMENT_APPROVAL;
            case MANAGEMENT -> RequestStageType.MGMT_APPROVAL;
        };
    }

    private static Role approvalQueueRole(ApprovalType type) {
        return switch (type) {
            case LEGAL -> Role.LAWYER;
            case FINANCE -> Role.FINANCE_CONTROLLER;
            case PROCUREMENT -> Role.PROCUREMENT_SPECIALIST;
            case MANAGEMENT -> Role.B2B_HEAD;
        };
    }

    /**
     * T06 принимает ТВ «со стройкой» только с CAPEX и сроком: без них этап
     * «Стройка» не имеет ни бюджета, ни норматива SLA (api-contract.md, 10.8;
     * sla.md, 4).
     */
    private static ConstructionTerms requireConstructionTerms(TechResultPayload payload) {
        String rawCapex = payload.getCapex();
        if (rawCapex == null || rawCapex.isBlank()) {
            throw ApiException.validation("Укажите CAPEX для ТВ со стройкой",
                    List.of(new Violation("capex", "REQUIRED", "CAPEX обязателен при WITH_CONSTRUCTION")));
        }
        String capexValue = rawCapex.trim();
        if (!MONEY.matcher(capexValue).matches()) {
            throw ApiException.validation("CAPEX должен быть деньгами с двумя знаками после точки",
                    List.of(new Violation("capex", "INVALID", "Формат: 300000.00")));
        }
        BigDecimal capex = new BigDecimal(capexValue);
        if (capex.signum() <= 0) {
            throw ApiException.validation("CAPEX должен быть больше нуля",
                    List.of(new Violation("capex", "INVALID", "CAPEX больше нуля")));
        }
        Integer days = payload.getConstructionDays();
        if (days == null) {
            throw ApiException.validation("Укажите срок стройки",
                    List.of(new Violation("constructionDays", "REQUIRED",
                            "Срок обязателен при WITH_CONSTRUCTION")));
        }
        if (days < 1) {
            throw ApiException.validation("Срок стройки должен быть не меньше одного дня",
                    List.of(new Violation("constructionDays", "INVALID", "Календарные дни, не меньше 1")));
        }
        return new ConstructionTerms(capex, days);
    }

    /**
     * Причина результата ТВ проверяется по справочнику {@code TECH_CHECK};
     * для {@code OTHER} обязателен комментарий. Общая проверка для T05 и T15b.
     */
    private String validateTechRejectReason(TechResultPayload payload) {
        String reasonCode = payload.getReasonCode();
        if (reasonCode == null || reasonCode.isBlank()) {
            throw ApiException.validation("Укажите причину отказа",
                    List.of(new Violation("reasonCode", "REQUIRED", "Причина обязательна")));
        }
        RejectionReason rejectionReason = rejectionReasonRepository.findByCodeAndActiveTrue(reasonCode)
                .orElseThrow(() -> ApiException.validation("Неизвестная причина отказа",
                        List.of(new Violation("reasonCode", "INVALID", "Код отсутствует в справочнике"))));
        if (!"OTHER".equals(reasonCode) && !"TECH_CHECK".equals(rejectionReason.getStageType())) {
            throw ApiException.validation("Причина не соответствует шагу",
                    List.of(new Violation("reasonCode", "INVALID", "Код не относится к технической проверке")));
        }
        if ("OTHER".equals(reasonCode) && normalizeComment(payload.getComment()) == null) {
            throw ApiException.validation("Для причины OTHER нужен комментарий",
                    List.of(new Violation("comment", "REQUIRED", "Комментарий обязателен")));
        }
        return reasonCode;
    }

    private static String normalizeComment(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * T20 замораживает открытые этапы: они остаются в {@code QUEUED}/{@code IN_PROGRESS},
     * но не должны попадать в очередь и браться по командам со старого экрана.
     */
    private List<RequestStage> excludeFrozen(List<RequestStage> stages) {
        if (stages.isEmpty()) {
            return stages;
        }
        Set<UUID> frozen = requestRepository.findAllById(
                        stages.stream().map(RequestStage::getRequestId).distinct().toList())
                .stream()
                .filter(request -> request.getStatus() == RequestStatus.CANCEL_REQUESTED)
                .map(Request::getId)
                .collect(Collectors.toSet());
        if (frozen.isEmpty()) {
            return stages;
        }
        return stages.stream().filter(stage -> !frozen.contains(stage.getRequestId())).toList();
    }

    private static void requireNotFrozen(Request request) {
        if (request.getStatus() == RequestStatus.CANCEL_REQUESTED) {
            throw ApiException.illegalTransition(
                    "Заявка заморожена: рассматривается запрос на отмену");
        }
    }

    private void cancelOtherOpenStages(Request request, RequestStage completed,
                                       CurrentUser actor, OffsetDateTime now) {
        for (RequestStage other : stageRepository.findByRequestIdOrderByCreatedAtAsc(request.getId())) {
            if (!other.getId().equals(completed.getId())
                    && OPEN_STAGE_STATUSES.contains(other.getStatus())) {
                other.setStatus(RequestStageStatus.CANCELLED);
                other.setFinishedAt(now);
                stageRepository.save(other);
                slaTimerService.stopStageTimer(other);
            }
        }
    }

    private void markWorkStartedIfNeeded(Request request, RequestStage stage,
                                         CurrentUser actor, OffsetDateTime now) {
        if (!stage.getType().isFirstExecution() || request.getWorkStartedAt() != null) {
            return;
        }
        request.setWorkStartedAt(now);
        request.setCommitmentLevel((short) Math.max(request.getCommitmentLevel(), 2));
        requestRepository.saveAndFlush(request);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_WORK_STARTED, "REQUEST", request.getId(),
                request.getStatus().name(), request.getStatus().name(), null,
                Map.of("transition", "T14", "stageId", stage.getId().toString()));
    }

    private StagePage toPage(List<RequestStage> stages, CurrentUser actor, int page, int size, String sort) {
        if (page < 0 || size < 1 || size > 100) {
            throw ApiException.validation("Некорректная пагинация",
                    List.of(new Violation("page", "INVALID", "page >= 0, size от 1 до 100")));
        }

        Map<UUID, SlaTimer> timers = new HashMap<>();
        for (RequestStage stage : stages) {
            slaTimerService.findActiveStageTimer(stage.getId()).ifPresent(timer -> timers.put(stage.getId(), timer));
        }
        Comparator<RequestStage> bySla = Comparator
                .comparing((RequestStage stage) -> timers.get(stage.getId()),
                        Comparator.nullsLast(Comparator.comparing(SlaTimer::getDueAt,
                                Comparator.nullsLast(Comparator.naturalOrder()))))
                .thenComparing(RequestStage::getCreatedAt);
        List<RequestStage> sorted = new ArrayList<>(stages);
        sorted.sort(bySla);

        int from = Math.min(page * size, sorted.size());
        int to = Math.min(from + size, sorted.size());
        List<RequestStage> pageContent = sorted.subList(from, to);

        List<UUID> requestIds = pageContent.stream().map(RequestStage::getRequestId).distinct().toList();
        Map<UUID, String> numbers = new LinkedHashMap<>();
        requestRepository.findAllById(requestIds).forEach(request -> numbers.put(request.getId(), request.getNumber()));

        boolean clientView = actor.effectiveActiveRole().isClientRole();
        return new StagePage()
                .page(new com.b2borderflow.core.api.model.PageInfo()
                        .number(page)
                        .size(size)
                        .totalElements((long) sorted.size())
                        .totalPages((int) Math.ceil((double) sorted.size() / size)))
                .content(pageContent.stream()
                        .map(stage -> stageViewMapper.toView(
                                stage, numbers.get(stage.getRequestId()), clientView,
                                timers.get(stage.getId())))
                        .toList());
    }

    private RequestStage loadStage(UUID stageId) {
        return stageRepository.findById(stageId)
                .orElseThrow(() -> ApiException.notFound("Этап не найден"));
    }

    private Request loadRequest(RequestStage stage) {
        return requestRepository.findByIdAndDeletedAtIsNull(stage.getRequestId())
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
    }

    private static void requireStageVersion(RequestStage stage, Long expectedVersion) {
        if (expectedVersion == null || stage.getVersion() != expectedVersion) {
            throw ApiException.versionConflict(
                    "Версия этапа устарела: актуальная версия " + stage.getVersion());
        }
    }

    private ApiException notInQueue() {
        return new ApiException(ErrorCode.STAGE_NOT_IN_YOUR_QUEUE,
                "Этап не в очереди активной роли");
    }

    private static ApiException stageAlreadyDecided(RequestStage stage) {
        return new ApiException(ErrorCode.STAGE_ALREADY_DECIDED,
                "Этап " + stage.getType() + " уже закрыт или решение уже принято");
    }

    private void auditStage(CurrentUser actor, Request request, RequestStage stage,
                            AuditAction action, String comment, Map<String, Object> details) {
        Map<String, Object> payload = details == null ? new HashMap<>() : new HashMap<>(details);
        payload.put("stageId", stage.getId().toString());
        payload.put("stageType", stage.getType().name());
        auditService.record(actor, request.getCompanyId(), request.getId(), action,
                "STAGE", stage.getId(), null, stage.getStatus().name(), comment, payload);
    }

    /** Проверенные CAPEX и срок стройки из результата ТВ (T06). */
    private record ConstructionTerms(BigDecimal capex, int days) {
    }
}
