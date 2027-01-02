package com.example.SKALA_Mini_Project_1.modules.finalization.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.SKALA_Mini_Project_1.modules.bookings.repository.BookingRepository;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingExpireRequest;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Ends bookings that have passed expires_at. payment-service does this only for bookings that have a payment.
 * An expired booking is never confirmed, so ending it does not depend on the payment: if the payment is approved
 * later, the confirmation finds the booking canceled and requests the refund.
 */
@Component
@ConditionalOnProperty(name = "ticketing.booking-expiry.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class ExpiredBookingScheduler {

    private static final int MAX_PER_RUN = 200;

    private final BookingRepository bookingRepository;
    private final TicketingFinalizationService ticketingFinalizationService;

    @Scheduled(fixedDelayString = "${ticketing.booking-expiry.fixed-delay-ms:15000}")
    public void expireBookings() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        for (UUID bookingId : bookingRepository.findExpiredHoldingIds(now, MAX_PER_RUN)) {
            try {
                ticketingFinalizationService.expireBooking(
                        new InternalBookingExpireRequest(null, null, "BOOKING_TIMEOUT", now, bookingId));
            } catch (RuntimeException e) {
                log.warn("Failed to expire booking. bookingId={}, reason={}", bookingId, e.getMessage());
            }
        }
    }
}
