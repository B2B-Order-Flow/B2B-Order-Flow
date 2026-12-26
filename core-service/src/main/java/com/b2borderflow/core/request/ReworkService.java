package com.b2borderflow.core.request;

import com.b2borderflow.core.api.model.RequestRevisionPage;
import com.b2borderflow.core.api.model.RequestView;
import com.b2borderflow.core.api.model.RouteStageView;
import com.b2borderflow.core.api.model.RouteView;
import com.b2borderflow.core.api.support.ApiEnums;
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
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import com.b2borderflow.core.sla.PauseReasonCode;
import com.b2borderflow.core.sla.SlaTimerService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Доработка и пересборка (T09b, T10, T12; EC-13): правка данных,
 * повторная отправка с новой ревизией, сохранение принятых решений,
 * план маршрута и история ревизий
 * (docs/system/status-model.md, 6.1; routing-rules.md, 6.1 и 7).
 */
@Service
public class ReworkService {

    private static final Pattern PERCENT = Pattern.compile("^[0-9]{1,3}(\\.[0-9]{1,2})?$");
    private static final Set<RequestStageStatus> OPEN_STATUSES = Set.of(
            RequestStageStatus.QUEUED, RequestStageStatus.IN_PROGRESS, RequestStageStatus.RETURNED);

    private final RequestRepository requestRepository;
    private final RequestStageRepository stageRepository;
    private final ServiceOfferRepository offerRepository;
    private final RequestAccessPolicy accessPolicy;
    private final RequestViewFactory viewFactory;
    private final RequestRevisionService revisionService;
    private final RouteRebuildService routeRebuildService;
    private final StageService stageService;
    private final SlaTimerService slaTimerService;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final Clock clock;

    public ReworkService(RequestRepository requestRepository,
                         RequestStageRepository stageRepository,
                         ServiceOfferRepository offerRepository,
                         RequestAccessPolicy accessPolicy,
                         RequestViewFactory viewFactory,
                         RequestRevisionService revisionService,
                         RouteRebuildService routeRebuildService,
                         StageService stageService,
                         SlaTimerService slaTimerService,
                         CurrentUserProvider currentUserProvider,
                         AuditService auditService,
                         NotificationService notificationService,
                         Clock clock) {
        this.requestRepository = requestRepository;
        this.stageRepository = stageRepository;
        this.offerRepository = offerRepository;
        this.accessPolicy = accessPolicy;
        this.viewFactory = viewFactory;
        this.revisionService = revisionService;
        this.routeRebuildService = routeRebuildService;
        this.stageService = stageService;
        this.slaTimerService = slaTimerService;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.clock = clock;
    }

    // --- PATCH данных ---

