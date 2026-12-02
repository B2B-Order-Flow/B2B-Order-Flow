package com.b2borderflow.core.approval;

/** Решение согласующего по этапу (docs/system/status-model.md, T08, T09; domain-model.md, 4.3). */
public enum ApprovalDecisionValue {
    APPROVE,
    RETURN,
    REJECT
}
