package com.b2borderflow.core.company;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.AbstractIntegrationTest;
import com.b2borderflow.core.user.AppUser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** SC-00 (шаги 4–6) и EC-17: управление сотрудниками компании. */
class CompanyMemberIntegrationTest extends AbstractIntegrationTest {

    /** Валидный ИНН для регистрации новой компании через API. */
    private static final String REGISTRATION_INN = "770112345127";

    private static String membersPath(UUID companyId) {
        return "/internal/v1/companies/" + companyId + "/members";
    }

    private static String memberPath(UUID companyId, UUID userId) {
        return membersPath(companyId) + "/" + userId;
    }

    private static String rolesPath(UUID companyId, UUID userId) {
        return memberPath(companyId, userId) + "/roles";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> members(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("content");
    }

    @Test
    void ownerAndAdminManageMembersAndRemovalRevokesAccess() {
        AppUser owner = createUser("tatyana", "Татьяна Морозова");
        Company company = createCompany("АО «Агрохолдинг Заря»", "7701234567",
                CompanyStatus.ACTIVE, owner);
        AppUser oleg = createUser("oleg", "Олег Никитин");
        AppUser irina = createUser("irina", "Ирина Павлова");
        String ownerToken = login("tatyana");

        ApiResponse initial = get(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER);
        assertThat(initial.status()).isEqualTo(200);
        List<Map<String, Object>> initialMembers = members(initial);
        assertThat(initialMembers).hasSize(1);
        assertThat(initialMembers.get(0))
                .containsEntry("userId", owner.getId().toString())
                .containsEntry("login", "tatyana")
                .containsEntry("fullName", "Татьяна Морозова")
                .containsEntry("roles", List.of("CLIENT_OWNER"));
        assertThat(initialMembers.get(0).get("addedAt")).isNotNull();

        ApiResponse addedOleg = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "  OLEG  ", "roles", List.of("CLIENT_ADMIN")));
        assertThat(addedOleg.status()).isEqualTo(201);
        assertThat(addedOleg.body())
                .containsEntry("userId", oleg.getId().toString())
                .containsEntry("login", "oleg")
                .containsEntry("fullName", "Олег Никитин")
                .containsEntry("roles", List.of("CLIENT_ADMIN"));
        assertThat(addedOleg.body().get("addedAt")).isNotNull();

        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ? and user_id = ? "
                        + "and removed_at is null and added_by = ?",
                Integer.class, company.getId(), oleg.getId(), owner.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where action = 'COMPANY_MEMBER_ADDED' "
                        + "and entity_id = ? and actor_id = ? and company_id = ?",
                Integer.class, oleg.getId(), owner.getId(), company.getId())).isEqualTo(1);

        String olegToken = login("oleg");
        ApiResponse listByAdmin = get(membersPath(company.getId()), olegToken, Role.CLIENT_ADMIN);
        assertThat(listByAdmin.status()).isEqualTo(200);
        assertThat(members(listByAdmin)).hasSize(2);

        ApiResponse adminAssignsOwner = post(membersPath(company.getId()), olegToken, Role.CLIENT_ADMIN,
                Map.of("login", "irina", "roles", List.of("CLIENT_OWNER")));
        assertThat(adminAssignsOwner.status()).isEqualTo(403);
        assertThat(adminAssignsOwner.body().get("code")).isEqualTo("ROLE_NOT_ASSIGNABLE");
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ? and user_id = ?",
                Integer.class, company.getId(), irina.getId())).isZero();

        ApiResponse addedIrina = post(membersPath(company.getId()), olegToken, Role.CLIENT_ADMIN,
                Map.of("login", "irina", "roles", List.of("CLIENT_REQUESTER")));
        assertThat(addedIrina.status()).isEqualTo(201);
        assertThat(addedIrina.body().get("roles")).isEqualTo(List.of("CLIENT_REQUESTER"));

        String irinaToken = login("irina");
        ApiResponse requestsByIrina = get("/internal/v1/requests", irinaToken, Role.CLIENT_REQUESTER);
        assertThat(requestsByIrina.status()).isEqualTo(200);
        ApiResponse draft = post("/internal/v1/requests", irinaToken, Role.CLIENT_REQUESTER,
                requestPayload());
        assertThat(draft.status()).isEqualTo(201);
        UUID requestId = UUID.fromString((String) draft.body().get("id"));

        ApiResponse changed = put(rolesPath(company.getId(), irina.getId()), olegToken, Role.CLIENT_ADMIN,
                Map.of("roles", List.of("CLIENT_REQUESTER", "CLIENT_ADMIN")));
        assertThat(changed.status()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<String> changedRoles = (List<String>) changed.body().get("roles");
        assertThat(changedRoles).containsExactlyInAnyOrder("CLIENT_ADMIN", "CLIENT_REQUESTER");
        assertThat(jdbc.queryForList(
                "select mr.role from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.company_id = ? and cm.user_id = ? and cm.removed_at is null",
                String.class, company.getId(), irina.getId()))
                .containsExactlyInAnyOrder("CLIENT_ADMIN", "CLIENT_REQUESTER");
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where action = 'COMPANY_MEMBER_ROLES_CHANGED' "
                        + "and entity_id = ? and actor_id = ?",
                Integer.class, irina.getId(), oleg.getId())).isEqualTo(1);

        ApiResponse forbiddenOwnerRole = put(rolesPath(company.getId(), irina.getId()),
                olegToken, Role.CLIENT_ADMIN, Map.of("roles", List.of("CLIENT_OWNER")));
        assertThat(forbiddenOwnerRole.status()).isEqualTo(403);
        assertThat(forbiddenOwnerRole.body().get("code")).isEqualTo("ROLE_NOT_ASSIGNABLE");
        assertThat(jdbc.queryForList(
                "select mr.role from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.company_id = ? and cm.user_id = ? and cm.removed_at is null",
                String.class, company.getId(), irina.getId()))
                .containsExactlyInAnyOrder("CLIENT_ADMIN", "CLIENT_REQUESTER");

        ApiResponse forbiddenOwnerChange = put(rolesPath(company.getId(), owner.getId()),
                olegToken, Role.CLIENT_ADMIN, Map.of("roles", List.of("CLIENT_REQUESTER")));
        assertThat(forbiddenOwnerChange.status()).isEqualTo(403);
        assertThat(forbiddenOwnerChange.body().get("code")).isEqualTo("ROLE_NOT_ASSIGNABLE");

        ApiResponse forbiddenOwnerRemoval = delete(memberPath(company.getId(), owner.getId()),
                olegToken, Role.CLIENT_ADMIN);
        assertThat(forbiddenOwnerRemoval.status()).isEqualTo(403);
        assertThat(forbiddenOwnerRemoval.body().get("code")).isEqualTo("ROLE_NOT_ASSIGNABLE");
        assertThat(jdbc.queryForObject(
                "select count(*) from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.company_id = ? and mr.role = 'CLIENT_OWNER' and cm.removed_at is null",
                Integer.class, company.getId())).isEqualTo(1);

        // после смены ролей права берутся из БД, а не из исходного токена
        ApiResponse irinaAsAdmin = get(membersPath(company.getId()), irinaToken, Role.CLIENT_ADMIN);
        assertThat(irinaAsAdmin.status()).isEqualTo(200);
        assertThat(members(irinaAsAdmin)).hasSize(3);

        // удаление закрывает доступ по членству, но сохраняет историю и заявки
        ApiResponse removed = delete(memberPath(company.getId(), irina.getId()),
                ownerToken, Role.CLIENT_OWNER);
        assertThat(removed.status()).isEqualTo(204);
        assertThat(removed.body()).isEmpty();
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ? and user_id = ? "
                        + "and removed_at is not null",
                Integer.class, company.getId(), irina.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.company_id = ? and cm.user_id = ?",
                Integer.class, company.getId(), irina.getId())).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where action = 'COMPANY_MEMBER_REMOVED' "
                        + "and entity_id = ? and actor_id = ?",
                Integer.class, irina.getId(), owner.getId())).isEqualTo(1);

        ApiResponse afterRemoval = get("/internal/v1/requests", irinaToken, Role.CLIENT_REQUESTER);
        assertThat(afterRemoval.status()).isEqualTo(403);
        assertThat(afterRemoval.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");

        ApiResponse afterRemovalWithoutActiveRole = get("/internal/v1/requests", irinaToken, null);
        assertThat(afterRemovalWithoutActiveRole.status()).isEqualTo(403);
        assertThat(afterRemovalWithoutActiveRole.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");

        ApiResponse afterRemovalAdmin = get(membersPath(company.getId()), irinaToken, Role.CLIENT_ADMIN);
        assertThat(afterRemovalAdmin.status()).isEqualTo(403);
        assertThat(afterRemovalAdmin.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");

        ApiResponse profile = get("/internal/v1/me", irinaToken, null);
        assertThat(profile.status()).isEqualTo(200);
        assertThat((List<?>) profile.body().get("companyRoles")).isEmpty();
        assertThat((List<?>) profile.body().get("companies")).isEmpty();

        // /me — операция без активной роли: устаревший X-Active-Role не мешает перечитать профиль
        for (Role staleRole : List.of(Role.CLIENT_REQUESTER, Role.CLIENT_ADMIN)) {
            ApiResponse profileWithStaleRole = get("/internal/v1/me", irinaToken, staleRole);
            assertThat(profileWithStaleRole.status()).isEqualTo(200);
            assertThat((List<?>) profileWithStaleRole.body().get("companyRoles")).isEmpty();
            assertThat((List<?>) profileWithStaleRole.body().get("companies")).isEmpty();
        }

        ApiResponse stillAvailable = get("/internal/v1/requests/" + requestId, ownerToken, Role.CLIENT_OWNER);
        assertThat(stillAvailable.status()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where request_id = ? and actor_id = ? and action = 'REQUEST_CREATED'",
                Integer.class, requestId, irina.getId())).isEqualTo(1);

        ApiResponse listAfterRemoval = get(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER);
        assertThat(members(listAfterRemoval)).extracting(row -> row.get("login"))
                .containsExactly("tatyana", "oleg");
    }

    @Test
    void ownerInvariantsPreventSecondOwnerAndOwnerRemoval() {
        AppUser owner = createUser("owner", "Владелец");
        Company company = createCompany("ООО «Вектор»", "7811001128", CompanyStatus.ACTIVE, owner);
        AppUser candidate = createUser("candidate", "Кандидат");
        String ownerToken = login("owner");

        ApiResponse secondOwner = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "candidate", "roles", List.of("CLIENT_OWNER")));
        assertThat(secondOwner.status()).isEqualTo(409);
        assertThat(secondOwner.body().get("code")).isEqualTo("OWNER_ALREADY_EXISTS");
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ? and user_id = ?",
                Integer.class, company.getId(), candidate.getId())).isZero();

        ApiResponse added = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "candidate", "roles", List.of("CLIENT_ADMIN")));
        assertThat(added.status()).isEqualTo(201);

        ApiResponse promote = put(rolesPath(company.getId(), candidate.getId()), ownerToken,
                Role.CLIENT_OWNER, Map.of("roles", List.of("CLIENT_OWNER")));
        assertThat(promote.status()).isEqualTo(409);
        assertThat(promote.body().get("code")).isEqualTo("OWNER_ALREADY_EXISTS");

        ApiResponse demoteSelf = put(rolesPath(company.getId(), owner.getId()), ownerToken,
                Role.CLIENT_OWNER, Map.of("roles", List.of("CLIENT_REQUESTER")));
        assertThat(demoteSelf.status()).isEqualTo(409);
        assertThat(demoteSelf.body().get("code")).isEqualTo("LAST_OWNER_REQUIRED");

        ApiResponse deleteSelf = delete(memberPath(company.getId(), owner.getId()),
                ownerToken, Role.CLIENT_OWNER);
        assertThat(deleteSelf.status()).isEqualTo(409);
        assertThat(deleteSelf.body().get("code")).isEqualTo("LAST_OWNER_REQUIRED");

        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ? and user_id = ? "
                        + "and removed_at is null",
                Integer.class, company.getId(), owner.getId())).isEqualTo(1);

        // владелец может добавить себе другую роль, но роль владельца остаётся
        ApiResponse addOwnAdmin = put(rolesPath(company.getId(), owner.getId()), ownerToken,
                Role.CLIENT_OWNER, Map.of("roles", List.of("CLIENT_OWNER", "CLIENT_ADMIN")));
        assertThat(addOwnAdmin.status()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<String> ownerRoles = (List<String>) addOwnAdmin.body().get("roles");
        assertThat(ownerRoles).containsExactlyInAnyOrder("CLIENT_OWNER", "CLIENT_ADMIN");

        // активная роль администратора не даёт трогать владельца, даже если это тот же пользователь
        ApiResponse asAdminRemoveOwner = delete(memberPath(company.getId(), owner.getId()),
                ownerToken, Role.CLIENT_ADMIN);
        assertThat(asAdminRemoveOwner.status()).isEqualTo(403);
        assertThat(asAdminRemoveOwner.body().get("code")).isEqualTo("ROLE_NOT_ASSIGNABLE");

        ApiResponse asAdminDemoteOwner = put(rolesPath(company.getId(), owner.getId()),
                ownerToken, Role.CLIENT_ADMIN, Map.of("roles", List.of("CLIENT_REQUESTER")));
        assertThat(asAdminDemoteOwner.status()).isEqualTo(403);
        assertThat(asAdminDemoteOwner.body().get("code")).isEqualTo("ROLE_NOT_ASSIGNABLE");
        assertThat(jdbc.queryForObject(
                "select count(*) from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.company_id = ? and cm.user_id = ? and mr.role = 'CLIENT_OWNER'",
                Integer.class, company.getId(), owner.getId())).isEqualTo(1);
    }

    @Test
    void foreignCompanyAndOtherRolesAreDenied() {
        AppUser ownerA = createUser("owner.a", "Владелец А");
        Company companyA = createCompany("ООО «Альфа»", "7701234567", CompanyStatus.ACTIVE, ownerA);
        AppUser ownerB = createUser("owner.b", "Владелец Б");
        Company companyB = createCompany("ООО «Бета»", "7801234567", CompanyStatus.ACTIVE, ownerB);
        AppUser requester = createUser("requester", "Инициатор");
        createUser("coordinator", "Координатор", Role.COORDINATOR);
        createUser("sysadmin", "Администратор", Role.ADMIN);
        String ownerAToken = login("owner.a");
        String ownerBToken = login("owner.b");
        String requesterToken = login("requester");

        ApiResponse added = post(membersPath(companyA.getId()), ownerAToken, Role.CLIENT_OWNER,
                Map.of("login", "requester", "roles", List.of("CLIENT_REQUESTER")));
        assertThat(added.status()).isEqualTo(201);
        UUID requesterId = requester.getId();

        // инициатор — участник компании, но не управляет сотрудниками
        assertThat(get(membersPath(companyA.getId()), requesterToken, Role.CLIENT_REQUESTER).status())
                .isEqualTo(403);
        assertThat(post(membersPath(companyA.getId()), requesterToken, Role.CLIENT_REQUESTER,
                Map.of("login", "owner.b", "roles", List.of("CLIENT_ADMIN"))).status()).isEqualTo(403);
        assertThat(put(rolesPath(companyA.getId(), ownerA.getId()), requesterToken,
                Role.CLIENT_REQUESTER, Map.of("roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(403);
        assertThat(delete(memberPath(companyA.getId(), ownerA.getId()), requesterToken,
                Role.CLIENT_REQUESTER).status()).isEqualTo(403);
        ApiResponse denied = get(membersPath(companyA.getId()), requesterToken, Role.CLIENT_REQUESTER);
        assertThat(denied.body().get("code")).isEqualTo("ACCESS_DENIED");

        // роли оператора и системный администратор не управляют клиентскими сотрудниками
        for (String loginName : List.of("coordinator", "sysadmin")) {
            String token = login(loginName);
            Role role = loginName.equals("coordinator") ? Role.COORDINATOR : Role.ADMIN;
            ApiResponse response = get(membersPath(companyA.getId()), token, role);
            assertThat(response.status()).isEqualTo(403);
            assertThat(response.body().get("code")).isEqualTo("ACCESS_DENIED");
        }

        // чужая компания не раскрывается: 404 на всех операциях
        assertThat(get(membersPath(companyA.getId()), ownerBToken, Role.CLIENT_OWNER).status()).isEqualTo(404);
        assertThat(post(membersPath(companyA.getId()), ownerBToken, Role.CLIENT_OWNER,
                Map.of("login", "requester", "roles", List.of("CLIENT_ADMIN"))).status()).isEqualTo(404);
        assertThat(put(rolesPath(companyA.getId(), requesterId), ownerBToken, Role.CLIENT_OWNER,
                Map.of("roles", List.of("CLIENT_OWNER"))).status()).isEqualTo(404);
        assertThat(delete(memberPath(companyA.getId(), requesterId), ownerBToken,
                Role.CLIENT_OWNER).status()).isEqualTo(404);
        assertThat(get(membersPath(UUID.randomUUID()), ownerBToken, Role.CLIENT_OWNER).status())
                .isEqualTo(404);
        assertThat(get(membersPath(companyB.getId()), ownerAToken, Role.CLIENT_OWNER).status())
                .isEqualTo(404);

        assertThat(jdbc.queryForObject(
                "select count(*) from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.company_id = ? and cm.user_id = ?",
                Integer.class, companyA.getId(), requesterId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ?",
                Integer.class, companyA.getId())).isEqualTo(2);

        // несуществующий активный участник — 404
        assertThat(put(rolesPath(companyA.getId(), UUID.randomUUID()), ownerAToken, Role.CLIENT_OWNER,
                Map.of("roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(404);
        assertThat(delete(memberPath(companyA.getId(), UUID.randomUUID()), ownerAToken,
                Role.CLIENT_OWNER).status()).isEqualTo(404);

        // при нескольких ролях нужна активная роль; роль без права — 403
        ApiResponse addedRequesterRoleToOwner = put(rolesPath(companyA.getId(), ownerA.getId()),
                ownerAToken, Role.CLIENT_OWNER,
                Map.of("roles", List.of("CLIENT_OWNER", "CLIENT_REQUESTER")));
        assertThat(addedRequesterRoleToOwner.status()).isEqualTo(200);
        ApiResponse noActiveRole = get(membersPath(companyA.getId()), ownerAToken, null);
        assertThat(noActiveRole.status()).isEqualTo(422);
        assertThat(noActiveRole.body().get("code")).isEqualTo("ACTIVE_ROLE_REQUIRED");
        ApiResponse requesterActiveRole = get(membersPath(companyA.getId()), ownerAToken,
                Role.CLIENT_REQUESTER);
        assertThat(requesterActiveRole.status()).isEqualTo(403);
        assertThat(requesterActiveRole.body().get("code")).isEqualTo("ACCESS_DENIED");
        ApiResponse ownerActiveRole = get(membersPath(companyA.getId()), ownerAToken, Role.CLIENT_OWNER);
        assertThat(ownerActiveRole.status()).isEqualTo(200);
        ApiResponse foreignActiveRole = get(membersPath(companyA.getId()), ownerAToken, Role.ADMIN);
        assertThat(foreignActiveRole.status()).isEqualTo(403);
        assertThat(foreignActiveRole.body().get("code")).isEqualTo("ACCESS_DENIED");
    }

    @Test
    void membershipOperationsValidateInputAndCompanyStatus() {
        AppUser owner = createUser("owner", "Владелец");
        Company company = createCompany("ООО «Гамма»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser inactive = createUser("inactive", "Неактивный");
        inactive.setActive(false);
        userRepository.saveAndFlush(inactive);
        AppUser otherOwner = createUser("other.owner", "Другой владелец");
        createCompany("ООО «Другая»", "7801234567", CompanyStatus.ACTIVE, otherOwner);
        String ownerToken = login("owner");

        ApiResponse unknownLogin = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "ghost", "roles", List.of("CLIENT_REQUESTER")));
        assertThat(unknownLogin.status()).isEqualTo(422);
        assertThat(unknownLogin.body().get("code")).isEqualTo("USER_NOT_FOUND");
        assertThat(violations(unknownLogin))
                .anySatisfy(v -> assertThat(v).containsEntry("field", "login")
                        .containsEntry("code", "NOT_FOUND"));

        ApiResponse inactiveLogin = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "inactive", "roles", List.of("CLIENT_REQUESTER")));
        assertThat(inactiveLogin.status()).isEqualTo(422);
        assertThat(inactiveLogin.body().get("code")).isEqualTo("USER_NOT_FOUND");

        ApiResponse blankLogin = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "   ", "roles", List.of("CLIENT_REQUESTER")));
        assertThat(blankLogin.status()).isEqualTo(422);
        assertThat(blankLogin.body().get("code")).isEqualTo("VALIDATION_FAILED");
        assertThat(violations(blankLogin))
                .anySatisfy(v -> assertThat(v).containsEntry("field", "login"));

        ApiResponse emptyRoles = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "other.owner", "roles", List.of()));
        assertThat(emptyRoles.status()).isEqualTo(422);
        assertThat(emptyRoles.body().get("code")).isEqualTo("VALIDATION_FAILED");

        ApiResponse notClientRole = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "other.owner", "roles", List.of("SALES_MANAGER")));
        assertThat(notClientRole.status()).isIn(400, 422);

        ApiResponse otherCompany = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "other.owner", "roles", List.of("CLIENT_REQUESTER")));
        assertThat(otherCompany.status()).isEqualTo(409);
        assertThat(otherCompany.body().get("code")).isEqualTo("USER_ALREADY_IN_COMPANY");

        AppUser colleague = createUser("colleague", "Коллега");
        ApiResponse duplicateRoles = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "colleague",
                        "roles", List.of("CLIENT_ADMIN", "CLIENT_ADMIN")));
        assertThat(duplicateRoles.status()).isEqualTo(422);
        assertThat(duplicateRoles.body().get("code")).isEqualTo("VALIDATION_FAILED");
        assertThat(violations(duplicateRoles))
                .anySatisfy(violation -> assertThat(violation)
                        .containsEntry("field", "roles")
                        .containsEntry("code", "DUPLICATE"));
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ? and user_id = ?",
                Integer.class, company.getId(), colleague.getId())).isZero();
        ApiResponse added = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "colleague", "roles", List.of("CLIENT_REQUESTER")));
        assertThat(added.status()).isEqualTo(201);
        ApiResponse duplicate = post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "COLLEAGUE", "roles", List.of("CLIENT_ADMIN")));
        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.body().get("code")).isEqualTo("MEMBER_ALREADY_EXISTS");

        ApiResponse emptyRoleUpdate = put(rolesPath(company.getId(), colleague.getId()), ownerToken,
                Role.CLIENT_OWNER, Map.of("roles", List.of()));
        assertThat(emptyRoleUpdate.status()).isEqualTo(422);
        assertThat(emptyRoleUpdate.body().get("code")).isEqualTo("VALIDATION_FAILED");

        ApiResponse duplicateRoleUpdate = put(rolesPath(company.getId(), colleague.getId()), ownerToken,
                Role.CLIENT_OWNER, Map.of("roles", List.of("CLIENT_ADMIN", "CLIENT_ADMIN")));
        assertThat(duplicateRoleUpdate.status()).isEqualTo(422);
        assertThat(duplicateRoleUpdate.body().get("code")).isEqualTo("VALIDATION_FAILED");
        assertThat(violations(duplicateRoleUpdate))
                .anySatisfy(violation -> assertThat(violation)
                        .containsEntry("field", "roles")
                        .containsEntry("code", "DUPLICATE"));
        assertThat(jdbc.queryForList(
                "select mr.role from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.company_id = ? and cm.user_id = ? and cm.removed_at is null",
                String.class, company.getId(), colleague.getId())).containsExactly("CLIENT_REQUESTER");

        ApiResponse malformedId = get("/internal/v1/companies/not-a-uuid/members", ownerToken,
                Role.CLIENT_OWNER);
        assertThat(malformedId.status()).isEqualTo(400);
        assertThat(malformedId.body().get("code")).isEqualTo("MALFORMED_REQUEST");

        // удалённого участника нельзя снова снять или менять ему роли
        ApiResponse removed = delete(memberPath(company.getId(), colleague.getId()),
                ownerToken, Role.CLIENT_OWNER);
        assertThat(removed.status()).isEqualTo(204);
        ApiResponse updateRemoved = put(rolesPath(company.getId(), colleague.getId()), ownerToken,
                Role.CLIENT_OWNER, Map.of("roles", List.of("CLIENT_ADMIN")));
        assertThat(updateRemoved.status()).isEqualTo(404);
        assertThat(updateRemoved.body().get("code")).isEqualTo("NOT_FOUND");
        ApiResponse deleteRemoved = delete(memberPath(company.getId(), colleague.getId()),
                ownerToken, Role.CLIENT_OWNER);
        assertThat(deleteRemoved.status()).isEqualTo(404);
        assertThat(deleteRemoved.body().get("code")).isEqualTo("NOT_FOUND");

        // неподтверждённая компания: состав не меняется ни на одной операции
        AppUser pendingOwner = createUser("pending.owner", "Ожидающий владелец");
        Company pending = createCompany("ООО «В ожидании»", "7901234567", CompanyStatus.PENDING,
                pendingOwner);
        AppUser newcomer = createUser("newcomer", "Новичок");
        String pendingToken = login("pending.owner");

        ApiResponse pendingList = get(membersPath(pending.getId()), pendingToken, Role.CLIENT_OWNER);
        assertThat(pendingList.status()).isEqualTo(422);
        assertThat(pendingList.body().get("code")).isEqualTo("COMPANY_NOT_CONFIRMED");
        ApiResponse pendingAdd = post(membersPath(pending.getId()), pendingToken, Role.CLIENT_OWNER,
                Map.of("login", "newcomer", "roles", List.of("CLIENT_REQUESTER")));
        assertThat(pendingAdd.status()).isEqualTo(422);
        assertThat(pendingAdd.body().get("code")).isEqualTo("COMPANY_NOT_CONFIRMED");
        ApiResponse pendingUpdate = put(rolesPath(pending.getId(), pendingOwner.getId()),
                pendingToken, Role.CLIENT_OWNER, Map.of("roles", List.of("CLIENT_REQUESTER")));
        assertThat(pendingUpdate.status()).isEqualTo(422);
        assertThat(pendingUpdate.body().get("code")).isEqualTo("COMPANY_NOT_CONFIRMED");
        ApiResponse pendingDelete = delete(memberPath(pending.getId(), pendingOwner.getId()),
                pendingToken, Role.CLIENT_OWNER);
        assertThat(pendingDelete.status()).isEqualTo(422);
        assertThat(pendingDelete.body().get("code")).isEqualTo("COMPANY_NOT_CONFIRMED");

        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ? and user_id = ?",
                Integer.class, pending.getId(), newcomer.getId())).isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where company_id = ? and removed_at is null",
                Integer.class, pending.getId())).isEqualTo(1);
    }

    @Test
    void roleChangeAffectsNextRequestWithoutNewToken() {
        AppUser owner = createUser("owner", "Владелец");
        Company company = createCompany("ООО «Дельта»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser ivan = createUser("ivan", "Иван");
        AppUser sofia = createUser("sofia", "София");
        String ownerToken = login("owner");

        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "ivan", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "sofia", "roles", List.of("CLIENT_ADMIN"))).status()).isEqualTo(201);

        String ivanToken = login("ivan");
        ApiResponse requesterCannotList = get(membersPath(company.getId()), ivanToken,
                Role.CLIENT_REQUESTER);
        assertThat(requesterCannotList.status()).isEqualTo(403);
        assertThat(requesterCannotList.body().get("code")).isEqualTo("ACCESS_DENIED");

        assertThat(put(rolesPath(company.getId(), ivan.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("roles", List.of("CLIENT_ADMIN"))).status()).isEqualTo(200);
        ApiResponse newlyAdmin = get(membersPath(company.getId()), ivanToken, Role.CLIENT_ADMIN);
        assertThat(newlyAdmin.status()).isEqualTo(200);
        ApiResponse meWithStaleRequester = get("/internal/v1/me", ivanToken, Role.CLIENT_REQUESTER);
        assertThat(meWithStaleRequester.status()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<String> rolesAfterPromotion = (List<String>) meWithStaleRequester.body().get("companyRoles");
        assertThat(rolesAfterPromotion).containsExactly("CLIENT_ADMIN");

        assertThat(put(rolesPath(company.getId(), ivan.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(200);
        ApiResponse adminRoleRemoved = get(membersPath(company.getId()), ivanToken, Role.CLIENT_ADMIN);
        assertThat(adminRoleRemoved.status()).isEqualTo(403);
        assertThat(adminRoleRemoved.body().get("code")).isEqualTo("ACCESS_DENIED");
        ApiResponse meWithStaleAdmin = get("/internal/v1/me", ivanToken, Role.CLIENT_ADMIN);
        assertThat(meWithStaleAdmin.status()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<String> rolesAfterDemotion = (List<String>) meWithStaleAdmin.body().get("companyRoles");
        assertThat(rolesAfterDemotion).containsExactly("CLIENT_REQUESTER");

        // администратор может сменить собственные роли; это не отзыв членства
        String sofiaToken = login("sofia");
        ApiResponse selfChange = put(rolesPath(company.getId(), sofia.getId()), sofiaToken,
                Role.CLIENT_ADMIN, Map.of("roles", List.of("CLIENT_REQUESTER")));
        assertThat(selfChange.status()).isEqualTo(200);
        ApiResponse formerAdmin = get(membersPath(company.getId()), sofiaToken, Role.CLIENT_ADMIN);
        assertThat(formerAdmin.status()).isEqualTo(403);
        assertThat(formerAdmin.body().get("code")).isEqualTo("ACCESS_DENIED");
        ApiResponse meWithStaleAdminForSofia = get("/internal/v1/me", sofiaToken, Role.CLIENT_ADMIN);
        assertThat(meWithStaleAdminForSofia.status()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<String> sofiaRoles = (List<String>) meWithStaleAdminForSofia.body().get("companyRoles");
        assertThat(sofiaRoles).containsExactly("CLIENT_REQUESTER");
    }

    @Test
    void concurrentAddToTwoCompaniesLeavesSingleActiveMembership() throws Exception {
        for (int round = 0; round < 3; round++) {
            AppUser ownerA = createUser("owner.a" + round, "Владелец А " + round);
            Company companyA = createCompany("ООО «Альфа " + round + "»", "770123456" + round,
                    CompanyStatus.ACTIVE, ownerA);
            AppUser ownerB = createUser("owner.b" + round, "Владелец Б " + round);
            Company companyB = createCompany("ООО «Бета " + round + "»", "780123456" + round,
                    CompanyStatus.ACTIVE, ownerB);
            String login = "target" + round;
            AppUser target = createUser(login, "Новый сотрудник " + round);
            String tokenA = login("owner.a" + round);
            String tokenB = login("owner.b" + round);

            List<Callable<ApiResponse>> calls = List.of(
                    () -> post(membersPath(companyA.getId()), tokenA, Role.CLIENT_OWNER,
                            Map.of("login", login, "roles", List.of("CLIENT_REQUESTER"))),
                    () -> post(membersPath(companyB.getId()), tokenB, Role.CLIENT_OWNER,
                            Map.of("login", login, "roles", List.of("CLIENT_REQUESTER"))));

            List<ApiResponse> responses = concurrently(calls);
            assertThat(responses).extracting(ApiResponse::status)
                    .containsExactlyInAnyOrder(201, 409);
            ApiResponse conflict = responses.stream()
                    .filter(response -> response.status() == 409)
                    .findFirst()
                    .orElseThrow();
            assertThat(conflict.body().get("code")).isEqualTo("USER_ALREADY_IN_COMPANY");
            assertThat(jdbc.queryForObject(
                    "select count(*) from company_membership where user_id = ? and removed_at is null",
                    Integer.class, target.getId())).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                    "select count(*) from company_membership where user_id = ?",
                    Integer.class, target.getId())).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                    "select count(*) from audit_log where action = 'COMPANY_MEMBER_ADDED' "
                            + "and entity_id = ?",
                    Integer.class, target.getId())).isEqualTo(1);
        }
    }

    @Test
    void concurrentRoleUpdatesReplaceWholeSetAndDoNotMerge() throws Exception {
        for (int round = 0; round < 3; round++) {
            AppUser owner = createUser("owner" + round, "Владелец " + round);
            Company company = createCompany("ООО «Параллель " + round + "»", "770123456" + round,
                    CompanyStatus.ACTIVE, owner);
            String token = login("owner" + round);

            List<Callable<ApiResponse>> calls = List.of(
                    () -> put(rolesPath(company.getId(), owner.getId()), token, Role.CLIENT_OWNER,
                            Map.of("roles", List.of("CLIENT_OWNER", "CLIENT_ADMIN"))),
                    () -> put(rolesPath(company.getId(), owner.getId()), token, Role.CLIENT_OWNER,
                            Map.of("roles", List.of("CLIENT_OWNER", "CLIENT_REQUESTER"))));

            List<ApiResponse> responses = concurrently(calls);
            assertThat(responses).extracting(ApiResponse::status).containsOnly(200);
            List<String> finalRoles = jdbc.queryForList(
                    "select mr.role from membership_role mr join company_membership cm on cm.id = mr.membership_id "
                            + "where cm.company_id = ? and cm.user_id = ? and cm.removed_at is null",
                    String.class, company.getId(), owner.getId());
            assertThat(finalRoles).hasSize(2).contains("CLIENT_OWNER");
            assertThat(finalRoles).containsAnyOf("CLIENT_ADMIN", "CLIENT_REQUESTER");
        }
    }

    @Test
    void userWithActiveMembershipCannotRegisterCompany() {
        AppUser owner = createUser("owner", "Владелец");
        Company company = createCompany("ООО «Основная»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser employee = createUser("employee", "Сотрудник");
        String ownerToken = login("owner");
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "employee", "roles", List.of("CLIENT_REQUESTER"))).status())
                .isEqualTo(201);
        String employeeToken = login("employee");
        stubRegistry(REGISTRATION_INN, false);

        ApiResponse registration = post("/internal/v1/companies", employeeToken,
                Role.CLIENT_REQUESTER, Map.of(
                        "name", "ООО «Вторая»",
                        "inn", REGISTRATION_INN,
                        "legalAddress", "г. Екатеринбург, ул. Мира, 1"));

        assertThat(registration.status()).isEqualTo(409);
        assertThat(registration.body().get("code")).isEqualTo("USER_ALREADY_IN_COMPANY");
        assertThat(jdbc.queryForObject(
                "select count(*) from company where inn = ?", Integer.class, REGISTRATION_INN))
                .isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where user_id = ? and removed_at is null",
                Integer.class, employee.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where action = 'COMPANY_REGISTERED' and actor_id = ?",
                Integer.class, employee.getId())).isZero();
    }

    @Test
    void concurrentCompanyRegistrationAndMemberAddLeaveSingleMembership() throws Exception {
        AppUser owner = createUser("owner", "Владелец");
        Company company = createCompany("ООО «Основная»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser guest = createUser("guest", "Гость");
        String ownerToken = login("owner");
        String guestToken = login("guest");
        stubRegistry(REGISTRATION_INN, false);

        List<Callable<ApiResponse>> calls = List.of(
                () -> post("/internal/v1/companies", guestToken, null,
                        Map.of("name", "ООО «Новая»",
                                "inn", REGISTRATION_INN,
                                "legalAddress", "г. Екатеринбург, ул. Мира, 1")),
                () -> post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                        Map.of("login", "guest", "roles", List.of("CLIENT_REQUESTER"))));

        List<ApiResponse> responses = concurrently(calls);
        ApiResponse registration = responses.get(0);
        ApiResponse adding = responses.get(1);
        assertThat(List.of(registration.status(), adding.status()))
                .containsExactlyInAnyOrder(201, 409);
        ApiResponse conflict = registration.status() == 409 ? registration : adding;
        assertThat(conflict.body().get("code")).isEqualTo("USER_ALREADY_IN_COMPANY");

        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where user_id = ? and removed_at is null",
                Integer.class, guest.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from company_membership where user_id = ?",
                Integer.class, guest.getId())).isEqualTo(1);
        int registeredCompanies = jdbc.queryForObject(
                "select count(*) from company where inn = ?", Integer.class, REGISTRATION_INN);
        if (registration.status() == 201) {
            assertThat(registeredCompanies).isEqualTo(1);
            UUID registeredCompanyId = UUID.fromString((String) registration.body().get("id"));
            assertThat(jdbc.queryForObject(
                    "select company_id from company_membership where user_id = ? and removed_at is null",
                    UUID.class, guest.getId())).isEqualTo(registeredCompanyId);
        } else {
            assertThat(registeredCompanies).isZero();
            assertThat(jdbc.queryForObject(
                    "select company_id from company_membership where user_id = ? and removed_at is null",
                    UUID.class, guest.getId())).isEqualTo(company.getId());
            assertThat(jdbc.queryForObject(
                    "select count(*) from audit_log where action = 'COMPANY_REGISTERED' and actor_id = ?",
                    Integer.class, guest.getId())).isZero();
        }
    }

    /** Запускает запросы одновременно, чтобы воспроизвести конкурентную запись. */
    private static List<ApiResponse> concurrently(List<Callable<ApiResponse>> calls) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch ready = new CountDownLatch(calls.size());
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ApiResponse>> futures = new ArrayList<>();
            for (Callable<ApiResponse> call : calls) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return call.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<ApiResponse> responses = new ArrayList<>();
            for (Future<ApiResponse> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            executor.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> violations(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("violations");
    }
}
