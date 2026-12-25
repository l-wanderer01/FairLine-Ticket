package com.example.SKALA_Mini_Project_1.modules.events.cleanup;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

@Component
@ConditionalOnProperty(name = "ticketing.outbox.cleanup.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class OutboxCleanupScheduler {

    private final OutboxCleanupService outboxCleanupService;

    @Scheduled(fixedDelayString = "${ticketing.outbox.cleanup.fixed-delay-ms:3600000}")
    public void cleanUp() {
        outboxCleanupService.cleanUp();
    }
}
