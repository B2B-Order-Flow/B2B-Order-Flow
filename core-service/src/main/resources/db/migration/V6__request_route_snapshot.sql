-- Final route fixed at T06 (routing-rules.md, 6.1). Wave 2 must use this snapshot:
-- changing routing_config thresholds applies only on the next route rebuild, not
-- between approval waves of an already fixed route.

alter table request add column route_snapshot jsonb;
