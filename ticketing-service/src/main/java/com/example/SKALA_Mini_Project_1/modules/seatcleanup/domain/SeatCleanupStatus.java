package com.example.SKALA_Mini_Project_1.modules.seatcleanup.domain;

public enum SeatCleanupStatus {
    PENDING,
    /** All automatic attempts failed. Waits for a retry by an operator. */
    FAILED
}
