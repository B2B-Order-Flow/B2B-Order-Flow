package com.b2borderflow.core.cancellation;

import com.b2borderflow.core.common.persistence.AuditableEntity;
import com.b2borderflow.core.request.RequestStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Запрос на отмену — и односторонняя отмена, и отмена по соглашению
 * (docs/system/domain-model.md, 4.5). Не более одного запроса в статусе
 * {@code OPEN} на заявку; ограничение продублировано уникальным индексом.
 */
@Entity
@Table(name = "cancellation_request")
public class CancellationRequest extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "request_id", nullable = false, updatable = false)
    private UUID requestId;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Enumerated(EnumType.STRING)
    @Column(name = "initiator", nullable = false, length = 16)
    private CancellationInitiator initiator;

    @Enumerated(EnumType.STRING)
    @Column(name = "method", nullable = false, length = 16)
    private CancellationMethod method;

    @Column(name = "level_at_request", nullable = false)
    private short levelAtRequest;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private CancellationStatus status = CancellationStatus.OPEN;

    @Column(name = "reason_code", nullable = false, length = 64)
    private String reasonCode;

    @Column(name = "reason_comment", length = 4000)
    private String reasonComment;

    @Enumerated(EnumType.STRING)
    @Column(name = "previous_status", length = 32)
    private RequestStatus previousStatus;

    @Column(name = "cost_amount", precision = 14, scale = 2)
    private BigDecimal costAmount;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "cost_breakdown", nullable = false, columnDefinition = "jsonb")
    private List<Map<String, Object>> costBreakdown = new ArrayList<>();

    @Column(name = "cost_fixed_by")
    private UUID costFixedBy;

    @Column(name = "cost_confirmed_by")
    private UUID costConfirmedBy;

    @Column(name = "approved_by")
    private UUID approvedBy;

    @Column(name = "requested_by", nullable = false, updatable = false)
    private UUID requestedBy;

    @Column(name = "requested_at", nullable = false)
    private OffsetDateTime requestedAt;

    @Column(name = "resolved_at")
    private OffsetDateTime resolvedAt;

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public UUID getRequestId() {
        return requestId;
    }

    public void setRequestId(UUID requestId) {
        this.requestId = requestId;
    }

    public long getVersion() {
        return version;
    }

    public void setVersion(long version) {
        this.version = version;
    }

    public CancellationInitiator getInitiator() {
        return initiator;
    }

    public void setInitiator(CancellationInitiator initiator) {
        this.initiator = initiator;
    }

    public CancellationMethod getMethod() {
        return method;
    }

    public void setMethod(CancellationMethod method) {
        this.method = method;
    }

    public short getLevelAtRequest() {
        return levelAtRequest;
    }

    public void setLevelAtRequest(short levelAtRequest) {
        this.levelAtRequest = levelAtRequest;
    }

    public CancellationStatus getStatus() {
        return status;
    }

    public void setStatus(CancellationStatus status) {
        this.status = status;
    }

    public String getReasonCode() {
        return reasonCode;
    }

    public void setReasonCode(String reasonCode) {
        this.reasonCode = reasonCode;
    }

    public String getReasonComment() {
        return reasonComment;
    }

    public void setReasonComment(String reasonComment) {
        this.reasonComment = reasonComment;
    }

    public RequestStatus getPreviousStatus() {
        return previousStatus;
    }

    public void setPreviousStatus(RequestStatus previousStatus) {
        this.previousStatus = previousStatus;
    }

    public BigDecimal getCostAmount() {
        return costAmount;
    }

    public void setCostAmount(BigDecimal costAmount) {
        this.costAmount = costAmount;
    }

    public List<Map<String, Object>> getCostBreakdown() {
        return costBreakdown;
    }

    public void setCostBreakdown(List<Map<String, Object>> costBreakdown) {
        this.costBreakdown = costBreakdown;
    }

    public UUID getCostFixedBy() {
        return costFixedBy;
    }

    public void setCostFixedBy(UUID costFixedBy) {
        this.costFixedBy = costFixedBy;
    }

    public UUID getCostConfirmedBy() {
        return costConfirmedBy;
    }

    public void setCostConfirmedBy(UUID costConfirmedBy) {
        this.costConfirmedBy = costConfirmedBy;
    }

    public UUID getApprovedBy() {
        return approvedBy;
    }

    public void setApprovedBy(UUID approvedBy) {
        this.approvedBy = approvedBy;
    }

    public UUID getRequestedBy() {
        return requestedBy;
    }

    public void setRequestedBy(UUID requestedBy) {
        this.requestedBy = requestedBy;
    }

    public OffsetDateTime getRequestedAt() {
        return requestedAt;
    }

    public void setRequestedAt(OffsetDateTime requestedAt) {
        this.requestedAt = requestedAt;
    }

    public OffsetDateTime getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(OffsetDateTime resolvedAt) {
        this.resolvedAt = resolvedAt;
    }
}
