package com.b2borderflow.core.invitation;

import com.b2borderflow.core.api.model.CreateRequestInvitationPayload;
import com.b2borderflow.core.api.model.RequestInvitationList;
import com.b2borderflow.core.api.model.RequestInvitationView;
import com.b2borderflow.core.audit.AuditAction;
import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.company.Company;
import com.b2borderflow.core.company.CompanyRepository;
import com.b2borderflow.core.company.CompanyStatus;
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
import com.b2borderflow.core.user.AppUser;
import com.b2borderflow.core.user.AppUserRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Приглашения зарегистрированного пользователя в одну заявку (docs/business/roles.md, §4.3).
 * Право приглашать и отзывать проверяется по актуальным членству, роли и статусу компании;
 * принять или отклонить приглашение может только адресат, в том числе без членства.
 */
@Service
public class RequestInvitationService {

    private static final String INVITATION_ENTITY = "REQUEST_INVITATION";
    private static final List<String> VIEWER_SECTIONS =
            List.of("CLIENT_CARD", "STAGES", "CLIENT_HISTORY");
    private static final Set<InvitationState> ACTIVE_STATES =
            EnumSet.of(InvitationState.PENDING, InvitationState.ACCEPTED);

    private final RequestInvitationRepository invitationRepository;
    private final RequestRepository requestRepository;
    private final CompanyRepository companyRepository;
    private final AppUserRepository userRepository;
    private final RequestAccessPolicy accessPolicy;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final Clock clock;

    public RequestInvitationService(RequestInvitationRepository invitationRepository,
                                    RequestRepository requestRepository,
                                    CompanyRepository companyRepository,
                                    AppUserRepository userRepository,
                                    RequestAccessPolicy accessPolicy,
                                    CurrentUserProvider currentUserProvider,
                                    AuditService auditService,
                                    NotificationService notificationService,
                                    Clock clock) {
        this.invitationRepository = invitationRepository;
        this.requestRepository = requestRepository;
        this.companyRepository = companyRepository;
        this.userRepository = userRepository;
        this.accessPolicy = accessPolicy;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.clock = clock;
    }

    @Transactional
    public RequestInvitationView create(UUID requestId, CreateRequestInvitationPayload payload) {
        CurrentUser actor = currentUserProvider.current();
        // Блокировка строки заявки сериализует повторные приглашения одного пользователя.
        Request request = requestRepository.findForUpdate(requestId)
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
        if (!canManage(request, actor)) {
            denyManagement(request, null, actor, "Заявка не найдена");
        }

        String login = payload == null || payload.getLogin() == null ? "" : payload.getLogin().trim();
        if (login.isEmpty()) {
            throw ApiException.validation("Проверьте данные приглашения",
                    List.of(new Violation("login", "REQUIRED", "Укажите логин приглашаемого пользователя")));
        }

        AppUser invitee = userRepository.findActiveByLoginForUpdate(login)
                .orElseThrow(() -> new ApiException(ErrorCode.USER_NOT_FOUND,
                        "Пользователь с таким логином не найден",
                        List.of(new Violation("login", "NOT_FOUND",
                                "Зарегистрированный активный пользователь с таким логином не найден"))));

        if (invitationRepository.existsByRequestIdAndUserIdAndStateIn(
                request.getId(), invitee.getId(), ACTIVE_STATES)) {
            throw new ApiException(ErrorCode.INVITATION_ALREADY_EXISTS,
                    "У пользователя уже есть действующее приглашение в эту заявку");
        }

        RequestInvitation invitation = new RequestInvitation();
        invitation.setRequestId(request.getId());
        invitation.setUserId(invitee.getId());
        invitation.setGrantedBy(actor.id());
        invitation.setAccessRole(InvitationAccessRole.VIEWER);
        invitation.setSections(new ArrayList<>(VIEWER_SECTIONS));
        invitation.setState(InvitationState.PENDING);
        invitation.setGrantedAt(OffsetDateTime.now(clock));
        RequestInvitation saved = invitationRepository.saveAndFlush(invitation);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("inviteeId", invitee.getId().toString());
        details.put("inviteeLogin", invitee.getLogin());
        details.put("accessRole", saved.getAccessRole().name());
        details.put("state", saved.getState().name());
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_INVITATION_CREATED, INVITATION_ENTITY, saved.getId(),
                null, null, null, details);

        Company company = companyRepository.findById(request.getCompanyId()).orElse(null);
        Map<String, Object> notificationPayload = new LinkedHashMap<>();
        notificationPayload.put("invitationId", saved.getId().toString());
        notificationPayload.put("requestNumber", request.getNumber());
        notificationPayload.put("companyName", company == null ? "" : company.getName());
        notificationPayload.put("invitedByName", actor.fullName());
        notificationPayload.put("accessRole", saved.getAccessRole().name());
        notificationPayload.put("state", saved.getState().name());
        notificationService.notifyUser(invitee.getId(), request.getId(),
                NotificationEvent.REQUEST_INVITED, notificationPayload);

