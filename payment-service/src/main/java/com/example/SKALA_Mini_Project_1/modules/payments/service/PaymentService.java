// 결제 상태를 전이표에 맞게만 변경하도록 강제하는 서비스

package com.example.SKALA_Mini_Project_1.modules.payments.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;

import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalBookedSeatDetailResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalBookingHistoryDetailResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalBookingHistoryDetailsResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalBookingPaymentContextResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalUserBookingIdsResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingBookingQueryClient;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingFinalizationClient;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.toss.TossPayment;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.toss.TossPaymentsClient;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentCancelRequest;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentConfirmResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentCreateResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentExitSignalRequest;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentGetResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentHistoryItemResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentHistorySeatResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentOpsSummaryResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentRefundRequiredItemResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentSchedulerHealthResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentSubmitResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentWebhookEventResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.RefundCompletionResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.RefundStatusResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.TossWebhookRequest;
import com.example.SKALA_Mini_Project_1.modules.payments.exception.PaymentApprovalFoundException;
import com.example.SKALA_Mini_Project_1.modules.payments.exception.TossPaymentsException;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.Payment;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.PaymentStatus;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.Refund;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentEventRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.RefundRepository;
import org.springframework.security.access.AccessDeniedException;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;


@Service
@Slf4j
@RequiredArgsConstructor
public class PaymentService {
    private static final String BOOKING_ENDED = "예약이 종료되었습니다. 좌석을 다시 선택해주세요.";
    /** The booking outlives the deposit deadline by this time, so that a deposit made just before it is confirmed. */
    private static final Duration DEPOSIT_PROCESSING_TIME = Duration.ofMinutes(1);

    private final PaymentRepository paymentRepository;
    private final TossPaymentsClient tossPaymentsClient;
    private final RefundRepository refundRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final PaymentEventRecorder paymentEventRecorder;
    private final TicketingBookingQueryClient ticketingBookingQueryClient;
    private final TicketingFinalizationClient ticketingFinalizationClient;
    @Value("${payment.redirect.success-url:http://localhost:5173/payments/success}")
    private String paymentSuccessRedirectUrl;
    @Value("${payment.redirect.fail-url:http://localhost:5173/payments/fail}")
    private String paymentFailRedirectUrl;
    @Value("${payment.expiration.create-minutes:5}")
    private long createExpireMinutes;
    @Value("${payment.expiration.paying-hard-deadline-minutes:10}")
    private long payingHardDeadlineMinutes;
    @Value("${payment.expiration.deposit-minutes:30}")
    private long depositMinutes;
    @Value("${payment.scheduler.expire.fixed-delay-ms:15000}")
    private long paymentExpireSchedulerDelayMs;


