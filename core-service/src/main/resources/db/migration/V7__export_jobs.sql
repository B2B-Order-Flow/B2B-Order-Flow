-- Week 3 P2: archive search and asynchronous export.
-- Source of truth: docs/system/archive-export.md, section 6. The archive itself
-- has no separate storage: closed requests stay in the same tables, and the
-- export job only tracks the generated file and its one-time download token.

create table export_job (
    id              uuid        primary key default gen_random_uuid(),
    user_id         uuid        not null references app_user (id) on delete restrict,
    role            text        not null,
    company_id      uuid        references company (id) on delete restrict,
    format          text        not null,
    status          text        not null default 'QUEUED',
    request_id      uuid        references request (id) on delete restrict,
    filters         jsonb       not null default '{}',
    row_count       integer,
    file_path       text,
    download_token  uuid        not null default gen_random_uuid(),
    downloaded_at   timestamptz,
    error_code      text,
    started_at      timestamptz,
    finished_at     timestamptz,
    expires_at      timestamptz,
    created_at      timestamptz not null default now(),
    updated_at      timestamptz not null default now(),
    version         bigint      not null default 0,

    constraint ck_export_job_format check (format in ('CSV', 'PDF')),
    constraint ck_export_job_status
        check (status in ('QUEUED', 'RUNNING', 'READY', 'FAILED', 'EXPIRED')),
    constraint ck_export_job_row_count check (row_count is null or row_count >= 0),
    constraint ck_export_job_role check (role in (
        'CLIENT_OWNER', 'CLIENT_ADMIN', 'CLIENT_REQUESTER', 'SALES_MANAGER',
        'TECH_SPECIALIST', 'LAWYER', 'FINANCE_CONTROLLER', 'PROCUREMENT_SPECIALIST',
        'B2B_HEAD', 'ENGINEER', 'COORDINATOR', 'ADMIN'
    )),
    constraint ck_export_job_pdf_request
        check (format = 'CSV' or request_id is not null)
);

-- Длительность прохождения заявки — вычисляемая колонка, чтобы архив мог
-- сортировать по ней без чтения всех строк в память (archive-export.md, 4).
alter table request
    add column duration_seconds bigint generated always as (
        case
            when closed_at is not null and submitted_at is not null
                then extract(epoch from (closed_at - submitted_at))::bigint
            else null
        end
    ) stored;

create index ix_request_duration on request (duration_seconds);

-- Один одновременный экспорт на пользователя (docs/system/archive-export.md, 6.2).
create unique index ux_export_job_active_user
    on export_job (user_id)
    where status in ('QUEUED', 'RUNNING');

create index ix_export_job_user_created
    on export_job (user_id, created_at desc);
create index ix_export_job_status_created
    on export_job (status, created_at);
create index ix_export_job_expires
    on export_job (status, expires_at)
    where expires_at is not null;
