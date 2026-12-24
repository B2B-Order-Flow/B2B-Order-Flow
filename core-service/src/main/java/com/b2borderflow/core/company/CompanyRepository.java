package com.b2borderflow.core.company;

import java.util.Optional;
import java.util.UUID;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CompanyRepository extends JpaRepository<Company, UUID> {

    Optional<Company> findByInn(String inn);

    /**
     * Блокирует строку компании на время решения администратора или повторной подачи,
     * чтобы устаревший снимок статуса не перезаписал более новое решение.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Company c where c.id = :id")
    Optional<Company> findByIdForUpdate(@Param("id") UUID id);

    boolean existsByInnAndStatus(String inn, CompanyStatus status);

    Page<Company> findByStatus(CompanyStatus status, Pageable pageable);
}
