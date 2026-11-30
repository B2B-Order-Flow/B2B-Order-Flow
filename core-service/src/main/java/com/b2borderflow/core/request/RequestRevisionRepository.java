package com.b2borderflow.core.request;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RequestRevisionRepository extends JpaRepository<RequestRevision, UUID> {

    Optional<RequestRevision> findTopByRequestIdOrderByRevisionNoDesc(UUID requestId);

    Page<RequestRevision> findByRequestId(UUID requestId, Pageable pageable);

    List<RequestRevision> findAllByRequestIdOrderByRevisionNoAsc(UUID requestId);
}
