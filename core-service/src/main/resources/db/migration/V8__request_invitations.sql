-- Приглашения в конкретную заявку (request_member).
-- Правила: docs/business/roles.md §4.3, docs/system/domain-model.md §4.2,
-- docs/dev-plan.md §4. Приглашение не создаёт членство в компании.
-- VIEWER действует только в состоянии ACCEPTED и прекращается при REVOKED.

create table request_member (
    id            uuid        primary key default gen_random_uuid(),
    request_id    uuid        not null references request (id) on delete restrict,
    user_id       uuid        not null references app_user (id) on delete restrict,
    granted_by    uuid        not null references app_user (id) on delete restrict,
    access_role   text        not null default 'VIEWER',
    sections      text[]      not null default '{CLIENT_CARD,STAGES,CLIENT_HISTORY}',
    state         text        not null default 'PENDING',
    granted_at    timestamptz not null default now(),
    accepted_at   timestamptz,
    rejected_at   timestamptz,
    revoked_at    timestamptz,
    created_at    timestamptz not null default now(),
    updated_at    timestamptz not null default now(),

    constraint ck_request_member_access_role check (access_role in ('VIEWER')),
    constraint ck_request_member_state
        check (state in ('PENDING', 'ACCEPTED', 'REJECTED', 'REVOKED')),
    constraint ck_request_member_accepted_state
        check (state <> 'ACCEPTED' or accepted_at is not null),
    constraint ck_request_member_accepted_time
        check (accepted_at is null or state in ('ACCEPTED', 'REVOKED')),
    constraint ck_request_member_rejected_state
        check (state <> 'REJECTED' or rejected_at is not null),
    constraint ck_request_member_rejected_time
        check (rejected_at is null or state = 'REJECTED'),
    constraint ck_request_member_revoked_state
        check ((state = 'REVOKED') = (revoked_at is not null))
);

-- Одно активное (ожидающее или принятое) приглашение на пару заявка+пользователь.
-- Отклонённое и отозванное остаются в истории и не мешают новому приглашению.
create unique index ux_request_member_active
    on request_member (request_id, user_id) where state in ('PENDING', 'ACCEPTED');
create index ix_request_member_user on request_member (user_id);
create index ix_request_member_request on request_member (request_id);
create index ix_request_member_request_user on request_member (request_id, user_id);
