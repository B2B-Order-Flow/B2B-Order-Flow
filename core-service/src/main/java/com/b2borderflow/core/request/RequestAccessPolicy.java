package com.b2borderflow.core.request;

import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.cancellation.CancellationRequestRepository;
import com.b2borderflow.core.cancellation.CancellationStatus;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.invitation.InvitationState;
import com.b2borderflow.core.invitation.RequestInvitation;
import com.b2borderflow.core.invitation.RequestInvitationRepository;
import com.b2borderflow.core.security.CurrentUser;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.util.UUID;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;

/**
 * Единая политика доступа к заявкам. Её нельзя «забыть» в контроллере: любой
 * запрос к заявке сначала проходит через этот компонент (domain-model.md, 7).
 *
 * <p>Клиент видит только заявки своей компании; чужая заявка отдаётся как 404
 * и попытка пишется в аудит (EC-16). Менеджер видит свои заявки и очередь
 * нераспределённых; координатор и руководитель B2B — все.
 */
@Component
public class RequestAccessPolicy {

    private final ExternalCheckRepository externalCheckRepository;
    private final RequestStageRepository stageRepository;
    private final AuditService auditService;
    private final CancellationRequestRepository cancellationRequestRepository;
    private final RequestInvitationRepository invitationRepository;

    public RequestAccessPolicy(ExternalCheckRepository externalCheckRepository,
                               RequestStageRepository stageRepository,
                               AuditService auditService,
                               CancellationRequestRepository cancellationRequestRepository,
                               RequestInvitationRepository invitationRepository) {
        this.externalCheckRepository = externalCheckRepository;
        this.stageRepository = stageRepository;
        this.auditService = auditService;
        this.cancellationRequestRepository = cancellationRequestRepository;
        this.invitationRepository = invitationRepository;
    }

    public void assertCanView(Request request, CurrentUser user) {
        if (!canView(request, user)) {
            auditService.recordDeniedAccess(user, request.getCompanyId(), request.getId(),
                    "Пользователь не имеет доступа к заявке");
            throw ApiException.notFound("Заявка не найдена");
        }
    }

    public boolean canView(Request request, CurrentUser user) {
        if (request.isDeleted()) {
            return false;
        }
        Role role = user.effectiveActiveRole();

        if (role.isClientRole()) {
            return user.membership(request.getCompanyId())
                    .map(membership -> membership.roles().contains(role))
                    .orElse(false);
        }
        if (role == Role.ADMIN) {
            return false;
        }
        if (role == Role.COORDINATOR || role == Role.B2B_HEAD) {
            return true;
        }
        if (role == Role.SALES_MANAGER) {
            return user.id().equals(request.getManagerId()) || isInManagerQueue(request);
        }
        // Финансовый контролёр подтверждает затраты при отмене по соглашению,
        // даже если он не участвовал в этапах этой заявки (roles.md, 6.6).
        if (role == Role.FINANCE_CONTROLLER
                && cancellationRequestRepository.existsByRequestIdAndStatus(
                        request.getId(), CancellationStatus.OPEN)) {
            return true;
        }
        return stageRepository.existsByRequestIdAndAssigneeId(request.getId(), user.id())
                || stageRepository.existsByRequestIdAndQueueRoleAndStatus(
                        request.getId(), role, RequestStageStatus.QUEUED);
    }

    /** Доступ по роли, членству или операторскому назначению — без приглашений. */
    public boolean hasRoleAccess(Request request, CurrentUser user) {
        try {
            return canView(request, user);
        } catch (ApiException ex) {
            return false;
        }
    }

    /** Принятое приглашение адресата к этой заявке (отозванное и отклонённое не считается). */
    public boolean hasAcceptedInvitation(Request request, CurrentUser user) {
        return !request.isDeleted()
                && invitationRepository.existsByRequestIdAndUserIdAndState(
                        request.getId(), user.id(), InvitationState.ACCEPTED);
    }

