package com.b2borderflow.core.cancellation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Причина отмены из справочника {@code cancel_reason} (docs/system/api-contract.md, 6.11). */
@Entity
@Table(name = "cancel_reason")
public class CancelReason {

    @Id
    @Column(name = "code", nullable = false, length = 64)
    private String code;

    @Column(name = "title", nullable = false)
    private String title;

    @Column(name = "party", nullable = false, length = 16)
    private String party;

    @Column(name = "requires_comment", nullable = false)
    private boolean requiresComment;

    @Column(name = "active", nullable = false)
    private boolean active = true;

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getParty() {
        return party;
    }

    public void setParty(String party) {
        this.party = party;
    }

    public boolean isRequiresComment() {
        return requiresComment;
    }

    public void setRequiresComment(boolean requiresComment) {
        this.requiresComment = requiresComment;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }
}
