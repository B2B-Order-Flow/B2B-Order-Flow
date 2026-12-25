package com.b2borderflow.core.company;

import com.b2borderflow.core.domain.Role;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface MembershipRoleRepository extends JpaRepository<MembershipRole, MembershipRoleId> {

    List<MembershipRole> findByIdMembershipId(UUID membershipId);

    List<MembershipRole> findByIdMembershipIdIn(Collection<UUID> membershipIds);

    /** Роль, которая была у пользователя в уже удалённом членстве (EC-17). */
    @Query("""
            select count(r) from MembershipRole r
            where r.id.role = :role
              and exists (select 1 from CompanyMembership m
                          where m.id = r.id.membershipId
                            and m.userId = :userId
                            and m.removedAt is not null)
            """)
    long countRevokedRole(@Param("userId") UUID userId, @Param("role") Role role);
}
