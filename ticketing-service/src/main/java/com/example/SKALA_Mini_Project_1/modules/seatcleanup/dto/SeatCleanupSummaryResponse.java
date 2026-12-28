package com.example.SKALA_Mini_Project_1.modules.seatcleanup.dto;

import java.time.OffsetDateTime;

public record SeatCleanupSummaryResponse(
        long pendingCount,
        long failedCount,
        OffsetDateTime oldestPendingCreatedAt
) {
}
