package com.b2borderflow.core.invitation;

import com.b2borderflow.core.api.InvitationsApi;
import com.b2borderflow.core.api.model.CreateRequestInvitationPayload;
import com.b2borderflow.core.api.model.RequestInvitationView;
import com.b2borderflow.core.api.model.RequestInvitationList;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** HTTP-слой приглашений в заявку: контроллер только вызывает сервис. */
@RestController
public class RequestInvitationController implements InvitationsApi {

    private final RequestInvitationService invitationService;

    public RequestInvitationController(RequestInvitationService invitationService) {
        this.invitationService = invitationService;
    }

    @Override
    public ResponseEntity<RequestInvitationList> listRequestInvitations(UUID requestId) {
        return ResponseEntity.ok(invitationService.list(requestId));
    }

    @Override
    public ResponseEntity<RequestInvitationView> createRequestInvitation(
            UUID requestId, CreateRequestInvitationPayload createRequestInvitationPayload) {
        RequestInvitationView view = invitationService.create(requestId, createRequestInvitationPayload);
        return ResponseEntity
                .created(URI.create("/internal/v1/invitations/" + view.getId()))
                .body(view);
    }

    @Override
    public ResponseEntity<RequestInvitationView> getRequestInvitation(UUID invitationId) {
        return ResponseEntity.ok(invitationService.get(invitationId));
    }

    @Override
    public ResponseEntity<RequestInvitationView> acceptRequestInvitation(UUID invitationId) {
        return ResponseEntity.ok(invitationService.accept(invitationId));
    }

    @Override
    public ResponseEntity<RequestInvitationView> rejectRequestInvitation(UUID invitationId) {
        return ResponseEntity.ok(invitationService.reject(invitationId));
    }

    @Override
    public ResponseEntity<RequestInvitationView> revokeRequestInvitation(UUID invitationId) {
        return ResponseEntity.ok(invitationService.revoke(invitationId));
    }
}
