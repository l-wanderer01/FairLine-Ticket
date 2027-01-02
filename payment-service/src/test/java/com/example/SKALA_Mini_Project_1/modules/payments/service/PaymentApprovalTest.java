package com.example.SKALA_Mini_Project_1.modules.payments.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.PaymentConfirmResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.controller.dto.TossWebhookRequest;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.Payment;
import com.example.SKALA_Mini_Project_1.modules.payments.domain.PaymentStatus;
import com.example.SKALA_Mini_Project_1.modules.payments.exception.PaymentApprovalFoundException;
import com.example.SKALA_Mini_Project_1.modules.payments.exception.TossPaymentsException;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.InternalBookingPaymentContextResponse;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingBookingQueryClient;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.ticketing.TicketingFinalizationClient;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.toss.TossPayment;
import com.example.SKALA_Mini_Project_1.modules.payments.integration.toss.TossPaymentsClient;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentEventRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.PaymentRepository;
import com.example.SKALA_Mini_Project_1.modules.payments.repository.RefundRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClientResponseException;

/** Issues #64, #65, #67: the state of a submitted payment is decided by what Toss reports. */
@ExtendWith(MockitoExtension.class)
class PaymentApprovalTest {
    static final long USER = 101L;

    @Mock PaymentRepository payments;
    @Mock TossPaymentsClient toss;
    @Mock RefundRepository refunds;
    @Mock PaymentEventRepository eventRepository;
    @Mock PaymentEventRecorder events;
    @Mock TicketingBookingQueryClient bookings;
    @Mock TicketingFinalizationClient ticketing;
    @InjectMocks PaymentService service;

    final Payment payment = new Payment();

    @BeforeEach
    void setUp() {
        payment.setId(UUID.randomUUID());
        payment.setBookingId(UUID.randomUUID());
        payment.setUserId(USER);
        payment.setAmount(10000L);
        payment.setStatus(PaymentStatus.PAYING);
        payment.setPgOrderId("PAY_1");
        lenient().when(payments.findByPgOrderIdForUpdate("PAY_1")).thenReturn(Optional.of(payment));
        lenient().when(payments.findByIdForUpdate(payment.getId())).thenReturn(Optional.of(payment));
        lenient().when(payments.findByBookingIdForUpdate(payment.getBookingId())).thenReturn(Optional.of(payment));
        lenient().when(toss.findByOrderId("PAY_1")).thenReturn(Optional.empty());
        booking("HOLDING", 3);
    }

    // ---- webhook

    @Test
    void webhookIsAppliedOnlyAsTossReportsIt() {
        tossReports("IN_PROGRESS");
        webhook();
        assertStatus(PaymentStatus.PAYING);

        tossReports("DONE");
        webhook();
        assertStatus(PaymentStatus.CONFIRMED);
    }

    @Test
    void webhookFailsIfTossDoesNotKnowThePaymentOrDoesNotAnswer() {
        assertThatThrownBy(this::webhook).isInstanceOf(IllegalArgumentException.class);
        when(toss.findByOrderId("PAY_1")).thenThrow(unknown());
        assertThatThrownBy(this::webhook).isInstanceOf(TossPaymentsException.class);
        assertStatus(PaymentStatus.PAYING);
    }

    @Test
    void webhookWithAnotherAmountIsRejected() {
        when(toss.findByOrderId("PAY_1")).thenReturn(Optional.of(new TossPayment("key", "PAY_1", "DONE", 1L, null)));
        assertThatThrownBy(this::webhook).isInstanceOf(IllegalStateException.class);
        assertStatus(PaymentStatus.PAYING);
    }

    @Test
    void repeatedWebhookIsAppliedOnce() {
        tossReports("DONE");
        webhook();
        webhook();
        assertStatus(PaymentStatus.CONFIRMED);
        verify(events, times(1)).record(eq(payment), eq("PAYMENT_PAID"), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ABORTED", "EXPIRED", "CANCELED"})
    void webhookOfAnEndedPaymentFailsIt(String status) {
        tossReports(status);
        webhook();
        assertStatus(PaymentStatus.FAILED);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"FAILED", "CANCELED", "EXPIRED"})
    void approvalOfAnEndedPaymentRequiresARefund(PaymentStatus ended) {
        payment.setStatus(ended);
        tossReports("DONE");
        webhook();
        assertStatus(PaymentStatus.REFUND_REQUIRED);
        assertThat(payment.getPgPaymentKey()).isEqualTo("key");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"eventType\":\"PAYMENT_STATUS_CHANGED\",\"createdAt\":\"x\",\"data\":{\"orderId\":\"PAY_1\",\"status\":\"DONE\"}}",
            "{\"createdAt\":\"x\",\"secret\":\"s\",\"status\":\"DONE\",\"transactionKey\":\"t\",\"orderId\":\"PAY_1\"}"})
    void bothWebhookFormatsAreRead(String json) throws Exception {
        assertThat(new ObjectMapper().readValue(json, TossWebhookRequest.class).resolveOrderId()).isEqualTo("PAY_1");
    }

