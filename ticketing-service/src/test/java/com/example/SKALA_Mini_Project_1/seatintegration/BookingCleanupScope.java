package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.global.redis.RedisKeyGenerator;
import com.example.SKALA_Mini_Project_1.modules.bookings.dto.CreateBookingRequest;
import com.example.SKALA_Mini_Project_1.modules.bookings.service.BookingService;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingCancelRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingConfirmRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingExpireRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.service.TicketingFinalizationService;
import com.example.SKALA_Mini_Project_1.modules.seats.controller.SeatController;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** Steps shared by the tests of issue #27: enter the seat screen, book seat 401 and end that booking. */
abstract class BookingCleanupScope extends SeatIntegrationSupport {
    @Autowired BookingService bookings;
    @Autowired TicketingFinalizationService finalizations;
    @Autowired SeatController seatController;
    @Autowired ObjectMapper mapper;

    /** What the queue does on admission (active + 1, entry token), followed by the real entry request. */
    void enter(long user) {
        String token = UUID.randomUUID().toString();
        redis.opsForValue().increment(activeKey());
        redis.opsForValue().set(RedisKeyGenerator.seatEntryKey(token), user + ":201:301", Duration.ofMinutes(3));
        assertThat(seatController.enterSeat(token, 201L, 301L).getStatusCode().is2xxSuccessful()).isTrue();
    }

    UUID holdAndBook401(long user) throws Exception {
        seats.reserveSeatTemporary(301L, 401L, user);
        return book401(user);
    }

    UUID book401(long user) throws Exception {
        return bookings.createBooking(user, mapper.readValue(
                "{\"concertId\":201,\"seatIds\":[401]}", CreateBookingRequest.class)).getBookingId();
    }

    void end(UUID booking, String action) {
        UUID payment = UUID.randomUUID();
        switch (action) {
            case "confirm" -> finalizations.confirmBooking(new InternalBookingConfirmRequest(
                    payment, "order", "key", 10000L, null, booking));
            case "cancel" -> finalizations.cancelBooking(new InternalBookingCancelRequest(
                    payment, "order", "TEST", null, booking));
            case "expire" -> finalizations.expireBooking(new InternalBookingExpireRequest(
                    payment, "order", "TEST", null, booking));
            default -> throw new IllegalArgumentException(action);
        }
    }

    String activeKey() { return RedisKeyGenerator.seatActiveKey(201L, 301L); }
    String active() { return redis.opsForValue().get(activeKey()); }
    boolean hasAccess(long user) {
        return Boolean.TRUE.equals(redis.hasKey(RedisKeyGenerator.seatAccessKey(user, 201L, 301L)))
                && Boolean.TRUE.equals(redis.hasKey(RedisKeyGenerator.seatAccessByScheduleKey(user, 301L)));
    }
}
