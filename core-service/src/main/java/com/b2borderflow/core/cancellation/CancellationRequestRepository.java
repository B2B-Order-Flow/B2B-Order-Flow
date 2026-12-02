package com.b2borderflow.core.cancellation;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CancellationRequestRepository extends JpaRepository<CancellationRequest, UUID> {

    Optional<CancellationRequest> findFirstByRequestIdAndStatusOrderByRequestedAtDesc(
            UUID requestId, CancellationStatus status);

    boolean existsByRequestIdAndStatus(UUID requestId, CancellationStatus status);

    Page<CancellationRequest> findByRequestIdOrderByRequestedAtDesc(UUID requestId, Pageable pageable);

    List<CancellationRequest> findByRequestIdOrderByRequestedAtDesc(UUID requestId);
}
