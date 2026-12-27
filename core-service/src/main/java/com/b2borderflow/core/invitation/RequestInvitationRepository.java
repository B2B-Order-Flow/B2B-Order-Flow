package com.b2borderflow.core.invitation;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RequestInvitationRepository extends JpaRepository<RequestInvitation, UUID> {

    /** Блокирует строку приглашения: accept/reject/revoke одного приглашения сериализуются. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from RequestInvitation i where i.id = :id")
    Optional<RequestInvitation> findByIdForUpdate(@Param("id") UUID id);

    boolean existsByRequestIdAndUserIdAndState(UUID requestId, UUID userId, InvitationState state);

    boolean existsByRequestIdAndUserIdAndStateIn(UUID requestId, UUID userId,
                                                  Collection<InvitationState> states);

    boolean existsByRequestIdAndUserId(UUID requestId, UUID userId);

    boolean existsByUserId(UUID userId);

    /** Все приглашения заявки, новые сверху (для карточки и отзыва). */
    List<RequestInvitation> findByRequestIdOrderByGrantedAtDesc(UUID requestId);

    /**
     * Принятые приглашения к ещё не удалённым заявкам: только они являются действующим
     * основанием чтения после отзыва членства. Удалённый черновик доступа не даёт.
     */
    @Query("""
            select count(i) from RequestInvitation i, Request r
            where i.userId = :userId
              and i.state = :state
              and r.id = i.requestId
              and r.deletedAt is null
            """)
    long countByUserIdAndStateForActiveRequest(@Param("userId") UUID userId,
                                               @Param("state") InvitationState state);

    default long countActiveAcceptedByUserId(UUID userId) {
        return countByUserIdAndStateForActiveRequest(userId, InvitationState.ACCEPTED);
    }
}
