package com.b2borderflow.core.request;

import com.b2borderflow.core.approval.ApprovalDecision;
import com.b2borderflow.core.approval.ApprovalDecisionRepository;
import com.b2borderflow.core.approval.ApprovalDecisionValue;
import com.b2borderflow.core.approval.ApprovalScope;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.routing.ApprovalType;
import com.b2borderflow.core.routing.RoutePlan;
import com.b2borderflow.core.routing.RoutingParametersFactory;
import com.b2borderflow.core.routing.RoutingService;
import com.b2borderflow.core.sla.PauseReasonCode;
import com.b2borderflow.core.sla.SlaTimerService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Пересборка маршрута (docs/system/routing-rules.md, раздел 7). Решения
 * согласующих не теряются: сохраняются те, чья область решения (scope_hash)
 * не изменилась; остальные помечаются {@code superseded_at}, а этап создаётся
 * заново. Версия маршрута увеличивается только при фактическом изменении.
 */
@Service
public class RouteRebuildService {

    private static final Set<RequestStageStatus> OPEN_STATUSES = EnumSet.of(
            RequestStageStatus.QUEUED,
            RequestStageStatus.IN_PROGRESS,
            RequestStageStatus.RETURNED);

    private final RequestStageRepository stageRepository;
    private final ApprovalDecisionRepository decisionRepository;
    private final ApprovalScope approvalScope;
    private final RoutingService routingService;
    private final RoutingParametersFactory parametersFactory;
    private final StageService stageService;
    private final SlaTimerService slaTimerService;
    private final Clock clock;

    public RouteRebuildService(RequestStageRepository stageRepository,
                               ApprovalDecisionRepository decisionRepository,
                               ApprovalScope approvalScope,
                               RoutingService routingService,
                               RoutingParametersFactory parametersFactory,
                               StageService stageService,
                               SlaTimerService slaTimerService,
                               Clock clock) {
        this.stageRepository = stageRepository;
        this.decisionRepository = decisionRepository;
        this.approvalScope = approvalScope;
        this.routingService = routingService;
        this.parametersFactory = parametersFactory;
        this.stageService = stageService;
        this.slaTimerService = slaTimerService;
        this.clock = clock;
    }

    /** Маршрут для текущего момента: окончательный после ТВ, иначе предварительный. */
    public RoutePlan planFor(Request request, ServiceOffer offer) {
        var parameters = parametersFactory.from(request, offer);
        return request.getTechResult() == null
                ? routingService.preliminary(parameters)
                : routingService.finalRoute(parameters);
    }

    /** Изменились ли правила и признак стройки относительно зафиксированного маршрута. */
    public boolean routeChanged(Request request, ServiceOffer offer) {
        RoutePlan plan = planFor(request, offer);
        Map<String, Object> snapshot = request.getRouteSnapshot();
        if (snapshot == null || snapshot.isEmpty()) {
            // Маршрут ещё не фиксировался: считаем, что любая правка может его изменить.
            return true;
        }
        return !RoutePlan.fromSnapshot(snapshot).equals(plan)
                || RouteSnapshots.parametersChanged(snapshot, request, offer);
    }