    /**
     * Правка данных в доработке с семантикой merge-patch: поле пропущено —
     * сохраняется, передано — обновляется, явный {@code null} — очищается
     * (разрешено только для desiredDate, contactName, contactPhone, discountPercent).
     */
    @Transactional
    public RequestView updateData(UUID requestId, JsonNode body) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.SALES_MANAGER);
        Request request = loadRequest(requestId);
        accessPolicy.assertCanView(request, actor);
        requireOwnerManager(request, actor);
        if (request.getStatus() != RequestStatus.REWORK) {
            throw ApiException.illegalTransition("Правка данных доступна только в статусе REWORK");
        }
        if (body == null || !body.has("version")) {
            throw ApiException.validation("Укажите версию заявки",
                    List.of(new Violation("version", "REQUIRED", "Версия обязательна")));
        }
        requireVersion(request, body.get("version").asLong());

        ServiceOffer offer = selectedOffer(request);
        Map<String, Object> changed = new LinkedHashMap<>();

        if (body.has("address")) {
            String address = text(body, "address");
            if (address == null) {
                throw notClearable("address");
            }
            request.setAddress(address.trim());
            changed.put("address", request.getAddress());
        }
        if (body.has("requestedSpeedMbps")) {
            Integer speed = integer(body, "requestedSpeedMbps");
            if (speed == null || speed < 1) {
                throw ApiException.validation("Скорость должна быть больше нуля",
                        List.of(new Violation("requestedSpeedMbps", "INVALID", "Минимум 1 Мбит/с")));
            }
            request.setRequestedSpeedMbps(speed);
            changed.put("requestedSpeedMbps", speed);
        }
        if (body.has("desiredDate")) {
            request.setDesiredDate(body.get("desiredDate").isNull()
                    ? null : LocalDate.parse(body.get("desiredDate").asText()));
            changed.put("desiredDate", request.getDesiredDate());
        }
        if (body.has("contactName")) {
            request.setContactName(body.get("contactName").isNull()
                    ? null : body.get("contactName").asText().trim());
            changed.put("contactName", request.getContactName());
        }
        if (body.has("contactPhone")) {
            request.setContactPhone(body.get("contactPhone").isNull()
                    ? null : body.get("contactPhone").asText().trim());
            changed.put("contactPhone", request.getContactPhone());
        }
        if (body.has("contractPreference")) {
            if (body.get("contractPreference").isNull()) {
                throw notClearable("contractPreference");
            }
            request.setContractPreference(ContractType.valueOf(body.get("contractPreference").asText()));
            changed.put("contractPreference", request.getContractPreference());
        }
        if (body.has("clientComment")) {
            if (body.get("clientComment").isNull()) {
                throw notClearable("clientComment");
            }
            request.setClientComment(body.get("clientComment").asText());
            changed.put("clientComment", request.getClientComment());
        }

        if (body.has("tariffType")) {
            if (body.get("tariffType").isNull()) {
                throw notClearable("tariffType");
            }
            offer.setTariffType(TariffType.valueOf(body.get("tariffType").asText()));
            changed.put("tariffType", offer.getTariffType());
        }
        if (body.has("discountPercent")) {
            offer.setDiscountPercent(body.get("discountPercent").isNull()
                    ? null : percent(body.get("discountPercent").asText()));
            changed.put("discountPercent",
                    offer.getDiscountPercent() == null ? null : offer.getDiscountPercent().toPlainString());
        }
        if (body.has("speedMbps")) {
            Integer speed = integer(body, "speedMbps");
            if (speed == null || speed < 1) {
                throw ApiException.validation("Скорость должна быть больше нуля",
                        List.of(new Violation("speedMbps", "INVALID", "Минимум 1 Мбит/с")));
            }
            offer.setSpeedMbps(speed);
            changed.put("speedMbps", speed);
        }
        if (body.has("contractType")) {
            if (body.get("contractType").isNull()) {
                throw notClearable("contractType");
            }
            offer.setContractType(ContractType.valueOf(body.get("contractType").asText()));
            changed.put("contractType", offer.getContractType());
        }

        if (offer.getTariffType() == TariffType.INDIVIDUAL && offer.getDiscountPercent() == null) {
            throw ApiException.validation("Для индивидуального тарифа нужна скидка",
                    List.of(new Violation("discountPercent", "REQUIRED", "Скидка обязательна")));
        }

        offerRepository.saveAndFlush(offer);
        // Даже если изменились только поля предложения, версия заявки должна вырасти:
        // иначе запись со старым version пройдёт и перезапишет чужие правки.
        // Явное обновление updated_at делает заявку изменённой для @Version.
        request.setUpdatedAt(OffsetDateTime.now(clock));
        Request saved = requestRepository.saveAndFlush(request);

        Map<String, Object> details = new HashMap<>();
        details.put("fields", changed.keySet());
        auditService.record(actor, saved.getCompanyId(), saved.getId(),
                AuditAction.REQUEST_REWORK_DATA_UPDATED, "REQUEST", saved.getId(),
                RequestStatus.REWORK.name(), RequestStatus.REWORK.name(), null, details);
        return viewFactory.toView(saved, actor, List.of());
    }

    // --- T10 ---

    /** T10: повторная отправка после доработки с новой ревизией и пересборкой. */
    @Transactional
    public RequestView resubmit(UUID requestId, long expectedVersion) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.SALES_MANAGER);
        Request request = loadRequest(requestId);
        accessPolicy.assertCanView(request, actor);
        requireOwnerManager(request, actor);
        if (request.getStatus() != RequestStatus.REWORK) {
            throw ApiException.illegalTransition("Повторная отправка доступна только из статуса REWORK");
        }
        requireVersion(request, expectedVersion);
        requireReworkFields(request);

        ServiceOffer offer = selectedOffer(request);
        OffsetDateTime now = OffsetDateTime.now(clock);

        Optional<RequestStage> returnedTech = latestStage(request, RequestStageType.TECH_CHECK)
                .filter(stage -> stage.getStatus() == RequestStageStatus.RETURNED);
        Optional<RequestStage> returnedApproval = stageRepository
                .findByRequestIdOrderByCreatedAtAsc(request.getId())
                .stream()
                .filter(stage -> stage.getType().isApproval())
                .filter(stage -> stage.getStatus() == RequestStageStatus.RETURNED)
                .reduce((first, second) -> second);
        Optional<RequestStage> signing = latestStage(request, RequestStageType.CONTRACT_SIGNING)
                .filter(stage -> stage.getStatus() == RequestStageStatus.IN_PROGRESS
                        || stage.getStatus() == RequestStageStatus.QUEUED);

        revisionService.create(request, offer, RevisionReason.REWORK, actor.id());

        boolean changed = routeRebuildService.routeChanged(request, offer);
        RouteRebuildService.RebuildResult rebuild = null;
        if (changed) {
            rebuild = routeRebuildService.rebuild(request, offer, actor.id(), now);
            revisionService.create(request, offer, RevisionReason.RECALC, actor.id());
            auditService.record(actor, request.getCompanyId(), request.getId(), AuditAction.ROUTE_REBUILT,
                    "REQUEST", request.getId(), null, null, null,
                    Map.of("oldRouteVersion", rebuild.oldVersion(),
                            "newRouteVersion", rebuild.newVersion()));
        }

        String previousStatus = request.getStatus().name();
        // Статус определяем по актуальному маршруту после пересборки: возвращённый
        // этап мог быть снят, и заявка не должна зависнуть в IN_APPROVAL без согласований.
        boolean returnedApprovalStillOpen = returnedApproval
                .map(stage -> OPEN_STATUSES.contains(stage.getStatus()))
                .orElse(false);
        if (returnedTech.isPresent()) {
            resumeStage(returnedTech.get(), request);
            request.setStatus(RequestStatus.TECH_CHECK);
        } else if (returnedApprovalStillOpen || hasOpenApprovals(request)) {
            resumeReturnedApprovals(request);
            if (signing.isPresent()) {
                cancelStage(signing.get(), now);
            }
            request.setStatus(RequestStatus.IN_APPROVAL);
        } else {
            request.setStatus(RequestStatus.CONTRACT_SIGNING);
            if (signing.isPresent()) {
                moveStage(signing.get(), request.getRouteVersion());
                resumeStage(signing.get(), request);
            } else {
                stageService.createStage(request, RequestStageType.CONTRACT_SIGNING, null,
                        request.getManagerId(), RequestStageStatus.IN_PROGRESS, List.of());
            }
        }
        request.setStatusChangedAt(now);
        Request saved = requestRepository.saveAndFlush(request);

        if (saved.getStatus() == RequestStatus.IN_APPROVAL) {
            stageService.resolveApprovalWave(saved, now);
        }

        Map<String, Object> details = new HashMap<>();
        details.put("transition", "T10");
        details.put("routeVersion", saved.getRouteVersion());
        details.put("rebuilt", rebuild != null);
        auditService.record(actor, saved.getCompanyId(), saved.getId(),
                AuditAction.REQUEST_REWORK_RESUBMITTED, "REQUEST", saved.getId(),
                previousStatus, saved.getStatus().name(), null, details);
        auditService.record(actor, saved.getCompanyId(), saved.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", saved.getId(),
                previousStatus, saved.getStatus().name(), null, Map.of("transition", "T10"));
        notificationService.notifyAuthorAndManager(saved, NotificationEvent.STATUS_CHANGED,
                Map.of("status", saved.getStatus().name()));
        return viewFactory.toView(saved, actor, List.of());
    }

    private void resumeReturnedApprovals(Request request) {
        for (RequestStage stage : stageRepository
                .findByRequestIdOrderByCreatedAtAsc(request.getId())) {
            if (stage.getType().isApproval() && stage.getStatus() == RequestStageStatus.RETURNED) {
                resumeStage(stage, request);
            }
        }
    }

    private void resumeStage(RequestStage stage, Request request) {
        stage.setRouteVersion(request.getRouteVersion());
        stage.setStatus(stage.getAssigneeId() == null
                ? RequestStageStatus.QUEUED : RequestStageStatus.IN_PROGRESS);
        stage.setFinishedAt(null);
        stageRepository.saveAndFlush(stage);
        slaTimerService.findActiveStageTimer(stage.getId())
                .ifPresent(timer -> slaTimerService.resumePause(timer, PauseReasonCode.REWORK));
    }

    private void moveStage(RequestStage stage, int routeVersion) {
        stage.setRouteVersion(routeVersion);
        stageRepository.saveAndFlush(stage);
    }

    private void cancelStage(RequestStage stage, OffsetDateTime now) {
        stage.setStatus(RequestStageStatus.CANCELLED);
        stage.setFinishedAt(now);
        stageRepository.saveAndFlush(stage);
        slaTimerService.stopStageTimer(stage);
    }

    private boolean hasOpenApprovals(Request request) {
        return stageRepository.findByRequestIdAndRouteVersionOrderByCreatedAtAsc(
                        request.getId(), request.getRouteVersion())
                .stream()
                .filter(stage -> stage.getType().isApproval())
                .anyMatch(stage -> OPEN_STATUSES.contains(stage.getStatus()));
    }

    // --- чтение ---

    @Transactional(readOnly = true)
    public RequestRevisionPage revisions(UUID requestId, int page, int size) {
        CurrentUser actor = currentUserProvider.current();
        Request request = loadRequest(requestId);
        accessPolicy.assertCanView(request, actor);
        Role role = actor.effectiveActiveRole();
        if (!(role == Role.SALES_MANAGER || role == Role.COORDINATOR || role == Role.B2B_HEAD)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "История ревизий доступна менеджеру, координатору и руководителю B2B");
        }
        return revisionService.list(requestId, page, size);
    }

    /** План маршрута: созданные этапы текущей версии и ещё не созданные согласования. */
    @Transactional(readOnly = true)
    public RouteView route(UUID requestId) {
        CurrentUser actor = currentUserProvider.current();
        Request request = loadRequest(requestId);
        // Принятое приглашение открывает клиентский план маршрута этой заявки;
        // до принятия и после отказа/отзыва доступа нет (assertCanRead вернёт 404).
        accessPolicy.assertCanRead(request, actor);
        boolean clientView = !accessPolicy.hasRoleAccess(request, actor)
                || RequestViewFactory.isClientView(actor);

        ServiceOffer offer = request.getSelectedOfferId() == null
                ? null
                : offerRepository.findById(request.getSelectedOfferId()).orElse(null);
        RoutePlan plan = request.getRouteSnapshot() == null || request.getRouteSnapshot().isEmpty()
                ? routeRebuildService.planFor(request, offer)
                : RoutePlan.fromSnapshot(request.getRouteSnapshot());

        List<RequestStage> stages = stageRepository
                .findByRequestIdAndRouteVersionOrderByCreatedAtAsc(request.getId(), request.getRouteVersion());
        Map<RequestStageType, RequestStage> byType = new LinkedHashMap<>();
        stages.forEach(stage -> byType.put(stage.getType(), stage));

        List<RouteStageView> entries = new ArrayList<>();
        addIfPresent(entries, byType, RequestStageType.TECH_CHECK, 0, null, clientView);
        addIfPresent(entries, byType, RequestStageType.RECHECK_TECH, 0, null, clientView);

        for (ApprovalType type : plan.wave1()) {
            RequestStageType stageType = RouteRebuildService.approvalStageType(type);
            addApproval(entries, byType.get(stageType), stageType, 1,
                    plan.rulesFor(type), clientView);
        }
        if (plan.requires(ApprovalType.MANAGEMENT)) {
            addApproval(entries, byType.get(RequestStageType.MGMT_APPROVAL),
                    RequestStageType.MGMT_APPROVAL, 2,
                    plan.rulesFor(ApprovalType.MANAGEMENT), clientView);
        }

        addIfPresent(entries, byType, RequestStageType.CONTRACT_SIGNING, 0, null, clientView);
        if (plan.construction()) {
            addIfPresent(entries, byType, RequestStageType.CONSTRUCTION, 0, null, clientView);
        }
        addIfPresent(entries, byType, RequestStageType.INSTALLATION, 0, null, clientView);
        addIfPresent(entries, byType, RequestStageType.ACTIVATION, 0, null, clientView);
        addIfPresent(entries, byType, RequestStageType.REMEDIATION, 0, null, clientView);
        addIfPresent(entries, byType, RequestStageType.CLOSING, 0, null, clientView);

        return new RouteView()
                .requestId(request.getId())
                .routeVersion(request.getRouteVersion())
                .requestClass(ApiEnums.requestClass(request.getRequestClass() == null
                        ? null : com.b2borderflow.core.routing.RequestClass.valueOf(request.getRequestClass())))
                .construction(plan.construction())
                .stages(entries);
    }

    private void addApproval(List<RouteStageView> entries, RequestStage stage,
                             RequestStageType type, int wave, List<com.b2borderflow.core.routing.RoutingRule> rules,
                             boolean clientView) {
        RouteStageView view = new RouteStageView()
                .type(ApiEnums.stageType(type))
                .wave(wave);
        if (stage != null) {
            view.stageId(stage.getId())
                    .status(ApiEnums.stageStatus(stage.getStatus()));
        }
        if (!clientView) {
            view.queueRole(ApiEnums.role(RouteRebuildService.approvalQueueRole(
                    RouteRebuildService.approvalType(type))));
            view.requiredByRules(stage != null && stage.getRequiredByRules() != null
                    ? List.copyOf(stage.getRequiredByRules())
                    : rules.stream().map(rule -> rule.code()).toList());
        } else {
            // Генератор инициализирует список пустым; в клиентском ответе поля быть не должно.
            view.requiredByRules(null);
        }
        entries.add(view);
    }

    private void addIfPresent(List<RouteStageView> entries, Map<RequestStageType, RequestStage> byType,
                              RequestStageType type, int wave,
                              List<com.b2borderflow.core.routing.RoutingRule> rules, boolean clientView) {
        RequestStage stage = byType.get(type);
        if (stage == null) {
            return;
        }
        RouteStageView view = new RouteStageView()
                .type(ApiEnums.stageType(type))
                .wave(wave)
                .stageId(stage.getId())
                .status(ApiEnums.stageStatus(stage.getStatus()));
        if (!clientView) {
            view.queueRole(ApiEnums.role(stage.getQueueRole()))
                    .requiredByRules(stage.getRequiredByRules() == null
                            ? List.of() : List.copyOf(stage.getRequiredByRules()));
        } else {
            view.requiredByRules(null);
        }
        entries.add(view);
    }

    // --- помощники ---

    private Request loadRequest(UUID requestId) {
        return requestRepository.findByIdAndDeletedAtIsNull(requestId)
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
    }

    private ServiceOffer selectedOffer(Request request) {
        if (request.getSelectedOfferId() == null) {
            throw new ApiException(ErrorCode.ILLEGAL_TRANSITION, "У заявки нет выбранного предложения");
        }
        return offerRepository.findById(request.getSelectedOfferId())
                .orElseThrow(() -> new ApiException(ErrorCode.ILLEGAL_TRANSITION,
                        "Выбранное предложение не найдено"));
    }

    private Optional<RequestStage> latestStage(Request request, RequestStageType type) {
        return stageRepository.findByRequestIdOrderByCreatedAtAsc(request.getId()).stream()
                .filter(stage -> stage.getType() == type)
                .reduce((first, second) -> second);
    }

    private static void requireOwnerManager(Request request, CurrentUser actor) {
        if (request.getManagerId() == null || !request.getManagerId().equals(actor.id())) {
            throw ApiException.accessDenied("Действие выполняет менеджер заявки");
        }
    }

    private static void requireVersion(Request request, long expectedVersion) {
        if (request.getVersion() != expectedVersion) {
            throw ApiException.versionConflict(
                    "Версия заявки устарела: актуальная версия " + request.getVersion());
        }
    }

    private static void requireReworkFields(Request request) {
        List<Violation> violations = new ArrayList<>();
        if (request.getDesiredDate() == null) {
            violations.add(new Violation("desiredDate", "REQUIRED",
                    "Заполните желаемую дату подключения"));
        }
        if (request.getContactName() == null || request.getContactName().isBlank()) {
            violations.add(new Violation("contactName", "REQUIRED", "Заполните контактное лицо"));
        }
        if (request.getContactPhone() == null || request.getContactPhone().isBlank()) {
            violations.add(new Violation("contactPhone", "REQUIRED", "Заполните телефон"));
        }
        if (!violations.isEmpty()) {
            throw ApiException.validation("Заполните обязательные поля", violations);
        }
    }

    private static ApiException notClearable(String field) {
        return ApiException.validation("Поле нельзя очистить",
                List.of(new Violation(field, "INVALID", "Очистка null для этого поля запрещена")));
    }

    private static BigDecimal percent(String raw) {
        if (raw == null || !PERCENT.matcher(raw).matches()) {
            throw ApiException.validation("Скидка должна быть числом",
                    List.of(new Violation("discountPercent", "INVALID", "Формат: 15.00")));
        }
        BigDecimal value = new BigDecimal(raw);
        if (value.signum() < 0 || value.compareTo(new BigDecimal("100")) > 0) {
            throw ApiException.validation("Скидка должна быть от 0 до 100",
                    List.of(new Violation("discountPercent", "INVALID", "Диапазон 0.00–100.00")));
        }
        return value;
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body.get(field);
        return value.isNull() ? null : value.asText();
    }

    private static Integer integer(JsonNode body, String field) {
        JsonNode value = body.get(field);
        return value.isNull() ? null : value.asInt();
    }
}
