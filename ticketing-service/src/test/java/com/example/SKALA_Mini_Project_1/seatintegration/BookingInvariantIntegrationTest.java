package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.kafka.PaymentEventConsumer;
import com.example.SKALA_Mini_Project_1.modules.bookings.dto.CreateBookingRequest;
import com.example.SKALA_Mini_Project_1.modules.bookings.dto.CreateBookingResponse;
import com.example.SKALA_Mini_Project_1.modules.bookings.service.BookingService;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingCancelRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingConfirmRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingExpireRequest;
import com.example.SKALA_Mini_Project_1.modules.events.service.TicketingInboxEventService;
import com.example.SKALA_Mini_Project_1.modules.finalization.service.TicketingFinalizationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.*;

@Import(BookingInvariantIntegrationTest.RaceConfiguration.class)
class BookingInvariantIntegrationTest extends SeatIntegrationSupport {
    @Autowired BookingService bookings;
    @Autowired TicketingFinalizationService finalizations;
    @Autowired ObjectMapper mapper;
    // The seat-test profile turns the Kafka listener bean off; messages are handed to the consumer directly.
    PaymentEventConsumer consumer;
    @Autowired TicketingInboxEventService inbox;
    @Autowired ConflictReadBarrier barrier;

    @BeforeEach
    void createConsumer() {
        consumer = new PaymentEventConsumer(inbox, finalizations, mapper);
    }

    CreateBookingRequest request() throws Exception {
        return mapper.readValue("{\"concertId\":201,\"seatIds\":[401]}", CreateBookingRequest.class);
    }