    // ---- approval

    @Test
    void lostApprovalResponseIsReadFromToss() {
        confirmFails(unknown());
        tossReports("DONE");
        assertThat(confirm()).isEqualTo("CONFIRMED");
    }

    @Test
    void rejectedApprovalKeepsPayingUntilTheBuyerIsToldSo() {
        confirmFails(rejected());
        assertThatThrownBy(this::confirm).isExactlyInstanceOf(IllegalStateException.class);
        assertStatus(PaymentStatus.PAYING);
        assertThat(payment.getPgPaymentKey()).isNull();

        service.failByUser(payment.getId(), USER, "CONFIRM_FAILED", "x");
        assertStatus(PaymentStatus.FAILED);
    }

    @Test
    void unknownApprovalResultBlocksFailureAndCancellation() {
        confirmFails(unknown());
        tossReports("IN_PROGRESS");
        assertThatThrownBy(this::confirm).isInstanceOf(PaymentApprovalFoundException.class);

        assertThatThrownBy(() -> service.failByUser(payment.getId(), USER, null, null))
                .isInstanceOf(PaymentApprovalFoundException.class);
        assertThatThrownBy(() -> service.cancelByUser(payment.getId(), USER, null))
                .isInstanceOf(PaymentApprovalFoundException.class);
        assertStatus(PaymentStatus.PAYING);
    }

    // ---- virtual account

    @Test
    void virtualAccountExtendsTheBookingOnceAndIsConfirmedByTheDeposit() {
        issueAccount();
        assertStatus(PaymentStatus.PAYING);
        OffsetDateTime dueAt = payment.getExpiredAt();
        assertThat(dueAt).isBetween(OffsetDateTime.now().plusMinutes(29), OffsetDateTime.now().plusMinutes(30));

        PaymentConfirmResponse again = service.confirm("key", "PAY_1", 10000L);
        assertThat(again.getDeposit()).isEqualTo(new PaymentConfirmResponse.Deposit("88", "110123", 10000L, dueAt));
        verify(ticketing, times(1)).extendBooking(payment, dueAt.plusMinutes(1));
        verify(toss, times(1)).confirm(anyString(), anyString(), anyLong());

        tossReports("DONE");
        webhook();
        assertStatus(PaymentStatus.CONFIRMED);
    }

    @Test
    void accountIsClosedIfTheBookingCannotBeExtended() {
        when(toss.confirm("key", "PAY_1", 10000L)).thenReturn(payment("WAITING_FOR_DEPOSIT"));
        doThrow(new IllegalStateException("ended")).when(ticketing).extendBooking(any(), any());
        assertThatThrownBy(this::confirm).isInstanceOf(PaymentApprovalFoundException.class);
        assertStatus(PaymentStatus.FAILED);
        verify(toss).cancelFully(eq("key"), anyString(), anyString());
    }

    @Test
    void accountIsClosedWhenTheDeadlinePassesOrTheBuyerCancels() {
        issueAccount();
        assertThat(service.confirmIfApproved(payment)).isFalse();
        verify(toss, times(1)).cancelFully(eq("key"), anyString(), anyString());

        service.cancelByUser(payment.getId(), USER, null);
        assertStatus(PaymentStatus.CANCELED);
        verify(toss, times(2)).cancelFully(eq("key"), anyString(), anyString());
    }

    @Test
    void paymentIsKeptIfTheAccountCannotBeClosed() {
        issueAccount();
        doThrow(rejected()).when(toss).cancelFully(anyString(), anyString(), anyString());
        assertThatThrownBy(() -> service.confirmIfApproved(payment)).isInstanceOf(TossPaymentsException.class);
        assertThatThrownBy(() -> service.cancelByUser(payment.getId(), USER, null)).isInstanceOf(TossPaymentsException.class);
        assertStatus(PaymentStatus.PAYING);
    }

    @Test
    void issuedAccountIsNotReplacedByANewPayment() {
        issueAccount();
        assertThatThrownBy(this::create).isInstanceOf(IllegalStateException.class);
        assertStatus(PaymentStatus.PAYING);
        verify(toss, never()).cancelFully(anyString(), anyString(), anyString());
    }

