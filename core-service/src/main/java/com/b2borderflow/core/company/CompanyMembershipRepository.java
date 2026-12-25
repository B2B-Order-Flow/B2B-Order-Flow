package com.b2borderflow.core.company;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CompanyMembershipRepository extends JpaRepository<CompanyMembership, UUID> {

    List<CompanyMembership> findByUserIdAndRemovedAtIsNullOrderByAddedAtAsc(UUID userId);

    Optional<CompanyMembership> findFirstByUserIdAndCompanyIdAndRemovedAtIsNull(UUID userId, UUID companyId);

    /**
     * Активное членство с блокировкой строки на время изменения: параллельные
     * замены ролей и удаление одного сотрудника выполняются последовательно.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select m from CompanyMembership m
            where m.companyId = :companyId
              and m.userId = :userId
              and m.removedAt is null
            """)
    Optional<CompanyMembership> findActiveForUpdate(@Param("companyId") UUID companyId,
                                                    @Param("userId") UUID userId);

    List<CompanyMembership> findByCompanyIdInAndRemovedAtIsNull(Collection<UUID> companyIds);

    List<CompanyMembership> findByCompanyIdAndRemovedAtIsNullOrderByAddedAtAsc(UUID companyId);

    boolean existsByUserIdAndRemovedAtIsNotNull(UUID userId);

    long countByUserIdAndRemovedAtIsNull(UUID userId);
}
