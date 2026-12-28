package com.example.SKALA_Mini_Project_1.modules.seatcleanup.domain;

import java.time.OffsetDateTime;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * Redis cleanup that is still to be done for an ended booking. Written in the transaction that ends the booking and
 * deleted when the cleanup has succeeded. The seats, hold tokens and session are read from the booking.
 */
@Entity
@Table(name = "seat_cleanup_tasks", schema = "ticketing",
        indexes = @Index(name = "seat_cleanup_tasks_due_idx", columnList = "status, next_attempt_at"))
@Getter
@Setter
public class SeatCleanupTask {

    @Id
    @Column(name = "id", nullable = false, columnDefinition = "uuid")
    private UUID id;

    @Column(name = "booking_id", nullable = false, columnDefinition = "uuid")
    private UUID bookingId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private SeatCleanupStatus status;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "next_attempt_at", nullable = false)
    private OffsetDateTime nextAttemptAt;

    @Column(name = "last_error", length = 1000)
    private String lastError;
}
