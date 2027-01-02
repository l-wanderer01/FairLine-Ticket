package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.global.redis.RedisKeyGenerator;
import com.example.SKALA_Mini_Project_1.modules.bookings.repository.BookingRepository;
import com.example.SKALA_Mini_Project_1.modules.finalization.service.ExpiredBookingScheduler;
import com.example.SKALA_Mini_Project_1.modules.finalization.service.TicketingFinalizationService;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Issue #68: a booking without a payment ends when the user leaves, or at the latest when it expires. */
class AbandonedBookingIntegrationTest extends BookingCleanupScope {
    static final String SEAT_KEY = RedisKeyGenerator.seatLockKey(201L, 301L, 401L);

    @Autowired BookingRepository repository;
    // The seat-test profile turns the scheduler bean off; the tests run it directly.
    ExpiredBookingScheduler scheduler;

    @BeforeEach
    void createScheduler() {
        scheduler = new ExpiredBookingScheduler(repository, finalizations);
    }

    @Test
    void leavingBeforeThePaymentFreesTheSeatForAnotherUser() throws Exception {
        enter(101);
        UUID booking = holdAndBook401(101);

        finalizations.cancelUnpaidBooking(booking, 101L);
        finalizations.cancelUnpaidBooking(booking, 101L);

        assertThat(status(booking)).isEqualTo("CANCELED");
        assertThat(owner(401)).isNull();
        assertThat(active()).isEqualTo("0");
        assertThat(status(holdAndBook401(102))).isEqualTo("HOLDING");
    }

    @Test
    void bookingOfAnotherUserOrWithAPaymentOrConfirmedIsKept() throws Exception {
        UUID booking = holdAndBook401(101);
        assertThatThrownBy(() -> finalizations.cancelUnpaidBooking(booking, 102L)).isInstanceOf(AccessDeniedException.class);

        paymentCreated(booking);
        assertThatThrownBy(() -> finalizations.cancelUnpaidBooking(booking, 101L)).isInstanceOf(IllegalStateException.class);
        assertThat(status(booking)).isEqualTo("HOLDING");

        end(booking, "confirm");
        assertThatThrownBy(() -> finalizations.cancelUnpaidBooking(booking, 101L)).isInstanceOf(IllegalStateException.class);
        assertThat(status(booking)).isEqualTo("CONFIRMED");
    }

    @Test
    void onlyExpiredHoldingBookingsAreSwept() throws Exception {
        UUID booking = holdAndBook401(101);
        scheduler.expireBookings();
        assertThat(status(booking)).isEqualTo("HOLDING");

        expireNow(booking);
        scheduler.expireBookings();
        assertThat(status(booking)).isEqualTo("CANCELED");
        assertThat(owner(401)).isNull();

        UUID confirmed = holdAndBook401(102);
        end(confirmed, "confirm");
        expireNow(confirmed);
        scheduler.expireBookings();
        assertThat(status(confirmed)).isEqualTo("CONFIRMED");
    }

    @Test
    void waitingForADepositKeepsTheBookingAndTheHoldUntilTheDeadline() throws Exception {
        UUID booking = holdAndBook401(101);
        finalizations.extendBooking(booking, OffsetDateTime.now().plusMinutes(31));
        assertThat(redis.getExpire(SEAT_KEY, TimeUnit.SECONDS)).isBetween(1800L, 1860L);

        // The booking protects the seat even if its Redis hold is lost.
        redis.delete(SEAT_KEY);
        assertThatThrownBy(() -> holdAndBook401(102)).isInstanceOf(IllegalStateException.class);
        seats.releaseSeatHold(301L, 401L, 102L);

        expireNow(booking);
        assertThatThrownBy(() -> finalizations.extendBooking(booking, OffsetDateTime.now().plusMinutes(31)))
                .isInstanceOf(IllegalStateException.class);
        scheduler.expireBookings();
        assertThat(status(booking)).isEqualTo("CANCELED");
        assertThat(status(holdAndBook401(102))).isEqualTo("HOLDING");
    }

    @Test
    void extendingABookingDoesNotExtendTheHoldOfAnotherUser() throws Exception {
        UUID booking = holdAndBook401(101);
        seats.releaseSeatHold(301L, 401L, 101L);
        seats.reserveSeatTemporary(301L, 401L, 102L);
        finalizations.extendBooking(booking, OffsetDateTime.now().plusMinutes(31));
        assertThat(redis.getExpire(SEAT_KEY, TimeUnit.SECONDS)).isLessThanOrEqualTo(300L);
    }

    private void expireNow(UUID booking) {
        jdbc.update("update ticketing.bookings set expires_at = now() - interval '1 second' where id = ?", booking);
    }

    private String status(UUID booking) {
        return jdbc.queryForObject("select status from ticketing.bookings where id = ?", String.class, booking);
    }

    private void paymentCreated(UUID booking) {
        jdbc.update("insert into ticketing.ticketing_inbox_events(id,dedupe_key,event_type,producer,booking_id,status) "
                + "values (?,?,'PAYMENT_CREATED','payment-service',?,'PROCESSED')", UUID.randomUUID(), "k" + booking, booking);
    }
}
