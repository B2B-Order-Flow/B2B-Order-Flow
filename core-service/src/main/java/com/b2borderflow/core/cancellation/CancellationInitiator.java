package com.b2borderflow.core.cancellation;

/** Сторона, инициировавшая отмену (docs/system/domain-model.md, 4.5). */
public enum CancellationInitiator {
    CLIENT,
    OPERATOR
}