        /**
     * 결제 생성: PENDING + expiredAt = now + 5분
     */
    // Create
    @Transactional(noRollbackFor = PaymentApprovalFoundException.class)
public PaymentCreateResponse createPayment(UUID bookingId, Long userId) {
    if (bookingId == null) {
        throw new IllegalArgumentException("bookingId is required");
    }
    if (userId == null) {
        throw new IllegalArgumentException("userId is required");
    }

    InternalBookingPaymentContextResponse bookingContext = ticketingBookingQueryClient.getPaymentContext(bookingId);

    if (!userId.equals(bookingContext.userId())) {
        throw new IllegalArgumentException("booking user mismatch");
    }

    // The end of a booking cannot be undone: a payment made now would only be refunded.
    if (!"HOLDING".equalsIgnoreCase(bookingContext.status())
            || bookingContext.expiresAt() == null
            || !bookingContext.expiresAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
        throw new IllegalStateException(BOOKING_ENDED);
    }

    return paymentRepository.findByBookingIdForUpdate(bookingId)
            .map(existing -> {
                PaymentStatus status = existing.getStatus();
                if (status == PaymentStatus.PENDING) {
                    return new PaymentCreateResponse(
                            existing.getId(),
                            existing.getStatus(),
                            existing.getCreatedAt(),
                            existing.getExpiredAt()
                    );
                }

                if (status == PaymentStatus.CANCELED || status == PaymentStatus.FAILED) {
                    // The event that cancels the booking may not have been consumed yet.
                    throw new IllegalStateException(BOOKING_ENDED);
                }

                if (status == PaymentStatus.PAYING) {
                    // The buyer closed the Toss window without paying and tries again.
                    TossPayment toss = requireNotApproved(existing);
                    if (toss != null && toss.isWaitingForDeposit()) {
                        // Toss does not accept the order id of an issued account for another payment.
                        throw new IllegalStateException("이미 발급된 가상계좌가 있습니다. 입금하거나 결제를 취소해주세요.");
                    }
                    resetToPending(existing);
                    paymentEventRecorder.record(
                            existing,
                            "PAYMENT_REOPENED",
                            status.name(),
                            existing.getStatus().name(),
                            "USER_RETRY",
                            existing.getPgOrderId()
                    );
                    return new PaymentCreateResponse(
                            existing.getId(),
                            existing.getStatus(),
                            existing.getCreatedAt(),
                            existing.getExpiredAt()
                    );
                }

                throw new IllegalStateException("Payment cannot be recreated from status: " + status);
            })
            .orElseGet(() -> {
                OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

                if (bookingContext.totalPrice() == null) {
                    throw new IllegalStateException("booking totalPrice is required");
                }

                long amount = bookingContext.totalPrice().longValue();
                if (amount <= 0) {
                    throw new IllegalStateException("booking amount is zero");
                }

                Payment payment = new Payment();
                payment.setBookingId(bookingId);
                payment.setUserId(userId);
                payment.setScheduleId(bookingContext.scheduleId());
                payment.setAmount(amount);
                payment.setStatus(PaymentStatus.PENDING);
                payment.setCreatedAt(now);
                payment.setUpdatedAt(now);
                payment.setExpiredAt(now.plusMinutes(createExpireMinutes));
                payment.setHardDeadlineAt(null);
                payment.setIdempotencyKey(null);

                Payment saved = paymentRepository.save(payment);
                paymentEventRecorder.record(
                        saved,
                        "PAYMENT_CREATED",
                        null,
                        saved.getStatus().name(),
                        null,
                        null
                );

                return new PaymentCreateResponse(
                        saved.getId(),
                        saved.getStatus(),
                        saved.getCreatedAt(),
                        saved.getExpiredAt()
                );
            });
}


    /**
     * 결제 단건 조회
     */
    @Transactional(readOnly = true)
    public PaymentGetResponse getPayment(UUID paymentId, Long userId) {
        Payment p = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("Payment not found: " + paymentId));
        ensureOwner(p, userId);