    /**
     * Чтение заявки: обычное право по роли/членству или принятое приглашение адресата.
     * Приглашение даёт только чтение этой заявки; остальные операции используют
     * {@link #assertCanView(Request, CurrentUser)} и собственные проверки роли.
     */
    public boolean canRead(Request request, CurrentUser user) {
        if (request.isDeleted()) {
            return false;
        }
        if (hasAcceptedInvitation(request, user)) {
            return true;
        }
        try {
            return canView(request, user);
        } catch (ApiException ex) {
            if (ex.getCode() == ErrorCode.MEMBERSHIP_REVOKED) {
                // После отзыва членства без действующего принятого приглашения фронт
                // должен получить 403 MEMBERSHIP_REVOKED и перечитать /me. Принятое
                // приглашение к другой заявке оставляет доступ только к ней (здесь 404).
                if (invitationRepository.countActiveAcceptedByUserId(user.id()) > 0) {
                    return false;
                }
                throw ex;
            }
            // Адресат без активной роли: до принятия, после отказа или отзыва
            // отвечаем 404 и не раскрываем данные заявки. Пользователь без ролей
            // не получает доступ и к другим заявкам компании (никакой роли для этого нет).
            if (user.roles().isEmpty()
                    || invitationRepository.existsByRequestIdAndUserId(request.getId(), user.id())) {
                return false;
            }
            throw ex;
        }
    }

    /** Единая проверка чтения карточки и истории; чужая заявка остаётся 404 (EC-16). */
    public void assertCanRead(Request request, CurrentUser user) {
        if (!canRead(request, user)) {
            auditService.recordDeniedAccess(user, request.getCompanyId(), request.getId(),
                    "Пользователь не имеет доступа к заявке");
            throw ApiException.notFound("Заявка не найдена");
        }
    }

    /** Заявка в очереди менеджеров: данные проверены, менеджера ещё нет. */
    public boolean isInManagerQueue(Request request) {
        return request.getStatus() == RequestStatus.DATA_CHECK
                && request.getManagerId() == null
                && !request.isIntegrationError()
                && externalCheckRepository.countSuccessfulSystems(request.getId()) == 3;
    }

    /**
     * Ограничение выборки для списка. Для клиента companyId подставляется из
     * членства, а не из фильтра запроса: иначе фильтром можно было бы увидеть чужое.
     */
    public Specification<Request> visibleTo(CurrentUser user) {
        Role role = user.effectiveActiveRole();
        if (role == Role.ADMIN) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Администратор не работает с заявками");
        }

