package com.b2borderflow.core.cancellation;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CancelReasonRepository extends JpaRepository<CancelReason, String> {

    Optional<CancelReason> findByCodeAndActiveTrue(String code);

    List<CancelReason> findByActiveTrueOrderByPartyAscTitleAsc();
}