    private void issueAccount() {
        ReflectionTestUtils.setField(service, "depositMinutes", 30L);
        when(toss.confirm("key", "PAY_1", 10000L)).thenReturn(payment("WAITING_FOR_DEPOSIT"));
        assertThat(service.confirm("key", "PAY_1", 10000L).getDeposit().accountNumber()).isEqualTo("110123");
        tossReports("WAITING_FOR_DEPOSIT");
    }

    // ---- failure page, cancellation, retry

    @Test
    void failureAndCancellationOfAnApprovedPaymentConfirmIt() {
        tossReports("DONE");
        assertThatThrownBy(() -> service.failByUser(payment.getId(), USER, null, null))
                .isInstanceOf(PaymentApprovalFoundException.class);
        assertStatus(PaymentStatus.CONFIRMED);

        payment.setStatus(PaymentStatus.PAYING);
        assertThatThrownBy(() -> service.cancelByUser(payment.getId(), USER, null))
                .isInstanceOf(PaymentApprovalFoundException.class);
        assertStatus(PaymentStatus.CONFIRMED);
    }

    @Test
    void closedTossWindowCanBeCanceled() {
        tossReports("IN_PROGRESS");
        service.cancelByUser(payment.getId(), USER, null);
        assertStatus(PaymentStatus.CANCELED);
    }

    @Test
    void failureOfAnotherUserIsRejectedAndOfAnEndedPaymentIsIgnored() {
        assertThatThrownBy(() -> service.failByUser(payment.getId(), 102L, null, null))
                .isInstanceOf(AccessDeniedException.class);
        payment.setStatus(PaymentStatus.CANCELED);
        assertThat(service.failByUser(payment.getId(), USER, null, null).getStatus()).isEqualTo("CANCELED");
        verify(toss, never()).findByOrderId(anyString());
    }

    @Test
    void submittedPaymentIsReopenedForARetryUnlessItIsApproved() {
        assertThat(create()).isEqualTo(PaymentStatus.PENDING);

        payment.setStatus(PaymentStatus.PAYING);
        payment.setPgOrderId("PAY_1");
        tossReports("DONE");
        assertThatThrownBy(this::create).isInstanceOf(PaymentApprovalFoundException.class);
        assertStatus(PaymentStatus.CONFIRMED);
    }

    @Test
    void endedBookingOrPaymentIsNotPaidAgain() {
        booking("CANCELED", 3);
        assertThatThrownBy(this::create).isInstanceOf(IllegalStateException.class);
        booking("HOLDING", -1);
        assertThatThrownBy(this::create).isInstanceOf(IllegalStateException.class);
        booking("HOLDING", 3);
        for (PaymentStatus ended : new PaymentStatus[] {PaymentStatus.FAILED, PaymentStatus.CANCELED}) {
            payment.setStatus(ended);
            assertThatThrownBy(this::create).isInstanceOf(IllegalStateException.class);
            assertStatus(ended);
        }
    }

    private PaymentStatus create() {
        return service.createPayment(payment.getBookingId(), USER).getStatus();
    }

    private void booking(String status, long minutesLeft) {
        lenient().when(bookings.getPaymentContext(payment.getBookingId())).thenReturn(new InternalBookingPaymentContextResponse(
                payment.getBookingId(), USER, 301L, BigDecimal.valueOf(10000), status,
                OffsetDateTime.now().plusMinutes(minutesLeft), null, null));
    }

    private String confirm() {
        return service.confirm("key", "PAY_1", 10000L).getStatus();
    }

    private void webhook() {
        service.handleWebhook(new TossWebhookRequest(null, new TossWebhookRequest.Data("PAY_1")));
    }

    private void tossReports(String status) {
        when(toss.findByOrderId("PAY_1")).thenReturn(Optional.of(payment(status)));
    }

    private void confirmFails(TossPaymentsException failure) {
        when(toss.confirm(anyString(), anyString(), anyLong())).thenThrow(failure);
    }

    private static TossPayment payment(String status) {
        return new TossPayment("key", "PAY_1", status, 10000L,
                "WAITING_FOR_DEPOSIT".equals(status) ? new TossPayment.VirtualAccount("88", "110123") : null);
    }

    private static TossPaymentsException unknown() {
        return new TossPaymentsException("timeout", new RuntimeException());
    }

    private static TossPaymentsException rejected() {
        return new TossPaymentsException("rejected", WebClientResponseException.create(400, "", null, null, null));
    }

    private void assertStatus(PaymentStatus expected) {
        assertThat(payment.getStatus()).isEqualTo(expected);
    }
}
