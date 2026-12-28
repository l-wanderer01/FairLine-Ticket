package com.example.SKALA_Mini_Project_1.modules.seatcleanup.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

@Component
@ConditionalOnProperty(name = "ticketing.seat-cleanup.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class SeatCleanupScheduler {

    private final SeatCleanupService seatCleanupService;

    @Scheduled(fixedDelayString = "${ticketing.seat-cleanup.fixed-delay-ms:5000}")
    public void processDueTasks() {
        seatCleanupService.processDueTasks();
    }
}
