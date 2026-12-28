package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.global.redis.RedisKeyGenerator;
import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository;
import com.example.SKALA_Mini_Project_1.modules.seats.repository.SeatRepository;
import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatReservationService;
import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatSessionService;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** Issue #29: leaving the seat screen while single Redis calls fail. */
class SeatLeaveFailureIntegrationTest extends BookingCleanupScope {

    @Autowired SeatRepository seatRepository;

    @BeforeEach
    void enterAndHoldThreeSeats() {
        enter(101);
        enter(102);
        seats.holdSeatsBatch(201L, List.of(401L, 402L, 403L), 101L);
    }

    @ParameterizedTest(name = "connection lost from script {0}")
    @ValueSource(ints = {1, 2, 3})
    void connectionLossReleasesAllSeatsOrNone(int lostFrom) {
        try {
            serviceFailingAt(call -> call >= lostFrom).leaveSeatScreen(201L, 301L, 101L);
        } catch (RedisConnectionFailureException expected) {
            // Not thrown if leaving needs fewer scripts than this.
        }
        assertThat(heldSeats()).isIn(0L, 3L);
        assertThat(redis.opsForSet().members(holds(101))).hasSize((int) heldSeats());
    }

    @Test
    void sessionIsClosedAlthoughTheReleaseFails() {
        assertFails(call -> call == 1);
        assertThat(redis.hasKey(RedisKeyGenerator.seatAccessKey(101L, 201L, 301L))).isFalse();
        assertThat(active()).isEqualTo("1");
        assertThat(hasAccess(102)).isTrue();
    }

    @Test
    void leavingAgainAfterAFailureReleasesTheRest() {
        assertFails(call -> call == 1);
        seats.leaveSeatScreen(201L, 301L, 101L);
        assertThat(heldSeats()).isZero();
        assertThat(redis.hasKey(holds(101))).isFalse();
        assertThat(active()).as("active is decremented once").isEqualTo("1");
    }

    @Test
    void seatsTakenOverByAnotherUserAreKept() {
        redis.delete(key(402)); // what the TTL does
        seats.holdSeatsBatch(201L, List.of(402L), 102L);

        assertThat(seats.leaveSeatScreen(201L, 301L, 101L).releasedSeatCount()).isEqualTo(2);

        assertThat(owner(402)).isEqualTo("102");
        assertThat(redis.opsForSet().members(holds(102))).containsExactly("402");
        assertThat(redis.hasKey(holds(101))).isFalse();
    }

    private void assertFails(IntPredicate failingCall) {
        assertThatThrownBy(() -> serviceFailingAt(failingCall).leaveSeatScreen(201L, 301L, 101L))
                .isInstanceOf(RedisConnectionFailureException.class);
    }

    private SeatReservationService serviceFailingAt(IntPredicate failingCall) {
        AtomicInteger scripts = new AtomicInteger();
        RedisTemplate<String, String> template = spy(redis);
        doAnswer(call -> {
            if (failingCall.test(scripts.incrementAndGet())) throw new RedisConnectionFailureException("injected");
            return call.callRealMethod();
        }).when(template).execute(any(RedisScript.class), anyList(), any(Object[].class));
        return new SeatReservationService(
                seatRepository, new RedisLockRepository(template), new SeatSessionService(template));
    }

    private long heldSeats() {
        return LongStream.of(401, 402, 403).filter(seat -> "101".equals(owner(seat))).count();
    }
}
