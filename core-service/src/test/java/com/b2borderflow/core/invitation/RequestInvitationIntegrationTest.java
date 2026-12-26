package com.b2borderflow.core.invitation;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.company.Company;
import com.b2borderflow.core.company.CompanyStatus;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.AbstractIntegrationTest;
import com.b2borderflow.core.user.AppUser;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * Приглашение зарегистрированного пользователя в одну заявку: права владельца и автора,
 * уведомление адресату, доступ до и после ответа, отказ, отзыв и границы одной заявки
 * (docs/business/roles.md §4.3, docs/business/scenarios.md «После MVP»).
 */
class RequestInvitationIntegrationTest extends AbstractIntegrationTest {

    @Test
    void ownerAndAuthorMayInviteWhileAdminAndOutsidersMayNot() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("АО «Агрохолдинг Заря»", "7701234567",
                CompanyStatus.ACTIVE, owner);
        AppUser admin = createUser("admin", "Администратор Компании");
        AppUser author = createUser("author", "Автор Заявки");
        AppUser colleague = createUser("colleague", "Другой Инициатор");
        AppUser observer1 = createUser("observer1", "Наблюдатель Один");
        AppUser observer2 = createUser("observer2", "Наблюдатель Два");
        AppUser observer3 = createUser("observer3", "Наблюдатель Три");
        AppUser inactive = createUser("inactive", "Неактивный");
        inactive.setActive(false);
        userRepository.saveAndFlush(inactive);
        createUser("coordinator", "Координатор", Role.COORDINATOR);
        AppUser otherOwner = createUser("other.owner", "Чужой Владелец");
        createCompany("ООО «Чужая Компания»", "7801234567", CompanyStatus.ACTIVE, otherOwner);

