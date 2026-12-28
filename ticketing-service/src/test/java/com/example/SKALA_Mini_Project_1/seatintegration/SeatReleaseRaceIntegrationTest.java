package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository;
import com.example.SKALA_Mini_Project_1.modules.seats.repository.SeatRepository;
import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatReservationService;
import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatSessionService;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** Issue #50: the same user holds an expired seat again while a release of that seat is in progress. */
class SeatReleaseRaceIntegrationTest extends SeatIntegrationSupport {
    @Autowired SeatRepository seatRepository;

    @Test
    void releaseAllKeepsReferenceOfSeatHeldAgainDuringRelease() {
        leaveExpiredReference(401);
        AtomicBoolean heldAgain = new AtomicBoolean();
        RedisLockRepository racing = new RedisLockRepository(holdAgainAfterFirstSeatCommand(heldAgain));

        racing.releaseUserHeldSeats(201L, 301L, "101");

        assertThat(heldAgain).isTrue();
        assertSeat401IsCountedTowardLimit();
    }

    @Test
    void singleReleaseKeepsReferenceOfSeatHeldAgainDuringRelease() {
        leaveExpiredReference(401);
        AtomicBoolean heldAgain = new AtomicBoolean();
        RedisTemplate<String, String> template = holdAgainAfterFirstSeatCommand(heldAgain);
        SeatReservationService racing =
                new SeatReservationService(seatRepository, new RedisLockRepository(template), new SeatSessionService(template));

        racing.releaseSeatHold(301L, 401L, 101L);

        assertThat(heldAgain).isTrue();
        assertSeat401IsCountedTowardLimit();
    }

    /** TC-16: the hold that the release has read expires, and the seat is held again before the release continues. */
    @ParameterizedTest(name = "TC-16 seat is held again by user {0}")
    @ValueSource(longs = {101, 102})
    void tc16DelayedReleaseKeepsTheHoldThatReplacedItsOwn(long nextUser) {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        AtomicBoolean replaced = new AtomicBoolean();
        RedisTemplate<String, String> template = afterFirstSeatCommand(() -> {
            if (replaced.compareAndSet(false, true)) {
                redis.delete(key(401)); // what the TTL does
                seats.reserveSeatTemporary(301L, 401L, nextUser);
            }
        });
        SeatReservationService delayed =
                new SeatReservationService(seatRepository, new RedisLockRepository(template), new SeatSessionService(template));

        delayed.releaseSeatHold(301L, 401L, 101L);

        assertThat(replaced).isTrue();
        assertThat(owner(401)).isEqualTo(String.valueOf(nextUser));
        assertThat(redis.opsForSet().members(holds(nextUser))).containsExactly("401");
    }

    @Test
    void concurrentReleaseAndHoldNeverLoseReferenceOfValidHold() throws Exception {
        int lostReferences = 0;
        for (int round = 0; round < 500; round++) {
            redis.delete(List.of(key(401), holds(101)));
            leaveExpiredReference(401);
            concurrent(2, index -> index == 0
                    ? locks.releaseUserHeldSeats(201L, 301L, "101")
                    : locks.lockSeatWithLimit(201L, 301L, 401L, "101", 4));
            boolean valid = "101".equals(owner(401));
            boolean listed = Boolean.TRUE.equals(redis.opsForSet().isMember(holds(101), "401"));
            if (valid != listed) lostReferences++;
        }
        assertThat(lostReferences).isZero();
    }

    @Test
    void releaseAllDropsReferenceButKeepsSeatTakenByOtherUser() {
        leaveExpiredReference(401);
        seats.reserveSeatTemporary(301L, 401L, 102L);
        seats.reserveSeatTemporary(301L, 402L, 101L);
        leaveExpiredReference(401);

        assertThat(locks.releaseUserHeldSeats(201L, 301L, "101")).isEqualTo(1);

        assertThat(owner(401)).isEqualTo("102");
        assertThat(redis.opsForSet().members(holds(102))).containsExactly("401");
        assertThat(owner(402)).isNull();
        assertThat(redis.hasKey(holds(101))).isFalse();
    }

    /** State left behind by TTL expiration: the seat key is gone, the user's hold set still lists the seat. */
    private void leaveExpiredReference(long seat) {
        redis.opsForSet().add(holds(101), String.valueOf(seat));
    }

    private void assertSeat401IsCountedTowardLimit() {
        assertThat(owner(401)).isEqualTo("101");
        assertThat(redis.opsForSet().members(holds(101))).containsExactly("401");
        for (long seat = 402; seat <= 404; seat++) seats.reserveSeatTemporary(301L, seat, 101L);
        assertThatThrownBy(() -> seats.reserveSeatTemporary(301L, 405L, 101L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("최대 4매");
        assertThat(LongStream.rangeClosed(401, 405).filter(id -> "101".equals(owner(id))).count()).isEqualTo(4);
    }

    /** Runs the competing hold right after the first Redis command that reads the seat key (GET or a script). */
    private RedisTemplate<String, String> holdAgainAfterFirstSeatCommand(AtomicBoolean heldAgain) {
        return afterFirstSeatCommand(() -> holdAgainOnce(heldAgain));
    }

    @SuppressWarnings("unchecked")
    private RedisTemplate<String, String> afterFirstSeatCommand(Runnable competitor) {
        RedisTemplate<String, String> template = spy(redis);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        doReturn(values).when(template).opsForValue();
        when(values.get(any())).thenAnswer(call -> {
            String value = redis.opsForValue().get(call.<String>getArgument(0));
            competitor.run();
            return value;
        });
        doAnswer(call -> {
            Object result = call.callRealMethod();
            competitor.run();
            return result;
        }).when(template).execute(any(RedisScript.class), anyList(), any(Object[].class));
        return template;
    }

    private void holdAgainOnce(AtomicBoolean heldAgain) {
        if (heldAgain.compareAndSet(false, true)) {
            assertThat(locks.lockSeatWithLimit(201L, 301L, 401L, "101", 4))
                    .isEqualTo(RedisLockRepository.SeatLockWithLimitResult.LOCKED);
        }
    }
}
