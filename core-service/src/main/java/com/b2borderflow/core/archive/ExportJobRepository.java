package com.b2borderflow.core.archive;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface ExportJobRepository extends JpaRepository<ExportJob, UUID> {

    Optional<ExportJob> findByIdAndUserId(UUID id, UUID userId);

    boolean existsByUserIdAndStatusIn(UUID userId, Collection<ExportStatus> statuses);

    List<ExportJob> findByStatusAndExpiresAtBefore(ExportStatus status, OffsetDateTime moment);

    /**
     * Забирает одно задание в работу с блокировкой строки: два экземпляра ядра
     * не должны выгружать один и тот же файл. {@code SKIP LOCKED} освобождает
     * параллельного читателя.
     */
    @Query(value = """
            select * from export_job
            where status = 'QUEUED'
            order by created_at
            limit 1
            for update skip locked
            """, nativeQuery = true)
    List<ExportJob> lockNextQueued();
}