        return new PaymentGetResponse(
                p.getId(),
                p.getBookingId(),
                p.getAmount(),
                p.getStatus().name(),
                p.getCreatedAt(),
                p.getExpiredAt(),
                p.getUpdatedAt(),
                p.getIdempotencyKey()
        );
    }

    @Transactional
    public PaymentSubmitResponse submit(UUID paymentId, Long userId) {

    Payment payment = paymentRepository.findByIdForUpdate(paymentId)
            .orElseThrow(() -> new EntityNotFoundException("Payment not found: " + paymentId));
    ensureOwner(payment, userId);

    OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

    String fromStatus = payment.getStatus() == null ? null : payment.getStatus().name();
    payment.changeStatus(PaymentStatus.PAYING);
    paymentEventRecorder.record(payment, "SUBMIT_PAYING", fromStatus, payment.getStatus().name(), null, payment.getPgOrderId());

    OffsetDateTime hardDeadline = now.plusMinutes(payingHardDeadlineMinutes);
    payment.setExpiredAt(hardDeadline);
    payment.setHardDeadlineAt(hardDeadline);

    payment.setIdempotencyKey(UUID.randomUUID().toString());
    payment.setUpdatedAt(now);

    payment.setPgProvider("TOSS");

    String orderId = "PAY_" + payment.getId();
    payment.setPgOrderId(orderId);

    if (payment.getOrderName() == null) {
        payment.setOrderName("Ticket Payment");
    }

    payment.setSubmittedAt(now);

    paymentRepository.save(payment);

    return new PaymentSubmitResponse(
            payment.getId(),
            payment.getStatus(),
            payment.getExpiredAt(),
            payment.getIdempotencyKey(),
            payment.getUpdatedAt(),
            payment.getBookingId(),
            payment.getAmount(),
            orderId,
            "USER_" + userId,
            payment.getOrderName(),
            paymentSuccessRedirectUrl,
            paymentFailRedirectUrl
    );
    }

    /** Toss sent the buyer back with a failure, or the approval failed. */
    @Transactional(noRollbackFor = PaymentApprovalFoundException.class)
    public PaymentConfirmResponse failByUser(UUID paymentId, Long userId, String code, String message) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("Payment not found: " + paymentId));
        ensureOwner(payment, userId);
        failIfPaying(payment, code, message);
        return toConfirmResponse(payment);
    }

    @Transactional(noRollbackFor = PaymentApprovalFoundException.class)
    public void handleTossFail(String orderId, String code, String message) {
        Payment payment = paymentRepository.findByPgOrderIdForUpdate(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Payment not found: " + orderId));
        failIfPaying(payment, code, message);
    }

    private void failIfPaying(Payment payment, String code, String message) {
        if (payment.getStatus() != PaymentStatus.PAYING) {
            return;
        }
        closeVirtualAccount(requireNotApproved(payment));
        String failInfo = "FAILED"
                + (code != null ? ("|" + code) : "")
                + (message != null ? ("|" + message) : "");
        fail(payment, failInfo);
    }

    private void fail(Payment payment, String reason) {
        String from = payment.getStatus().name();
        payment.setPgStatus(reason.length() <= 255 ? reason : reason.substring(0, 255));
        payment.setUpdatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        payment.changeStatus(PaymentStatus.FAILED);
        paymentEventRecorder.record(payment, "PAYMENT_FAILED", from, payment.getStatus().name(), reason, payment.getPgOrderId());
        // ticketing-service Kafka consumer가 비동기로 booking을 취소한다
    }

    @Transactional(noRollbackFor = PaymentApprovalFoundException.class)
    public PaymentConfirmResponse confirm(String paymentKey, String orderId, Long amount) {
        Payment payment = paymentRepository.findByPgOrderIdForUpdate(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Payment not found"));

        if (payment.getStatus() == PaymentStatus.PAID) {
            confirmPayment(payment, OffsetDateTime.now(ZoneOffset.UTC));
        }
        if (payment.getStatus() == PaymentStatus.CONFIRMED) {
            return toConfirmResponse(payment);
        }
        if (payment.getStatus() != PaymentStatus.PAYING) {
            throw new IllegalStateException("Invalid payment status: " + payment.getStatus());
        }
        if (!payment.getAmount().equals(amount)) {
            throw new IllegalStateException("Amount mismatch");
        }

        TossPayment toss = approve(payment, paymentKey);
        if (toss.isWaitingForDeposit()) {
            return waitForDeposit(payment, toss);
        }
        applyApproval(payment, toss);
        return toConfirmResponse(payment);
    }

    /**
     * A virtual account is approved by the deposit, which Toss reports by webhook. Until then the booking stays HOLDING,
     * and it is extended to the deposit deadline. Opening the page again returns the same account and deadline.
     */
    private PaymentConfirmResponse waitForDeposit(Payment payment, TossPayment toss) {
        requireMatch(payment, toss);
        if (!TossPayment.WAITING_FOR_DEPOSIT.equals(payment.getPgStatus())) {
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            OffsetDateTime dueAt = now.plusMinutes(depositMinutes);
            payment.setPgPaymentKey(toss.paymentKey());
            payment.setPgStatus(toss.status());
            payment.setUpdatedAt(now);
            try {
                ticketingFinalizationClient.extendBooking(payment, dueAt.plus(DEPOSIT_PROCESSING_TIME));
            } catch (RuntimeException e) {
                log.warn("Booking was not extended for the deposit. paymentId={}", payment.getId(), e);
                closeVirtualAccount(toss);
                fail(payment, "BOOKING_NOT_EXTENDED");
                throw new PaymentApprovalFoundException("예약을 연장하지 못해 가상계좌를 취소했습니다. 좌석을 다시 선택해주세요.");
            }
            payment.setExpiredAt(dueAt);
            payment.setHardDeadlineAt(dueAt);
            paymentEventRecorder.record(payment, "VIRTUAL_ACCOUNT_ISSUED", payment.getStatus().name(),
                    payment.getStatus().name(), null, payment.getPgOrderId());
        }
        TossPayment.VirtualAccount account = toss.virtualAccount();
        return new PaymentConfirmResponse(payment.getId(), payment.getBookingId(), payment.getStatus().name(),
                account == null ? null : new PaymentConfirmResponse.Deposit(
                        account.bankCode(), account.accountNumber(), payment.getAmount(), payment.getExpiredAt()));
    }

    /**
     * Ends an issued account, so that nothing can be paid into it after the booking has ended. Toss rejects this once
     * the deposit has been made, because a refund needs the bank account of the buyer.
     */
    private void closeVirtualAccount(TossPayment toss) {
        if (toss != null && toss.isWaitingForDeposit()) {
            tossPaymentsClient.cancelFully(toss.paymentKey(), "입금 전 결제 종료", UUID.randomUUID().toString());
        }
    }

    /** Asks Toss to approve the payment. If the answer is lost, reads the result from Toss instead. */
    private TossPayment approve(Payment payment, String paymentKey) {
        if (TossPayment.WAITING_FOR_DEPOSIT.equals(payment.getPgStatus())) {
            // The account was issued before: the buyer opened its page again.
            return tossPaymentsClient.findByOrderId(payment.getPgOrderId())
                    .filter(toss -> toss.isApproved() || toss.isWaitingForDeposit())
                    .orElseThrow(() -> new IllegalStateException("입금 기한이 지났거나 취소된 결제입니다."));
        }
        try {
            return tossPaymentsClient.confirm(paymentKey, payment.getPgOrderId(), payment.getAmount());
        } catch (TossPaymentsException confirmFailure) {
            TossPayment found = null;
            boolean known = false;
            try {
                found = tossPaymentsClient.findByOrderId(payment.getPgOrderId()).orElse(null);
                known = true;
            } catch (TossPaymentsException queryFailure) {
                confirmFailure.addSuppressed(queryFailure);
            }
            if (found != null && (found.isApproved() || found.isWaitingForDeposit())) {
                return found;
            }
            log.warn("Toss approval failed. paymentId={}", payment.getId(), confirmFailure);
            if (known && (confirmFailure.isRejected() || (found != null && found.hasEnded()))) {
                throw new IllegalStateException("결제가 승인되지 않았습니다.", confirmFailure);
            }
            // The payment stays PAYING. The key marks that Toss may still approve it: see requireNotApproved.
            payment.setPgPaymentKey(paymentKey);
            payment.setUpdatedAt(OffsetDateTime.now(ZoneOffset.UTC));
            throw new PaymentApprovalFoundException("결제 승인 결과를 확인하고 있습니다. 잠시 후 마이페이지에서 확인해주세요.");
        }
    }

    /**
     * Must be called before a submitted payment ends without an approval: the answer to an approval may have been lost.
     * If Toss has approved the payment, it is confirmed here and the caller's request is rejected.
     *
     * @return the payment at Toss, or null if there is none
     */
    private TossPayment requireNotApproved(Payment payment) {
        TossPayment toss = tossPaymentsClient.findByOrderId(payment.getPgOrderId()).orElse(null);
        if (toss == null) {
            return null;
        }
        if (toss.isApproved()) {
            applyApproval(payment, toss);
            throw new PaymentApprovalFoundException("이미 승인된 결제입니다. 마이페이지에서 예매 내역을 확인해주세요.");
        }
        if (toss.isInProgress() && payment.getPgPaymentKey() != null) {
            throw new PaymentApprovalFoundException("결제 승인 결과를 확인하고 있습니다. 잠시 후 마이페이지에서 확인해주세요.");
        }
        return toss;
    }

    private void requireMatch(Payment payment, TossPayment toss) {
        if (!payment.getPgOrderId().equals(toss.orderId()) || !payment.getAmount().equals(toss.totalAmount())) {
            throw new IllegalStateException("Toss payment does not match. paymentId=" + payment.getId());
        }
    }

    /**
     * Applies an approval reported by Toss, never by a caller. A payment that had already ended is refunded.
     * Whether the booking is still valid is decided by ticketing-service, which requests the refund if it is not.
     */
    private void applyApproval(Payment payment, TossPayment toss) {
        requireMatch(payment, toss);
        if (!toss.isApproved()) {
            throw new IllegalStateException("Toss payment is not approved. paymentId=" + payment.getId());
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        payment.setPgPaymentKey(toss.paymentKey());
        payment.setPgStatus(toss.status());
        payment.setUpdatedAt(now);

        switch (payment.getStatus()) {
            case PAYING -> {
                String from = payment.getStatus().name();
                payment.changeStatus(PaymentStatus.PAID);
                payment.setCompletedAt(now);
                paymentEventRecorder.record(payment, "PAYMENT_PAID", from, payment.getStatus().name(), null, payment.getPgOrderId());
                confirmPayment(payment, now);
            }
            case PAID -> confirmPayment(payment, now);
            case FAILED, CANCELED, EXPIRED -> {
                String from = payment.getStatus().name();
                payment.changeStatus(PaymentStatus.REFUND_REQUIRED);
                paymentEventRecorder.record(payment, "REFUND_REQUIRED_MARKED", from, payment.getStatus().name(),
                        "LATE_DONE_AFTER_" + from, payment.getPgOrderId());
            }
            default -> {
                // Already applied.
            }
        }
    }

    @Transactional
    public void handleWebhook(TossWebhookRequest request) {
        String orderId = request.resolveOrderId();
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId is required");
        }
        Payment payment = paymentRepository.findByPgOrderIdForUpdate(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Payment not found"));

        // If the query fails, the webhook fails too and Toss sends it again.
        TossPayment toss = tossPaymentsClient.findByOrderId(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Payment not found at Toss"));

        String webhookType = "WEBHOOK_" + toss.status() + "_RECEIVED";
        String webhookEventId = toss.status() + "|" + toss.paymentKey();
        if (!paymentEventRepository.existsByPaymentIdAndEventTypeAndPgEventId(payment.getId(), webhookType, webhookEventId)) {
            String currentStatus = payment.getStatus().name();
            paymentEventRecorder.record(payment, webhookType, currentStatus, currentStatus, null, webhookEventId);
        }

        if (toss.isApproved()) {
            applyApproval(payment, toss);
        } else if (toss.hasEnded() && payment.getStatus() == PaymentStatus.PAYING) {
            fail(payment, toss.status());
        }
    }

    /**
     * Called by the expiry scheduler, which holds the row lock. Closes the virtual account of an unpaid payment.
     *
     * @return whether Toss had approved the payment. It is then confirmed instead of expired.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean confirmIfApproved(Payment payment) {
        TossPayment toss = tossPaymentsClient.findByOrderId(payment.getPgOrderId()).orElse(null);
        if (toss == null || !toss.isApproved()) {
            closeVirtualAccount(toss);
            return false;
        }
        applyApproval(payment, toss);
        return true;
    }

    private PaymentConfirmResponse toConfirmResponse(Payment payment) {
        return new PaymentConfirmResponse(payment.getId(), payment.getBookingId(), payment.getStatus().name());
    }

    @Transactional(noRollbackFor = PaymentApprovalFoundException.class)
    public PaymentConfirmResponse cancelByUser(UUID paymentId, Long userId, PaymentCancelRequest request) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("Payment not found: " + paymentId));
        ensureOwner(payment, userId);

        if (payment.getStatus() == PaymentStatus.CANCELED) {
            return new PaymentConfirmResponse(payment.getId(), payment.getBookingId(), payment.getStatus().name());
        }

        if (payment.getStatus() != PaymentStatus.PENDING
                && payment.getStatus() != PaymentStatus.PAYING) {
            throw new IllegalStateException("User cancel is only allowed in PENDING/PAYING: " + payment.getStatus());
        }
        if (payment.getStatus() == PaymentStatus.PAYING) {
            closeVirtualAccount(requireNotApproved(payment));
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String from = payment.getStatus().name();
        payment.changeStatus(PaymentStatus.CANCELED);
        payment.setUpdatedAt(now);
        payment.setPgStatus("USER_CANCELED");
        paymentEventRecorder.recordWithMetadata(
                payment,
                "PAYMENT_CANCELED_BY_USER",
                from,
                payment.getStatus().name(),
                buildReasonMetadata(
                        request == null ? null : request.getReasonCode(),
                        request == null ? null : request.getSource(),
                        request == null ? null : request.getClientRoute(),
                        false
                ),
                payment.getPgOrderId()
        );
        // ticketing-service Kafka consumer가 비동기로 booking을 취소한다

        return new PaymentConfirmResponse(payment.getId(), payment.getBookingId(), payment.getStatus().name());
    }

    @Transactional
    public PaymentConfirmResponse cancelConfirmedBooking(UUID paymentId, Long userId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("Payment not found: " + paymentId));
        ensureOwner(payment, userId);

        if (payment.getStatus() == PaymentStatus.REFUNDED) {
            return new PaymentConfirmResponse(payment.getId(), payment.getBookingId(), payment.getStatus().name());
        }

        if (payment.getStatus() != PaymentStatus.CONFIRMED) {
            throw new IllegalStateException("Booking cancel is only allowed in CONFIRMED status: " + payment.getStatus());
        }

        tossPaymentsClient.cancel(
                payment.getPgPaymentKey(),
                payment.getAmount(),
                "사용자 예매 취소"
        );

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        Refund refund = new Refund();
        refund.setPaymentId(paymentId);
        refund.setStatus("COMPLETED");
        refund.setReasonCode("USER_BOOKING_CANCEL");
        refund.setAmount(BigDecimal.valueOf(payment.getAmount() == null ? 0L : payment.getAmount()));
        refund.setRequestedAt(now);
        refund.setCompletedAt(now);
        refundRepository.save(refund);

        String from = payment.getStatus().name();
        payment.changeStatus(PaymentStatus.REFUNDED);
        payment.setUpdatedAt(now);
        paymentEventRecorder.recordWithMetadata(
                payment,
                "PAYMENT_CANCELED_BY_USER",
                from,
                payment.getStatus().name(),
                buildReasonMetadata("USER_BOOKING_CANCEL", "mypage", "/mypage", false),
                payment.getPgOrderId()
        );

        return new PaymentConfirmResponse(payment.getId(), payment.getBookingId(), payment.getStatus().name());
    }

    @Transactional
    public void recordExitSignal(UUID paymentId, Long userId, PaymentExitSignalRequest request) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("Payment not found: " + paymentId));
        ensureOwner(payment, userId);

        if (payment.getStatus() != PaymentStatus.PENDING
                && payment.getStatus() != PaymentStatus.PAYING) {
            return;
        }

        paymentEventRecorder.recordWithMetadata(
                payment,
                "PAYMENT_EXIT_DETECTED",
                payment.getStatus().name(),
                payment.getStatus().name(),
                buildReasonMetadata(
                        request == null ? null : request.getReasonCode(),
                        request == null ? null : request.getSource(),
                        request == null ? null : request.getClientRoute(),
                        true
                ),
                payment.getPgOrderId()
        );
    }

    private void confirmPayment(Payment payment, OffsetDateTime now) {
        if (payment.getStatus() == PaymentStatus.CONFIRMED) {
            return;
        }
        if (payment.getStatus() != PaymentStatus.PAID) {
            throw new IllegalStateException("Payment must be PAID before confirm: " + payment.getStatus());
        }

        String from = payment.getStatus().name();
        payment.changeStatus(PaymentStatus.CONFIRMED);
        paymentEventRecorder.record(payment, "PAYMENT_CONFIRMED", from, payment.getStatus().name(), null, payment.getPgOrderId());
        payment.setUpdatedAt(now);
        // ticketing-service Kafka consumer가 PAYMENT_CONFIRMED 이벤트를 소비해 booking finalization을 수행한다
    }

    @Transactional(readOnly = true)
    public List<PaymentRefundRequiredItemResponse> getRefundRequiredPayments(Long userId) {
        if (userId == null) {
            throw new AccessDeniedException("인증 사용자 정보가 없습니다.");
        }
        List<UUID> ownedBookingIds = getOwnedBookingIds(userId);
        if (ownedBookingIds.isEmpty()) {
            return List.of();
        }

        List<Payment> payments = paymentRepository.findTop50ByBookingIdInAndStatusOrderByUpdatedAtDesc(
                ownedBookingIds,
                PaymentStatus.REFUND_REQUIRED
        );
        return payments.stream()
                .map(p -> new PaymentRefundRequiredItemResponse(
                        p.getId(),
                        p.getBookingId(),
                        p.getAmount(),
                        p.getStatus().name(),
                        p.getPgOrderId(),
                        p.getUpdatedAt()
                ))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<PaymentHistoryItemResponse> getMyPaymentHistory(Long userId) {
        if (userId == null) {
            throw new AccessDeniedException("인증 사용자 정보가 없습니다.");
        }

        List<UUID> ownedBookingIds = getOwnedBookingIds(userId);
        if (ownedBookingIds.isEmpty()) {
            return List.of();
        }

        List<Payment> payments = paymentRepository.findTop100ByBookingIdInOrderByUpdatedAtDesc(ownedBookingIds);
        List<UUID> bookingIds = payments.stream()
                .map(Payment::getBookingId)
                .toList();
        InternalBookingHistoryDetailsResponse historyDetailsResponse =
                ticketingBookingQueryClient.getHistoryDetails(bookingIds);
        Map<UUID, InternalBookingHistoryDetailResponse> historyDetailsByBookingId = new HashMap<>();
        if (historyDetailsResponse != null && historyDetailsResponse.items() != null) {
            for (InternalBookingHistoryDetailResponse detail : historyDetailsResponse.items()) {
                historyDetailsByBookingId.put(detail.bookingId(), detail);
            }
        }

        List<PaymentHistoryItemResponse> rows = new ArrayList<>();

        for (Payment payment : payments) {
            InternalBookingHistoryDetailResponse detail = historyDetailsByBookingId.get(payment.getBookingId());
            List<PaymentHistorySeatResponse> seats = new ArrayList<>();
            List<String> seatLabels = detail == null || detail.seatLabels() == null
                    ? new ArrayList<>()
                    : new ArrayList<>(detail.seatLabels());
            if (detail != null && detail.seats() != null) {
                for (InternalBookedSeatDetailResponse seatDetail : detail.seats()) {
                    seats.add(new PaymentHistorySeatResponse(
                            seatDetail.seatId(),
                            seatDetail.section(),
                            seatDetail.rowNumber(),
                            seatDetail.seatNumber(),
                            seatDetail.grade(),
                            seatDetail.price()
                    ));
                }
            }
            rows.add(new PaymentHistoryItemResponse(
                    payment.getId(),
                    payment.getBookingId(),
                    payment.getStatus().name(),
                    payment.getAmount(),
                    payment.getOrderName(),
                    payment.getPgOrderId(),
                    payment.getCreatedAt(),
                    payment.getSubmittedAt(),
                    payment.getCompletedAt(),
                    payment.getUpdatedAt(),
                    payment.getStatus() == PaymentStatus.REFUND_REQUIRED,
                    detail == null ? null : detail.bookingStatus(),
                    detail == null ? null : detail.bookingConfirmedAt(),
                    detail == null ? null : detail.bookingCanceledAt(),
                    detail == null ? null : detail.concertName(),
                    detail == null ? null : detail.concertVenue(),
                    detail == null ? null : detail.showDateTime(),
                    detail == null || detail.seatCount() == null ? seats.size() : detail.seatCount(),
                    seatLabels,
                    seats
            ));
        }

        return rows;
    }

    @Transactional
    public RefundStatusResponse requestRefund(UUID paymentId, Long userId, String reasonCode) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("Payment not found: " + paymentId));
        ensureOwner(payment, userId);

        if (payment.getStatus() != PaymentStatus.REFUND_REQUIRED) {
            throw new IllegalStateException("Payment is not REFUND_REQUIRED: " + payment.getStatus());
        }

        Refund existing = refundRepository.findTopByPaymentIdOrderByRequestedAtDesc(paymentId).orElse(null);
        if (existing != null && ("REQUESTED".equalsIgnoreCase(existing.getStatus())
                || "COMPLETED".equalsIgnoreCase(existing.getStatus()))) {
            return new RefundStatusResponse(
                    existing.getId(),
                    existing.getPaymentId(),
                    existing.getStatus(),
                    existing.getReasonCode(),
                    existing.getAmount(),
                    existing.getRequestedAt(),
                    existing.getCompletedAt(),
                    existing.getPgRefundId()
            );
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Refund refund = new Refund();
        refund.setPaymentId(paymentId);
        refund.setStatus("REQUESTED");
        refund.setReasonCode((reasonCode == null || reasonCode.isBlank()) ? "EXPIRED_AFTER_PAY" : reasonCode);
        refund.setAmount(BigDecimal.valueOf(payment.getAmount() == null ? 0L : payment.getAmount()));
        refund.setRequestedAt(now);
        Refund saved = refundRepository.save(refund);

        paymentEventRecorder.record(payment, "REFUND_REQUESTED", payment.getStatus().name(), payment.getStatus().name(), null, payment.getPgOrderId());

        return new RefundStatusResponse(
                saved.getId(),
                saved.getPaymentId(),
                saved.getStatus(),
                saved.getReasonCode(),
                saved.getAmount(),
                saved.getRequestedAt(),
                saved.getCompletedAt(),
                saved.getPgRefundId()
        );
    }

    @Transactional
    public RefundCompletionResponse completeRefund(UUID paymentId, Long userId, String paymentStatus, String pgRefundId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("Payment not found: " + paymentId));
        ensureOwner(payment, userId);

        if (payment.getStatus() != PaymentStatus.REFUND_REQUIRED) {
            throw new IllegalStateException("Payment is not REFUND_REQUIRED: " + payment.getStatus());
        }

        Refund refund = refundRepository.findTopByPaymentIdOrderByRequestedAtDesc(paymentId)
                .orElseThrow(() -> new IllegalStateException("No refund request found for payment: " + paymentId));

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        refund.setStatus("COMPLETED");
        refund.setCompletedAt(now);
        if (pgRefundId != null && !pgRefundId.isBlank()) {
            refund.setPgRefundId(pgRefundId);
        }

        PaymentStatus target = "CANCELED".equalsIgnoreCase(paymentStatus)
                ? PaymentStatus.CANCELED
                : PaymentStatus.REFUNDED;
        String from = payment.getStatus().name();
        payment.changeStatus(target);
        payment.setUpdatedAt(now);
        paymentEventRecorder.record(payment, "REFUND_COMPLETED", from, payment.getStatus().name(), null, payment.getPgOrderId());

        return new RefundCompletionResponse(
                payment.getId(),
                payment.getStatus().name(),
                refund.getId(),
                refund.getStatus(),
                refund.getCompletedAt(),
                refund.getPgRefundId()
        );
    }

    @Transactional(readOnly = true)
    public PaymentOpsSummaryResponse getOpsSummary() {
        long total = paymentRepository.count();
        long expired = paymentRepository.countByStatus(PaymentStatus.EXPIRED);
        long refundRequired = paymentRepository.countByStatus(PaymentStatus.REFUND_REQUIRED);
        long webhookDoneReceived = paymentEventRepository.countByEventType("WEBHOOK_DONE_RECEIVED");
        long duplicateWebhookDone = paymentEventRepository.countDuplicateDoneWebhookEvents();

        double expiredRate = total == 0 ? 0.0 : (expired * 100.0) / total;
        double refundRequiredRate = total == 0 ? 0.0 : (refundRequired * 100.0) / total;

        return new PaymentOpsSummaryResponse(
                total,
                expired,
                Math.round(expiredRate * 100.0) / 100.0,
                refundRequired,
                Math.round(refundRequiredRate * 100.0) / 100.0,
                webhookDoneReceived,
                duplicateWebhookDone
        );
    }

    @Transactional(readOnly = true)
    public List<PaymentRefundRequiredItemResponse> getOpsRefundRequiredPayments() {
        return paymentRepository.findTop50ByStatusOrderByUpdatedAtDesc(PaymentStatus.REFUND_REQUIRED)
                .stream()
                .map(payment -> new PaymentRefundRequiredItemResponse(
                        payment.getId(),
                        payment.getBookingId(),
                        payment.getAmount(),
                        payment.getStatus().name(),
                        payment.getPgOrderId(),
                        payment.getUpdatedAt()
                ))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<PaymentWebhookEventResponse> getOpsWebhookEvents() {
        return paymentEventRepository.findTop100ByEventTypeStartingWithOrderByCreatedAtDesc("WEBHOOK_")
                .stream()
                .map(event -> new PaymentWebhookEventResponse(
                        event.getEventId(),
                        event.getPaymentId(),
                        event.getEventType(),
                        event.getPgEventId(),
                        event.getFromStatus(),
                        event.getToStatus(),
                        event.getCreatedAt(),
                        event.getOccurredAt()
                ))
                .toList();
    }

    @Transactional(readOnly = true)
    public PaymentSchedulerHealthResponse getOpsSchedulerHealth() {
        return new PaymentSchedulerHealthResponse(
                paymentExpireSchedulerDelayMs,
                paymentRepository.countByStatus(PaymentStatus.PENDING),
                paymentRepository.countByStatus(PaymentStatus.PAYING),
                paymentRepository.countByStatus(PaymentStatus.EXPIRED),
                paymentRepository.countByStatus(PaymentStatus.REFUND_REQUIRED)
        );
    }

    private void ensureOwner(Payment payment, Long userId) {
        if (userId == null) {
            throw new AccessDeniedException("본인 결제만 조회/처리할 수 있습니다.");
        }
        InternalBookingPaymentContextResponse bookingContext =
                ticketingBookingQueryClient.getPaymentContext(payment.getBookingId());
        if (bookingContext.userId() == null || !bookingContext.userId().equals(userId)) {
            throw new AccessDeniedException("본인 결제만 조회/처리할 수 있습니다.");
        }
    }

    private List<UUID> getOwnedBookingIds(Long userId) {
        InternalUserBookingIdsResponse response = ticketingBookingQueryClient.getUserBookingIds(userId);
        if (response == null || response.bookingIds() == null) {
            return List.of();
        }
        return response.bookingIds();
    }

    private void resetToPending(Payment payment) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        payment.changeStatus(PaymentStatus.PENDING);
        payment.setExpiredAt(now.plusMinutes(createExpireMinutes));
        payment.setHardDeadlineAt(null);
        payment.setSubmittedAt(null);
        payment.setCompletedAt(null);
        payment.setPgOrderId(null);
        payment.setPgPaymentKey(null);
        payment.setPgStatus(null);
        payment.setIdempotencyKey(null);
        payment.setUpdatedAt(now);
        payment.setPgProvider("TOSS");
        if (payment.getOrderName() == null) {
            payment.setOrderName("Ticket Payment");
        }
    }

    private Map<String, Object> buildReasonMetadata(String reasonCode, String source, String clientRoute, boolean bestEffort) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (reasonCode != null && !reasonCode.isBlank()) {
            metadata.put("reason", reasonCode);
        }
        if (source != null && !source.isBlank()) {
            metadata.put("source", source);
        }
        if (clientRoute != null && !clientRoute.isBlank()) {
            metadata.put("clientRoute", clientRoute);
        }
        metadata.put("bestEffort", bestEffort);
        return metadata;
    }

}
