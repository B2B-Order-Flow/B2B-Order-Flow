package com.b2borderflow.core.request;

import com.b2borderflow.core.api.model.StageView;
import com.b2borderflow.core.api.model.StageSlaSummary;
import com.b2borderflow.core.api.model.StageSlaStatus;
import com.b2borderflow.core.api.support.ApiEnums;
import com.b2borderflow.core.sla.SlaTimer;
import com.b2borderflow.core.sla.SlaTimerService;
import com.b2borderflow.core.sla.SlaTimerStatus;
import com.b2borderflow.core.user.AppUserRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.stereotype.Component;

/** Представление этапа для очереди и карточки заявки (docs/system/api-contract.md, 6.4). */
@Component
public class StageViewMapper {

    private final AppUserRepository userRepository;
    private final SlaTimerService slaTimerService;
    private final Clock clock;

    public StageViewMapper(AppUserRepository userRepository,
                           SlaTimerService slaTimerService,
                           Clock clock) {
        this.userRepository = userRepository;
        this.slaTimerService = slaTimerService;
        this.clock = clock;
    }

    public StageView toView(RequestStage stage, String requestNumber, boolean clientView) {
        return toView(stage, requestNumber, clientView, null);
    }

    /**
     * Представление этапа; для очередей и «Моих задач» передаётся активный таймер, из
     * которого считается краткая сводка срока (StageSlaSummary). Клиенту она не отдаётся.
     */
    public StageView toView(RequestStage stage, String requestNumber, boolean clientView,
                            SlaTimer timer) {
        StageView view = new StageView()
                .id(stage.getId())
                .requestId(stage.getRequestId())
                .requestNumber(requestNumber)
                .type(ApiEnums.stageType(stage.getType()))
                .status(ApiEnums.stageStatus(stage.getStatus()))
                .routeVersion(stage.getRouteVersion())
                .version(stage.getVersion())
                .createdAt(stage.getCreatedAt())
                .takenAt(stage.getTakenAt())
                .finishedAt(stage.getFinishedAt());

        if (clientView) {
            // Клиенту — только тип и статус этапа; исполнители и служебные поля скрыты.
            view.assigneeId(null)
                    .assigneeName(null)
                    .needsReassignment(false)
                    .queueRole(null)
                    .requiredByRules(List.of());
        } else {
            view.assigneeId(stage.getAssigneeId())
                    .assigneeName(assigneeName(stage.getAssigneeId()))
                    .needsReassignment(stage.isNeedsReassignment())
                    .queueRole(ApiEnums.role(stage.getQueueRole()))
                    .requiredByRules(stage.getRequiredByRules() == null
                            ? List.of()
                            : List.copyOf(stage.getRequiredByRules()));
        }
        if (!clientView && timer != null) {
            view.sla(stageSlaSummary(timer));
        }
        return view;
    }

    private StageSlaSummary stageSlaSummary(SlaTimer timer) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        long elapsed = slaTimerService.elapsedSlaSeconds(timer, now);
        long remainingSeconds = (long) timer.getNormMinutes() * 60L - elapsed;
        boolean overdue = timer.getBreachedAt() != null
                || remainingSeconds <= 0
                || (timer.getStatus() == SlaTimerStatus.RUNNING
                        && timer.getDueAt() != null
                        && now.isAfter(timer.getDueAt()));
        StageSlaStatus status = switch (timer.getStatus()) {
            case STOPPED -> StageSlaStatus.STOPPED;
            case PAUSED -> StageSlaStatus.PAUSED;
            case RUNNING -> overdue ? StageSlaStatus.BREACHED : StageSlaStatus.RUNNING;
        };
        // Положительный остаток округляем вверх (время ещё есть), просрочку — от нуля,
        // чтобы любая ненулевая просрочка оставалась отрицательной в минутах.
        long minutes = remainingSeconds >= 0
                ? (remainingSeconds + 59) / 60
                : -((-remainingSeconds + 59) / 60);
        return new StageSlaSummary()
                .status(status)
                .dueAt(timer.getDueAt())
                .remainingMinutes((int) minutes)
                .overdue(overdue);
    }

    private String assigneeName(java.util.UUID assigneeId) {
        if (assigneeId == null) {
            return null;
        }
        return userRepository.findById(assigneeId)
                .map(user -> user.getFullName())
                .orElse(null);
    }
}