        return toView(saved, request, company,
                userRepository.findById(actor.id()).orElse(null), invitee);
    }

    @Transactional(readOnly = true)
    public RequestInvitationView get(UUID invitationId) {
        CurrentUser actor = currentUserProvider.current();
        RequestInvitation invitation = invitationRepository.findById(invitationId)
                .orElseThrow(() -> ApiException.notFound("Приглашение не найдено"));
        if (!isRecipient(invitation, actor)) {
            Request request = requestRepository.findById(invitation.getRequestId()).orElse(null);
            if (request == null || !canManageSafely(request, actor)) {
                throw ApiException.notFound("Приглашение не найдено");
            }
        }
        return toView(invitation);
    }

    /**
     * Приглашения заявки для карточки: только владелец или уполномоченный автор, тот же
     * круг, что может создавать и отзывать. Исторические REJECTED/REVOKED тоже возвращаются,
     * чтобы интерфейс показал состояние после повторного открытия карточки.
     */
    @Transactional(readOnly = true)
    public RequestInvitationList list(UUID requestId) {
        CurrentUser actor = currentUserProvider.current();
        Request request = requestRepository.findByIdAndDeletedAtIsNull(requestId)
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
        if (!canManage(request, actor)) {
            denyManagement(request, null, actor, "Заявка не найдена");
        }
        List<RequestInvitationView> invitations = invitationRepository
                .findByRequestIdOrderByGrantedAtDesc(requestId).stream()
                .map(this::toView)
                .toList();
        return new RequestInvitationList().content(invitations);
    }

    @Transactional
    public RequestInvitationView accept(UUID invitationId) {
        return respond(invitationId, InvitationState.ACCEPTED, AuditAction.REQUEST_INVITATION_ACCEPTED);
    }

    @Transactional
    public RequestInvitationView reject(UUID invitationId) {
        return respond(invitationId, InvitationState.REJECTED, AuditAction.REQUEST_INVITATION_REJECTED);
    }

    private RequestInvitationView respond(UUID invitationId, InvitationState target,
                                           AuditAction auditAction) {
        CurrentUser actor = currentUserProvider.current();
        RequestInvitation invitation = invitationRepository.findByIdForUpdate(invitationId)
                .orElseThrow(() -> ApiException.notFound("Приглашение не найдено"));
        // Чужое приглашение не раскрывается: ответ тот же, что для несуществующего.
        if (!isRecipient(invitation, actor)) {
            throw ApiException.notFound("Приглашение не найдено");
        }
        if (invitation.getState() != InvitationState.PENDING) {
            throw new ApiException(ErrorCode.INVITATION_NOT_PENDING,
                    "Приглашение уже не ожидает ответа: " + invitation.getState());
        }
        Request request = requestRepository.findById(invitation.getRequestId())
                .orElseThrow(() -> ApiException.notFound("Приглашение не найдено"));
        if (target == InvitationState.ACCEPTED && request.isDeleted()) {
            throw ApiException.illegalTransition("Нельзя принять приглашение в удалённую заявку");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        invitation.setState(target);
        if (target == InvitationState.ACCEPTED) {
            invitation.setAcceptedAt(now);
        } else {
            invitation.setRejectedAt(now);
        }
        RequestInvitation saved = invitationRepository.saveAndFlush(invitation);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("inviteeId", actor.id().toString());
        details.put("state", saved.getState().name());
        auditService.record(actor, request.getCompanyId(), request.getId(), auditAction,
                INVITATION_ENTITY, saved.getId(), null, null, null, details);
        return toView(saved, request, companyRepository.findById(request.getCompanyId()).orElse(null),
                userRepository.findById(saved.getGrantedBy()).orElse(null),
                userRepository.findById(saved.getUserId()).orElse(null));
    }

    @Transactional
    public RequestInvitationView revoke(UUID invitationId) {
        CurrentUser actor = currentUserProvider.current();
        RequestInvitation invitation = invitationRepository.findByIdForUpdate(invitationId)
                .orElseThrow(() -> ApiException.notFound("Приглашение не найдено"));
        Request request = requestRepository.findById(invitation.getRequestId())
                .orElseThrow(() -> ApiException.notFound("Приглашение не найдено"));
        if (!canManage(request, actor)) {
            denyManagement(request, invitation.getUserId(), actor, "Приглашение не найдено");
        }
        if (invitation.getState() != InvitationState.PENDING
                && invitation.getState() != InvitationState.ACCEPTED) {
            throw new ApiException(ErrorCode.INVITATION_NOT_ACTIVE,
                    "Приглашение уже нельзя отозвать: " + invitation.getState());
        }

        invitation.setState(InvitationState.REVOKED);
        invitation.setRevokedAt(OffsetDateTime.now(clock));
        RequestInvitation saved = invitationRepository.saveAndFlush(invitation);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("inviteeId", saved.getUserId().toString());
        details.put("state", saved.getState().name());
        auditService.record(actor, request.getCompanyId(), request.getId(),
                AuditAction.REQUEST_INVITATION_REVOKED, INVITATION_ENTITY, saved.getId(),
                null, null, null, details);
        return toView(saved, request, companyRepository.findById(request.getCompanyId()).orElse(null),
                userRepository.findById(saved.getGrantedBy()).orElse(null),
                userRepository.findById(saved.getUserId()).orElse(null));
    }

    private boolean isRecipient(RequestInvitation invitation, CurrentUser actor) {
        return invitation.getUserId().equals(actor.id());
    }

    /**
     * Владелец активной компании заявки или её автор с действующим правом от имени компании.
     * Активная роль должна принадлежать членству в этой компании; ADMIN и роль без членства
     * права приглашать не дают. Ошибки выбора активной роли намеренно пробрасываются.
     */
    private boolean canManage(Request request, CurrentUser actor) {
        Company company = companyRepository.findById(request.getCompanyId()).orElse(null);
        if (company == null || company.getStatus() != CompanyStatus.ACTIVE) {
            return false;
        }
        CurrentUser.Membership membership = actor.membership(request.getCompanyId()).orElse(null);
        if (membership == null || membership.roles().isEmpty()) {
            return false;
        }
        boolean owner = membership.roles().contains(Role.CLIENT_OWNER);
        boolean authorWithRight = request.getCreatedBy() != null
                && request.getCreatedBy().equals(actor.id())
                && (membership.roles().contains(Role.CLIENT_REQUESTER) || owner);
        if (!owner && !authorWithRight) {
            return false;
        }
        Role active = actor.effectiveActiveRole();
        return active.isClientRole() && membership.roles().contains(active);
    }

    private boolean canManageSafely(Request request, CurrentUser actor) {
        try {
            return canManage(request, actor);
        } catch (ApiException ex) {
            return false;
        }
    }

    /**
     * Отказ: тот, кто уже знает заявку или приглашение (адресат, видит заявку по роли или
     * принятому приглашению), получает 403; постороннему не раскрывается существование
     * объекта (404), попытка доступа к чужой заявке пишется в аудит.
     */
    private void denyManagement(Request request, UUID invitationUserId, CurrentUser actor,
                                String notFoundDetail) {
        boolean recipient = invitationUserId != null && invitationUserId.equals(actor.id());
        boolean formerAuthor = request.getCreatedBy() != null
                && request.getCreatedBy().equals(actor.id());
        boolean accepted = invitationRepository.existsByRequestIdAndUserIdAndState(
                request.getId(), actor.id(), InvitationState.ACCEPTED);
        if (!recipient && !formerAuthor && !accepted && !accessPolicy.hasRoleAccess(request, actor)) {
            auditService.recordDeniedAccess(actor, request.getCompanyId(), request.getId(),
                    "Пользователь не имеет права управлять приглашениями заявки");
            throw ApiException.notFound(notFoundDetail);
        }
        throw ApiException.accessDenied(
                "Недостаточно прав для управления приглашениями этой заявки");
    }

    private RequestInvitationView toView(RequestInvitation invitation) {
        Request request = requestRepository.findById(invitation.getRequestId())
                .orElseThrow(() -> ApiException.notFound("Приглашение не найдено"));
        Company company = companyRepository.findById(request.getCompanyId()).orElse(null);
        AppUser inviter = userRepository.findById(invitation.getGrantedBy()).orElse(null);
        AppUser invitee = userRepository.findById(invitation.getUserId()).orElse(null);
        return toView(invitation, request, company, inviter, invitee);
    }

    private static RequestInvitationView toView(RequestInvitation invitation, Request request,
                                                Company company, AppUser inviter, AppUser invitee) {
        return new RequestInvitationView()
                .id(invitation.getId())
                .requestId(request.getId())
                .requestNumber(request.getNumber())
                .companyId(request.getCompanyId())
                .companyName(company == null ? null : company.getName())
                .state(com.b2borderflow.core.api.model.InvitationState.valueOf(invitation.getState().name()))
                .accessRole(com.b2borderflow.core.api.model.InvitationAccessRole.valueOf(
                        invitation.getAccessRole().name()))
                .invitedBy(invitation.getGrantedBy())
                .invitedByName(inviter == null ? null : inviter.getFullName())
                .inviteeId(invitation.getUserId())
                .inviteeLogin(invitee == null ? null : invitee.getLogin())
                .inviteeName(invitee == null ? null : invitee.getFullName())
                .grantedAt(invitation.getGrantedAt())
                .acceptedAt(invitation.getAcceptedAt())
                .rejectedAt(invitation.getRejectedAt())
                .revokedAt(invitation.getRevokedAt());
    }
}