    /**
     * Пересобирает маршрут: поднимает версию, сохраняет решения с неизменной
     * областью, помечает устаревшие, возобновляет возвращённые этапы и создаёт
     * недостающие. Вызывается из T10 и T15b до смены статуса заявки.
     */
    @Transactional
    public RebuildResult rebuild(Request request, ServiceOffer offer, UUID actorId, OffsetDateTime now) {
        int oldVersion = request.getRouteVersion();
        int newVersion = oldVersion + 1;
        RoutePlan newPlan = planFor(request, offer);

        request.setRouteVersion(newVersion);
        request.setRouteSnapshot(RouteSnapshots.withParameters(newPlan, request, offer));
        request.setRequestClass(newPlan.requestClass().name());

        List<RequestStage> stages = stageRepository.findByRequestIdOrderByCreatedAtAsc(request.getId());
        Map<RequestStageType, RequestStage> latestByType = latestByType(stages);
        Set<RequestStageType> needNew = EnumSet.noneOf(RequestStageType.class);
        // До результата ТВ окончательный маршрут не построен: согласования появятся
        // на T06, поэтому пересборка здесь только переносит этап ТВ на новую версию.
        boolean approvalPhase = request.getTechResult() != null;

        if (approvalPhase) {
            for (ApprovalType type : newPlan.approvalTypes()) {
                RequestStageType stageType = approvalStageType(type);
                RequestStage latest = latestByType.get(stageType);
                ApprovalDecision active = latest == null
                        ? null
                        : decisionRepository.findFirstByStageIdAndSupersededAtIsNullOrderByDecidedAtDesc(
                                latest.getId()).orElse(null);
                if (active != null && active.getDecision() == ApprovalDecisionValue.APPROVE) {
                    Map<String, Object> scope = approvalScope.snapshot(request, offer, type,
                            profileDecisionIds(stages, newPlan));
                    if (approvalScope.hash(scope).equals(active.getScopeHash())) {
                        continue;
                    }
                    active.setSupersededAt(now);
                    decisionRepository.saveAndFlush(active);
                    needNew.add(stageType);
                } else if (latest == null
                        || !(OPEN_STATUSES.contains(latest.getStatus())
                        || latest.getStatus() == RequestStageStatus.DONE)) {
                    needNew.add(stageType);
                }
            }
        }

        // Управленческое согласование опирается на набор профильных решений
        // (routing-rules.md, 7.1). Если пересборка добавляет или пересматривает
        // профильное согласование, прежнее управленческое решение принято по
        // старому набору и должно быть пересмотрено, даже когда его scope_hash
        // ещё совпадает: решения по новому профильному этапу пока нет.
        if (approvalPhase && needNew.stream()
                .anyMatch(type -> type != RequestStageType.MGMT_APPROVAL && type.isApproval())) {
            reopenManagement(latestByType, needNew, now);
        }

        for (RequestStage stage : latestByType.values()) {
            if (!approvalPhase) {
                moveToVersion(stage, newVersion, now);
                continue;
            }
            if (stage.getType().isApproval() && !newPlan.requires(approvalType(stage.getType()))) {
                if (OPEN_STATUSES.contains(stage.getStatus())) {
                    cancel(stage, now);
                }
                continue;
            }
            if (needNew.contains(stage.getType())) {
                if (OPEN_STATUSES.contains(stage.getStatus())) {
                    cancel(stage, now);
                }
                continue;
            }
            moveToVersion(stage, newVersion, now);
        }

        if (approvalPhase) {
            // Сначала создаём все недостающие профильные этапы волны 1. Проверять
            // волну по списку, загруженному до их создания, нельзя: управленческое
            // согласование открылось бы одновременно с профильными.
            for (ApprovalType type : newPlan.wave1()) {
                RequestStageType stageType = approvalStageType(type);
                if (!needNew.contains(stageType)) {
                    continue;
                }
                createApprovalStage(request, newPlan, type);
            }
            if (newPlan.requires(ApprovalType.MANAGEMENT)
                    && needNew.contains(RequestStageType.MGMT_APPROVAL)) {
                if (newPlan.wave1().isEmpty() || !hasOpenWave1(request.getId(), newVersion)) {
                    createApprovalStage(request, newPlan, ApprovalType.MANAGEMENT);
                }
                // Иначе управленческое создаст resolveApprovalWave после волны 1.
            }
        }

        boolean approvalsRequired = newPlan.requiresApprovals();
        long openApprovals = stageRepository
                .findByRequestIdAndRouteVersionOrderByCreatedAtAsc(request.getId(), newVersion)
                .stream()
                .filter(stage -> stage.getType().isApproval())
                .filter(stage -> OPEN_STATUSES.contains(stage.getStatus()))
                .count();
        return new RebuildResult(oldVersion, newVersion, approvalsRequired, openApprovals, newPlan);
    }

    private void reopenManagement(Map<RequestStageType, RequestStage> latestByType,
                                  Set<RequestStageType> needNew, OffsetDateTime now) {
        RequestStage management = latestByType.get(RequestStageType.MGMT_APPROVAL);
        if (management == null || needNew.contains(RequestStageType.MGMT_APPROVAL)) {
            return;
        }
        if (!OPEN_STATUSES.contains(management.getStatus())
                && management.getStatus() != RequestStageStatus.DONE) {
            return;
        }
        decisionRepository.findFirstByStageIdAndSupersededAtIsNullOrderByDecidedAtDesc(
                        management.getId())
                .filter(decision -> decision.getDecision() == ApprovalDecisionValue.APPROVE)
                .ifPresent(decision -> {
                    decision.setSupersededAt(now);
                    decisionRepository.saveAndFlush(decision);
                });
        needNew.add(RequestStageType.MGMT_APPROVAL);
    }

