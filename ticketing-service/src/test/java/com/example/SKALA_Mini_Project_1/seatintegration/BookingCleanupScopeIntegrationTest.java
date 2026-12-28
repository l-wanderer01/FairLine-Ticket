package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatReservationService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Issue #27: ending a booking cleans up only the holds and the session that this booking was made with. */
class BookingCleanupScopeIntegrationTest extends BookingCleanupScope {

    @ParameterizedTest
    @ValueSource(strings = {"confirm", "cancel", "expire"})
    void endingABookingReleasesItsHoldAndSessionOnce(String action) throws Exception {
        enter(101);
        enter(102);
        UUID booking = holdAndBook401(101);

        end(booking, action);
        end(booking, action);

        assertThat(owner(401)).isNull();
        assertThat(redis.hasKey(holds(101))).isFalse();
        assertThat(hasAccess(101)).isFalse();
        assertThat(hasAccess(102)).isTrue();
        assertThat(active()).isEqualTo("1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"confirm", "cancel", "expire"})
    void newHoldOfTheSameUserOnTheSameSeatIsKept(String action) throws Exception {
        UUID booking = holdAndBook401(101);
        seats.releaseSeatHold(301L, 401L, 101L);
        seats.reserveSeatTemporary(301L, 401L, 101L);

        end(booking, action);

        assertThat(owner(401)).isEqualTo("101");
        assertThat(redis.opsForSet().members(holds(101))).containsExactly("401");
    }

    @ParameterizedTest(name = "TC-24 {0}")
    @ValueSource(strings = {"confirm", "cancel", "expire"})
    void tc24NewSeatOfTheSameUserIsKept(String action) throws Exception {
        UUID booking = holdAndBook401(101);
        seats.reserveSeatTemporary(301L, 402L, 101L);

        end(booking, action);

        assertThat(owner(401)).isNull();
        assertThat(owner(402)).isEqualTo("101");
        assertThat(redis.opsForSet().members(holds(101))).containsExactly("402");
    }

    @ParameterizedTest
    @ValueSource(strings = {"confirm", "cancel", "expire"})
    void holdOfAnotherUserIsKept(String action) throws Exception {
        UUID booking = holdAndBook401(101);
        seats.releaseSeatHold(301L, 401L, 101L);
        seats.reserveSeatTemporary(301L, 401L, 102L);

        end(booking, action);

        assertThat(owner(401)).isEqualTo("102");
        assertThat(redis.opsForSet().members(holds(102))).containsExactly("401");
    }

    @ParameterizedTest
    @ValueSource(strings = {"confirm", "cancel", "expire"})
    void newSessionOfTheSameUserIsKept(String action) throws Exception {
        enter(101);
        UUID booking = holdAndBook401(101);
        seats.leaveSeatScreen(201L, 301L, 101L);
        enter(101);
        assertThat(active()).isEqualTo("1");

        end(booking, action);

        assertThat(hasAccess(101)).isTrue();
        assertThat(active()).isEqualTo("1");
    }

    @Test
    void tc23ConcurrentLeavesDecrementActiveOnce() throws Exception {
        for (int round = 0; round < 100; round++) {
            redis.delete(activeKey());
            enter(101);
            enter(102);

            long decremented = concurrent(4, index -> seats.leaveSeatScreen(201L, 301L, 101L)).stream()
                    .filter(SeatReservationService.LeaveSeatScreenResult::activeDecremented).count();

            assertThat(active()).as("active after round %d", round).isEqualTo("1");
            assertThat(decremented).isEqualTo(1);
            assertThat(hasAccess(102)).isTrue();
        }
    }

    @Test
    void tc23LeaveAndConfirmationDecrementActiveOnce() throws Exception {
        for (int round = 0; round < 50; round++) {
            resetFixture();
            enter(101);
            enter(102);
            UUID booking = holdAndBook401(101);

            concurrent(2, index -> {
                if (index == 0) seats.leaveSeatScreen(201L, 301L, 101L);
                else end(booking, "confirm");
                return null;
            });

            assertThat(active()).as("active after round %d", round).isEqualTo("1");
            assertThat(owner(401)).isNull();
            assertThat(hasAccess(101)).isFalse();
            assertThat(hasAccess(102)).isTrue();
        }
    }
}
