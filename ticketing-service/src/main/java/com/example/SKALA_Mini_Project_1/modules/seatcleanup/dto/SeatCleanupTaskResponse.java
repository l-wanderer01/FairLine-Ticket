package com.example.SKALA_Mini_Project_1.modules.seatcleanup.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

import com.example.SKALA_Mini_Project_1.modules.seatcleanup.domain.SeatCleanupTask;

public record SeatCleanupTaskResponse(
        UUID taskId,
        UUID bookingId,
        String status,
        int attemptCount,
        OffsetDateTime createdAt,
        OffsetDateTime nextAttemptAt,
        String lastError
) {
    public static SeatCleanupTaskResponse from(SeatCleanupTask task) {
        return new SeatCleanupTaskResponse(
                task.getId(),
                task.getBookingId(),
                task.getStatus().name(),
                task.getAttemptCount(),
                task.getCreatedAt(),
                task.getNextAttemptAt(),
                task.getLastError()
        );
    }
}
