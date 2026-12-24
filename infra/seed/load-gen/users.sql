-- Только после seed.sql на временном стенде b2b_load_test.
BEGIN;

DO $$
BEGIN
    IF current_database() <> 'b2b_load_test' THEN
        RAISE EXCEPTION 'Отказ: ожидалась только БД b2b_load_test';
    END IF;
    IF (SELECT count(*) FROM request) <> 20000 THEN
        RAISE EXCEPTION 'Отказ: ожидалось ровно 20000 синтетических заявок';
    END IF;
    IF EXISTS (SELECT 1 FROM app_user WHERE login LIKE 'k6.user.%') THEN
        RAISE EXCEPTION 'Отказ: логины k6.user.* уже существуют';
    END IF;
    IF (SELECT count(*)
        FROM generate_series(1, 300) AS gs(n)
        JOIN app_user u ON u.login = format('load.user.%s', gs.n)
        WHERE NOT u.is_active) <> 300 THEN
        RAISE EXCEPTION 'Отказ: не найдены 300 ожидаемых неактивных load.user.N';
    END IF;
    IF (SELECT count(*) FROM company
        WHERE inn IN ('770112345127', '7725012341', '5050123455', '7844002230')
          AND status = 'ACTIVE') <> 4 THEN
        RAISE EXCEPTION 'Отказ: одна из четырёх целевых компаний отсутствует или неактивна';
    END IF;
    IF (SELECT count(*) FROM request
        WHERE number BETWEEN 'REQ-2026-000001' AND 'REQ-2026-010000'
          AND status = 'CLOSED') < 2400 THEN
        RAISE EXCEPTION 'Отказ: нет 2400 завершённых заявок для назначения менеджерам';
    END IF;
END $$;

CREATE TEMP TABLE k6_account_plan ON COMMIT DROP AS
WITH numbered AS (
    SELECT n, mod(n - 1, 20) AS slot
    FROM generate_series(1, 300) AS gs(n)
), client_rows AS (
    SELECT n, row_number() OVER (ORDER BY n) AS client_row
    FROM numbered
    WHERE slot BETWEEN 3 AND 12
), company_map(company_no, inn) AS (
    VALUES (1, '770112345127'), (2, '7725012341'),
           (3, '5050123455'), (4, '7844002230')
)
SELECT num.n,
       num.slot,
       u.id AS user_id,
       format('k6.user.%s', num.n) AS new_login,
       CASE
           WHEN num.slot BETWEEN 3 AND 12 THEN 'CLIENT_REQUESTER'
           WHEN num.slot BETWEEN 13 AND 16 THEN 'SALES_MANAGER'
           WHEN num.slot IN (17, 18) THEN 'TECH_SPECIALIST'
           WHEN num.slot IN (2, 19) THEN 'LAWYER'
           ELSE 'B2B_HEAD'
       END AS role,
       co.inn AS company_inn
FROM numbered num
JOIN app_user u ON u.login = format('load.user.%s', num.n) AND NOT u.is_active
LEFT JOIN client_rows cr ON cr.n = num.n
LEFT JOIN company_map co ON co.company_no = mod(cr.client_row - 1, 4) + 1;

UPDATE app_user u
SET login = p.new_login,
    password_hash = template.password_hash,
    full_name = format('Нагрузочный пользователь %s', p.n),
    email = format('k6.user.%s@invalid.test', p.n),
    is_active = true,
    updated_at = now()
FROM k6_account_plan p
CROSS JOIN (SELECT password_hash FROM app_user WHERE login = 'a.sokolov') AS template
WHERE u.id = p.user_id;

INSERT INTO operator_role (user_id, role)
SELECT user_id, role
FROM k6_account_plan
WHERE role IN ('SALES_MANAGER', 'TECH_SPECIALIST', 'LAWYER', 'B2B_HEAD');

WITH memberships AS (
    INSERT INTO company_membership (company_id, user_id, added_by)
    SELECT c.id, p.user_id, owner.id
    FROM k6_account_plan p
    JOIN company c ON c.inn = p.company_inn AND c.status = 'ACTIVE'
    JOIN company_membership cm ON cm.company_id = c.id AND cm.removed_at IS NULL
    JOIN membership_role mr ON mr.membership_id = cm.id AND mr.role = 'CLIENT_OWNER'
    JOIN app_user owner ON owner.id = cm.user_id
    WHERE p.role = 'CLIENT_REQUESTER'
    RETURNING id
)
INSERT INTO membership_role (membership_id, role)
SELECT id, 'CLIENT_REQUESTER' FROM memberships;