    private void moveToVersion(RequestStage stage, int newVersion, OffsetDateTime now) {
        if (stage.getRouteVersion() == newVersion) {
            return;
        }
        stage.setRouteVersion(newVersion);
        if (stage.getStatus() == RequestStageStatus.RETURNED) {
            stage.setStatus(stage.getAssigneeId() == null
                    ? RequestStageStatus.QUEUED
                    : RequestStageStatus.IN_PROGRESS);
            stage.setFinishedAt(null);
            slaTimerService.findActiveStageTimer(stage.getId())
                    .ifPresent(timer -> slaTimerService.resumePause(timer, PauseReasonCode.REWORK));
        }
        stageRepository.saveAndFlush(stage);
    }

    private void cancel(RequestStage stage, OffsetDateTime now) {
        stage.setStatus(RequestStageStatus.CANCELLED);
        stage.setFinishedAt(now);
        stageRepository.saveAndFlush(stage);
        slaTimerService.stopStageTimer(stage);
    }

    private void createApprovalStage(Request request, RoutePlan plan, ApprovalType type) {
        stageService.createStage(request, approvalStageType(type), approvalQueueRole(type), null,
                RequestStageStatus.QUEUED,
                plan.rulesFor(type).stream().map(rule -> rule.code()).toList());
    }

    /**
     * Читает волну 1 из БД после создания новых этапов: снимок списка до
     * пересборки не содержит только что созданные профильные согласования.
     */
    private boolean hasOpenWave1(UUID requestId, int version) {
        return stageRepository.findByRequestIdAndRouteVersionOrderByCreatedAtAsc(requestId, version)
                .stream()
                .filter(stage -> stage.getType().isApproval())
                .filter(stage -> approvalType(stage.getType()) != ApprovalType.MANAGEMENT)
                .anyMatch(stage -> OPEN_STATUSES.contains(stage.getStatus()));
    }

    /**
     * Профильные решения, на которые опирается управленческое согласование.
     * В новую область входят только виды согласований, которые требует новый
     * маршрут: решение по исключённому профильному этапу не должно удерживать
     * прежнее управленческое решение (routing-rules.md, 7.1).
     */
    private List<UUID> profileDecisionIds(List<RequestStage> stages, RoutePlan plan) {
        Map<RequestStageType, RequestStage> latest = latestByType(stages);
        List<UUID> ids = new ArrayList<>();
        for (RequestStageType type : List.of(RequestStageType.LEGAL_APPROVAL,
                RequestStageType.FINANCE_APPROVAL, RequestStageType.PROCUREMENT_APPROVAL)) {
            if (!plan.requires(approvalType(type))) {
                continue;
            }
            RequestStage stage = latest.get(type);
            if (stage == null) {
                continue;
            }
            decisionRepository.findFirstByStageIdAndSupersededAtIsNullOrderByDecidedAtDesc(stage.getId())
                    .filter(decision -> decision.getDecision() == ApprovalDecisionValue.APPROVE)
                    .ifPresent(decision -> ids.add(decision.getId()));
        }
        return ids;
    }

    private static Map<RequestStageType, RequestStage> latestByType(List<RequestStage> stages) {
        Map<RequestStageType, RequestStage> latest = new LinkedHashMap<>();
        for (RequestStage stage : stages) {
            latest.put(stage.getType(), stage);
        }
        return latest;
    }

    static RequestStageType approvalStageType(ApprovalType type) {
        return switch (type) {
            case LEGAL -> RequestStageType.LEGAL_APPROVAL;
            case FINANCE -> RequestStageType.FINANCE_APPROVAL;
            case PROCUREMENT -> RequestStageType.PROCUREMENT_APPROVAL;
            case MANAGEMENT -> RequestStageType.MGMT_APPROVAL;
        };
    }

    static ApprovalType approvalType(RequestStageType type) {
        return switch (type) {
            case LEGAL_APPROVAL -> ApprovalType.LEGAL;
            case FINANCE_APPROVAL -> ApprovalType.FINANCE;
            case PROCUREMENT_APPROVAL -> ApprovalType.PROCUREMENT;
            case MGMT_APPROVAL -> ApprovalType.MANAGEMENT;
            default -> throw new IllegalArgumentException("Не согласование: " + type);
        };
    }

    static Role approvalQueueRole(ApprovalType type) {
        return switch (type) {
            case LEGAL -> Role.LAWYER;
            case FINANCE -> Role.FINANCE_CONTROLLER;
            case PROCUREMENT -> Role.PROCUREMENT_SPECIALIST;
            case MANAGEMENT -> Role.B2B_HEAD;
        };
    }

    /** Итог пересборки: версии маршрута и нужны ли ещё согласования. */
    public record RebuildResult(int oldVersion, int newVersion, boolean approvalsRequired,
                                long openApprovals, RoutePlan plan) {
    }
}
