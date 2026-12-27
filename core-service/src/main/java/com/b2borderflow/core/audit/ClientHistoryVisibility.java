package com.b2borderflow.core.audit;

import java.util.Set;

/**
 * Правила клиентской истории: клиенту показываются только события жизненного
 * цикла заявки и клиентские действия. Служебные записи (доступ, маршрут,
 * согласования, SLA, экспорт и т.п.) остаются внутренними.
 */
public final class ClientHistoryVisibility {

    private static final Set<String> VISIBLE_ACTIONS = Set.of(
            AuditAction.REQUEST_CREATED.name(),
            AuditAction.REQUEST_FROM_REJECTED_CREATED.name(),
            AuditAction.REQUEST_UPDATED.name(),
            AuditAction.REQUEST_DELETED.name(),
            AuditAction.REQUEST_SUBMITTED.name(),
            AuditAction.REQUEST_STATUS_CHANGED.name(),
            AuditAction.REQUEST_COMMERCIAL_TERMS_SET.name(),
            AuditAction.REQUEST_WORK_STARTED.name(),
            AuditAction.REQUEST_CONTRACT_SENT.name(),
            AuditAction.REQUEST_CONTRACT_CONCLUDED.name(),
            AuditAction.REQUEST_OFFER_ACCEPTED.name(),
            AuditAction.REQUEST_ACT_SENT.name(),
            AuditAction.REQUEST_ACT_SIGNED.name(),
            AuditAction.REQUEST_CLOSED_BY_DEFAULT.name(),
            AuditAction.REQUEST_CANCELLED.name(),
            AuditAction.CANCELLATION_REQUESTED.name(),
            AuditAction.CANCELLATION_TERMS_READY.name(),
            AuditAction.CANCELLATION_APPROVED.name(),
            AuditAction.CANCELLATION_ACCEPTED.name(),
            AuditAction.CANCELLATION_REJECTED.name(),
            AuditAction.CANCELLATION_WITHDRAWN.name(),
            AuditAction.CANCELLATION_EXPIRED.name());

    private ClientHistoryVisibility() {
    }

    /** Действия, которые клиент видит в истории заявки и в PDF-досье. */
    public static Set<String> visibleActions() {
        return VISIBLE_ACTIONS;
    }

    public static boolean isVisible(AuditLog entry) {
        return entry != null && VISIBLE_ACTIONS.contains(entry.getAction());
    }
}