WITH managers AS (
    SELECT user_id, row_number() OVER (ORDER BY n) AS manager_no
    FROM k6_account_plan
    WHERE role = 'SALES_MANAGER'
), finished_requests AS (
    SELECT id, row_number() OVER (ORDER BY number) AS request_no
    FROM request
    WHERE number BETWEEN 'REQ-2026-000001' AND 'REQ-2026-010000'
      AND status = 'CLOSED'
    ORDER BY number
    LIMIT 2400
)
UPDATE request r
SET manager_id = m.user_id
FROM finished_requests f
JOIN managers m ON m.manager_no = mod(f.request_no - 1, 60) + 1
WHERE r.id = f.id;

DO $$
BEGIN
    IF (SELECT count(*) FROM app_user WHERE login LIKE 'k6.user.%' AND is_active) <> 300 THEN
        RAISE EXCEPTION 'Отказ: итоговое число активных k6.user.* не равно 300';
    END IF;
    IF (SELECT count(*) FROM k6_account_plan WHERE role = 'CLIENT_REQUESTER') <> 150
       OR (SELECT count(*) FROM k6_account_plan WHERE role = 'SALES_MANAGER') <> 60
       OR (SELECT count(*) FROM k6_account_plan WHERE role = 'TECH_SPECIALIST') <> 30
       OR (SELECT count(*) FROM k6_account_plan WHERE role = 'LAWYER') <> 30
       OR (SELECT count(*) FROM k6_account_plan WHERE role = 'B2B_HEAD') <> 30 THEN
        RAISE EXCEPTION 'Отказ: неверное распределение ролей по слотам';
    END IF;
    IF EXISTS (SELECT 1 FROM k6_account_plan p LEFT JOIN request r ON p.user_id = r.manager_id
               WHERE p.role = 'SALES_MANAGER' GROUP BY p.user_id HAVING count(r.id) <> 40) THEN
        RAISE EXCEPTION 'Отказ: у менеджера должно быть 40 заявок';
    END IF;
    IF (SELECT count(*) FROM request r
        JOIN k6_account_plan p ON p.user_id = r.manager_id
        WHERE p.role = 'SALES_MANAGER'
          AND r.number BETWEEN 'REQ-2026-000001' AND 'REQ-2026-010000'
          AND r.status = 'CLOSED') <> 2400 THEN
        RAISE EXCEPTION 'Отказ: менеджерам не назначено ровно 2400 завершённых заявок';
    END IF;
END $$;

-- У каждой из двух ролей 20 задач в очереди и по одной в работе на сотрудника.
-- Берём 100 синтетических заявок из выборки REJECTED, не меняя размер базы.
CREATE TEMP TABLE k6_work ON COMMIT DROP AS
WITH staff AS (
    SELECT role, user_id, row_number() OVER (PARTITION BY role ORDER BY n) AS pos
    FROM k6_account_plan WHERE role IN ('TECH_SPECIALIST', 'LAWYER')
), jobs AS (
    SELECT id, CASE WHEN number <= 'REQ-2026-010050' THEN 'TECH_SPECIALIST' ELSE 'LAWYER' END AS role,
           mod(right(number, 6)::int - 1, 50) + 1 AS pos
    FROM request WHERE status = 'REJECTED' AND number BETWEEN 'REQ-2026-010001' AND 'REQ-2026-010100'
)
SELECT jobs.id, jobs.role, staff.user_id
FROM jobs LEFT JOIN staff USING (role, pos);

UPDATE request r SET closed_at = NULL, commitment_level = 0,
    status = CASE WHEN w.role = 'LAWYER' THEN 'IN_APPROVAL' ELSE 'TECH_CHECK' END
FROM k6_work w WHERE r.id = w.id;

UPDATE request_stage s
SET status = CASE WHEN s.queue_role = w.role THEN
                     CASE WHEN w.user_id IS NULL THEN 'QUEUED' ELSE 'IN_PROGRESS' END
                  WHEN s.type = 'TECH_CHECK' THEN 'DONE' ELSE 'SUPERSEDED' END,
    finished_at = CASE WHEN s.queue_role <> w.role THEN s.finished_at END,
    taken_at = CASE WHEN s.queue_role = w.role AND w.user_id IS NOT NULL THEN now() END,
    assignee_id = CASE WHEN s.queue_role = w.role THEN w.user_id END
FROM k6_work w WHERE s.request_id = w.id;

DO $$
BEGIN
    IF (SELECT count(*) FROM k6_work) <> 100 OR (SELECT count(user_id) FROM k6_work) <> 60 THEN
        RAISE EXCEPTION 'Отказ: неверное распределение активных задач';
    END IF;
END $$;
COMMIT;
ANALYZE request;
ANALYZE request_stage;
