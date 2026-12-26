package com.b2borderflow.core.invitation;

/** Состояния приглашения в одну заявку (docs/business/roles.md, §4.3). */
public enum InvitationState {
    PENDING,
    ACCEPTED,
    REJECTED,
    REVOKED
}
