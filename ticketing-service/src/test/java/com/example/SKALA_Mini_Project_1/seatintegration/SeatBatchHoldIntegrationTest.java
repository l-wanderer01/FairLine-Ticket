package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository;
import com.example.SKALA_Mini_Project_1.modules.seats.repository.SeatRepository;
import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatReservationService;
import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatReservationService.BatchHoldResult;
import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatSessionService;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** Issue #24: a batch hold takes all requested seats or none, and a hold request can be repeated safely. */
class SeatBatchHoldIntegrationTest extends SeatIntegrationSupport {
    private static final int ROUNDS = 300;

    @Autowired SeatRepository seatRepository;

    @Test
    void tc10BatchHoldsFourSeats() {
        BatchHoldResult result = hold(101, 401, 402, 403, 404);

        assertThat(result.success()).isTrue();
        assertThat(result.heldSeatIds()).containsExactlyInAnyOrder(401L, 402L, 403L, 404L);
        assertHeldExactly(101, 401, 402, 403, 404);
        assertThat(LongStream.rangeClosed(401, 404).mapToObj(this::value).distinct().count())
                .as("every hold has its own token").isEqualTo(4);
    }

    @Test
    void tc11ConflictKeepsExistingHoldsAndAddsNone() {
        hold(101, 401);
        hold(102, 403);
        String own = value(401);
        String others = value(403);

        BatchHoldResult result = hold(101, 401, 402, 403);

        assertThat(result.success()).isFalse();
        assertThat(result.failedSeatIds()).containsExactly(403L);
        assertThat(value(401)).isEqualTo(own);
        assertThat(value(403)).isEqualTo(others);
        assertHeldExactly(101, 401);
        assertHeldExactly(102, 403);
    }

    @Test
    void tc12OverlappingBatchesHoldAllSeatsOrNone() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            resetHolds();
            List<BatchHoldResult> results = concurrent(2, index ->
                    index == 0 ? hold(101, 401, 402) : hold(102, 402, 403));