        String ownerToken = login("owner");
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "admin", "roles", List.of("CLIENT_ADMIN"))).status()).isEqualTo(201);
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "author", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "colleague", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);

        String adminToken = login("admin");
        String authorToken = login("author");
        String colleagueToken = login("colleague");
        String coordinatorToken = login("coordinator");
        String otherOwnerToken = login("other.owner");

        ApiResponse created = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(created.status()).isEqualTo(201);
        UUID requestId = idOf(created);
        String requestNumber = (String) created.body().get("number");

        // Администратор компании сам по себе и другой инициатор приглашать не могут.
        ApiResponse adminAttempt = invite(requestId, adminToken, Role.CLIENT_ADMIN, "observer1");
        assertThat(adminAttempt.status()).isEqualTo(403);
        assertThat(adminAttempt.body().get("code")).isEqualTo("ACCESS_DENIED");
        ApiResponse colleagueAttempt = invite(requestId, colleagueToken, Role.CLIENT_REQUESTER, "observer1");
        assertThat(colleagueAttempt.status()).isEqualTo(403);
        assertThat(colleagueAttempt.body().get("code")).isEqualTo("ACCESS_DENIED");
        ApiResponse coordinatorAttempt = invite(requestId, coordinatorToken, Role.COORDINATOR, "observer1");
        assertThat(coordinatorAttempt.status()).isEqualTo(403);
        ApiResponse outsiderAttempt = invite(requestId, otherOwnerToken, Role.CLIENT_OWNER, "observer1");
        assertThat(outsiderAttempt.status()).isEqualTo(404);
        assertThat(outsiderAttempt.body().get("code")).isEqualTo("NOT_FOUND");
        assertThat(jdbc.queryForObject("select count(*) from request_member", Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where request_id = ? and action = 'ACCESS_DENIED'",
                Integer.class, requestId)).isEqualTo(1);

        // Автор заявки с действующим членством приглашает наблюдателя без компании.
        ApiResponse authorInvite = invite(requestId, authorToken, Role.CLIENT_REQUESTER, "observer1");
        assertThat(authorInvite.status()).isEqualTo(201);
        UUID firstInvitation = idOf(authorInvite);
        assertThat(authorInvite.body())
                .containsEntry("requestId", requestId.toString())
                .containsEntry("requestNumber", requestNumber)
                .containsEntry("companyId", company.getId().toString())
                .containsEntry("companyName", company.getName())
                .containsEntry("state", "PENDING")
                .containsEntry("accessRole", "VIEWER")
                .containsEntry("invitedBy", author.getId().toString())
                .containsEntry("invitedByName", author.getFullName())
                .containsEntry("inviteeId", observer1.getId().toString())
                .containsEntry("inviteeLogin", "observer1")
                .containsEntry("inviteeName", observer1.getFullName());
        assertThat(authorInvite.body().get("grantedAt")).isNotNull();
        assertThat(authorInvite.body()).doesNotContainKeys("acceptedAt", "rejectedAt", "revokedAt");

        // Владелец компании приглашает независимо от авторства.
        ApiResponse ownerInvite = invite(requestId, ownerToken, Role.CLIENT_OWNER, "observer2");
        assertThat(ownerInvite.status()).isEqualTo(201);
        assertThat(ownerInvite.body()).containsEntry("invitedBy", owner.getId().toString());
        UUID ownerInvitation = idOf(ownerInvite);

        // Автор, получивший также роль администратора, сохраняет право автора.
        assertThat(put(membersPath(company.getId()) + "/" + author.getId() + "/roles",
                ownerToken, Role.CLIENT_OWNER,
                Map.of("roles", List.of("CLIENT_REQUESTER", "CLIENT_ADMIN"))).status()).isEqualTo(200);
        ApiResponse authorAsAdminInvite = invite(requestId, authorToken, Role.CLIENT_ADMIN, "observer3");
        assertThat(authorAsAdminInvite.status()).isEqualTo(201);
        UUID observer3Invitation = idOf(authorAsAdminInvite);

        // Повтор активного приглашения (логин без учёта регистра и с пробелами) — конфликт.
        ApiResponse duplicate = invite(requestId, authorToken, Role.CLIENT_ADMIN, "  OBSERVER1  ");
        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.body().get("code")).isEqualTo("INVITATION_ALREADY_EXISTS");
        assertThat(jdbc.queryForObject("select count(*) from request_member where user_id = ?",
                Integer.class, observer1.getId())).isEqualTo(1);

        ApiResponse unknownLogin = invite(requestId, authorToken, Role.CLIENT_ADMIN, "ghost");
        assertThat(unknownLogin.status()).isEqualTo(422);
        assertThat(unknownLogin.body().get("code")).isEqualTo("USER_NOT_FOUND");
        assertThat(violations(unknownLogin)).anySatisfy(v -> assertThat(v)
                .containsEntry("field", "login").containsEntry("code", "NOT_FOUND"));
        ApiResponse inactiveLogin = invite(requestId, authorToken, Role.CLIENT_ADMIN, "inactive");
        assertThat(inactiveLogin.status()).isEqualTo(422);
        assertThat(inactiveLogin.body().get("code")).isEqualTo("USER_NOT_FOUND");
        ApiResponse blankLogin = invite(requestId, authorToken, Role.CLIENT_ADMIN, "   ");
        assertThat(blankLogin.status()).isEqualTo(422);
        assertThat(blankLogin.body().get("code")).isEqualTo("VALIDATION_FAILED");
        assertThat(violations(blankLogin)).anySatisfy(v -> assertThat(v)
                .containsEntry("field", "login").containsEntry("code", "REQUIRED"));

        // Отзывать может владелец или уполномоченный автор; администратор без авторства,
        // другой сотрудник и оператор получают 403, посторонний — 404.
        for (String token : List.of(adminToken, colleagueToken, coordinatorToken)) {
            ApiResponse revokeAttempt = request(HttpMethod.POST, revokePath(ownerInvitation),
                    authorizedHeaders(token, token.equals(adminToken) ? Role.CLIENT_ADMIN
                            : token.equals(colleagueToken) ? Role.CLIENT_REQUESTER : Role.COORDINATOR), null);
            assertThat(revokeAttempt.status()).isEqualTo(403);
            assertThat(revokeAttempt.body().get("code")).isEqualTo("ACCESS_DENIED");
        }
        ApiResponse outsiderRevoke = request(HttpMethod.POST, revokePath(ownerInvitation),
                authorizedHeaders(otherOwnerToken, Role.CLIENT_OWNER), null);
        assertThat(outsiderRevoke.status()).isEqualTo(404);
        assertThat(outsiderRevoke.body().get("code")).isEqualTo("NOT_FOUND");
        assertThat(jdbc.queryForObject("select state from request_member where id = ?",
                String.class, ownerInvitation)).isEqualTo("PENDING");
        ApiResponse authorRevoke = request(HttpMethod.POST, revokePath(observer3Invitation),
                authorizedHeaders(authorToken, Role.CLIENT_ADMIN), null);
        assertThat(authorRevoke.status()).isEqualTo(200);
        assertThat(authorRevoke.body()).containsEntry("state", "REVOKED");
        assertThat(jdbc.queryForObject("select state from request_member where id = ?",
                String.class, ownerInvitation)).isEqualTo("PENDING");

        // Список приглашений заявки доступен владельцу и уполномоченному автору; из него
        // видно состояние (включая исторические REJECTED/REVOKED) для отзыва из карточки.
        ApiResponse ownerInvitations = get(invitationPathForRequest(requestId),
                ownerToken, Role.CLIENT_OWNER);
        assertThat(ownerInvitations.status()).isEqualTo(200);
        List<Map<String, Object>> invitationRows = content(ownerInvitations);
        assertThat(invitationRows).extracting(row -> row.get("id"))
                .containsExactlyInAnyOrder(firstInvitation.toString(),
                        ownerInvitation.toString(), observer3Invitation.toString());
        assertThat(invitationRows).filteredOn(row -> row.get("id").equals(observer3Invitation.toString()))
                .singleElement().satisfies(row -> assertThat(row).containsEntry("state", "REVOKED"));
        ApiResponse authorInvitations = get(invitationPathForRequest(requestId),
                authorToken, Role.CLIENT_ADMIN);
        assertThat(authorInvitations.status()).isEqualTo(200);
        assertThat(content(authorInvitations)).hasSize(3);
        for (String token : List.of(adminToken, colleagueToken, coordinatorToken)) {
            ApiResponse listAttempt = get(invitationPathForRequest(requestId), token,
                    token.equals(adminToken) ? Role.CLIENT_ADMIN
                            : token.equals(colleagueToken) ? Role.CLIENT_REQUESTER : Role.COORDINATOR);
            assertThat(listAttempt.status()).isEqualTo(403);
            assertThat(listAttempt.body().get("code")).isEqualTo("ACCESS_DENIED");
        }
        assertThat(get(invitationPathForRequest(requestId), otherOwnerToken, Role.CLIENT_OWNER).status())
                .isEqualTo(404);

        // Приглашение не создаёт членства в компании.
        assertThat(jdbc.queryForObject("select count(*) from company_membership where user_id = ?",
                Integer.class, observer1.getId())).isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_log where action = 'REQUEST_INVITATION_CREATED' "
                        + "and actor_id = ? and request_id = ? and entity_id = ?",
                Integer.class, author.getId(), requestId, firstInvitation)).isEqualTo(1);

        // Уведомление получает только адресат; в нём достаточно сведений для ответа.
        String observer1Token = login("observer1");
        ApiResponse notifications = get("/internal/v1/notifications", observer1Token, null);
        assertThat(notifications.status()).isEqualTo(200);
        List<Map<String, Object>> notificationContent = content(notifications);
        assertThat(notificationContent).hasSize(1);
        assertThat(notificationContent.get(0))
                .containsEntry("eventType", "REQUEST_INVITED")
                .containsEntry("requestId", requestId.toString())
                .containsEntry("requestNumber", requestNumber);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) notificationContent.get(0).get("payload");
        assertThat(payload)
                .containsEntry("invitationId", firstInvitation.toString())
                .containsEntry("requestNumber", requestNumber)
                .containsEntry("companyName", company.getName())
                .containsEntry("invitedByName", author.getFullName())
                .containsEntry("accessRole", "VIEWER")
                .containsEntry("state", "PENDING");
        assertThat(payload.keySet()).doesNotContain("address", "contactPhone", "status");

        assertThat(get("/internal/v1/notifications", adminToken, null).body().get("content"))
                .asList().isEmpty();
        assertThat(get("/internal/v1/notifications", authorToken, Role.CLIENT_ADMIN).body()
                .get("content")).asList().isEmpty();
        assertThat(jdbc.queryForList(
                "select recipient_user_id from notification where event_type = 'REQUEST_INVITED'",
                UUID.class)).containsExactlyInAnyOrder(observer1.getId(), observer2.getId(), observer3.getId());
        assertThat(jdbc.queryForObject("select count(*) from notification", Integer.class)).isEqualTo(3);
    }

    @Test
    void beforeAcceptOnlyInvitationIsVisibleAndAfterAcceptOnlyClientVersionOfOneRequestOpens() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("АО «Агрохолдинг Заря»", "7701234567",
                CompanyStatus.ACTIVE, owner);
        AppUser author = createUser("author", "Автор Заявки");
        AppUser observer = createUser("observer", "Приглашённый Наблюдатель");
        AppUser stranger = createUser("stranger", "Посторонний Пользователь");
        AppUser otherOwner = createUser("other.owner", "Чужой Владелец");
        createCompany("ООО «Чужая Компания»", "7801234567", CompanyStatus.ACTIVE, otherOwner);
        String ownerToken = login("owner");
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "author", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        String authorToken = login("author");
        String otherOwnerToken = login("other.owner");

        ApiResponse first = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(first.status()).isEqualTo(201);
        UUID firstRequest = idOf(first);
        long firstVersion = number(first.body().get("version"));
        ApiResponse second = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(second.status()).isEqualTo(201);
        UUID secondRequest = idOf(second);
        ApiResponse foreign = post("/internal/v1/requests", otherOwnerToken, Role.CLIENT_OWNER, requestPayload());
        assertThat(foreign.status()).isEqualTo(201);
        UUID foreignRequest = idOf(foreign);

        // Этап с исполнителем и очередью: наблюдателю должны быть видны только тип и статус.
        UUID stageId = UUID.randomUUID();
        jdbc.update("insert into request_stage (id, request_id, route_version, type, status, queue_role) "
                        + "values (?, ?, 0, 'TECH_CHECK', 'QUEUED', 'TECH_SPECIALIST')",
                stageId, firstRequest);
        jdbc.update("insert into audit_log (actor_id, company_id, request_id, action, entity_type, entity_id) "
                        + "values (?, ?, ?, 'REQUEST_MANAGER_ASSIGNED', 'REQUEST', ?)",
                owner.getId(), company.getId(), firstRequest, firstRequest);

        ApiResponse createdInvitation = invite(firstRequest, ownerToken, Role.CLIENT_OWNER, "observer");
        assertThat(createdInvitation.status()).isEqualTo(201);
        UUID invitationId = idOf(createdInvitation);
        String observerToken = login("observer");
        String strangerToken = login("stranger");

        // До принятия: только сведения приглашения, без карточки, этапов и истории.
        ApiResponse invitationBefore = get(invitationPath(invitationId), observerToken, null);
        assertThat(invitationBefore.status()).isEqualTo(200);
        assertThat(invitationBefore.body()).containsEntry("state", "PENDING");
        assertThat(invitationBefore.body()).doesNotContainKeys(
                "address", "requestedSpeedMbps", "clientComment", "status", "version",
                "stages", "managerId", "debtAmount", "requestedSpeedMbps", "history");
        assertThat(get(requestPath(firstRequest), observerToken, null).status()).isEqualTo(404);
        assertThat(get(requestPath(firstRequest), observerToken, null).body().get("code"))
                .isEqualTo("NOT_FOUND");
        assertThat(get(historyPath(firstRequest), observerToken, null).status()).isEqualTo(404);
        assertThat(content(get("/internal/v1/requests", observerToken, null))).isEmpty();
        assertThat(get(requestPath(secondRequest), observerToken, null).status()).isEqualTo(404);
        assertThat(get(invitationPath(invitationId), strangerToken, null).status()).isEqualTo(404);
        assertThat(get(requestPath(firstRequest), strangerToken, null).status()).isEqualTo(404);
        ApiResponse strangerList = get("/internal/v1/requests", strangerToken, null);
        assertThat(strangerList.status()).isEqualTo(422);
        assertThat(strangerList.body().get("code")).isEqualTo("ACTIVE_ROLE_REQUIRED");

        // Ответить за адресата нельзя ни владельцу, ни автору, ни постороннему.
        for (String token : List.of(ownerToken, authorToken, strangerToken)) {
            ApiResponse acceptAttempt = request(HttpMethod.POST, acceptPath(invitationId),
                    authorizedHeaders(token, null), null);
            assertThat(acceptAttempt.status()).isEqualTo(404);
            ApiResponse rejectAttempt = request(HttpMethod.POST, rejectPath(invitationId),
                    authorizedHeaders(token, null), null);
            assertThat(rejectAttempt.status()).isEqualTo(404);
        }
        assertThat(jdbc.queryForObject("select state from request_member where id = ?",
                String.class, invitationId)).isEqualTo("PENDING");

        // Адресат без членства принимает приглашение; членство не появляется.
        ApiResponse accepted = request(HttpMethod.POST, acceptPath(invitationId),
                authorizedHeaders(observerToken, null), null);
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(accepted.body()).containsEntry("state", "ACCEPTED");
        assertThat(accepted.body().get("acceptedAt")).isNotNull();
        assertThat(accepted.body()).doesNotContainKeys("rejectedAt", "revokedAt");
        assertThat(jdbc.queryForMap("select state, accepted_at, revoked_at from request_member where id = ?",
                invitationId)).containsEntry("state", "ACCEPTED");
        assertThat(jdbc.queryForObject("select count(*) from company_membership where user_id = ?",
                Integer.class, observer.getId())).isZero();

        // После принятия открывается ровно одна клиентская карточка, её этапы и клиентская история.
        ApiResponse opened = get(requestPath(firstRequest), observerToken, null);
        assertThat(opened.status()).isEqualTo(200);
        assertThat(opened.body())
                .containsEntry("id", firstRequest.toString())
                .containsEntry("createdBy", author.getId().toString())
                .containsEntry("address", requestPayload().get("address"));
        assertThat(opened.body()).doesNotContainKeys("managerId", "debtAmount", "crmManagerId");
        List<Map<String, Object>> stages = listOfMaps(opened.body().get("stages"));
        assertThat(stages).hasSize(1);
        assertThat(stages.get(0))
                .containsEntry("id", stageId.toString())
                .containsEntry("type", "TECH_CHECK")
                .containsEntry("status", "QUEUED")
                .doesNotContainKeys("assigneeId", "assigneeName", "queueRole", "sla");
        assertThat(listOfStrings(stages.get(0).get("requiredByRules"))).isEmpty();

        ApiResponse historyAfter = get(historyPath(firstRequest), observerToken, null);
        assertThat(historyAfter.status()).isEqualTo(200);
        List<Map<String, Object>> history = content(historyAfter);
        assertThat(history).extracting(entry -> entry.get("action"))
                .containsExactly("REQUEST_CREATED");

        ApiResponse listAfter = get("/internal/v1/requests", observerToken, null);
        assertThat(listAfter.status()).isEqualTo(200);
        List<Map<String, Object>> listed = content(listAfter);
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0)).containsEntry("id", firstRequest.toString())
                .doesNotContainKeys("managerId", "debtAmount", "crmManagerId");
        assertThat(get(requestPath(secondRequest), observerToken, null).status()).isEqualTo(404);
        assertThat(get(historyPath(secondRequest), observerToken, null).status()).isEqualTo(404);
        assertThat(get(requestPath(foreignRequest), observerToken, null).status()).isEqualTo(404);

        // Приглашение не даёт права менять заявку: PATCH отклоняется, данные не меняются.
        Map<String, Object> change = new LinkedHashMap<>(requestPayload());
        change.put("address", "г. Екатеринбург, ул. Изменённая, 99");
        change.put("version", firstVersion);
        ApiResponse updateAttempt = request(HttpMethod.PATCH, requestPath(firstRequest),
                authorizedHeaders(observerToken, null), change);
        assertThat(updateAttempt.status()).isIn(403, 422);
        assertThat(jdbc.queryForObject("select address from request where id = ?",
                String.class, firstRequest)).isEqualTo(requestPayload().get("address"));

        // Владелец и адресат по-прежнему видят сведения приглашения.
        assertThat(get(invitationPath(invitationId), ownerToken, Role.CLIENT_OWNER).status()).isEqualTo(200);
        assertThat(get(invitationPath(invitationId), observerToken, null).body())
                .containsEntry("state", "ACCEPTED");
    }

    @Test
    void rejectRevokeBeforeAndAfterAcceptKeepOtherActiveRightsButReinviteIsPossible() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("ООО «Альфа»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser author = createUser("author", "Автор Заявки");
        AppUser member = createUser("member", "Сотрудник Компании");
        AppUser observer = createUser("observer", "Наблюдатель");
        AppUser secondObserver = createUser("observer2", "Второй Наблюдатель");
        String ownerToken = login("owner");
        for (String login : List.of("author", "member")) {
            assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                    Map.of("login", login, "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        }
        String authorToken = login("author");
        String memberToken = login("member");
        String observerToken = login("observer");
        String secondObserverToken = login("observer2");

        ApiResponse createdRequest = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER,
                requestPayload());
        assertThat(createdRequest.status()).isEqualTo(201);
        UUID requestId = idOf(createdRequest);

        // Отказ адресата: доступ не возникает, состояние и моменты сохраняются.
        ApiResponse rejectedInvitation = invite(requestId, authorToken, Role.CLIENT_REQUESTER, "observer");
        assertThat(rejectedInvitation.status()).isEqualTo(201);
        UUID rejectedId = idOf(rejectedInvitation);
        ApiResponse rejected = request(HttpMethod.POST, rejectPath(rejectedId),
                authorizedHeaders(observerToken, null), null);
        assertThat(rejected.status()).isEqualTo(200);
        assertThat(rejected.body()).containsEntry("state", "REJECTED");
        assertThat(rejected.body().get("rejectedAt")).isNotNull();
        assertThat(rejected.body()).doesNotContainKeys("acceptedAt", "revokedAt");
        assertThat(get(requestPath(requestId), observerToken, null).status()).isEqualTo(404);
        assertThat(get(historyPath(requestId), observerToken, null).status()).isEqualTo(404);
        assertThat(content(get("/internal/v1/requests", observerToken, null))).isEmpty();
        assertThat(get(invitationPath(rejectedId), observerToken, null).body())
                .containsEntry("state", "REJECTED");
        ApiResponse acceptAfterReject = request(HttpMethod.POST, acceptPath(rejectedId),
                authorizedHeaders(observerToken, null), null);
        assertThat(acceptAfterReject.status()).isEqualTo(409);
        assertThat(acceptAfterReject.body().get("code")).isEqualTo("INVITATION_NOT_PENDING");
        ApiResponse revokeAfterReject = request(HttpMethod.POST, revokePath(rejectedId),
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null);
        assertThat(revokeAfterReject.status()).isEqualTo(409);
        assertThat(revokeAfterReject.body().get("code")).isEqualTo("INVITATION_NOT_ACTIVE");

        // После отказа можно пригласить снова; новое приглашение можно отозвать до ответа.
        ApiResponse reinvite = invite(requestId, authorToken, Role.CLIENT_REQUESTER, "observer");
        assertThat(reinvite.status()).isEqualTo(201);
        UUID pendingId = idOf(reinvite);
        assertThat(pendingId).isNotEqualTo(rejectedId);
        ApiResponse revokedPending = request(HttpMethod.POST, revokePath(pendingId),
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null);
        assertThat(revokedPending.status()).isEqualTo(200);
        assertThat(revokedPending.body()).containsEntry("state", "REVOKED");
        assertThat(revokedPending.body().get("revokedAt")).isNotNull();
        ApiResponse acceptRevoked = request(HttpMethod.POST, acceptPath(pendingId),
                authorizedHeaders(observerToken, null), null);
        assertThat(acceptRevoked.status()).isEqualTo(409);
        assertThat(acceptRevoked.body().get("code")).isEqualTo("INVITATION_NOT_PENDING");
        assertThat(get(requestPath(requestId), observerToken, null).status()).isEqualTo(404);
        assertThat(get(invitationPath(pendingId), observerToken, null).body())
                .containsEntry("state", "REVOKED");
        assertThat(jdbc.queryForObject("select count(*) from request_member where id = ? and accepted_at is not null",
                Integer.class, pendingId)).isZero();

        // Отзыв после принятия: момент принятия сохранён, доступ пропадает.
        ApiResponse acceptedInvitation = invite(requestId, authorToken, Role.CLIENT_REQUESTER, "observer2");
        assertThat(acceptedInvitation.status()).isEqualTo(201);
        UUID acceptedId = idOf(acceptedInvitation);
        ApiResponse accepted = request(HttpMethod.POST, acceptPath(acceptedId),
                authorizedHeaders(secondObserverToken, null), null);
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(get(requestPath(requestId), secondObserverToken, null).status()).isEqualTo(200);
        ApiResponse revokedAccepted = request(HttpMethod.POST, revokePath(acceptedId),
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null);
        assertThat(revokedAccepted.status()).isEqualTo(200);
        assertThat(revokedAccepted.body()).containsEntry("state", "REVOKED");
        assertThat(revokedAccepted.body().get("acceptedAt")).isNotNull();
        assertThat(revokedAccepted.body().get("revokedAt")).isNotNull();
        assertThat(get(requestPath(requestId), secondObserverToken, null).status()).isEqualTo(404);
        assertThat(get(historyPath(requestId), secondObserverToken, null).status()).isEqualTo(404);
        assertThat(content(get("/internal/v1/requests", secondObserverToken, null))).isEmpty();
        ApiResponse acceptAfterRevoke = request(HttpMethod.POST, acceptPath(acceptedId),
                authorizedHeaders(secondObserverToken, null), null);
        assertThat(acceptAfterRevoke.status()).isEqualTo(409);
        assertThat(acceptAfterRevoke.body().get("code")).isEqualTo("INVITATION_NOT_PENDING");
        ApiResponse revokeAgain = request(HttpMethod.POST, revokePath(acceptedId),
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null);
        assertThat(revokeAgain.status()).isEqualTo(409);
        assertThat(revokeAgain.body().get("code")).isEqualTo("INVITATION_NOT_ACTIVE");

        // У сотрудника с членством после отзыва приглашения сохраняется доступ по роли.
        ApiResponse memberInvitation = invite(requestId, ownerToken, Role.CLIENT_OWNER, "member");
        assertThat(memberInvitation.status()).isEqualTo(201);
        UUID memberInvitationId = idOf(memberInvitation);
        assertThat(request(HttpMethod.POST, acceptPath(memberInvitationId),
                authorizedHeaders(memberToken, Role.CLIENT_REQUESTER), null).status()).isEqualTo(200);
        assertThat(request(HttpMethod.POST, revokePath(memberInvitationId),
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null).status()).isEqualTo(200);
        assertThat(get(requestPath(requestId), memberToken, Role.CLIENT_REQUESTER).status()).isEqualTo(200);
        assertThat(content(get("/internal/v1/requests", memberToken, Role.CLIENT_REQUESTER)))
                .extracting(row -> row.get("id")).contains(requestId.toString());

        assertThat(jdbc.queryForList("select action from audit_log where entity_type = 'REQUEST_INVITATION' "
                        + "and request_id = ? order by created_at", String.class, requestId))
                .contains("REQUEST_INVITATION_CREATED", "REQUEST_INVITATION_ACCEPTED",
                        "REQUEST_INVITATION_REJECTED", "REQUEST_INVITATION_REVOKED");
    }

    @Test
    void formerAuthorCannotManageAndAcceptedInvitationSurvivesMembershipRemovalForOneRequestOnly() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("ООО «Бета»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser author = createUser("author", "Бывший Автор");
        AppUser observer = createUser("observer", "Наблюдатель");
        String ownerToken = login("owner");
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "author", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        String authorToken = login("author");
        String observerToken = login("observer");

        ApiResponse first = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        ApiResponse second = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(201);
        UUID firstRequest = idOf(first);
        UUID secondRequest = idOf(second);

        ApiResponse created = invite(firstRequest, authorToken, Role.CLIENT_REQUESTER, "observer");
        assertThat(created.status()).isEqualTo(201);
        UUID invitationId = idOf(created);
        assertThat(request(HttpMethod.POST, acceptPath(invitationId),
                authorizedHeaders(observerToken, null), null).status()).isEqualTo(200);

        // Автор удалён из компании: прежний токен больше не даёт ролей и права управлять.
        assertThat(delete(membersPath(company.getId()) + "/" + author.getId(),
                ownerToken, Role.CLIENT_OWNER).status()).isEqualTo(204);
        ApiResponse authorList = get("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER);
        assertThat(authorList.status()).isEqualTo(403);
        assertThat(authorList.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
        ApiResponse authorInvite = invite(secondRequest, authorToken, Role.CLIENT_REQUESTER, "observer");
        assertThat(authorInvite.status()).isEqualTo(403);
        assertThat(authorInvite.body().get("code")).isEqualTo("ACCESS_DENIED");
        ApiResponse authorRevoke = request(HttpMethod.POST, revokePath(invitationId),
                authorizedHeaders(authorToken, Role.CLIENT_REQUESTER), null);
        assertThat(authorRevoke.status()).isEqualTo(403);
        assertThat(authorRevoke.body().get("code")).isEqualTo("ACCESS_DENIED");
        assertThat(jdbc.queryForObject("select state from request_member where id = ?",
                String.class, invitationId)).isEqualTo("ACCEPTED");

        // После удаления автора у наблюдателя остаётся только чтение приглашённой заявки.
        assertThat(get(requestPath(firstRequest), observerToken, null).status()).isEqualTo(200);
        assertThat(get(requestPath(secondRequest), observerToken, null).status()).isEqualTo(404);
        assertThat(get(historyPath(firstRequest), observerToken, null).status()).isEqualTo(200);
        ApiResponse list = get("/internal/v1/requests", observerToken, null);
        assertThat(content(list)).extracting(row -> row.get("id"))
                .containsExactly(firstRequest.toString());

        // Владелец сохраняет право отзыва; после отзыва доступа по приглашению нет.
        ApiResponse revoked = request(HttpMethod.POST, revokePath(invitationId),
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null);
        assertThat(revoked.status()).isEqualTo(200);
        assertThat(revoked.body()).containsEntry("state", "REVOKED");
        assertThat(get(requestPath(firstRequest), observerToken, null).status()).isEqualTo(404);
        assertThat(get(historyPath(firstRequest), observerToken, null).status()).isEqualTo(404);
        assertThat(content(get("/internal/v1/requests", observerToken, null))).isEmpty();
    }

    @Test
    void operatorInvitedAsObserverReceivesOnlyClientViewAndFilteredHistory() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("ООО «Гамма»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser author = createUser("author", "Автор Заявки");
        AppUser manager = createUser("manager", "Сотрудник Оператора", Role.SALES_MANAGER);
        String ownerToken = login("owner");
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "author", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        String authorToken = login("author");
        String managerToken = login("manager");
        ApiResponse created = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(created.status()).isEqualTo(201);
        UUID requestId = idOf(created);
        ApiResponse invitation = invite(requestId, authorToken, Role.CLIENT_REQUESTER, "manager");
        assertThat(invitation.status()).isEqualTo(201);
        UUID invitationId = idOf(invitation);

        // Чужая для менеджера заявка до принятия приглашения недоступна.
        assertThat(get(requestPath(requestId), managerToken, Role.SALES_MANAGER).status()).isEqualTo(404);
        assertThat(content(get("/internal/v1/requests", managerToken, Role.SALES_MANAGER))).isEmpty();
        assertThat(request(HttpMethod.POST, acceptPath(invitationId),
                authorizedHeaders(managerToken, Role.SALES_MANAGER), null).status()).isEqualTo(200);

        // Активная операторская роль не расширяет доступ по приглашению до служебных полей.
        ApiResponse opened = get(requestPath(requestId), managerToken, Role.SALES_MANAGER);
        assertThat(opened.status()).isEqualTo(200);
        assertThat(opened.body()).doesNotContainKeys("managerId", "crmManagerId", "debtAmount");
        List<Map<String, Object>> listed = content(get("/internal/v1/requests", managerToken, Role.SALES_MANAGER));
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0)).containsEntry("id", requestId.toString())
                .doesNotContainKeys("managerId", "crmManagerId", "debtAmount");
        List<Map<String, Object>> history = content(get(historyPath(requestId), managerToken, Role.SALES_MANAGER));
        assertThat(history).extracting(entry -> entry.get("action")).containsExactly("REQUEST_CREATED");
    }

    @Test
    void authorWhoLostRequesterRoleAfterRoleChangeCannotInviteOrRevokeWhileStillMember() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("ООО «Зета»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser author = createUser("author", "Автор Заявки");
        AppUser observer = createUser("observer", "Наблюдатель");
        AppUser secondObserver = createUser("observer2", "Второй Наблюдатель");
        String ownerToken = login("owner");
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "author", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        String authorToken = login("author");

        ApiResponse created = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(created.status()).isEqualTo(201);
        UUID requestId = idOf(created);
        ApiResponse invitation = invite(requestId, authorToken, Role.CLIENT_REQUESTER, "observer");
        assertThat(invitation.status()).isEqualTo(201);
        UUID invitationId = idOf(invitation);

        // Меняем роль без удаления из компании: автор теряет право действовать от её имени.
        assertThat(put(membersPath(company.getId()) + "/" + author.getId() + "/roles",
                ownerToken, Role.CLIENT_OWNER, Map.of("roles", List.of("CLIENT_ADMIN"))).status())
                .isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from company_membership "
                        + "where user_id = ? and removed_at is null",
                Integer.class, author.getId())).isEqualTo(1);
        assertThat(jdbc.queryForList("select mr.role from membership_role mr "
                        + "join company_membership cm on cm.id = mr.membership_id "
                        + "where cm.user_id = ? and cm.removed_at is null",
                String.class, author.getId())).containsExactly("CLIENT_ADMIN");

        String authorAdminToken = login("author");
        ApiResponse inviteAttempt = invite(requestId, authorAdminToken, Role.CLIENT_ADMIN, "observer2");
        assertThat(inviteAttempt.status()).isEqualTo(403);
        assertThat(inviteAttempt.body().get("code")).isEqualTo("ACCESS_DENIED");
        assertThat(jdbc.queryForObject("select count(*) from request_member where user_id = ?",
                Integer.class, secondObserver.getId())).isZero();
        ApiResponse listAttempt = get(invitationPathForRequest(requestId),
                authorAdminToken, Role.CLIENT_ADMIN);
        assertThat(listAttempt.status()).isEqualTo(403);
        assertThat(listAttempt.body().get("code")).isEqualTo("ACCESS_DENIED");

        // Уже созданное приглашение автор тоже больше не может отозвать.
        ApiResponse revokeAttempt = request(HttpMethod.POST, revokePath(invitationId),
                authorizedHeaders(authorAdminToken, Role.CLIENT_ADMIN), null);
        assertThat(revokeAttempt.status()).isEqualTo(403);
        assertThat(revokeAttempt.body().get("code")).isEqualTo("ACCESS_DENIED");
        assertThat(jdbc.queryForObject("select state from request_member where id = ?",
                String.class, invitationId)).isEqualTo("PENDING");

        // Прежний токен с отозванной ролью также не даёт оснований на авторство.
        ApiResponse staleInvite = invite(requestId, authorToken, Role.CLIENT_REQUESTER, "observer2");
        assertThat(staleInvite.status()).isEqualTo(403);
        assertThat(staleInvite.body().get("code")).isEqualTo("ACCESS_DENIED");

        // Владелец компании сохраняет право отзыва.
        ApiResponse ownerRevoke = request(HttpMethod.POST, revokePath(invitationId),
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null);
        assertThat(ownerRevoke.status()).isEqualTo(200);
        assertThat(ownerRevoke.body()).containsEntry("state", "REVOKED");
    }

    @Test
    void managerIdFilterAppliesOnlyWhereManagerAssignmentIsVisible() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("ООО «Фильтр»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser observer = createUser("observer", "Наблюдатель");
        AppUser managerA = createUser("manager.a", "Менеджер А", Role.SALES_MANAGER);
        AppUser managerB = createUser("manager.b", "Менеджер Б", Role.SALES_MANAGER);
        String ownerToken = login("owner");
        String observerToken = login("observer");
        String managerAToken = login("manager.a");
        String managerBToken = login("manager.b");

        ApiResponse created = post("/internal/v1/requests", ownerToken, Role.CLIENT_OWNER, requestPayload());
        assertThat(created.status()).isEqualTo(201);
        UUID requestId = idOf(created);
        jdbc.update("update request set manager_id = ? where id = ?", managerA.getId(), requestId);

        ApiResponse observerInvitation = invite(requestId, ownerToken, Role.CLIENT_OWNER, "observer");
        assertThat(observerInvitation.status()).isEqualTo(201);
        assertThat(request(HttpMethod.POST, acceptPath(idOf(observerInvitation)),
                authorizedHeaders(observerToken, null), null).status()).isEqualTo(200);
        ApiResponse managerBInvitation = invite(requestId, ownerToken, Role.CLIENT_OWNER, "manager.b");
        assertThat(managerBInvitation.status()).isEqualTo(201);
        assertThat(request(HttpMethod.POST, acceptPath(idOf(managerBInvitation)),
                authorizedHeaders(managerBToken, Role.SALES_MANAGER), null).status()).isEqualTo(200);

        // Клиентская роль не видит назначение менеджера — фильтр не сужает её выборку.
        for (UUID filter : List.of(managerA.getId(), UUID.randomUUID())) {
            ApiResponse clientList = get("/internal/v1/requests?size=100&managerId=" + filter,
                    ownerToken, Role.CLIENT_OWNER);
            assertThat(clientList.status()).isEqualTo(200);
            assertThat(content(clientList)).extracting(row -> row.get("id")).contains(requestId.toString());
        }
        // Приглашённый наблюдатель без роли видит заявку при любом managerId.
        for (UUID filter : List.of(managerA.getId(), UUID.randomUUID(), managerB.getId())) {
            ApiResponse observerList = get("/internal/v1/requests?size=100&managerId=" + filter,
                    observerToken, null);
            assertThat(observerList.status()).isEqualTo(200);
            assertThat(content(observerList)).extracting(row -> row.get("id")).contains(requestId.toString());
        }
        // Менеджер B получил доступ только по приглашению: права видеть назначение нет,
        // поэтому фильтр по чужому/несуществующему менеджеру не отсекает приглашённую заявку.
        for (UUID filter : List.of(managerA.getId(), UUID.randomUUID())) {
            ApiResponse invitedManagerList = get("/internal/v1/requests?size=100&managerId=" + filter,
                    managerBToken, Role.SALES_MANAGER);
            assertThat(invitedManagerList.status()).isEqualTo(200);
            assertThat(content(invitedManagerList)).extracting(row -> row.get("id"))
                    .contains(requestId.toString());
        }
        // У менеджера A есть право видеть назначение по роли: фильтр работает как раньше.
        ApiResponse ownManagerList = get("/internal/v1/requests?size=100&managerId=" + managerA.getId(),
                managerAToken, Role.SALES_MANAGER);
        assertThat(ownManagerList.status()).isEqualTo(200);
        assertThat(content(ownManagerList)).extracting(row -> row.get("id")).contains(requestId.toString());
        ApiResponse otherManagerList = get("/internal/v1/requests?size=100&managerId=" + managerB.getId(),
                managerAToken, Role.SALES_MANAGER);
        assertThat(otherManagerList.status()).isEqualTo(200);
        assertThat(content(otherManagerList)).extracting(row -> row.get("id"))
                .doesNotContain(requestId.toString());

        // Черновик без менеджера (manager_id IS NULL) и приглашённые менеджер/исполнитель:
        // предикат roleVisible вычисляется в SQL как NULL, поэтому NOT(NULL) не должен
        // исключать заявку, доступную только по приглашению, при заданном managerId.
        ApiResponse unassignedCreated = post("/internal/v1/requests", ownerToken, Role.CLIENT_OWNER,
                requestPayload());
        assertThat(unassignedCreated.status()).isEqualTo(201);
        UUID unassignedId = idOf(unassignedCreated);
        assertThat(jdbc.queryForObject("select count(*) from request where id = ? and manager_id is null",
                Integer.class, unassignedId)).isEqualTo(1);
        ApiResponse unassignedManagerInvite = invite(unassignedId, ownerToken, Role.CLIENT_OWNER, "manager.b");
        assertThat(unassignedManagerInvite.status()).isEqualTo(201);
        assertThat(request(HttpMethod.POST, acceptPath(idOf(unassignedManagerInvite)),
                authorizedHeaders(managerBToken, Role.SALES_MANAGER), null).status()).isEqualTo(200);
        AppUser tech = createUser("tech", "Технический Специалист", Role.TECH_SPECIALIST);
        String techToken = login("tech");
        ApiResponse unassignedTechInvite = invite(unassignedId, ownerToken, Role.CLIENT_OWNER, "tech");
        assertThat(unassignedTechInvite.status()).isEqualTo(201);
        assertThat(request(HttpMethod.POST, acceptPath(idOf(unassignedTechInvite)),
                authorizedHeaders(techToken, Role.TECH_SPECIALIST), null).status()).isEqualTo(200);
        for (UUID filter : List.of(managerA.getId(), managerB.getId(), UUID.randomUUID())) {
            ApiResponse invitedManagerList = get("/internal/v1/requests?size=100&managerId=" + filter,
                    managerBToken, Role.SALES_MANAGER);
            assertThat(invitedManagerList.status()).isEqualTo(200);
            assertThat(content(invitedManagerList)).extracting(row -> row.get("id"))
                    .contains(unassignedId.toString());
        }
        ApiResponse invitedTechList = get(
                "/internal/v1/requests?size=100&managerId=" + UUID.randomUUID(),
                techToken, Role.TECH_SPECIALIST);
        assertThat(invitedTechList.status()).isEqualTo(200);
        assertThat(content(invitedTechList)).extracting(row -> row.get("id"))
                .contains(unassignedId.toString());
    }

    @Test
    void removedMemberWithoutActiveInvitationRetainsMembershipRevokedOnReads() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("ООО «Возврат»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser author = createUser("author", "Бывший Сотрудник");
        String ownerToken = login("owner");
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "author", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        String authorToken = login("author");
        ApiResponse created = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(created.status()).isEqualTo(201);
        UUID requestId = idOf(created);
        // Старое, уже не действующее приглашение остаётся в истории.
        ApiResponse invitation = invite(requestId, ownerToken, Role.CLIENT_OWNER, "author");
        assertThat(invitation.status()).isEqualTo(201);
        ApiResponse rejected = request(HttpMethod.POST, rejectPath(idOf(invitation)),
                authorizedHeaders(authorToken, Role.CLIENT_REQUESTER), null);
        assertThat(rejected.status()).isEqualTo(200);
        assertThat(rejected.body().get("state")).isEqualTo("REJECTED");

        assertThat(delete(membersPath(company.getId()) + "/" + author.getId(),
                ownerToken, Role.CLIENT_OWNER).status()).isEqualTo(204);
        String removedToken = login("author");
        assertThat(jdbc.queryForObject("select count(*) from request_member where user_id = ? "
                + "and state = 'REJECTED'", Integer.class, author.getId())).isEqualTo(1);

        // Старое приглашение не должно давать 200 с пустым списком или 404 на чтение.
        for (Role role : new Role[]{null, Role.CLIENT_REQUESTER}) {
            ApiResponse list = get("/internal/v1/requests", removedToken, role);
            assertThat(list.status()).isEqualTo(403);
            assertThat(list.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
            ApiResponse card = get(requestPath(requestId), removedToken, role);
            assertThat(card.status()).isEqualTo(403);
            assertThat(card.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
            ApiResponse route = get(routePath(requestId), removedToken, role);
            assertThat(route.status()).isEqualTo(403);
            assertThat(route.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
            ApiResponse history = get(historyPath(requestId), removedToken, role);
            assertThat(history.status()).isEqualTo(403);
            assertThat(history.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
        }
    }

    @Test
    void removedMemberKeepsClientReadOnlyOfAcceptedInvitationUntilItIsRevoked() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("ООО «Наблюдатель»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser author = createUser("author", "Бывший Сотрудник");
        String ownerToken = login("owner");
        assertThat(post(membersPath(company.getId()), ownerToken, Role.CLIENT_OWNER,
                Map.of("login", "author", "roles", List.of("CLIENT_REQUESTER"))).status()).isEqualTo(201);
        String authorToken = login("author");
        ApiResponse first = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(first.status()).isEqualTo(201);
        UUID firstRequest = idOf(first);
        ApiResponse second = post("/internal/v1/requests", authorToken, Role.CLIENT_REQUESTER, requestPayload());
        assertThat(second.status()).isEqualTo(201);
        UUID secondRequest = idOf(second);

        ApiResponse invitation = invite(firstRequest, ownerToken, Role.CLIENT_OWNER, "author");
        assertThat(invitation.status()).isEqualTo(201);
        UUID invitationId = idOf(invitation);
        assertThat(request(HttpMethod.POST, acceptPath(invitationId),
                authorizedHeaders(authorToken, Role.CLIENT_REQUESTER), null).status()).isEqualTo(200);
        assertThat(delete(membersPath(company.getId()) + "/" + author.getId(),
                ownerToken, Role.CLIENT_OWNER).status()).isEqualTo(204);
        String removedToken = login("author");

        // Принятое приглашение остаётся действующим: только оно даёт клиентское чтение одной заявки.
        for (Role role : new Role[]{null, Role.CLIENT_REQUESTER}) {
            ApiResponse list = get("/internal/v1/requests", removedToken, role);
            assertThat(list.status()).isEqualTo(200);
            assertThat(content(list)).extracting(row -> row.get("id"))
                    .containsExactly(firstRequest.toString());
            assertThat(get(requestPath(firstRequest), removedToken, role).status()).isEqualTo(200);
            assertThat(get(routePath(firstRequest), removedToken, role).status()).isEqualTo(200);
            assertThat(get(historyPath(firstRequest), removedToken, role).status()).isEqualTo(200);
            assertThat(get(requestPath(secondRequest), removedToken, role).status()).isEqualTo(404);
        }

        ApiResponse revoked = request(HttpMethod.POST, revokePath(invitationId),
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null);
        assertThat(revoked.status()).isEqualTo(200);
        assertThat(revoked.body()).containsEntry("state", "REVOKED");
        for (Role role : new Role[]{null, Role.CLIENT_REQUESTER}) {
            ApiResponse list = get("/internal/v1/requests", removedToken, role);
            assertThat(list.status()).isEqualTo(403);
            assertThat(list.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
            ApiResponse card = get(requestPath(firstRequest), removedToken, role);
            assertThat(card.status()).isEqualTo(403);
            assertThat(card.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
            ApiResponse route = get(routePath(firstRequest), removedToken, role);
            assertThat(route.status()).isEqualTo(403);
            assertThat(route.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
            ApiResponse history = get(historyPath(firstRequest), removedToken, role);
            assertThat(history.status()).isEqualTo(403);
            assertThat(history.body().get("code")).isEqualTo("MEMBERSHIP_REVOKED");
        }
    }

    @Test
    void cannotAcceptInvitationIntoDeletedDraft() {
        AppUser owner = createUser("owner", "Владелец Компании");
        Company company = createCompany("ООО «Черновик»", "7701234567", CompanyStatus.ACTIVE, owner);
        AppUser observer = createUser("observer", "Наблюдатель");
        String ownerToken = login("owner");
        String observerToken = login("observer");
        ApiResponse created = post("/internal/v1/requests", ownerToken, Role.CLIENT_OWNER, requestPayload());
        assertThat(created.status()).isEqualTo(201);
        UUID requestId = idOf(created);
        long version = number(created.body().get("version"));
        ApiResponse invitation = invite(requestId, ownerToken, Role.CLIENT_OWNER, "observer");
        assertThat(invitation.status()).isEqualTo(201);
        UUID invitationId = idOf(invitation);

        ApiResponse deleted = request(HttpMethod.DELETE,
                requestPath(requestId) + "?version=" + version,
                authorizedHeaders(ownerToken, Role.CLIENT_OWNER), null);
        assertThat(deleted.status()).isEqualTo(204);
        ApiResponse accepted = request(HttpMethod.POST, acceptPath(invitationId),
                authorizedHeaders(observerToken, null), null);
        assertThat(accepted.status()).isEqualTo(409);
        assertThat(accepted.body().get("code")).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(jdbc.queryForObject("select count(*) from request_member where id = ? "
                + "and state = 'PENDING' and accepted_at is null", Integer.class, invitationId)).isEqualTo(1);
        assertThat(get(requestPath(requestId), observerToken, null).status()).isEqualTo(404);
    }

    private ApiResponse invite(UUID requestId, String token, Role role, String login) {
        return post(invitationPathForRequest(requestId), token, role, Map.of("login", login));
    }

    private static String invitationPathForRequest(UUID requestId) {
        return "/internal/v1/requests/" + requestId + "/invitations";
    }

    private static String invitationPath(UUID invitationId) {
        return "/internal/v1/invitations/" + invitationId;
    }

    private static String acceptPath(UUID invitationId) {
        return invitationPath(invitationId) + "/accept";
    }

    private static String rejectPath(UUID invitationId) {
        return invitationPath(invitationId) + "/reject";
    }

    private static String revokePath(UUID invitationId) {
        return invitationPath(invitationId) + "/revoke";
    }

    private static String requestPath(UUID requestId) {
        return "/internal/v1/requests/" + requestId;
    }

    private static String historyPath(UUID requestId) {
        return requestPath(requestId) + "/history";
    }

    private static String routePath(UUID requestId) {
        return requestPath(requestId) + "/route";
    }

    private static String membersPath(UUID companyId) {
        return "/internal/v1/companies/" + companyId + "/members";
    }

    private static UUID idOf(ApiResponse response) {
        return UUID.fromString((String) response.body().get("id"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> content(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("content");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<String> listOfStrings(Object value) {
        return value == null ? List.of() : (List<String>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> violations(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("violations");
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }
}
