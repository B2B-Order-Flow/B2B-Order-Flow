-- Запускать только после seed.sql на БД b2b_load_test.
-- Соответствует фильтру status=CLOSED и sort=closedAt,desc;
-- id DESC добавлен ядром для стабильного порядка равных closedAt.
EXPLAIN (ANALYZE, BUFFERS, VERBOSE)
SELECT r.*
FROM request r
WHERE r.deleted_at IS NULL AND r.status = 'CLOSED'
ORDER BY r.closed_at DESC, r.id DESC
LIMIT 20 OFFSET 0;
