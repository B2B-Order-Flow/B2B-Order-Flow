-- Только свежая отдельная БД b2b_load_test после Flyway и demo migrations.
-- Запуск: psql -v ON_ERROR_STOP=1 -d b2b_load_test -f infra/seed/load-gen/seed.sql
-- Никаких DROP/DELETE; любой guard failure откатывает одну транзакцию целиком.
BEGIN;

DO $$
BEGIN
    IF current_database() <> 'b2b_load_test' THEN
        RAISE EXCEPTION 'Отказ: ожидалась только БД b2b_load_test, текущая: %', current_database();
    END IF;
    IF EXISTS (SELECT 1 FROM request) THEN
        RAISE EXCEPTION 'Отказ: таблица request не пуста';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM app_user u JOIN operator_role r ON r.user_id = u.id
        WHERE u.login = 'm.gromov' AND r.role = 'B2B_HEAD'
    ) THEN
        RAISE EXCEPTION 'Отказ: после demo migrations не найден m.gromov с ролью B2B_HEAD';
    END IF;
END $$;

-- Итоговые количества: 1000 компаний и 2000 пользователей с учётом demo migrations.
INSERT INTO company (name, inn, status)
SELECT format('Нагрузочная компания %s', n), lpad((8000000000 + n)::text, 10, '0'), 'ACTIVE'
FROM generate_series(1, 1000 - (SELECT count(*) FROM company)) AS n;

INSERT INTO app_user (login, password_hash, full_name, email, is_active)
SELECT format('load.user.%s', n), 'NO_LOGIN_LOAD_TEST_ACCOUNT', format('Нагрузочный пользователь %s', n),
       format('load.user.%s@invalid.test', n), false
FROM generate_series(1, 2000 - (SELECT count(*) FROM app_user)) AS n;

WITH companies AS (
    SELECT id, row_number() OVER (ORDER BY inn) AS rn FROM company
), users AS (
    SELECT id, row_number() OVER (ORDER BY login) AS rn FROM app_user
), m AS (
    SELECT id FROM app_user WHERE login = 'a.smirnova'
)
INSERT INTO request (
    number, company_id, created_by, manager_id, status, status_changed_at,
    request_class, commitment_level, address, requested_speed_mbps, segment,
    is_gov_customer, debt_amount, tech_result, capex, construction_days,
    submitted_at, closed_at, created_at, updated_at
)
SELECT format('REQ-2026-%s', lpad(g.n::text, 6, '0')),
       c.id,
       u.id,
       m.id,
       CASE WHEN g.n <= 10000 THEN 'CLOSED' WHEN g.n > 19980 THEN 'IN_APPROVAL' ELSE 'REJECTED' END,
       timestamptz '2026-01-01 00:00:00+00' + (g.n || ' minutes')::interval,
       CASE WHEN g.n % 3 = 0 THEN 'LARGE' ELSE 'STANDARD' END,
       (g.n % 4)::smallint,
       format('Тестовый адрес %s, Москва', g.n),
       100 + (g.n % 900),
       (ARRAY['SMB', 'LARGE', 'STRATEGIC'])[1 + (g.n % 3)],
       (g.n % 5 = 0),
       (g.n % 10000)::numeric(14,2),
       CASE WHEN g.n <= 10000 OR g.n > 19980 THEN 'AVAILABLE' ELSE 'NONE' END,
       (g.n % 2000000)::numeric(14,2),
       10 + (g.n % 90),
       timestamptz '2026-01-01 00:00:00+00' + (g.n || ' minutes')::interval,
       CASE WHEN g.n <= 19980 THEN timestamptz '2026-02-01 00:00:00+00' + (g.n || ' minutes')::interval END,
       timestamptz '2025-12-01 00:00:00+00' + (g.n || ' minutes')::interval,
       timestamptz '2026-02-01 00:00:00+00' + (g.n || ' minutes')::interval
FROM generate_series(1, 20000) AS g(n)
JOIN companies c ON c.rn = 1 + ((g.n - 1) % (SELECT count(*) FROM companies))
JOIN users u ON u.rn = 1 + ((g.n - 1) % (SELECT count(*) FROM users))
CROSS JOIN m;

INSERT INTO request_stage (request_id, route_version, type, status, queue_role, created_at, updated_at, finished_at)
SELECT r.id, 1, (ARRAY['TECH_CHECK','LEGAL_APPROVAL','FINANCE_APPROVAL','PROCUREMENT_APPROVAL',
                        'MGMT_APPROVAL','CONTRACT_SIGNING','INSTALLATION','CLOSING'])[s.n],
       CASE WHEN r.status = 'IN_APPROVAL' AND s.n = 5 THEN 'QUEUED'
            WHEN r.status = 'IN_APPROVAL' AND s.n > 5 THEN 'SUPERSEDED'
            WHEN r.status = 'REJECTED' AND s.n = 1 THEN 'REJECTED'
            WHEN r.status = 'REJECTED' THEN 'CANCELLED'
            ELSE 'DONE' END,
       (ARRAY['TECH_SPECIALIST','LAWYER','FINANCE_CONTROLLER','PROCUREMENT_SPECIALIST',
              'B2B_HEAD','SALES_MANAGER','ENGINEER','SALES_MANAGER'])[s.n],
       r.created_at + (s.n || ' hours')::interval,
       r.submitted_at + (s.n || ' hours')::interval,
       CASE WHEN r.status = 'IN_APPROVAL' AND s.n = 5 THEN NULL ELSE r.submitted_at + (s.n || ' hours')::interval END
FROM request r CROSS JOIN generate_series(1, 8) AS s(n);

INSERT INTO audit_log (created_at, actor_id, actor_role, company_id, request_id, action, entity_type,
                       entity_id, from_status, to_status, comment, details)
SELECT r.created_at + (a.n || ' minutes')::interval, r.created_by, 'B2B_HEAD', r.company_id, r.id,
       CASE WHEN a.n = 1 THEN 'REQUEST_SUBMITTED' ELSE 'REQUEST_STATUS_CHANGED' END,
       'REQUEST', r.id, NULL, r.status, 'Synthetic load-test history', jsonb_build_object('sequence', a.n)
FROM request r CROSS JOIN generate_series(1, 25) AS a(n);

INSERT INTO notification (recipient_user_id, request_id, event_type, payload, created_at, read_at, published_at)
SELECT r.created_by, r.id,
       CASE WHEN r.status = 'CLOSED' THEN 'REQUEST_CLOSED' ELSE 'STATUS_CHANGED' END,
       jsonb_build_object('number', r.number, 'synthetic', true),
       r.updated_at + (n.n || ' minutes')::interval,
       CASE WHEN n.n % 2 = 0 THEN r.updated_at + (n.n || ' minutes')::interval END,
       r.updated_at + (n.n || ' minutes')::interval
FROM request r CROSS JOIN generate_series(1, 10) AS n(n);

SELECT setval('request_number_seq', 20000);
COMMIT;
ANALYZE request;
ANALYZE request_stage;
ANALYZE audit_log;
ANALYZE notification;
