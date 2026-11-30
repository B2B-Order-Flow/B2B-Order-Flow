package com.b2borderflow.core.approval;

import com.b2borderflow.core.common.persistence.CreatedEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Решение согласующего. Журнал только добавляет записи: при пересборке маршрута
 * решение либо сохраняется, либо получает {@code superseded_at}, но не удаляется
 * (docs/system/domain-model.md, 4.3; routing-rules.md, 7.1–7.2).
 */
@Entity
@Table(name = "approval_decision")
public class ApprovalDecision extends CreatedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "stage_id", nullable = false, updatable = false)
    private UUID stageId;

    @Column(name = "decided_by", nullable = false, updatable = false)
    private UUID decidedBy;

    @Enumerated(EnumType.STRING)
    @Column(name = "decision", nullable = false, length = 16)
    private ApprovalDecisionValue decision;

    @Column(name = "comment", length = 4000)
    private String comment;

    @Column(name = "reject_reason_code", length = 64)
    private String rejectReasonCode;

    @Column(name = "scope_hash", nullable = false, updatable = false)
    private String scopeHash;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "scope_snapshot", nullable = false, columnDefinition = "jsonb")
    private Map<String, Object> scopeSnapshot = new HashMap<>();

    @Column(name = "decided_at", nullable = false)
    private OffsetDateTime decidedAt;

    @Column(name = "superseded_at")
    private OffsetDateTime supersededAt;

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public UUID getStageId() {
        return stageId;
    }

    public void setStageId(UUID stageId) {
        this.stageId = stageId;
    }

    public UUID getDecidedBy() {
        return decidedBy;
    }

    public void setDecidedBy(UUID decidedBy) {
        this.decidedBy = decidedBy;
    }

    public ApprovalDecisionValue getDecision() {
        return decision;
    }

    public void setDecision(ApprovalDecisionValue decision) {
        this.decision = decision;
    }

    public String getComment() {
        return comment;
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    public String getRejectReasonCode() {
        return rejectReasonCode;
    }

    public void setRejectReasonCode(String rejectReasonCode) {
        this.rejectReasonCode = rejectReasonCode;
    }

    public String getScopeHash() {
        return scopeHash;
    }

    public void setScopeHash(String scopeHash) {
        this.scopeHash = scopeHash;
    }

    public Map<String, Object> getScopeSnapshot() {
        return scopeSnapshot;
    }

    public void setScopeSnapshot(Map<String, Object> scopeSnapshot) {
        this.scopeSnapshot = scopeSnapshot;
    }

    public OffsetDateTime getDecidedAt() {
        return decidedAt;
    }

    public void setDecidedAt(OffsetDateTime decidedAt) {
        this.decidedAt = decidedAt;
    }

    public OffsetDateTime getSupersededAt() {
        return supersededAt;
    }

    public void setSupersededAt(OffsetDateTime supersededAt) {
        this.supersededAt = supersededAt;
    }
}
