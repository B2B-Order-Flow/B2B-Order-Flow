package com.b2borderflow.core.request;

import com.b2borderflow.core.api.model.StageProblem;
import com.b2borderflow.core.api.model.StageProblemPayload;
import com.b2borderflow.core.api.model.StageView;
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
import com.b2borderflow.core.sla.SlaTimerService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Проблемы на объекте (EC-11, EC-22). «Нет доступа» — организационная пауза
 * координатора; «подключение невозможно» — T15: заявка возвращается на
 * повторную ТВ, таймер этапа исполнения встаёт на автопаузу {@code RECHECK_TECH},
 * уровень обязательств не снижается (docs/system/status-model.md, 6.1 и 7).
 */
@Service
public class ExecutionService {

    private static final Set<RequestStageType> EXECUTION_TYPES = Set.of(
            RequestStageType.CONSTRUCTION,
            RequestStageType.INSTALLATION,
            RequestStageType.ACTIVATION);

    private final RequestStageRepository stageRepository;
    private final RequestRepository requestRepository;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final SlaTimerService slaTimerService;
    private final StageService stageService;
    private final StageViewMapper stageViewMapper;
    private final Clock clock;

    public ExecutionService(RequestStageRepository stageRepository,
                            RequestRepository requestRepository,
                            CurrentUserProvider currentUserProvider,
                            AuditService auditService,
                            NotificationService notificationService,
                            SlaTimerService slaTimerService,
                            StageService stageService,
                            StageViewMapper stageViewMapper,
                            Clock clock) {
        this.stageRepository = stageRepository;
        this.requestRepository = requestRepository;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.slaTimerService = slaTimerService;
        this.stageService = stageService;
        this.stageViewMapper = stageViewMapper;
        this.clock = clock;
    }

    /** T15: инженер сообщает о проблеме на этапе исполнения. */
    @Transactional
    public StageView reportProblem(UUID stageId, StageProblemPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.ENGINEER);

        RequestStage stage = stageRepository.findById(stageId)
                .orElseThrow(() -> ApiException.notFound("Этап не найден"));
        Request request = requestRepository.findByIdAndDeletedAtIsNull(stage.getRequestId())
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
        if (payload.getVersion() == null || stage.getVersion() != payload.getVersion()) {
            throw ApiException.versionConflict(
                    "Версия этапа устарела: актуальная версия " + stage.getVersion());
        }
        if (!EXECUTION_TYPES.contains(stage.getType())) {
            throw ApiException.illegalTransition("Проблема на объекте относится к этапу исполнения");
        }
        if (request.getStatus() != RequestStatus.IN_EXECUTION) {
            throw ApiException.illegalTransition("Заявка не находится в исполнении");
        }
        if (stage.getStatus() != RequestStageStatus.IN_PROGRESS
                || !actor.id().equals(stage.getAssigneeId())) {
            throw new ApiException(ErrorCode.STAGE_ALREADY_DECIDED,
                    "Этап не взят исполнителем или уже закрыт");
        }
        String comment = payload.getComment() == null ? null : payload.getComment().trim();
        if (comment == null || comment.isEmpty()) {
            throw ApiException.validation("Комментарий обязателен",
                    List.of(new Violation("comment", "REQUIRED", "Опишите проблему на объекте")));
        }
        if (payload.getProblem() == null) {
            throw ApiException.validation("Укажите вид проблемы",
                    List.of(new Violation("problem", "REQUIRED", "Проблема обязательна")));
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        if (payload.getProblem() == StageProblem.NO_ACCESS) {
            reportNoAccess(stage, request, actor, comment, now);
            return stageViewMapper.toView(stage, request.getNumber(), false);
        }
        startRecheck(stage, request, actor, comment, now);
        return stageViewMapper.toView(stage, request.getNumber(), false);
    }

    private void reportNoAccess(RequestStage stage, Request request, CurrentUser actor,
                                String comment, OffsetDateTime now) {
        Map<String, Object> details = new HashMap<>();
        details.put("problem", StageProblem.NO_ACCESS.name());
        details.put("stageId", stage.getId().toString());
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_PROBLEM_REPORTED, "STAGE", stage.getId(),
                request.getStatus().name(), request.getStatus().name(), comment, details);
        // Ручную паузу ставит координатор по сообщению инженера (EC-11, sla.md 6.1).
        notificationService.notifyCoordinators(request, NotificationEvent.STATUS_CHANGED,
                Map.of("problem", StageProblem.NO_ACCESS.name(),
                        "stageId", stage.getId().toString(),
                        "comment", comment,
                        "status", request.getStatus().name()));
    }

    private void startRecheck(RequestStage stage, Request request, CurrentUser actor,
                              String comment, OffsetDateTime now) {
        String previousStatus = request.getStatus().name();
        request.setStatus(RequestStatus.TECH_CHECK);
        request.setStatusChangedAt(now);
        requestRepository.saveAndFlush(request);

        stageService.createStage(request, RequestStageType.RECHECK_TECH, Role.TECH_SPECIALIST,
                null, RequestStageStatus.QUEUED, List.of());
        slaTimerService.pauseStage(stage, PauseReasonCode.RECHECK_TECH,
                "Подключение невозможно по факту: повторная ТВ");

        Map<String, Object> details = new HashMap<>();
        details.put("problem", StageProblem.CONNECTION_IMPOSSIBLE.name());
        details.put("transition", "T15");
        details.put("stageId", stage.getId().toString());
        details.put("commitmentLevel", request.getCommitmentLevel());
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_TECH_RECHECK_STARTED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.TECH_CHECK.name(), comment, details);
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_STATUS_CHANGED, "REQUEST", request.getId(),
                previousStatus, RequestStatus.TECH_CHECK.name(), null, Map.of("transition", "T15"));
        notificationService.notifyManager(request, NotificationEvent.TECH_RECHECK_REQUIRED,
                Map.of("comment", comment, "status", RequestStatus.TECH_CHECK.name()));
        notificationService.notifyCoordinators(request, NotificationEvent.TECH_RECHECK_REQUIRED,
                Map.of("comment", comment, "status", RequestStatus.TECH_CHECK.name()));
    }
}