            assertThat(results.stream().filter(BatchHoldResult::success).count()).isEqualTo(1);
            assertHeldExactly(101, results.get(0).success() ? new long[] {401, 402} : new long[0]);
            assertHeldExactly(102, results.get(1).success() ? new long[] {402, 403} : new long[0]);
        }
    }

    @Test
    void sameSeatsInOppositeOrderAlwaysGoToOneUser() throws Exception {
        int nobodyWon = 0;
        for (int round = 0; round < ROUNDS; round++) {
            resetHolds();
            List<BatchHoldResult> results = concurrent(2, index -> index == 0
                    ? hold(101, 401, 402, 403, 404)
                    : hold(102, 404, 403, 402, 401));
            if (results.stream().noneMatch(BatchHoldResult::success)) nobodyWon++;
        }
        assertThat(nobodyWon).as("rounds of %d in which both users failed", ROUNDS).isZero();
    }

    @Test
    void sameRequestSentTwiceAtOnceSucceedsTwice() throws Exception {
        int rejected = 0;
        for (int round = 0; round < ROUNDS; round++) {
            resetHolds();
            List<Boolean> results = concurrent(2, index -> succeeds(101, 401, 402, 403, 404));
            rejected += (int) results.stream().filter(success -> !success).count();
            assertHeldExactly(101, 401, 402, 403, 404);
        }
        assertThat(rejected).as("rejected requests of %d", ROUNDS * 2).isZero();
    }

    @Test
    void tc13ExceedingTheLimitAddsNoSeat() {
        hold(101, 401, 402, 403);

        assertThatThrownBy(() -> hold(101, 404, 405))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("최대 4매");

        assertHeldExactly(101, 401, 402, 403);
    }

    @Test
    void seatsAlreadyOwnedAreNotCountedTwice() {
        hold(101, 401, 402, 403);
        assertThat(hold(101, 401, 402, 403, 404).success()).isTrue();
        assertHeldExactly(101, 401, 402, 403, 404);
    }

    @Test
    void concurrentBatchesOfOneUserKeepTheLimitAndOneSucceeds() throws Exception {
        int bothRejected = 0;
        for (int round = 0; round < ROUNDS; round++) {
            resetHolds();
            List<Boolean> results = concurrent(2, index ->
                    index == 0 ? succeeds(101, 401, 402, 403) : succeeds(101, 404, 405, 406));
            assertThat(results).as("six seats exceed the limit").isNotEqualTo(List.of(true, true));
            assertThat(LongStream.rangeClosed(401, 408).filter(seat -> owner(seat) != null).count())
                    .isLessThanOrEqualTo(4);
            if (!results.contains(true)) bothRejected++;
        }
        assertThat(bothRejected).as("rounds of %d in which both requests failed", ROUNDS).isZero();
    }

    @Test
    void expiredSeatsDoNotCountTowardTheLimit() {
        redis.opsForSet().add(holds(101), "405", "406", "407"); // what TTL expiration leaves behind
        assertThat(hold(101, 401, 402, 403, 404).success()).isTrue();
        assertHeldExactly(101, 401, 402, 403, 404);
    }

    @Test
    void wrongKeyTypeFailsBeforeAnyWrite() {
        redis.opsForList().leftPush(key(402), "not a hold");
        assertThatThrownBy(() -> hold(101, 401, 402)).isInstanceOf(RuntimeException.class);
        assertThat(redis.hasKey(key(401))).isFalse();
        assertThat(redis.hasKey(holds(101))).isFalse();
    }

    /** TC-25: Redis stops answering after the first or the second script of the batch. */
    @ParameterizedTest(name = "TC-25 connection lost before script {0}")
    @ValueSource(ints = {1, 2})
    void tc25ConnectionLossLeavesAllSeatsOrNone(int lostFrom) {
        AtomicInteger scripts = new AtomicInteger();
        SeatReservationService failing = serviceWith(call -> {
            if (scripts.incrementAndGet() >= lostFrom) throw new RedisConnectionFailureException("injected");
            return call.callRealMethod();
        });
        try {
            failing.holdSeatsBatch(201L, List.of(401L, 402L), 101L);
        } catch (RedisConnectionFailureException expected) {
            // The caller cannot tell how far the batch got. Redis must not contain a part of it.
        }
        assertThat(LongStream.of(401, 402).filter(seat -> owner(seat) != null).count()).isIn(0L, 2L);
    }

    @Test
    void batchCanBeRepeatedAfterItsResponseIsLost() throws Exception {
        assertThatThrownBy(() -> serviceLosingResponses().holdSeatsBatch(201L, List.of(401L, 402L), 101L))
                .isInstanceOf(RedisConnectionFailureException.class);
        String first = value(401);
        long ttlBefore = ttl(401);
        Thread.sleep(20);

        assertThat(hold(101, 401, 402).success()).isTrue();

        assertHeldExactly(101, 401, 402);
        assertThat(value(401)).as("the first hold is kept").isEqualTo(first);
        assertThat(ttl(401)).as("a repeated request does not extend the hold").isLessThan(ttlBefore);
    }

    /** A cleanup of an old booking (#27) compares tokens, so a token must never be used for two holds. */
    @Test
    void repeatingTheRequestAfterExpirationCreatesANewHold() {
        hold(101, 401);
        RedisLockRepository.SeatHold expired = locks.getSeatHold(201L, 301L, 401L);
        redis.delete(key(401)); // what the TTL does

        hold(101, 401);

        assertThat(locks.releaseSeatHold(201L, 301L, 401L, expired)).isFalse();
        assertHeldExactly(101, 401);
    }

    /** TC-04: selecting is not a toggle, so repeating it keeps the seat. */
    @Test
    void tc04SingleHoldCanBeRepeatedAndIsReleasedOnlyByRelease() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        String first = value(401);
        long ttlBefore = ttl(401);
        Thread.sleep(20);

        seats.reserveSeatTemporary(301L, 401L, 101L);

        assertThat(value(401)).isEqualTo(first);
        assertThat(ttl(401)).isLessThan(ttlBefore);
        assertHeldExactly(101, 401);
        seats.releaseSeatHold(301L, 401L, 101L);
        assertHeldExactly(101);
    }

    @Test
    void tc04SingleHoldCanBeRepeatedAfterItsResponseIsLost() {
        assertThatThrownBy(() -> serviceLosingResponses().reserveSeatTemporary(301L, 401L, 101L))
                .isInstanceOf(RedisConnectionFailureException.class);
        seats.reserveSeatTemporary(301L, 401L, 101L);
        assertHeldExactly(101, 401);
    }

    /** The fourth seat: the repeated request must not be mistaken for a fifth seat either. */
    @Test
    void tc04DoubleClickOnTheFourthSeatSucceedsTwice() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            resetHolds();
            hold(101, 401, 402, 403);
            concurrent(2, index -> seats.reserveSeatTemporary(301L, 404L, 101L));
            assertHeldExactly(101, 401, 402, 403, 404);
        }
    }

    /** What the screen does when the user deselects a seat whose hold has expired in the meantime. */
    @Test
    void releasingAnExpiredHoldDoesNotHoldTheSeatAgain() {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        redis.delete(key(401)); // what the TTL does

        assertThat(seats.releaseSeatHold(301L, 401L, 101L))
                .isEqualTo(SeatReservationService.SeatReleaseResult.ALREADY_RELEASED);

        assertHeldExactly(101);
    }

    private BatchHoldResult hold(long user, long... seatIds) {
        return seats.holdSeatsBatch(201L, LongStream.of(seatIds).boxed().toList(), user);
    }

    private boolean succeeds(long user, long... seatIds) {
        try {
            return hold(user, seatIds).success();
        } catch (IllegalArgumentException limitExceeded) {
            return false;
        }
    }

    private String value(long seat) {
        return redis.opsForValue().get(key(seat));
    }

    private void assertHeldExactly(long user, long... seatIds) {
        String[] expected = LongStream.of(seatIds).mapToObj(String::valueOf).toArray(String[]::new);
        assertThat(LongStream.rangeClosed(401, 408).filter(seat -> String.valueOf(user).equals(owner(seat)))
                .mapToObj(String::valueOf)).as("seats of user %d", user).containsExactlyInAnyOrder(expected);
        assertThat(redis.opsForSet().members(holds(user))).as("hold set of user %d", user)
                .containsExactlyInAnyOrder(expected);
        for (long seat : seatIds) assertThat(ttl(seat)).isBetween(1L, 300000L);
    }

    private void resetHolds() {
        for (long seat = 401; seat <= 408; seat++) redis.delete(key(seat));
        redis.delete(List.of(holds(101), holds(102)));
    }

    /** Redis runs the script, but the application receives an error instead of the reply. */
    private SeatReservationService serviceLosingResponses() {
        return serviceWith(call -> {
            call.callRealMethod();
            throw new RedisConnectionFailureException("injected: reply lost");
        });
    }

    private SeatReservationService serviceWith(org.mockito.stubbing.Answer<Object> script) {
        RedisTemplate<String, String> template = spy(redis);
        doAnswer(script).when(template).execute(any(RedisScript.class), anyList(), any(Object[].class));
        return new SeatReservationService(
                seatRepository, new RedisLockRepository(template), new SeatSessionService(template));
    }
}
