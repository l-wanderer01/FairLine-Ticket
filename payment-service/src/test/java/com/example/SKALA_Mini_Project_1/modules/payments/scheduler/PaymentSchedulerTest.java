package com.example.SKALA_Mini_Project_1.modules.payments.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.SKALA_Mini_Project_1.modules.payments.domain.Payment;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.PaymentStatus;
import com.example.SKALA_Mini_Project_1.modules.payments.exception.TossPaymentsException;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalBookingFinalizationResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingFinalizationClient;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentEventRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.service.PaymentEventRecorder;
import com.example.SKALA_Mini_Project_1.modules.payments.service.PaymentService;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.reactive.function.client.WebClientResponseException;

/** Issues #65, #66: one payment must not keep the others from expiring, and an approved one must not expire. */
class PaymentSchedulerTest {
    final PaymentRepository payments = mock();
    final PaymentService service = mock();
    final TicketingFinalizationClient ticketing = mock();
    final PaymentScheduler scheduler = new PaymentScheduler(payments, mock(PaymentEventRepository.class),
            mock(PaymentEventRecorder.class), service, ticketing, TransactionOperations.withoutTransaction());

    final Payment paying1 = payment(PaymentStatus.PAYING);
    final Payment paying2 = payment(PaymentStatus.PAYING);
    final Payment pending = payment(PaymentStatus.PENDING);

    @BeforeEach
    void setUp() {
        InternalBookingFinalizationResponse expired = mock();
        when(expired.outcome()).thenReturn("EXPIRED");
        lenient().when(ticketing.finalizeBooking(any(), any(), any(), any())).thenReturn(expired);
        due(paying1, paying2, pending);
    }

    @Test
    void approvedPaymentIsNotExpired() {
        when(service.confirmIfApproved(paying1)).thenReturn(true);
        scheduler.expireTimedOutPayments();
        verify(ticketing, never()).finalizeBooking(eq(paying1), any(), any(), any());
        assertStatuses(PaymentStatus.PAYING, PaymentStatus.EXPIRED, PaymentStatus.EXPIRED);
    }

    @Test
    void withoutAnAnswerFromTossOnlyUnsubmittedPaymentsExpire() {
        when(service.confirmIfApproved(any())).thenThrow(new TossPaymentsException("timeout", new RuntimeException()));
        scheduler.expireTimedOutPayments();
        verify(service, never()).confirmIfApproved(paying2);
        assertStatuses(PaymentStatus.PAYING, PaymentStatus.PAYING, PaymentStatus.EXPIRED);
    }

    @Test
    void rejectionOfOnePaymentDoesNotStopTheOtherSubmittedPayments() {
        when(service.confirmIfApproved(paying1)).thenThrow(new TossPaymentsException("rejected",
                WebClientResponseException.create(400, "", null, null, null)));
        scheduler.expireTimedOutPayments();
        assertStatuses(PaymentStatus.PAYING, PaymentStatus.EXPIRED, PaymentStatus.EXPIRED);
    }

    @Test
    void lockedPaymentAndTicketingFailureDoNotStopTheOthers() {
        when(payments.lockIfDue(eq(paying1.getId()), any())).thenReturn(Optional.empty());
        when(ticketing.finalizeBooking(eq(paying2), any(), any(), any())).thenThrow(new IllegalStateException("down"));
        scheduler.expireTimedOutPayments();
        assertStatuses(PaymentStatus.PAYING, PaymentStatus.PAYING, PaymentStatus.EXPIRED);
    }

    private void due(Payment... due) {
        when(payments.findDueIds(any(), any())).thenReturn(Arrays.stream(due).map(Payment::getId).toList());
        for (Payment payment : due) {
            when(payments.lockIfDue(eq(payment.getId()), any())).thenReturn(Optional.of(payment));
        }
    }

    private void assertStatuses(PaymentStatus... expected) {
        assertThat(new PaymentStatus[] {paying1.getStatus(), paying2.getStatus(), pending.getStatus()}).isEqualTo(expected);
    }

    private static Payment payment(PaymentStatus status) {
        Payment payment = new Payment();
        payment.setId(UUID.randomUUID());
        payment.setStatus(status);
        return payment;
    }
}
