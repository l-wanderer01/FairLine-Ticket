package com.example.SKALA_Mini_Project_1.seatintegration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.SKALA_Mini_Project_1.integration.concert.ConcertServiceClient;
import com.example.SKALA_Mini_Project_1.integration.userauth.UserAuthClient;
import com.example.SKALA_Mini_Project_1.kafka.PaymentEventConsumer;
import com.example.SKALA_Mini_Project_1.modules.bookings.dto.CreateBookingRequest;
import com.example.SKALA_Mini_Project_1.modules.bookings.service.BookingService;
import com.example.SKALA_Mini_Project_1.modules.events.service.TicketingInboxEventService;
import com.example.SKALA_Mini_Project_1.modules.fanscore.FanScoreService;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingCancelRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingConfirmRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingExpireRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.service.TicketingFinalizationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Confirmation of a two-seat booking: all seats or nothing, repeated requests, races with cancel and expire (#26). */
@TestPropertySource(properties = "ticketing.fan-score.sync.enabled=true")
class BookingConfirmationIntegrationTest extends SeatIntegrationSupport {
    @Autowired BookingService bookings;
    @Autowired TicketingFinalizationService finalizations;
    @Autowired FanScoreService fanScores;
    @Autowired TicketingInboxEventService inbox;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper mapper;
    // The other services are outside this test. Only the calls to them are counted.
    @MockitoBean UserAuthClient userAuth;
    @MockitoBean ConcertServiceClient concerts;
    final UUID payment = UUID.randomUUID();
    UUID booking;

    @BeforeEach
    void createHoldingBookingOfTwoSeats() throws Exception {
        // Read by the fan score queries. The shared test schema has no payment tables.
        jdbc.execute("create schema if not exists payment");
        jdbc.execute("create table if not exists payment.payments(id uuid primary key, booking_id uuid, status varchar(40))");
        jdbc.execute("truncate payment.payments");
        seats.reserveSeatTemporary(301L, 401L, 101L);
        seats.reserveSeatTemporary(301L, 402L, 101L);
        booking = bookings.createBooking(101L, mapper.readValue(
                "{\"concertId\":201,\"seatIds\":[401,402]}", CreateBookingRequest.class)).getBookingId();
    }

    @Test
    void confirmationThatCannotReserveEverySeatIsRolledBack() {
        sellSeat402WithoutBooking();
        assertThatThrownBy(this::confirm).isInstanceOf(IllegalStateException.class);
        assertUnchangedAfterFailedConfirmation();
    }

    @Test
    void failedConfirmationEventCanBeProcessedAgain() throws Exception {
        sellSeat402WithoutBooking();
        String event = paymentConfirmedEvent();
        assertThatThrownBy(() -> consume(event)).isInstanceOf(IllegalStateException.class);
        assertUnchangedAfterFailedConfirmation();
        assertThat(jdbc.queryForObject("select count(*) from ticketing.ticketing_inbox_events", Long.class))
                .as("the event is not recorded as processed").isZero();

        jdbc.update("update concert.seats set status='AVAILABLE' where id=402");
        consume(event);
        assertConfirmedOnce();
    }

    @Test
    void failedConfirmationEventRequestsRefundOnceTheBookingHasExpired() throws Exception {
        sellSeat402WithoutBooking();
        String event = paymentConfirmedEvent();
        assertThatThrownBy(() -> consume(event)).isInstanceOf(IllegalStateException.class);

        jdbc.update("update ticketing.bookings set expires_at=now()-interval '1 second' where id=?", booking);
        consume(event);
        assertAll("the redelivered event ends the booking",
                () -> assertThat(bookingStatus()).isEqualTo("CANCELED"),
                () -> assertThat(outboxEvents("booking.confirmed")).isZero(),
                () -> assertThat(jdbc.queryForObject("select count(*) from ticketing.reconciliation_tasks "
                        + "where booking_id=? and mismatch_type='INVALID_HOLD'", Long.class, booking)).isEqualTo(1));
    }

    @Test
    void tc21RepeatedAndConcurrentConfirmationsTakeEffectOnce() throws Exception {
        endConcertWithConfirmedPayment();
        List<String> outcomes = new ArrayList<>(startWhileBookingIsLocked(Collections.nCopies(6, this::confirm)));
        outcomes.add(confirm());
        assertThat(outcomes.get(0)).as("the first request in the lock queue").isEqualTo("CONFIRMED");
        assertThat(outcomes.subList(1, 7)).containsOnly("ALREADY_CONFIRMED");

        fanScores.syncArtistFanScoresFromConfirmedBookings();
        assertThat(confirm()).isEqualTo("ALREADY_CONFIRMED");
        fanScores.syncArtistFanScoresFromConfirmedBookings();
        assertConfirmedOnce();
        verify(userAuth, times(1)).applyAttendanceConfirmedFanScore(eq(101L), eq(booking), eq(201L), eq(11L), any());
    }

    @ParameterizedTest(name = "TC-22 {0}, confirm first={1}")
    @CsvSource({"cancel,true", "cancel,false", "expire,true", "expire,false"})
    void tc22ConfirmationRacingWithTheEndOfTheBooking(String action, boolean confirmFirst) throws Exception {
        Callable<String> end = () -> "cancel".equals(action)
                ? finalizations.cancelBooking(new InternalBookingCancelRequest(
                        payment, "test-fake-order", "TEST", now(), booking)).outcome()
                : finalizations.expireBooking(new InternalBookingExpireRequest(
                        payment, "test-fake-order", "TEST", now(), booking)).outcome();
        List<String> outcomes = startWhileBookingIsLocked(
                confirmFirst ? List.of(this::confirm, end) : List.of(end, this::confirm));

        String ended = "cancel".equals(action) ? "booking.canceled" : "booking.expired";
        if (confirmFirst) {
            assertThat(outcomes).containsExactly("CONFIRMED", "BOOKING_ALREADY_CONFIRMED");
            assertConfirmedOnce();
            assertThat(outboxEvents(ended)).isZero();
        } else {
            assertThat(outcomes).containsExactly(
                    "cancel".equals(action) ? "CANCELED_BY_PAYMENT" : "EXPIRED_BY_PAYMENT", "BOOKING_ALREADY_CANCELED");
            assertThat(bookingStatus()).isEqualTo("CANCELED");
            assertThat(seatStatuses()).containsOnly("AVAILABLE");
            assertThat(outboxEvents("booking.confirmed")).isZero();
            assertThat(outboxEvents(ended)).isEqualTo(1);
        }
    }

    /**
     * Queues the actions on the locked booking row one after another, then releases the row.
     * All of them are in progress at the same time and PostgreSQL grants the row in the queue order.
     */
    private List<String> startWhileBookingIsLocked(List<Callable<String>> actions) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(actions.size());
        List<Future<String>> futures = new ArrayList<>();
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("select id from ticketing.bookings where id=? for update")) {
                lock.setObject(1, booking);
                lock.execute();
                for (Callable<String> action : actions) {
                    futures.add(pool.submit(action));
                    long waiting = futures.size();
                    Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject(
                            "select count(*) from pg_stat_activity where wait_event_type='Lock'", Long.class) == waiting);
                }
            } finally {
                connection.rollback();
                connection.setAutoCommit(true);
            }
            List<String> outcomes = new ArrayList<>();
            for (Future<String> future : futures) outcomes.add(future.get(30, TimeUnit.SECONDS));
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    /** No code path produces this state. It stands for a manual data change or a later defect. */
    private void sellSeat402WithoutBooking() {
        jdbc.update("update concert.seats set status='RESERVED' where id=402");
    }

    private void endConcertWithConfirmedPayment() {
        jdbc.update("update concert.schedules set end_time=now()-interval '1 hour' where id=301");
        jdbc.update("insert into payment.payments(id,booking_id,status) values (?,?,'CONFIRMED')", payment, booking);
        when(concerts.getArtistIdForConcert(201L)).thenReturn(11L);
    }

    private void assertUnchangedAfterFailedConfirmation() {
        assertAll("nothing of the confirmation is committed",
                () -> assertThat(bookingStatus()).isEqualTo("HOLDING"),
                () -> assertThat(jdbc.queryForObject("select confirmed_at is null from ticketing.bookings where id=?",
                        Boolean.class, booking)).isTrue(),
                () -> assertThat(seatStatuses()).containsExactly("AVAILABLE", "RESERVED"),
                () -> assertThat(outboxEvents("booking.confirmed")).isZero(),
                () -> assertThat(jdbc.queryForObject("select count(*) from ticketing.seat_cleanup_tasks", Long.class))
                        .isZero(),
                () -> assertThat(owner(401)).as("the hold is kept").isEqualTo("101"));
    }

    private void assertConfirmedOnce() {
        assertAll("confirmed once",
                () -> assertThat(bookingStatus()).isEqualTo("CONFIRMED"),
                () -> assertThat(seatStatuses()).containsOnly("RESERVED"),
                () -> assertThat(outboxEvents("booking.confirmed")).isEqualTo(1));
    }

    private String confirm() {
        return finalizations.confirmBooking(new InternalBookingConfirmRequest(
                payment, "test-fake-order", "test-fake-key", 20000L, now(), booking)).outcome();
    }

    /** The listener bean is off in this profile. Its transaction is opened here instead of by the bean proxy. */
    private void consume(String event) {
        PaymentEventConsumer consumer = new PaymentEventConsumer(inbox, finalizations, mapper);
        new TransactionTemplate(transactions).executeWithoutResult(status -> consumer.consume(event));
    }

    private String paymentConfirmedEvent() throws Exception {
        return mapper.writeValueAsString(Map.of("eventId", UUID.randomUUID(), "eventType", "PAYMENT_CONFIRMED",
                "paymentId", payment, "bookingId", booking, "fromStatus", "PAID", "toStatus", "CONFIRMED",
                "occurredAt", now().toString()));
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private String bookingStatus() {
        return jdbc.queryForObject("select status from ticketing.bookings where id=?", String.class, booking);
    }

    private List<String> seatStatuses() {
        return jdbc.queryForList("select status from concert.seats where id in (401,402) order by id", String.class);
    }

    private long outboxEvents(String type) {
        return jdbc.queryForObject("select count(*) from ticketing.ticketing_outbox where booking_id=? and event_type=?",
                Long.class, booking, type);
    }
}
