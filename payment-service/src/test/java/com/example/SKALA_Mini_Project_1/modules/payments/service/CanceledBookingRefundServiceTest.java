package com.example.SKALA_Mini_Project_1.modules.payments.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.example.SKALA_Mini_Project_1.modules.payments.domain.Payment;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.PaymentStatus;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.Refund;
import com.example.SKALA_Mini_Project_1.modules.payments.exception.TossPaymentsException;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalBookingPaymentContextResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingBookingQueryClient;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.toss.TossPaymentsClient;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.RefundRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CanceledBookingRefundServiceTest {
    @Mock PaymentRepository payments;
    @Mock RefundRepository refunds;
    @Mock PaymentEventRecorder events;
    @Mock TicketingBookingQueryClient bookings;
    @Mock TossPaymentsClient toss;
    @InjectMocks CanceledBookingRefundService service;

    final UUID requestId = UUID.randomUUID();
    final Payment payment = new Payment();

    @BeforeEach
    void setUp() {
        payment.setId(UUID.randomUUID());
        payment.setBookingId(UUID.randomUUID());
        payment.setAmount(10000L);
        payment.setPgPaymentKey("key");
        lenient().when(payments.findByIdForUpdate(payment.getId())).thenReturn(Optional.of(payment));
        lenient().when(refunds.findTopByPaymentIdOrderByRequestedAtDesc(any())).thenReturn(Optional.empty());
        bookingStatus("CANCELED");
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"CONFIRMED", "REFUND_REQUIRED"})
    void refundsApprovedPayment(PaymentStatus status) {
        payment.setStatus(status);
        refund();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        verify(toss).cancelFully("key", "예약이 취소되어 자동 환불", requestId.toString());
        ArgumentCaptor<Refund> saved = ArgumentCaptor.forClass(Refund.class);
        verify(refunds).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo("COMPLETED");
        assertThat(saved.getValue().getReasonCode()).isEqualTo("INVALID_HOLD");
        verifyEvent("REFUND_COMPLETED", status, "REFUNDED");
    }

    @Test
    void repeatedRequestIsAnsweredWithoutCallingTossAgain() {
        payment.setStatus(PaymentStatus.REFUNDED);
        refund();
        verify(toss, never()).cancelFully(anyString(), anyString(), anyString());
        verify(refunds, never()).save(any());
        verifyEvent("REFUND_COMPLETED", PaymentStatus.REFUNDED, "REFUNDED");
    }

    @Test
    void tossFailureKeepsPaymentAndReportsFailure() {
        payment.setStatus(PaymentStatus.CONFIRMED);
        doThrow(new TossPaymentsException("toss down")).when(toss).cancelFully(anyString(), anyString(), anyString());
        refund();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CONFIRMED);
        verify(refunds, never()).save(any());
        verifyEvent("REFUND_FAILED", PaymentStatus.CONFIRMED, "CONFIRMED");
    }

    @Test
    void bookingThatIsNotCanceledIsNeverRefunded() {
        payment.setStatus(PaymentStatus.CONFIRMED);
        bookingStatus("CONFIRMED");
        refund();
        verifyNotRefunded(PaymentStatus.CONFIRMED);
    }

    @Test
    void unpaidPaymentIsNeverRefunded() {
        payment.setStatus(PaymentStatus.PAYING);
        refund();
        verifyNotRefunded(PaymentStatus.PAYING);
    }

    void refund() {
        service.refund(requestId, payment.getId(), payment.getBookingId(), "INVALID_HOLD");
    }

    void bookingStatus(String status) {
        lenient().when(bookings.getPaymentContext(payment.getBookingId())).thenReturn(
                new InternalBookingPaymentContextResponse(payment.getBookingId(), 1L, 1L, null, status, null, null, null));
    }

    void verifyNotRefunded(PaymentStatus status) {
        verify(toss, never()).cancelFully(anyString(), anyString(), anyString());
        assertThat(payment.getStatus()).isEqualTo(status);
        verifyEvent("REFUND_FAILED", status, status.name());
    }

    void verifyEvent(String type, PaymentStatus from, String to) {
        verify(events).recordWithMetadata(eq(payment), eq(type), eq(from.name()), eq(to), any(), any());
    }
}
