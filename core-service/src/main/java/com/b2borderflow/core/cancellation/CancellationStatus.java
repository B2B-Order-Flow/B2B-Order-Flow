package com.b2borderflow.core.cancellation;

/** Статус запроса на отмену (docs/system/domain-model.md, 4.5). */
public enum CancellationStatus {
    OPEN,
    ACCEPTED,
    WITHDRAWN,
    REJECTED,
    EXPIRED
}