    @Test
    void commonFixtureAndBookingAmountExpiryUseActualNativeQueries() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        long before = locks.getSeatLockTtlSeconds(201L, 301L, 401L);
        CreateBookingResponse response = bookings.createBooking(101L, request());
        assertThat(response.getStatus()).isEqualTo("HOLDING");
        assertThat(response.getTotalPrice()).isEqualTo(10000);
        assertThat(jdbc.queryForObject("select count(*) from ticketing.booking_items where booking_id=?", Integer.class,
                response.getBookingId())).isEqualTo(1);
        Long duration = jdbc.queryForObject("select extract(epoch from expires_at-created_at)::bigint "
                + "from ticketing.bookings where id=?", Long.class, response.getBookingId());
        assertThat(duration).isBetween(before - 2, before);
    }

    @Test
    void tc19ConcurrentBookingsMustNotCreateTwoActiveReservations() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        CreateBookingRequest request = request();
        barrier.arm();
        List<UUID> results;
        try {
            results = concurrent(2, index -> {
                try {
                    return bookings.createBooking(101L, request).getBookingId();
                } catch (IllegalStateException legitimateConflict) {
                    assertThat(legitimateConflict).hasMessageContaining("이미 진행 중이거나 확정된 예약");
                    return null;
                }
            });
        } finally {
            barrier.disarm();
        }
        List<UUID> created = results.stream().filter(java.util.Objects::nonNull).toList();
        assertThat(barrier.pids).as("TC-19 must run in two separate PostgreSQL connections").hasSize(2);
        assertThat(barrier.arrivals.get()).as("both transactions reached the seat lock together").isEqualTo(2);
        long active = activeReservations();
        System.out.printf("TC-19 evidence: pids=%s, arrivals=%d, emptyReads=%d, conflictReads=%d, bookingIds=%s, active=%d%n",
                barrier.pids, barrier.arrivals.get(), barrier.emptyReads.get(), barrier.conflictReads.get(), created, active);
        assertThat(active).as("TC-19 / INV-06: simultaneous active reservations for seat 401").isLessThanOrEqualTo(1);
        assertThat(created).as("exactly one of the two requests creates a booking").hasSize(1);
        assertThat(barrier.emptyReads.get()).as("the first transaction sees no conflict").isEqualTo(1);
        assertThat(barrier.conflictReads.get()).as("the waiting transaction sees the committed booking").isEqualTo(1);
    }

    @ParameterizedTest(name = "TC-20 late A confirmation first={0}")
    @ValueSource(booleans = {true, false})
    void tc20LateConfirmationMustNotDoubleConfirm(boolean lateFirst) throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID a = bookings.createBooking(101L, request()).getBookingId();
        // Boundary injection, distinct from TC-15's real 5-minute wait.
        redis.expire(key(401), java.time.Duration.ofMillis(1));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(() -> owner(401) == null);
        jdbc.update("update ticketing.bookings set expires_at=now()-interval '1 second' where id=?", a);
        assertThat(jdbc.queryForObject("select expires_at < now() from ticketing.bookings where id=?", Boolean.class,a)).isTrue();
        seats.reserveSeatTemporary(301L, 401L, 102L);
        UUID b = bookings.createBooking(102L, request()).getBookingId();
        UUID first = lateFirst ? a : b;
        UUID second = lateFirst ? b : a;
        var firstResponse = finalizations.confirmBooking(confirm(first));
        var secondResponse = finalizations.confirmBooking(confirm(second));
        long confirmed = jdbc.queryForObject("select count(distinct b.id) from ticketing.bookings b "
                + "join ticketing.booking_items bi on bi.booking_id=b.id where bi.seat_id=401 and b.status='CONFIRMED'", Long.class);
        String firstStored = jdbc.queryForObject("select status from ticketing.bookings where id=?", String.class, first);
        String secondStored = jdbc.queryForObject("select status from ticketing.bookings where id=?", String.class, second);
        System.out.printf("TC-20 evidence: lateFirst=%s, a=%s, b=%s, outcomes=%s/%s, holdValid=%s/%s, stored=%s/%s, confirmed=%d%n",
                lateFirst,a,b,firstResponse.outcome(),secondResponse.outcome(),
                firstResponse.holdValid(),secondResponse.holdValid(),firstStored,secondStored,confirmed);
        // A zero count must not give a vacuous pass when both responses claim CONFIRMED.
        org.junit.jupiter.api.Assertions.assertAll("TC-20 persisted outcome and uniqueness",
                () -> assertThat(confirmed).as("INV-04: confirmed reservations for seat 401").isLessThanOrEqualTo(1),
                () -> assertThat(firstStored).as("first response bookingStatus must match committed DB")
                        .isEqualTo(firstResponse.bookingStatus()),
                () -> assertThat(secondStored).as("second response bookingStatus must match committed DB")
                        .isEqualTo(secondResponse.bookingStatus()),
                () -> assertThat(jdbc.queryForObject("select status from concert.seats where id=401", String.class))
                        .as("successful confirmation must reserve the seat").isEqualTo("RESERVED"),
                () -> assertThat(confirmedEvents(first)).as("first booking.confirmed outbox events match committed status")
                        .isEqualTo("CONFIRMED".equals(firstStored) ? 1 : 0),
                () -> assertThat(confirmedEvents(second)).as("second booking.confirmed outbox events match committed status")
                        .isEqualTo("CONFIRMED".equals(secondStored) ? 1 : 0),
                () -> assertThat(reconciliationTasks(a, "INVALID_HOLD"))
                        .as("rejected late confirmation of A leaves a reconciliation task").isEqualTo(1));
    }

    @Test
    void validConfirmationPersistsStatusSeatAndOutboxTogether() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID id = bookings.createBooking(101L, request()).getBookingId();
        var response = finalizations.confirmBooking(confirm(id));
        String stored = jdbc.queryForObject("select status from ticketing.bookings where id=?", String.class, id);
        Boolean confirmedAtSet = jdbc.queryForObject(
                "select confirmed_at is not null from ticketing.bookings where id=?", Boolean.class, id);
        org.junit.jupiter.api.Assertions.assertAll("valid confirmation persisted outcome",
                () -> assertThat(response.outcome()).isEqualTo("CONFIRMED"),
                () -> assertThat(stored).as("response bookingStatus must match committed DB")
                        .isEqualTo(response.bookingStatus()).isEqualTo("CONFIRMED"),
                () -> assertThat(confirmedAtSet).as("confirmed_at must be committed").isTrue(),
                () -> assertThat(jdbc.queryForObject("select status from concert.seats where id=401", String.class))
                        .isEqualTo("RESERVED"),
                () -> assertThat(confirmedEvents(id)).as("one booking.confirmed outbox event").isEqualTo(1));
    }

    @Test
    void confirmationAndCompetingBookingsOfTheSameSeatsDoNotDeadlock() throws Exception {
        List<Long> seatIds = List.of(401L, 402L, 403L, 404L);
        for (long seat : seatIds) seats.reserveSeatTemporary(301L, seat, 101L);
        // With realistic row counts the planner reads the booking's seats through a hash table, so the confirmation's
        // UPDATE visits them in hash order. The few fixture rows would be visited in id order by accident.
        jdbc.update("insert into concert.seats(id,section,row_number,seat_number,schedule_id,status,version,grade,price) "
                + "select 10000+n,'B',1,n,301,'AVAILABLE',0,'TEST',10000 from generate_series(1,20000) n");
        jdbc.update("with canceled as (insert into ticketing.bookings(id,user_id,schedule_id,status) "
                + "select gen_random_uuid(),102,301,'CANCELED' from generate_series(1,2000) returning id) "
                + "insert into ticketing.booking_items(booking_id,seat_id) "
                + "select id,10000+n from canceled cross join generate_series(1,4) n");
        jdbc.execute("ANALYZE concert.seats, ticketing.bookings, ticketing.booking_items");
        CreateBookingRequest request = mapper.readValue(
                "{\"concertId\":201,\"seatIds\":[401,402,403,404]}", CreateBookingRequest.class);
        for (int round = 0; round < 10; round++) {
            UUID id = bookings.createBooking(101L, request).getBookingId();
            List<String> outcomes = concurrent(8, index -> {
                try {
                    if (index == 0) return finalizations.confirmBooking(confirm(id)).outcome();
                    bookings.createBooking(101L, request);
                    return "created";
                } catch (IllegalStateException legitimateConflict) {
                    return "rejected";
                } catch (org.springframework.dao.PessimisticLockingFailureException deadlock) {
                    return "deadlock";
                }
            });
            assertThat(outcomes.get(0)).as("round %d: the payment is confirmed", round).isEqualTo("CONFIRMED");
            assertThat(outcomes.subList(1, 8)).as("round %d: competing bookings", round).containsOnly("rejected");
            // Make the same seats bookable again for the next round.
            jdbc.update("update ticketing.bookings set status='CANCELED' where id=?", id);
            jdbc.update("update concert.seats set status='AVAILABLE' where id between 401 and 404");
            // The confirmation releases the user's holds right after its commit, before it returns.
            for (long seat : seatIds) seats.reserveSeatTemporary(301L, seat, 101L);
        }
    }

    @Test
    void expiredBookingIsNeverConfirmedEvenWithoutCompetingBooking() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID id = bookings.createBooking(101L, request()).getBookingId();
        // Boundary injection, distinct from TC-15's real 5-minute wait.
        redis.expire(key(401), java.time.Duration.ofMillis(1));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(() -> owner(401) == null);
        jdbc.update("update ticketing.bookings set expires_at=now()-interval '1 second' where id=?", id);
        var response = finalizations.confirmBooking(confirm(id));
        String stored = jdbc.queryForObject("select status from ticketing.bookings where id=?", String.class, id);
        org.junit.jupiter.api.Assertions.assertAll("expired booking confirmation is rejected",
                () -> assertThat(response.outcome()).isEqualTo("INVALID_HOLD"),
                () -> assertThat(stored).as("response bookingStatus must match committed DB")
                        .isEqualTo(response.bookingStatus()).isEqualTo("CANCELED"),
                () -> assertThat(jdbc.queryForObject("select status from concert.seats where id=401", String.class))
                        .as("expired booking must not reserve the seat").isNotEqualTo("RESERVED"),
                () -> assertThat(confirmedEvents(id)).as("no booking.confirmed outbox event").isZero(),
                () -> assertThat(jdbc.queryForObject("select count(*) from ticketing.ticketing_outbox "
                        + "where booking_id=? and event_type='booking.expired'", Long.class, id)).isEqualTo(1),
                () -> assertThat(reconciliationTasks(id, "INVALID_HOLD")).isEqualTo(1));
    }

    @Test
    void lostRedisHoldDoesNotRejectAValidBooking() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID id = bookings.createBooking(101L, request()).getBookingId();
        // Redis restarted without its data: every key is gone, the booking in the database is still valid.
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();
        // Another user can take the hold now, but cannot book the seat.
        seats.reserveSeatTemporary(301L, 401L, 102L);
        CreateBookingRequest request = request();
        assertThatThrownBy(() -> bookings.createBooking(102L, request)).isInstanceOf(IllegalStateException.class);
        var response = finalizations.confirmBooking(confirm(id));
        org.junit.jupiter.api.Assertions.assertAll("valid booking without a hold",
                () -> assertThat(response.outcome()).isEqualTo("CONFIRMED"),
                () -> assertThat(bookingStatus(id)).isEqualTo("CONFIRMED"),
                () -> assertThat(seatStatus(401)).isEqualTo("RESERVED"),
                () -> assertThat(confirmedEvents(id)).isEqualTo(1),
                () -> assertThat(reconciliationTasks(id, "INVALID_HOLD")).isZero(),
                () -> assertThat(owner(401)).as("the hold of another user is not removed").isEqualTo("102"));
    }

    @Test
    void bookingThatExpiresWhileWaitingForTheSeatLockIsRejected() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID id = bookings.createBooking(101L, request()).getBookingId();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            connection.createStatement().execute("select id from concert.seats where id=401 for update");
            jdbc.update("update ticketing.bookings set expires_at=now()+interval '2 seconds' where id=?", id);
            var confirmation = executor.submit(() -> finalizations.confirmBooking(confirm(id)));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2)).until(() -> jdbc.queryForObject(
                    "select count(*) from pg_stat_activity where wait_event_type='Lock'", Long.class) > 0);
            assertThat(jdbc.queryForObject("select expires_at>now() from ticketing.bookings where id=?", Boolean.class, id))
                    .as("still valid when the confirmation starts to wait").isTrue();
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                    "select expires_at<now() from ticketing.bookings where id=?", Boolean.class, id));
            connection.rollback();
            assertThat(confirmation.get(15, TimeUnit.SECONDS).outcome()).isEqualTo("INVALID_HOLD");
        } finally {
            executor.shutdownNow();
        }
        assertThat(bookingStatus(id)).isEqualTo("CANCELED");
        assertThat(seatStatus(401)).isNotEqualTo("RESERVED");
    }

    @Test
    void bookingStaysConfirmableAfterItsHoldIsReleased() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID id = bookings.createBooking(101L, request()).getBookingId();
        // Selecting the same seat again releases the hold. The booking is only ended by cancel or expiry.
        seats.reserveSeatTemporary(301L, 401L, 101L);
        assertThat(owner(401)).isNull();
        assertThat(finalizations.confirmBooking(confirm(id)).outcome()).isEqualTo("CONFIRMED");
        assertThat(bookingStatus(id)).isEqualTo("CONFIRMED");
    }

    @Test
    void refundedConfirmedBookingIsCanceledAndSeatGoesBackOnSale() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID id = bookings.createBooking(101L, request()).getBookingId();
        finalizations.confirmBooking(confirm(id));
        // A new selection made after the confirmation must survive the cancellation.
        seats.reserveSeatTemporary(301L, 402L, 101L);
        consumer.consume(canceledByUser(id, "CONFIRMED", "REFUNDED"));
        org.junit.jupiter.api.Assertions.assertAll("refunded booking",
                () -> assertThat(bookingStatus(id)).isEqualTo("CANCELED"),
                () -> assertThat(seatStatus(401)).isEqualTo("AVAILABLE"),
                () -> assertThat(outboxEvents(id, "booking.canceled")).isEqualTo(1),
                () -> assertThat(reconciliationTasks(id, "BOOKING_ALREADY_CONFIRMED")).isZero(),
                () -> assertThat(owner(402)).as("hold of the new selection").isEqualTo("101"));
    }

    @Test
    void cancelWithoutRefundKeepsConfirmedBooking() throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID id = bookings.createBooking(101L, request()).getBookingId();
        finalizations.confirmBooking(confirm(id));
        consumer.consume(canceledByUser(id, "PAYING", "CANCELED"));
        org.junit.jupiter.api.Assertions.assertAll("confirmed booking stays",
                () -> assertThat(bookingStatus(id)).isEqualTo("CONFIRMED"),
                () -> assertThat(seatStatus(401)).isEqualTo("RESERVED"),
                () -> assertThat(outboxEvents(id, "booking.canceled")).isZero(),
                () -> assertThat(reconciliationTasks(id, "BOOKING_ALREADY_CONFIRMED")).isEqualTo(1));
    }

    @ParameterizedTest(name = "expired A closed by {0} keeps the seat sold to B")
    @ValueSource(strings = {"cancel", "expire"})
    void closingExpiredBookingMustNotReleaseSeatSoldToAnother(String action) throws Exception {
        seats.reserveSeatTemporary(301L, 401L, 101L);
        UUID a = bookings.createBooking(101L, request()).getBookingId();
        // Boundary injection, distinct from TC-15's real 5-minute wait.
        redis.expire(key(401), java.time.Duration.ofMillis(1));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(() -> owner(401) == null);
        jdbc.update("update ticketing.bookings set expires_at=now()-interval '1 second' where id=?", a);
        seats.reserveSeatTemporary(301L, 401L, 102L);
        UUID b = bookings.createBooking(102L, request()).getBookingId();
        finalizations.confirmBooking(confirm(b));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if ("cancel".equals(action)) {
            finalizations.cancelBooking(new InternalBookingCancelRequest(UUID.randomUUID(), "test-fake-order", "TEST", now, a));
        } else {
            finalizations.expireBooking(new InternalBookingExpireRequest(UUID.randomUUID(), "test-fake-order", "TEST", now, a));
        }
        org.junit.jupiter.api.Assertions.assertAll("seat sold to B",
                () -> assertThat(bookingStatus(a)).isEqualTo("CANCELED"),
                () -> assertThat(bookingStatus(b)).isEqualTo("CONFIRMED"),
                () -> assertThat(seatStatus(401)).isEqualTo("RESERVED"));
    }

    String bookingStatus(UUID id) {
        return jdbc.queryForObject("select status from ticketing.bookings where id=?", String.class, id);
    }

    String seatStatus(long seatId) {
        return jdbc.queryForObject("select status from concert.seats where id=?", String.class, seatId);
    }

    long outboxEvents(UUID bookingId, String type) {
        return jdbc.queryForObject("select count(*) from ticketing.ticketing_outbox where booking_id=? and event_type=?",
                Long.class, bookingId, type);
    }

    String canceledByUser(UUID bookingId, String from, String to) throws Exception {
        return mapper.writeValueAsString(java.util.Map.of("eventId", UUID.randomUUID(),
                "eventType", "PAYMENT_CANCELED_BY_USER", "paymentId", UUID.randomUUID(), "bookingId", bookingId,
                "fromStatus", from, "toStatus", to, "occurredAt", OffsetDateTime.now(ZoneOffset.UTC).toString()));
    }

    long confirmedEvents(UUID bookingId) {
        return jdbc.queryForObject("select count(*) from ticketing.ticketing_outbox "
                + "where booking_id=? and event_type='booking.confirmed'", Long.class, bookingId);
    }

    long reconciliationTasks(UUID bookingId, String mismatchType) {
        return jdbc.queryForObject("select count(*) from ticketing.reconciliation_tasks "
                + "where booking_id=? and mismatch_type=?", Long.class, bookingId, mismatchType);
    }

    long activeReservations() {
        return jdbc.queryForObject("select count(distinct b.id) from ticketing.bookings b "
                + "join ticketing.booking_items bi on bi.booking_id=b.id where bi.seat_id=401 and "
                + "(b.status='CONFIRMED' or (b.status='HOLDING' and b.expires_at>now()))", Long.class);
    }

    InternalBookingConfirmRequest confirm(UUID id) {
        return new InternalBookingConfirmRequest(UUID.randomUUID(), "test-fake-order", "test-fake-key", 10000L,
                OffsetDateTime.now(ZoneOffset.UTC), id);
    }

    @TestConfiguration
    @EnableAspectJAutoProxy
    static class RaceConfiguration {
        @Bean ConflictReadBarrier conflictReadBarrier(JdbcTemplate jdbc) { return new ConflictReadBarrier(jdbc); }
    }

    // Test-only advice. Actual Spring Data native queries and transactions proceed.
    // No mock query, transaction rollback wrapper or production hooks.
    // The barrier sits just before the seat row lock, so both transactions are open on separate
    // connections and enter the critical section at the same moment.
    @Aspect
    static class ConflictReadBarrier {
        final JdbcTemplate jdbc;
        volatile CyclicBarrier gate;
        final Set<Integer> pids = ConcurrentHashMap.newKeySet();
        final java.util.concurrent.atomic.AtomicInteger arrivals = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger emptyReads = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger conflictReads = new java.util.concurrent.atomic.AtomicInteger();
        ConflictReadBarrier(JdbcTemplate jdbc) { this.jdbc = jdbc; }
        void arm() {
            pids.clear(); arrivals.set(0); emptyReads.set(0); conflictReads.set(0);
            gate = new CyclicBarrier(2);
        }
        void disarm() { gate = null; }

        @Around("execution(* com.example.SKALA_Mini_Project_1.modules.seats.repository.SeatRepository.lockSeatsForBooking(..))")
        Object beforeSeatLock(ProceedingJoinPoint join) throws Throwable {
            CyclicBarrier current = gate;
            if (current != null) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                pids.add(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                arrivals.incrementAndGet();
                current.await(15, TimeUnit.SECONDS);
            }
            return join.proceed();
        }

        @Around("execution(* com.example.SKALA_Mini_Project_1.modules.bookings.repository.BookingItemRepository.findActiveConflictSeatIds(..))")
        Object recordConflictRead(ProceedingJoinPoint join) throws Throwable {
            Object result = join.proceed();
            if (gate != null) {
                if (((List<?>) result).isEmpty()) emptyReads.incrementAndGet();
                else conflictReads.incrementAndGet();
            }
            return result;
        }
    }
}
