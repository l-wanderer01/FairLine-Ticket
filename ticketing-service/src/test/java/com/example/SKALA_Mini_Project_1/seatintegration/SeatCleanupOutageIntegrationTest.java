package com.example.SKALA_Mini_Project_1.seatintegration;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Issue #27: Redis does not answer while a booking ends. The real scheduler finishes the cleanup afterwards. */
@TestPropertySource(properties = {
        "ticketing.seat-cleanup.scheduling.enabled=true",
        "ticketing.seat-cleanup.fixed-delay-ms=200",
        "ticketing.seat-cleanup.retry.initial-backoff-ms=200",
        "spring.data.redis.timeout=300ms"
})
class SeatCleanupOutageIntegrationTest extends BookingCleanupScope {

    @ParameterizedTest
    @ValueSource(strings = {"confirm", "cancel", "expire"})
    void cleanupIsFinishedAfterRedisRecovers(String action) throws Exception {
        enter(101);
        enter(102);
        UUID booking = holdAndBook401(101);

        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            end(booking, action);
            assertThat(jdbc.queryForObject("select status from ticketing.bookings where id=?", String.class, booking))
                    .as("the booking is committed without Redis")
                    .isEqualTo("confirm".equals(action) ? "CONFIRMED" : "CANCELED");
            Thread.sleep(1500); // long enough for at least one failed retry
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }

        // Far below the 5 minute TTL, so an expired key cannot make this pass.
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(owner(401)).isNull();
            assertThat(hasAccess(101)).isFalse();
            assertThat(active()).isEqualTo("1");
        });
        assertThat(hasAccess(102)).isTrue();
    }
}
