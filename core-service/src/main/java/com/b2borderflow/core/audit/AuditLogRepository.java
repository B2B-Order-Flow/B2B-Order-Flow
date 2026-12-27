package com.b2borderflow.core.audit;

import java.util.Collection;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditLogRepository extends JpaRepository<AuditLog, UUID> {

    Page<AuditLog> findByRequestIdOrderByCreatedAtAsc(UUID requestId, Pageable pageable);

    /** Клиентская история: только действия из белого списка, пагинация по отфильтрованной выборке. */
    Page<AuditLog> findByRequestIdAndActionInOrderByCreatedAtAsc(UUID requestId,
                                                               Collection<String> actions,
                                                               Pageable pageable);
}
