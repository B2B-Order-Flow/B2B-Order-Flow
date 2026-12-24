package com.b2borderflow.core.company;

import com.b2borderflow.core.api.model.AddCompanyMemberRequest;
import com.b2borderflow.core.api.model.CompanyMemberList;
import com.b2borderflow.core.api.model.CompanyMemberView;
import com.b2borderflow.core.api.model.CompanyRole;
import com.b2borderflow.core.api.model.UpdateCompanyMemberRolesRequest;
import com.b2borderflow.core.api.support.ApiEnums;
import com.b2borderflow.core.audit.AuditAction;
import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.error.Violation;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import com.b2borderflow.core.user.AppUser;
import com.b2borderflow.core.user.AppUserRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Управление сотрудниками компании-клиента (docs/business/scenarios.md, SC-00;
 * docs/business/roles.md, 4.3 и 6.1). Каждое действие проверяет активную роль,
 * принадлежность компании, её статус и допустимость назначения ролей.
 */
@Service
public class CompanyMemberService {

    private static final String MEMBER_ENTITY = "COMPANY_MEMBER";

    private final CompanyRepository companyRepository;
    private final CompanyMembershipRepository membershipRepository;
    private final MembershipRoleRepository membershipRoleRepository;
    private final AppUserRepository userRepository;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final Clock clock;

    public CompanyMemberService(CompanyRepository companyRepository,
                                CompanyMembershipRepository membershipRepository,
                                MembershipRoleRepository membershipRoleRepository,
                                AppUserRepository userRepository,
                                CurrentUserProvider currentUserProvider,
                                AuditService auditService,
                                Clock clock) {
        this.companyRepository = companyRepository;
        this.membershipRepository = membershipRepository;
        this.membershipRoleRepository = membershipRoleRepository;
        this.userRepository = userRepository;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public CompanyMemberList list(UUID companyId) {
        CurrentUser actor = currentUserProvider.current();
        Role activeRole = actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_ADMIN);
        requireActiveCompany(actor, activeRole, companyId);

        List<CompanyMembership> memberships = membershipRepository
                .findByCompanyIdAndRemovedAtIsNullOrderByAddedAtAsc(companyId);
        Map<UUID, Set<Role>> rolesByMembership = rolesByMembership(memberships);
        Map<UUID, AppUser> users = memberships.isEmpty()
                ? Map.of()
                : userRepository.findAllById(memberships.stream()
                                .map(CompanyMembership::getUserId).toList()).stream()
                        .collect(Collectors.toMap(AppUser::getId, user -> user));

        List<CompanyMemberView> content = new ArrayList<>();
        for (CompanyMembership membership : memberships) {
            AppUser user = users.get(membership.getUserId());
            if (user == null) {
                continue;
            }
            content.add(toView(membership,
                    rolesByMembership.getOrDefault(membership.getId(), Set.of()), user));
        }
        return new CompanyMemberList().content(content);
    }

    @Transactional
    public CompanyMemberView add(UUID companyId, AddCompanyMemberRequest request) {
        CurrentUser actor = currentUserProvider.current();
        Role activeRole = actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_ADMIN);
        requireActiveCompany(actor, activeRole, companyId);

        List<Violation> violations = new ArrayList<>();
        String login = request.getLogin() == null ? "" : request.getLogin().trim();
        if (login.isEmpty()) {
            violations.add(new Violation("login", "REQUIRED", "Укажите логин сотрудника"));
        }
        Set<Role> requestedRoles = requestedRoles(request.getRoles(), violations);
        if (!violations.isEmpty()) {
            throw ApiException.validation("Проверьте данные добавляемого сотрудника", violations);
        }

        // Блокировка строки аккаунта сериализует добавления одного пользователя
        // в разные компании: второе увидит уже закоммиченное членство и получит 409.
        AppUser user = userRepository.findActiveByLoginForUpdate(login)
                .orElseThrow(() -> new ApiException(ErrorCode.USER_NOT_FOUND,
                        "Пользователь с таким логином не найден",
                        List.of(new Violation("login", "NOT_FOUND",
                                "Зарегистрированный пользователь с таким логином не найден"))));

        List<CompanyMembership> activeMemberships = membershipRepository
                .findByUserIdAndRemovedAtIsNullOrderByAddedAtAsc(user.getId());
        if (activeMemberships.stream().anyMatch(m -> m.getCompanyId().equals(companyId))) {
            throw new ApiException(ErrorCode.MEMBER_ALREADY_EXISTS,
                    "Пользователь уже состоит в этой компании");
        }
        if (!activeMemberships.isEmpty()) {
            throw new ApiException(ErrorCode.USER_ALREADY_IN_COMPANY,
                    "Пользователь уже состоит в другой компании");
        }

