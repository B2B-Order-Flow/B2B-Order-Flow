package com.b2borderflow.core.approval;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ApprovalDecisionRepository extends JpaRepository<ApprovalDecision, UUID> {

    Optional<ApprovalDecision> findFirstByStageIdAndSupersededAtIsNullOrderByDecidedAtDesc(UUID stageId);

    List<ApprovalDecision> findByStageIdInAndSupersededAtIsNullOrderByDecidedAtAsc(Collection<UUID> stageIds);

    List<ApprovalDecision> findByStageIdInOrderByDecidedAtAsc(Collection<UUID> stageIds);
}
