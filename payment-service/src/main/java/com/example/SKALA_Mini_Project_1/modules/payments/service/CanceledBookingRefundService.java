package com.example.SKALA_Mini_Project_1.modules.payments.service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.SKALA_Mini_Project_1.modules.payments.domain.Payment;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.PaymentStatus;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.Refund;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingBookingQueryClient;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.toss.TossPaymentsClient;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.RefundRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Refunds an approved payment whose booking ticketing-service has canceled.
 * ticketing-service repeats the request until it receives an event whose toStatus is REFUNDED,
 * so every request must be answered, including a repeated one.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CanceledBookingRefundService {

    private final PaymentRepository paymentRepository;
    private final RefundRepository refundRepository;
    private final PaymentEventRecorder paymentEventRecorder;
    private final TicketingBookingQueryClient ticketingBookingQueryClient;
    private final TossPaymentsClient tossPaymentsClient;

    @Transactional
    public void refund(UUID requestId, UUID paymentId, UUID bookingId, String reasonCode) {
        // The row lock serializes this with a cancellation by the user and with repeated requests.
        Payment payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null);
        if (payment == null) {
            log.error("Refund requested for unknown payment. paymentId={}, bookingId={}", paymentId, bookingId);
            return;
        }

        if (payment.getStatus() == PaymentStatus.REFUNDED) {
            record(payment, "REFUND_COMPLETED", PaymentStatus.REFUNDED, reasonCode);
            return;
        }

        PaymentStatus from = payment.getStatus();
        try {
            validate(payment, bookingId);
            tossPaymentsClient.cancelFully(payment.getPgPaymentKey(), "예약이 취소되어 자동 환불", requestId.toString());
        } catch (RuntimeException e) {
            log.warn("Automatic refund failed. paymentId={}, bookingId={}", paymentId, bookingId, e);
            record(payment, "REFUND_FAILED", from, e.getMessage());
            return;
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        completeRefundRow(payment, reasonCode, now);
        payment.changeStatus(PaymentStatus.REFUNDED);
        payment.setUpdatedAt(now);
        record(payment, "REFUND_COMPLETED", from, reasonCode);
    }

    private void validate(Payment payment, UUID bookingId) {
        if (!payment.getBookingId().equals(bookingId)) {
            throw new IllegalStateException("Payment belongs to another booking");
        }
        if (payment.getStatus() != PaymentStatus.CONFIRMED && payment.getStatus() != PaymentStatus.REFUND_REQUIRED) {
            throw new IllegalStateException("Payment is not refundable: " + payment.getStatus());
        }
        if (payment.getPgPaymentKey() == null || payment.getPgPaymentKey().isBlank()) {
            throw new IllegalStateException("Payment has no Toss payment key");
        }
        String bookingStatus = ticketingBookingQueryClient.getPaymentContext(bookingId).status();
        if (!"CANCELED".equalsIgnoreCase(bookingStatus)) {
            throw new IllegalStateException("Booking is not canceled: " + bookingStatus);
        }
    }

    private void completeRefundRow(Payment payment, String reasonCode, OffsetDateTime now) {
        // Reuse the row if the user has already asked for this refund.
        Refund refund = refundRepository.findTopByPaymentIdOrderByRequestedAtDesc(payment.getId())
                .filter(existing -> "REQUESTED".equalsIgnoreCase(existing.getStatus()))
                .orElseGet(() -> {
                    Refund created = new Refund();
                    created.setPaymentId(payment.getId());
                    created.setReasonCode(reasonCode);
                    created.setAmount(BigDecimal.valueOf(payment.getAmount()));
                    created.setRequestedAt(now);
                    return created;
                });
        refund.setStatus("COMPLETED");
        refund.setCompletedAt(now);
        refundRepository.save(refund);
    }

    private void record(Payment payment, String eventType, PaymentStatus from, String reason) {
        paymentEventRecorder.recordWithMetadata(
                payment,
                eventType,
                from.name(),
                payment.getStatus().name(),
                Map.of("reason", String.valueOf(reason)),
                payment.getPgOrderId()
        );
    }
}
