package com.example.SKALA_Mini_Project_1.modules.reconciliation.repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.example.SKALA_Mini_Project_1.modules.reconciliation.domain.ReconciliationTask;
import com.example.SKALA_Mini_Project_1.modules.reconciliation.domain.ReconciliationTaskStatus;

import jakarta.persistence.LockModeType;

public interface ReconciliationTaskRepository extends JpaRepository<ReconciliationTask, UUID> {
    boolean existsByBookingIdAndPaymentIdAndMismatchTypeAndStatusIn(
            UUID bookingId,
            UUID paymentId,
            String mismatchType,
            List<ReconciliationTaskStatus> statuses
    );

    long countByStatus(ReconciliationTaskStatus status);

    long countByStatusIn(List<ReconciliationTaskStatus> statuses);

    List<ReconciliationTask> findTop50ByOrderByRequestedAtDesc();

    List<ReconciliationTask> findTop20ByStatusOrderByRequestedAtAsc(ReconciliationTaskStatus status);

    List<ReconciliationTask> findTop20ByStatusOrderByRequestedAtDesc(ReconciliationTaskStatus status);

    List<ReconciliationTask> findTop50ByStatusOrderByRequestedAtDesc(ReconciliationTaskStatus status);

    List<ReconciliationTask> findTop50ByStatusInOrderByRequestedAtAsc(List<ReconciliationTaskStatus> statuses);

    /** Due tasks only, so that tasks waiting for a retry do not fill the batch. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select t from ReconciliationTask t
            where t.status = com.example.SKALA_Mini_Project_1.modules.reconciliation.domain.ReconciliationTaskStatus.REQUESTED
               or (t.status = com.example.SKALA_Mini_Project_1.modules.reconciliation.domain.ReconciliationTaskStatus.RETRY_WAIT
                   and (t.nextRetryAt is null or t.nextRetryAt <= :now))
            order by t.requestedAt asc
            """)
    List<ReconciliationTask> findDueForUpdate(@Param("now") OffsetDateTime now, Limit limit);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<ReconciliationTask> findByPaymentIdAndMismatchTypeInAndStatusIn(
            UUID paymentId,
            Collection<String> mismatchTypes,
            Collection<ReconciliationTaskStatus> statuses
    );
}