        return (root, query, criteriaBuilder) -> {
            Predicate notDeleted = criteriaBuilder.isNull(root.get("deletedAt"));

            if (role.isClientRole()) {
                UUID companyId = user.activeCompanyId();
                return criteriaBuilder.and(
                        notDeleted,
                        criteriaBuilder.equal(root.get("companyId"), companyId));
            }
            if (role == Role.COORDINATOR || role == Role.B2B_HEAD) {
                return notDeleted;
            }
            if (role == Role.SALES_MANAGER) {
                Predicate own = criteriaBuilder.equal(root.get("managerId"), user.id());
                Predicate queue = criteriaBuilder.and(
                        criteriaBuilder.equal(root.get("status"), RequestStatus.DATA_CHECK),
                        criteriaBuilder.isNull(root.get("managerId")),
                        criteriaBuilder.isFalse(root.get("integrationError")),
                        hasThreeSuccessfulChecks(root, query, criteriaBuilder));
                return criteriaBuilder.and(notDeleted, criteriaBuilder.or(own, queue));
            }

            Subquery<UUID> stageSubquery = query.subquery(UUID.class);
            Root<RequestStage> stage = stageSubquery.from(RequestStage.class);
            stageSubquery.select(stage.get("id")).where(criteriaBuilder.and(
                    criteriaBuilder.equal(stage.get("requestId"), root.get("id")),
                    criteriaBuilder.or(
                            criteriaBuilder.equal(stage.get("assigneeId"), user.id()),
                            criteriaBuilder.and(
                                    criteriaBuilder.equal(stage.get("queueRole"), role),
                                    criteriaBuilder.equal(stage.get("status"), RequestStageStatus.QUEUED)))));

            return criteriaBuilder.and(
                    notDeleted,
                    criteriaBuilder.or(
                            criteriaBuilder.equal(root.get("managerId"), user.id()),
                            criteriaBuilder.exists(stageSubquery)));
        };
    }

    /**
     * Выборка GET /requests: заявки по обычному праву и по принятым приглашениям.
     * Для архива и остальных выборок остаётся {@link #visibleTo(CurrentUser)}:
     * приглашение не открывает другие заявки компании и выгрузки.
     */
    public Specification<Request> visibleToForRead(CurrentUser user) {
        if (invitationRepository.countActiveAcceptedByUserId(user.id()) == 0) {
            // Пользователь без ролей, но с историей приглашений (ожидающее, отклонённое,
            // отозванное) получает пустой список, как и раньше. После отзыва членства
            // такого «старого» приглашения недостаточно: сохраняем 403 MEMBERSHIP_REVOKED.
            if (user.roles().isEmpty() && !user.isMembershipRevoked()
                    && invitationRepository.existsByUserId(user.id())) {
                return acceptedInvitations(user.id());
            }
            return visibleTo(user);
        }
        Specification<Request> invitations = acceptedInvitations(user.id());
        if (user.roles().isEmpty()) {
            return invitations;
        }
        try {
            Role role = user.effectiveActiveRole();
            if (role == Role.ADMIN) {
                return invitations;
            }
            return visibleTo(user).or(invitations);
        } catch (ApiException ex) {
            // Приглашение — самостоятельное основание чтения: если активную роль
            // выбрать нельзя (несколько ролей без заголовка, отозванная роль),
            // список всё равно показывает заявки, принятые по приглашению.
            return invitations;
        }
    }

    /**
     * Выборка обычного списка с фильтром managerId. Фильтр назначения менеджера
     * применяется только к заявкам, где пользователь имеет право видеть назначение:
     * это операторские роли с доступом по роли. Клиентская роль и приглашённый
     * наблюдатель такого права не получают, поэтому для доступных только по
     * приглашению заявок параметр managerId выдачу не сужает.
     */
    public Specification<Request> visibleToForRead(CurrentUser user, UUID managerId) {
        Specification<Request> base = visibleToForRead(user);
        if (managerId == null || user.roles().isEmpty() || RequestViewFactory.isClientView(user)) {
            return base;
        }
        Role role;
        try {
            role = user.effectiveActiveRole();
        } catch (ApiException ex) {
            return base;
        }
        if (role == Role.ADMIN || role.isClientRole()) {
            return base;
        }
        Specification<Request> roleVisibility = visibleTo(user);
        Specification<Request> invitations = acceptedInvitations(user.id());
        return (root, query, criteriaBuilder) -> {
            // roleVisible может вычисляться в SQL как NULL (например, manager_id = NULL
            // для доступной только по приглашению заявки). COALESCE трактует NULL как false,
            // иначе NOT(NULL) исключил бы приглашённую заявку без менеджера.
            Expression<Boolean> roleVisible = criteriaBuilder.coalesce(
                    roleVisibility.toPredicate(root, query, criteriaBuilder), Boolean.FALSE);
            Predicate managerScoped = criteriaBuilder.and(criteriaBuilder.isTrue(roleVisible),
                    criteriaBuilder.equal(root.get("managerId"), managerId));
            Predicate invitedOnly = criteriaBuilder.and(
                    invitations.toPredicate(root, query, criteriaBuilder),
                    criteriaBuilder.isFalse(roleVisible));
            return criteriaBuilder.or(managerScoped, invitedOnly);
        };
    }

    private static Specification<Request> acceptedInvitations(UUID userId) {
        return (root, query, criteriaBuilder) -> {
            Predicate notDeleted = criteriaBuilder.isNull(root.get("deletedAt"));
            Subquery<UUID> invitationSubquery = query.subquery(UUID.class);
            Root<RequestInvitation> invitation = invitationSubquery.from(RequestInvitation.class);
            invitationSubquery.select(invitation.get("id")).where(
                    criteriaBuilder.equal(invitation.get("requestId"), root.get("id")),
                    criteriaBuilder.equal(invitation.get("userId"), userId),
                    criteriaBuilder.equal(invitation.get("state"), InvitationState.ACCEPTED));
            return criteriaBuilder.and(notDeleted, criteriaBuilder.exists(invitationSubquery));
        };
    }

    private static Predicate hasThreeSuccessfulChecks(Root<Request> request,
                                                      jakarta.persistence.criteria.CriteriaQuery<?> query,
                                                      jakarta.persistence.criteria.CriteriaBuilder criteriaBuilder) {
        Subquery<Long> countSubquery = query.subquery(Long.class);
        Root<ExternalCheck> check = countSubquery.from(ExternalCheck.class);
        countSubquery.select(criteriaBuilder.countDistinct(check.get("system")))
                .where(
                        criteriaBuilder.equal(check.get("requestId"), request.get("id")),
                        criteriaBuilder.equal(check.get("status"), ExternalCheckStatus.OK));
        return criteriaBuilder.equal(countSubquery, 3L);
    }
}
