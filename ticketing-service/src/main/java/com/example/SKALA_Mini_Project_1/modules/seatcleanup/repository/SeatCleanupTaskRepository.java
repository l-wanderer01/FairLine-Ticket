package com.example.SKALA_Mini_Project_1.modules.seatcleanup.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.example.SKALA_Mini_Project_1.modules.seatcleanup.domain.SeatCleanupStatus;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.domain.SeatCleanupTask;

public interface SeatCleanupTaskRepository extends JpaRepository<SeatCleanupTask, UUID> {

    /** SKIP LOCKED: several service instances work on different tasks instead of waiting for each other. */
    @Query(
            value = """
                    SELECT *
                    FROM ticketing.seat_cleanup_tasks
                    WHERE status = 'PENDING' AND next_attempt_at <= :now
                    ORDER BY next_attempt_at
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """,
            nativeQuery = true
    )
    Optional<SeatCleanupTask> lockNextDue(@Param("now") OffsetDateTime now);

    long countByStatus(SeatCleanupStatus status);

    Optional<SeatCleanupTask> findFirstByStatusOrderByCreatedAtAsc(SeatCleanupStatus status);

    List<SeatCleanupTask> findTop50ByStatusOrderByCreatedAtAsc(SeatCleanupStatus status);
}
