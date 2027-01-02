package com.example.SKALA_Mini_Project_1.modules.payments.scheduler;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import com.example.SKALA_Mini_Project_1.modules.payments.domain.Payment;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.PaymentStatus;
import com.example.SKALA_Mini_Project_1.modules.payments.exception.TossPaymentsException;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalBookingFinalizationResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingFinalizationAction;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingFinalizationClient;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentEventRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.service.PaymentEventRecorder;
import com.example.SKALA_Mini_Project_1.modules.payments.service.PaymentService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@Slf4j
@RequiredArgsConstructor
public class PaymentScheduler {

    private static final Limit MAX_PER_RUN = Limit.of(200);

    private final PaymentRepository paymentRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final PaymentEventRecorder paymentEventRecorder;
    private final PaymentService paymentService;
    private final TicketingFinalizationClient ticketingFinalizationClient;
    private final TransactionOperations transaction;

    /**
     * 만료 시각이 지난 결제를 EXPIRED로 바꾸고 예약과 좌석을 복구한다. 토스가 이미 승인한 결제는 만료 대신 확정한다.
     * 결제마다 트랜잭션을 나누고 잠긴 결제는 건너뛰므로, 승인 응답을 기다리는 결제가 다른 결제의 만료를 막지 않는다.
     */
    @Scheduled(fixedDelayString = "${payment.scheduler.expire.fixed-delay-ms:15000}")
    public void expireTimedOutPayments() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        boolean tossAvailable = true;
        for (UUID paymentId : paymentRepository.findDueIds(now, MAX_PER_RUN)) {
            boolean askToss = tossAvailable;
            try {
                transaction.executeWithoutResult(status ->
                        paymentRepository.lockIfDue(paymentId, now).ifPresent(payment -> expire(payment, now, askToss)));
            } catch (TossPaymentsException e) {
                // Without an answer from Toss a submitted payment must not be treated as unpaid. Try again next time,
                // and do not wait for the same timeout with every other submitted payment.
                // A rejection is an answer about this payment only, e.g. the deposit came just before the account was closed.
                tossAvailable &= e.isRejected();
                log.warn("Skip expiring submitted payments: Toss state unknown. paymentId={}, reason={}", paymentId, e.getMessage());
            } catch (RuntimeException e) {
                log.warn("Skip expiring payment. paymentId={}, reason={}", paymentId, e.getMessage());
            }
        }
    }

    private void expire(Payment payment, OffsetDateTime now, boolean askToss) {
        if (payment.getStatus() == PaymentStatus.PAYING && (!askToss || paymentService.confirmIfApproved(payment))) {
            return;
        }

        String expirationReason = paymentEventRepository.existsByPaymentIdAndEventType(
                payment.getId(),
                "PAYMENT_EXIT_DETECTED"
        ) ? "TIMEOUT_AFTER_EXIT_SIGNAL" : "PAYMENT_TIMEOUT";
        InternalBookingFinalizationResponse response = ticketingFinalizationClient.finalizeBooking(
                payment,
                TicketingFinalizationAction.EXPIRE,
                now,
                expirationReason
        );
        if ("BOOKING_ALREADY_CONFIRMED".equalsIgnoreCase(response.outcome())) {
            log.info("Skip expiring payment because booking is already confirmed. paymentId={}", payment.getId());
            return;
        }
        String from = payment.getStatus().name();
        payment.changeStatus(PaymentStatus.EXPIRED);
        payment.setUpdatedAt(now);
        paymentEventRecorder.record(
                payment,
                "PAYMENT_EXPIRED",
                from,
                payment.getStatus().name(),
                expirationReason,
                payment.getPgOrderId()
        );
    }
}
