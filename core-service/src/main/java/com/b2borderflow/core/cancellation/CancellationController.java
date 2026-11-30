package com.b2borderflow.core.cancellation;

import com.b2borderflow.core.api.CancellationApi;
import com.b2borderflow.core.api.model.CancellationCostsPayload;
import com.b2borderflow.core.api.model.CancellationReasonPayload;
import com.b2borderflow.core.api.model.CancellationRejectPayload;
import com.b2borderflow.core.api.model.CancellationRequestPage;
import com.b2borderflow.core.api.model.CancellationRequestView;
import com.b2borderflow.core.api.model.ConfirmCostsPayload;
import com.b2borderflow.core.api.model.RequestView;
import com.b2borderflow.core.api.model.VersionedAction;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** HTTP-слой отмены по уровням обязательств (T19–T22). */
@RestController
public class CancellationController implements CancellationApi {

    private final CancellationService cancellationService;

    public CancellationController(CancellationService cancellationService) {
        this.cancellationService = cancellationService;
    }

    @Override
    public ResponseEntity<RequestView> cancelRequest(UUID requestId,
                                                    CancellationReasonPayload payload) {
        return ResponseEntity.ok(cancellationService.cancelUnilateral(requestId, payload));
    }

    @Override
    public ResponseEntity<CancellationRequestView> createCancellationRequest(
            UUID requestId, CancellationReasonPayload payload, UUID idempotencyKey) {
        return ResponseEntity.status(201).body(
                cancellationService.createAgreement(requestId, payload, idempotencyKey));
    }

    @Override
    public ResponseEntity<CancellationRequestPage> listCancellationRequests(
            UUID requestId, Integer page, Integer size) {
        return ResponseEntity.ok(cancellationService.list(requestId, page, size));
    }

    @Override
    public ResponseEntity<CancellationRequestView> setCancellationCosts(
            UUID cancellationId, CancellationCostsPayload payload) {
        return ResponseEntity.ok(cancellationService.setCosts(cancellationId, payload));
    }

    @Override
    public ResponseEntity<CancellationRequestView> confirmCancellationCosts(
            UUID cancellationId, ConfirmCostsPayload payload) {
        return ResponseEntity.ok(cancellationService.confirmCosts(cancellationId, payload));
    }

    @Override
    public ResponseEntity<CancellationRequestView> approveCancellation(
            UUID cancellationId, VersionedAction action) {
        return ResponseEntity.ok(cancellationService.approve(cancellationId, action));
    }

    @Override
    public ResponseEntity<CancellationRequestView> acceptCancellation(
            UUID cancellationId, VersionedAction action) {
        return ResponseEntity.ok(cancellationService.accept(cancellationId, action));
    }

    @Override
    public ResponseEntity<CancellationRequestView> rejectCancellation(
            UUID cancellationId, CancellationRejectPayload payload) {
        return ResponseEntity.ok(cancellationService.reject(cancellationId, payload));
    }

    @Override
    public ResponseEntity<CancellationRequestView> withdrawCancellation(
            UUID cancellationId, VersionedAction action) {
        return ResponseEntity.ok(cancellationService.withdraw(cancellationId, action));
    }
}