        assertRolesAssignable(activeRole, Set.of(), requestedRoles);

        CompanyMembership membership = new CompanyMembership();
        membership.setCompanyId(companyId);
        membership.setUserId(user.getId());
        membership.setAddedBy(actor.id());
        membership.setAddedAt(OffsetDateTime.now(clock));
        CompanyMembership saved = membershipRepository.saveAndFlush(membership);
        for (Role role : requestedRoles) {
            membershipRoleRepository.save(new MembershipRole(new MembershipRoleId(saved.getId(), role)));
        }
        membershipRoleRepository.flush();

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("login", user.getLogin());
        details.put("roles", roleNames(requestedRoles));
        auditService.record(actor, companyId, null, AuditAction.COMPANY_MEMBER_ADDED,
                MEMBER_ENTITY, user.getId(), null, null, null, details);

        return toView(saved, requestedRoles, user);
    }

    @Transactional
    public CompanyMemberView updateRoles(UUID companyId, UUID userId,
                                         UpdateCompanyMemberRolesRequest request) {
        CurrentUser actor = currentUserProvider.current();
        Role activeRole = actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_ADMIN);
        requireActiveCompany(actor, activeRole, companyId);

        List<Violation> violations = new ArrayList<>();
        Set<Role> requestedRoles = requestedRoles(request.getRoles(), violations);
        if (!violations.isEmpty()) {
            throw ApiException.validation("Проверьте роли сотрудника", violations);
        }

        CompanyMembership membership = requireMemberForUpdate(companyId, userId);
        Set<Role> currentRoles = rolesOf(membership.getId());
        assertRolesAssignable(activeRole, currentRoles, requestedRoles);

        AppUser user = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.notFound("Участник компании не найден"));
        if (currentRoles.equals(requestedRoles)) {
            return toView(membership, currentRoles, user);
        }

        for (MembershipRole membershipRole : membershipRoleRepository.findByIdMembershipId(membership.getId())) {
            if (!requestedRoles.contains(membershipRole.getId().getRole())) {
                membershipRoleRepository.delete(membershipRole);
            }
        }
        membershipRoleRepository.flush();
        for (Role role : requestedRoles) {
            if (!currentRoles.contains(role)) {
                membershipRoleRepository.save(new MembershipRole(new MembershipRoleId(membership.getId(), role)));
            }
        }
        membershipRoleRepository.flush();

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("login", user.getLogin());
        details.put("from", roleNames(currentRoles));
        details.put("to", roleNames(requestedRoles));
        auditService.record(actor, companyId, null, AuditAction.COMPANY_MEMBER_ROLES_CHANGED,
                MEMBER_ENTITY, userId, null, null, null, details);

        return toView(membership, requestedRoles, user);
    }

    @Transactional
    public void remove(UUID companyId, UUID userId) {
        CurrentUser actor = currentUserProvider.current();
        Role activeRole = actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_ADMIN);
        requireActiveCompany(actor, activeRole, companyId);

        CompanyMembership membership = requireMemberForUpdate(companyId, userId);
        Set<Role> currentRoles = rolesOf(membership.getId());
        if (currentRoles.contains(Role.CLIENT_OWNER)) {
            if (activeRole == Role.CLIENT_ADMIN) {
                throw new ApiException(ErrorCode.ROLE_NOT_ASSIGNABLE,
                        "Администратор компании не может удалить владельца");
            }
            throw new ApiException(ErrorCode.LAST_OWNER_REQUIRED,
                    "Нельзя удалить владельца компании: передача владения не поддерживается");
        }

        membership.setRemovedAt(OffsetDateTime.now(clock));
        membershipRepository.save(membership);

        Map<String, Object> details = new LinkedHashMap<>();
        userRepository.findById(userId).ifPresent(user -> details.put("login", user.getLogin()));
        details.put("roles", roleNames(currentRoles));
        auditService.record(actor, companyId, null, AuditAction.COMPANY_MEMBER_REMOVED,
                MEMBER_ENTITY, userId, null, null, null, details);
    }

    /**
     * Активная роль должна относиться к этой компании, а компания — быть подтверждённой.
     * Чужая компания не раскрывается: ответ тот же, что для несуществующей.
     */
    private void requireActiveCompany(CurrentUser actor, Role activeRole, UUID companyId) {
        boolean hasRoleInCompany = actor.membership(companyId)
                .map(membership -> membership.roles().contains(activeRole))
                .orElse(false);
        if (!hasRoleInCompany) {
            throw ApiException.notFound("Компания не найдена");
        }
        Company company = companyRepository.findById(companyId)
                .orElseThrow(() -> ApiException.notFound("Компания не найдена"));
        if (company.getStatus() != CompanyStatus.ACTIVE) {
            throw new ApiException(ErrorCode.COMPANY_NOT_CONFIRMED,
                    "Управление сотрудниками доступно только активной компании");
        }
    }

    /**
     * Блокирует активное членство до конца транзакции, чтобы параллельные PUT ролей
     * и удаление выполнялись последовательно и не оставляли объединение ролей.
     */
    private CompanyMembership requireMemberForUpdate(UUID companyId, UUID userId) {
        return membershipRepository.findActiveForUpdate(companyId, userId)
                .orElseThrow(() -> ApiException.notFound("Участник компании не найден"));
    }

    /**
     * Проверяет допустимость назначения ролей: администратор не трогает владельца,
     * роль владельца остаётся единственной и не может быть снята.
     */
    private static void assertRolesAssignable(Role activeRole, Set<Role> currentRoles,
                                              Set<Role> requestedRoles) {
        boolean targetIsOwner = currentRoles.contains(Role.CLIENT_OWNER);
        boolean assignsOwner = requestedRoles.contains(Role.CLIENT_OWNER);
        if (activeRole == Role.CLIENT_ADMIN) {
            if (targetIsOwner || assignsOwner) {
                throw new ApiException(ErrorCode.ROLE_NOT_ASSIGNABLE,
                        "Администратор компании не может назначать роль владельца "
                                + "и менять роли владельца");
            }
            return;
        }
        if (assignsOwner && !targetIsOwner) {
            throw new ApiException(ErrorCode.OWNER_ALREADY_EXISTS,
                    "У компании уже есть владелец: роль CLIENT_OWNER назначается один раз");
        }
        if (targetIsOwner && !assignsOwner) {
            throw new ApiException(ErrorCode.LAST_OWNER_REQUIRED,
                    "Нельзя снять роль CLIENT_OWNER с владельца компании");
        }
    }

    private static Set<Role> requestedRoles(List<CompanyRole> apiRoles, List<Violation> violations) {
        Set<Role> result = EnumSet.noneOf(Role.class);
        if (apiRoles == null || apiRoles.isEmpty()) {
            violations.add(new Violation("roles", "REQUIRED", "Назначьте хотя бы одну роль компании"));
            return result;
        }
        for (CompanyRole apiRole : apiRoles) {
            if (apiRole == null) {
                violations.add(new Violation("roles", "INVALID", "Роль не указана"));
                continue;
            }
            Role role = Role.valueOf(apiRole.getValue());
            if (!role.isClientRole()) {
                violations.add(new Violation("roles", "INVALID",
                        "Роль " + role + " не является ролью компании"));
                continue;
            }
            if (!result.add(role)) {
                violations.add(new Violation("roles", "DUPLICATE",
                        "Роль " + role + " указана повторно"));
            }
        }
        return result;
    }

    private Map<UUID, Set<Role>> rolesByMembership(List<CompanyMembership> memberships) {
        if (memberships.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Set<Role>> result = new HashMap<>();
        List<UUID> membershipIds = memberships.stream().map(CompanyMembership::getId).toList();
        for (MembershipRole membershipRole : membershipRoleRepository.findByIdMembershipIdIn(membershipIds)) {
            result.computeIfAbsent(membershipRole.getId().getMembershipId(),
                            key -> EnumSet.noneOf(Role.class))
                    .add(membershipRole.getId().getRole());
        }
        return result;
    }

    private Set<Role> rolesOf(UUID membershipId) {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (MembershipRole membershipRole : membershipRoleRepository.findByIdMembershipId(membershipId)) {
            roles.add(membershipRole.getId().getRole());
        }
        return roles;
    }

    private static List<String> roleNames(Set<Role> roles) {
        return roles.stream().map(Enum::name).toList();
    }

    private static CompanyMemberView toView(CompanyMembership membership, Set<Role> roles, AppUser user) {
        return new CompanyMemberView()
                .userId(user.getId())
                .login(user.getLogin())
                .fullName(user.getFullName())
                .roles(roles.stream().map(ApiEnums::companyRole).toList())
                .addedAt(membership.getAddedAt());
    }
}
