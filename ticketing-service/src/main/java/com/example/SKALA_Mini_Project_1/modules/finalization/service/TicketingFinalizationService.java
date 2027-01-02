package com.example.SKALA_Mini_Project_1.modules.finalization.service;

import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository;
import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository.SeatHold;
import com.example.SKALA_Mini_Project_1.modules.bookings.domain.Booking;
import com.example.SKALA_Mini_Project_1.modules.bookings.domain.BookingItem;
import com.example.SKALA_Mini_Project_1.modules.bookings.repository.BookingItemRepository;
import com.example.SKALA_Mini_Project_1.modules.bookings.repository.BookingRepository;
import com.example.SKALA_Mini_Project_1.modules.events.repository.TicketingInboxEventRepository;
import com.example.SKALA_Mini_Project_1.modules.events.service.TicketingOutboxRecorder;
import com.example.SKALA_Mini_Project_1.modules.fanscore.FanScoreService;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingCancelRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingConfirmRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingExpireRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingFinalizationResponse;
import com.example.SKALA_Mini_Project_1.modules.reconciliation.service.ReconciliationTaskService;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.service.SeatCleanupService;
import com.example.SKALA_Mini_Project_1.modules.seats.repository.SeatRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TicketingFinalizationService {

    private static final Logger log = LoggerFactory.getLogger(TicketingFinalizationService.class);
    private static final String BOOKING_STATUS_HOLDING = "HOLDING";
    private static final String BOOKING_STATUS_CONFIRMED = "CONFIRMED";
    private static final String BOOKING_STATUS_CANCELED = "CANCELED";

    private final BookingRepository bookingRepository;
    private final BookingItemRepository bookingItemRepository;
    private final SeatRepository seatRepository;
    private final SeatCleanupService seatCleanupService;
    private final FanScoreService fanScoreService;
    private final ReconciliationTaskService reconciliationTaskService;
    private final TicketingOutboxRecorder ticketingOutboxRecorder;
    private final TicketingInboxEventRepository ticketingInboxEventRepository;
    private final RedisLockRepository redisLockRepository;

    @Transactional
    public InternalBookingFinalizationResponse confirmBooking(InternalBookingConfirmRequest request) {
        Booking booking = bookingRepository.findByIdForUpdate(request.bookingId())
                .orElseThrow(() -> new EntityNotFoundException("예약 정보를 찾을 수 없습니다."));

        BookingContext context = loadContext(booking);
        OffsetDateTime processedAt = resolveTime(request.confirmedAt());

        if (BOOKING_STATUS_CONFIRMED.equalsIgnoreCase(booking.getStatus())) {
            return response(
                    "ALREADY_CONFIRMED",
                    booking,
                    context,
                    true,
                    null,
                    request.paymentId(),
                    request.pgOrderId(),
                    request.pgPaymentKey(),
                    request.amount(),
                    processedAt
            );
        }

        if (BOOKING_STATUS_CANCELED.equalsIgnoreCase(booking.getStatus())) {
            return response(
                    "BOOKING_ALREADY_CANCELED",
                    booking,
                    context,
                    false,
                    null,
                    request.paymentId(),
                    request.pgOrderId(),
                    request.pgPaymentKey(),
                    request.amount(),
                    processedAt
            );
        }

        // Lock the seat rows by id, in the same order as createBooking: a confirmation and a booking of the same
        // seats cannot deadlock, and no other booking of these seats can appear between the check and the commit.
        // The expiry is read after the lock, because the booking may expire while this transaction waits for it.
        seatRepository.lockSeatsForBooking(context.seatIds());
        BookingValidationResult validation = validateBooking(booking, context);
        if (!validation.valid()) {
            // Policy: a booking is valid until expires_at, which createBooking sets to the end of the seat hold
            // (5 minutes). After that it is never confirmed, whether or not another booking has taken the seat.
            // Seats are not released here: they may already be held or reserved by another booking.
            log.warn(
                    "Rejecting confirmation of an expired or conflicting booking. bookingId={}, paymentId={}, userId={}, concertId={}, scheduleId={}, seatIds={}, details={}",
                    booking.getId(),
                    request.paymentId(),
                    booking.getUserId(),
                    context.concertId(),
                    context.scheduleId(),
                    context.seatIds(),
                    validation.details()
            );
            booking.setStatus(BOOKING_STATUS_CANCELED);
            booking.setCanceledAt(processedAt);
            ticketingOutboxRecorder.record("booking.expired", booking.getId(), request.paymentId(), null, processedAt);
            seatCleanupService.request(booking, context.concertId());
            // INVALID_HOLD is recorded as a reconciliation task for the payment follow-up (refund).
            return response(
                    "INVALID_HOLD",
                    booking,
                    context,
                    false,
                    null,
                    request.paymentId(),
                    request.pgOrderId(),
                    request.pgPaymentKey(),
                    request.amount(),
                    processedAt
            );
        }

        int reservedSeats = seatRepository.reserveSeatsByBookingId(booking.getId());
        if (reservedSeats != context.seatIds().size()) {
            // A seat of this booking is already RESERVED although no other active booking owns it: the data is
            // inconsistent. Roll back everything. The payment event must stay retryable: once the booking has expired,
            // a retry ends in INVALID_HOLD above, which requests the refund.
            throw new IllegalStateException("예약 좌석을 모두 확정하지 못했습니다. bookingId=" + booking.getId()
                    + ", seatIds=" + context.seatIds() + ", reservedSeats=" + reservedSeats);
        }
        // reserveSeatsByBookingId clears the persistence context (clearAutomatically = true),
        // so the booking loaded above is detached here. Changes to it would never be flushed.
        // Reload a managed instance and apply the confirmation to that instance only.
        Booking confirmed = bookingRepository.findById(booking.getId())
                .orElseThrow(() -> new EntityNotFoundException("예약 정보를 찾을 수 없습니다."));
        confirmed.setStatus(BOOKING_STATUS_CONFIRMED);
        confirmed.setConfirmedAt(processedAt);

        fanScoreService.applyConfirmedBookingScore(confirmed.getId(), confirmed.getUserId());
        ticketingOutboxRecorder.record("booking.confirmed", confirmed.getId(), request.paymentId(), null, processedAt);
        seatCleanupService.request(confirmed, context.concertId());

        return response(
                "CONFIRMED",
                confirmed,
                context,
                true,
                null,
                request.paymentId(),
                request.pgOrderId(),
                request.pgPaymentKey(),
                request.amount(),
                processedAt
        );
    }

    @Transactional
    public InternalBookingFinalizationResponse cancelBooking(InternalBookingCancelRequest request) {
        return cancelBooking(request, false);
    }

    /**
     * Cancels a booking whose payment has already been refunded. Unlike {@link #cancelBooking},
     * a CONFIRMED booking is canceled as well and its seats go back on sale.
     */
    @Transactional
    public InternalBookingFinalizationResponse cancelRefundedBooking(InternalBookingCancelRequest request) {
        return cancelBooking(request, true);
    }

    private InternalBookingFinalizationResponse cancelBooking(InternalBookingCancelRequest request, boolean refunded) {
        OffsetDateTime canceledAt = resolveTime(request.canceledAt());
        InternalBookingFinalizationResponse result = closeBooking(
                request.bookingId(),
                request.paymentId(),
                request.pgOrderId(),
                request.reasonCode(),
                canceledAt,
                refunded,
                "CANCELED_BY_PAYMENT",
                "ALREADY_CANCELED"
        );
        if ("CANCELED_BY_PAYMENT".equals(result.outcome())) {
            ticketingOutboxRecorder.record("booking.canceled", request.bookingId(), request.paymentId(), null, canceledAt);
        }
        return result;
    }

    @Transactional
    public InternalBookingFinalizationResponse expireBooking(InternalBookingExpireRequest request) {
        OffsetDateTime expiredAt = resolveTime(request.expiredAt());
        InternalBookingFinalizationResponse result = closeBooking(
                request.bookingId(),
                request.paymentId(),
                request.pgOrderId(),
                request.reasonCode(),
                expiredAt,
                false,
                "EXPIRED_BY_PAYMENT",
                "ALREADY_EXPIRED_OR_CANCELED"
        );
        if ("EXPIRED_BY_PAYMENT".equals(result.outcome())) {
            ticketingOutboxRecorder.record("booking.expired", request.bookingId(), request.paymentId(), null, expiredAt);
        }
        return result;
    }

    /**
     * Keeps a valid booking until the given time, while the payment waits for the deposit to a virtual account.
     * The booking row alone protects the seats. The Redis holds are extended so that others see the seats as taken.
     */
    @Transactional
    public void extendBooking(UUID bookingId, OffsetDateTime expiresAt) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new EntityNotFoundException("예약 정보를 찾을 수 없습니다."));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (!BOOKING_STATUS_HOLDING.equalsIgnoreCase(booking.getStatus())
                || booking.getExpiresAt() == null
                || !booking.getExpiresAt().isAfter(now)) {
            throw new IllegalStateException("이미 끝난 예약은 연장할 수 없습니다.");
        }
        if (expiresAt.isAfter(booking.getExpiresAt())) {
            booking.setExpiresAt(expiresAt);
        }
        BookingContext context = loadContext(booking);
        try {
            for (BookingItem item : bookingItemRepository.findByBookingId(bookingId)) {
                redisLockRepository.extendSeatHold(
                        context.concertId(),
                        booking.getScheduleId(),
                        item.getSeatId(),
                        new SeatHold(String.valueOf(booking.getUserId()), item.getHoldToken()),
                        Duration.between(now, booking.getExpiresAt()));
            }
        } catch (DataAccessException e) {
            log.warn("Seat holds were not extended. bookingId={}", bookingId, e);
        }
    }

    /**
     * The user left before starting a payment. Without this, the seats stay unavailable to others until the booking
     * expires, although their Redis holds are released.
     */
    @Transactional
    public void cancelUnpaidBooking(UUID bookingId, Long userId) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new EntityNotFoundException("예약 정보를 찾을 수 없습니다."));
        if (!booking.getUserId().equals(userId)) {
            throw new AccessDeniedException("본인 예약만 취소할 수 있습니다.");
        }
        if (BOOKING_STATUS_CANCELED.equalsIgnoreCase(booking.getStatus())) {
            return;
        }
        // The payment event arrives with a delay. If it is not here yet, the booking is canceled and the payment,
        // if it is approved, is refunded like any other payment of a canceled booking.
        if (!BOOKING_STATUS_HOLDING.equalsIgnoreCase(booking.getStatus())
                || ticketingInboxEventRepository.existsByBookingIdAndEventType(bookingId, "PAYMENT_CREATED")) {
            throw new IllegalStateException("결제가 시작된 예약은 결제 취소로 끝내야 합니다.");
        }
        cancelBooking(new InternalBookingCancelRequest(null, null, "LEFT_BEFORE_PAYMENT", null, bookingId));
    }

    /**
     * The payment was approved after it had expired. If its booking is canceled, records a task that requests the refund.
     */
    @Transactional
    public void requestRefundForCanceledBooking(UUID bookingId, UUID paymentId, String pgOrderId, OffsetDateTime markedAt) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new EntityNotFoundException("예약 정보를 찾을 수 없습니다."));
        if (!BOOKING_STATUS_CANCELED.equalsIgnoreCase(booking.getStatus())) {
            log.warn("Skip refund request: booking is not canceled. bookingId={}, paymentId={}, status={}",
                    bookingId, paymentId, booking.getStatus());
            return;
        }
        response(
                "PAYMENT_REFUND_REQUIRED",
                booking,
                loadContext(booking),
                false,
                null,
                paymentId,
                pgOrderId,
                null,
                null,
                resolveTime(markedAt)
        );
    }

    @Transactional
    public void completeRefund(UUID paymentId, OffsetDateTime refundedAt) {
        reconciliationTaskService.completeRefundTasks(paymentId, resolveTime(refundedAt));
    }

    @Transactional
    public void recordRefundFailure(UUID paymentId, String reason) {
        reconciliationTaskService.recordRefundFailure(paymentId, reason);
    }

    private InternalBookingFinalizationResponse closeBooking(
            UUID bookingId,
            UUID paymentId,
            String pgOrderId,
            String reasonCode,
            OffsetDateTime processedAt,
            boolean refunded,
            String successOutcome,
            String noopOutcome
    ) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new EntityNotFoundException("예약 정보를 찾을 수 없습니다."));

        BookingContext context = loadContext(booking);
        boolean wasConfirmed = BOOKING_STATUS_CONFIRMED.equalsIgnoreCase(booking.getStatus());

        if (wasConfirmed && !refunded) {
            return response(
                    "BOOKING_ALREADY_CONFIRMED",
                    booking,
                    context,
                    false,
                    reasonCode,
                    paymentId,
                    pgOrderId,
                    null,
                    null,
                    processedAt
            );
        }

        if (BOOKING_STATUS_CANCELED.equalsIgnoreCase(booking.getStatus())) {
            return response(
                    noopOutcome,
                    booking,
                    context,
                    false,
                    reasonCode,
                    paymentId,
                    pgOrderId,
                    null,
                    null,
                    processedAt
            );
        }

        booking.setStatus(BOOKING_STATUS_CANCELED);
        booking.setCanceledAt(processedAt);

        // Wait for a concurrent confirmation of the same seats, so that the release below
        // (a new statement, Read Committed) sees whether another booking has been confirmed.
        seatRepository.lockSeatsForBooking(context.seatIds());
        seatRepository.releaseSeatHoldsByBookingId(bookingId);
        if (!wasConfirmed) {
            // The cleanup of a confirmed booking was already requested at confirmation.
            seatCleanupService.request(booking, context.concertId());
        }

        return response(
                successOutcome,
                booking,
                context,
                false,
                reasonCode,
                paymentId,
                pgOrderId,
                null,
                null,
                processedAt
        );
    }

    private BookingContext loadContext(Booking booking) {
        Long concertId = bookingRepository.findConcertIdByBookingId(booking.getId())
                .orElseThrow(() -> new IllegalStateException("예약의 콘서트 정보를 찾을 수 없습니다."));
        List<Long> seatIds = bookingItemRepository.findSeatIdsByBookingId(booking.getId());
        if (seatIds == null || seatIds.isEmpty()) {
            throw new IllegalStateException("예약 좌석 정보가 비어 있습니다.");
        }

        return new BookingContext(
                concertId,
                booking.getScheduleId(),
                booking.getUserId(),
                seatIds
        );
    }

    /**
     * Decides from the database alone. Redis may have lost the seat holds (restart without persistence, new volume)
     * or be down, while the booking is still valid. Must be called after the seat rows are locked.
     */
    private BookingValidationResult validateBooking(Booking booking, BookingContext context) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime expiresAt = booking.getExpiresAt();
        if (expiresAt == null || !expiresAt.isAfter(now)) {
            return new BookingValidationResult(false, "expiresAt=" + expiresAt + ",now=" + now);
        }
        List<Long> conflictSeatIds = bookingItemRepository.findSeatIdsActiveInOtherBookings(
                context.seatIds(), booking.getId(), now);
        return new BookingValidationResult(conflictSeatIds.isEmpty(), "conflictSeatIds=" + conflictSeatIds);
    }

    private OffsetDateTime resolveTime(OffsetDateTime requestedAt) {
        return requestedAt == null ? OffsetDateTime.now(ZoneOffset.UTC) : requestedAt;
    }

    private InternalBookingFinalizationResponse response(
            String outcome,
            Booking booking,
            BookingContext context,
            boolean holdValid,
            String reasonCode,
            UUID paymentId,
            String pgOrderId,
            String pgPaymentKey,
            Long amount,
            OffsetDateTime processedAt
    ) {
        InternalBookingFinalizationResponse response = new InternalBookingFinalizationResponse(
                booking.getId(),
                paymentId,
                outcome,
                booking.getStatus(),
                holdValid,
                booking.getUserId(),
                context.concertId(),
                booking.getScheduleId(),
                context.seatIds(),
                reasonCode,
                pgOrderId,
                pgPaymentKey,
                amount,
                processedAt
        );
        reconciliationTaskService.recordFinalizationMismatchIfNeeded(response);
        return response;
    }

    private record BookingContext(
            Long concertId,
            Long scheduleId,
            Long userId,
            List<Long> seatIds
    ) {
    }

    private record BookingValidationResult(
            boolean valid,
            String details
    ) {
    }
}
