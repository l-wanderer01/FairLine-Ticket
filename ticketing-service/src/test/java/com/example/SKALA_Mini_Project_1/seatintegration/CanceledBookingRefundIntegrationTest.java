package com.example.SKALA_Mini_Project_1.seatintegration;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.SKALA_Mini_Project_1.kafka.PaymentEventConsumer;
import com.example.SKALA_Mini_Project_1.modules.events.service.TicketingInboxEventService;
import com.example.SKALA_Mini_Project_1.modules.finalization.service.TicketingFinalizationService;
import com.example.SKALA_Mini_Project_1.modules.reconciliation.service.ReconciliationTaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The payment is approved but the booking is canceled: refund requests, answers and the manual fallback. */
class CanceledBookingRefundIntegrationTest extends SeatIntegrationSupport {
    @Autowired TicketingFinalizationService finalizations;
    @Autowired TicketingInboxEventService inbox;
    @Autowired ReconciliationTaskService reconciliations;
    @Autowired ObjectMapper mapper;
    // The seat-test profile turns the Kafka listener bean off; messages are handed to the consumer directly.
    PaymentEventConsumer consumer;
    final UUID booking = UUID.randomUUID();
    final UUID payment = UUID.randomUUID();

    @BeforeEach
    void createHoldingBookingWithoutRedisHold() {
        consumer = new PaymentEventConsumer(inbox, finalizations, mapper);
        jdbc.update("insert into ticketing.bookings(id,user_id,schedule_id,total_price,status,created_at,expires_at) "
                + "values (?,101,301,10000,'HOLDING',now(),now())", booking);
        jdbc.update("insert into ticketing.booking_items(booking_id,seat_id) values (?,401)", booking);
    }

    @Test
    void rejectedConfirmationRequestsRefundAndCompletesWhenRefunded() throws Exception {
        publish("PAYMENT_CONFIRMED", "CONFIRMED", "");
        assertThat(task()).isEqualTo("INVALID_HOLD/REQUESTED/0");

        reconciliations.processRequestedTasks();
        assertThat(refundRequests()).isEqualTo(1);
        assertThat(task()).isEqualTo("INVALID_HOLD/RETRY_WAIT/1");

        reconciliations.processRequestedTasks();
        assertThat(refundRequests()).as("not repeated before the retry wait ends").isEqualTo(1);

        publish("REFUND_COMPLETED", "REFUNDED", "");
        assertThat(task()).isEqualTo("INVALID_HOLD/COMPLETED/1");
        retryNow();
        assertThat(refundRequests()).as("no request after completion").isEqualTo(1);
    }

    @Test
    void repeatedFailureEndsInManualApprovalAndOperatorRetryRequestsAgain() throws Exception {
        publish("PAYMENT_CONFIRMED", "CONFIRMED", "");
        for (int attempt = 1; attempt <= 3; attempt++) {
            retryNow();
            publish("REFUND_FAILED", "CONFIRMED", "toss down");
            assertThat(refundRequests()).isEqualTo(attempt);
        }
        retryNow();
        assertThat(refundRequests()).isEqualTo(3);
        assertThat(task()).isEqualTo("INVALID_HOLD/WAITING_MANUAL_APPROVAL/3");
        assertThat(jdbc.queryForObject("select last_error from ticketing.reconciliation_tasks where booking_id=?",
                String.class, booking)).contains("toss down");

        reconciliations.retryTask(jdbc.queryForObject("select id from ticketing.reconciliation_tasks where booking_id=?",
                UUID.class, booking));
        reconciliations.processRequestedTasks();
        assertThat(refundRequests()).isEqualTo(4);
    }

    @Test
    void userCancellationAlsoCompletesTheTask() throws Exception {
        publish("PAYMENT_CONFIRMED", "CONFIRMED", "");
        publish("PAYMENT_CANCELED_BY_USER", "REFUNDED", "");
        assertThat(task()).isEqualTo("INVALID_HOLD/COMPLETED/0");
    }

    @Test
    void paymentApprovedAfterExpiryRequestsRefund() throws Exception {
        publish("PAYMENT_EXPIRED", "EXPIRED", "");
        publish("REFUND_REQUIRED_MARKED", "REFUND_REQUIRED", "");
        reconciliations.processRequestedTasks();
        assertThat(refundRequests()).isEqualTo(1);
        assertThat(task()).isEqualTo("PAYMENT_REFUND_REQUIRED/RETRY_WAIT/1");
    }

    @Test
    void confirmedBookingNeverRequestsRefund() throws Exception {
        jdbc.update("update ticketing.bookings set status='CONFIRMED' where id=?", booking);
        publish("REFUND_REQUIRED_MARKED", "REFUND_REQUIRED", "");
        publish("PAYMENT_FAILED", "FAILED", "");
        reconciliations.processRequestedTasks();
        assertThat(refundRequests()).isZero();
        assertThat(task()).isEqualTo("BOOKING_ALREADY_CONFIRMED/COMPLETED/1");
    }

    void retryNow() {
        jdbc.update("update ticketing.reconciliation_tasks set next_retry_at=now()-interval '1 second' where booking_id=? "
                + "and status='RETRY_WAIT'", booking);
        reconciliations.processRequestedTasks();
    }

    String task() {
        return jdbc.queryForObject("select mismatch_type||'/'||status||'/'||retry_count from ticketing.reconciliation_tasks "
                + "where booking_id=?", String.class, booking);
    }

    long refundRequests() {
        return jdbc.queryForObject("select count(*) from ticketing.ticketing_outbox "
                + "where booking_id=? and payment_id=? and event_type='booking.refund_requested'", Long.class, booking, payment);
    }

    void publish(String type, String toStatus, String reason) throws Exception {
        consumer.consume(mapper.writeValueAsString(Map.of("eventId", UUID.randomUUID(), "eventType", type,
                "paymentId", payment, "bookingId", booking, "toStatus", toStatus,
                "occurredAt", OffsetDateTime.now(ZoneOffset.UTC).toString(),
                "payloadJson", mapper.writeValueAsString(Map.of("reason", reason, "amount", 10000)))));
    }
}
