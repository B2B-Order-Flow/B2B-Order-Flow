package com.b2borderflow.core.archive;

/** Состояние асинхронного задания экспорта (docs/system/archive-export.md, 6). */
public enum ExportStatus {
    QUEUED,
    RUNNING,
    READY,
    FAILED,
    EXPIRED
}
