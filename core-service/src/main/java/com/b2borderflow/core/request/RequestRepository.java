package com.b2borderflow.core.request;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RequestRepository extends JpaRepository<Request, UUID>, JpaSpecificationExecutor<Request> {

    Optional<Request> findByIdAndDeletedAtIsNull(UUID id);

    /**
     * Блокирует заявку на время решения согласующего: два параллельных решения
     * одной волны должны видеть решения друг друга, иначе T11 может потеряться.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Request r where r.id = :id and r.deletedAt is null")
    Optional<Request> findForUpdate(@Param("id") UUID id);

    boolean existsByNumber(String number);
}
