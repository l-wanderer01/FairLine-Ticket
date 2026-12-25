package com.example.SKALA_Mini_Project_1.kafka;

import com.example.SKALA_Mini_Project_1.global.config.TicketingKafkaConfig;
import com.example.SKALA_Mini_Project_1.modules.events.service.TicketingInboxEventService;
import com.example.SKALA_Mini_Project_1.modules.finalization.service.TicketingFinalizationService;
import jakarta.persistence.EntityNotFoundException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 결제 이벤트 소비가 실패했을 때 이벤트가 사라지지 않는지 실제 브로커로 확인한다. */
@SpringBootTest(
        classes = {PaymentEventConsumer.class, KafkaErrorHandlingConfig.class, TicketingKafkaConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
                "ticketing.kafka.retry.initial-interval-ms=10",
                "ticketing.kafka.retry.max-interval-ms=20",
                "ticketing.kafka.retry.max-retries=3"
        })
@ImportAutoConfiguration({KafkaAutoConfiguration.class, JacksonAutoConfiguration.class})
@EmbeddedKafka(topics = KafkaErrorHandlingConfig.PAYMENT_EVENTS_TOPIC, partitions = 3)
@DirtiesContext
class PaymentEventConsumerErrorHandlingTest {

    private static final String DEAD_LETTER_TOPIC = "payment.events.v1.ticketing-service.DLT";
    private static final int MAX_ATTEMPTS = 4;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @MockitoBean
    private TicketingInboxEventService inbox;
    @MockitoBean
    private TicketingFinalizationService finalization;

    @Test
    void transientFailureIsRetriedUntilTheEventIsProcessed() {
        UUID eventId = UUID.randomUUID();
        when(inbox.tryRecordKafkaEvent(eq(eventId), any(), any(), any(), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("db down"))
                .thenThrow(new DataAccessResourceFailureException("db down"))
                .thenReturn(true);

        kafkaTemplate.send(KafkaErrorHandlingConfig.PAYMENT_EVENTS_TOPIC, "transient", event(eventId));

        verify(finalization, timeout(10_000)).confirmBooking(any());
        assertThat(deadLetter("transient", Duration.ofSeconds(1))).isNull();
    }

    @Test
    void eventIsKeptInDeadLetterTopicWhenRetriesAreExhausted() {
        UUID eventId = UUID.randomUUID();
        when(inbox.tryRecordKafkaEvent(eq(eventId), any(), any(), any(), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        kafkaTemplate.send(KafkaErrorHandlingConfig.PAYMENT_EVENTS_TOPIC, "exhausted", event(eventId));

        ConsumerRecord<String, String> deadLetter = deadLetter("exhausted", Duration.ofSeconds(10));
        assertThat(deadLetter).isNotNull();
        assertThat(deadLetter.value()).isEqualTo(event(eventId));
        verify(inbox, times(MAX_ATTEMPTS)).tryRecordKafkaEvent(eq(eventId), any(), any(), any(), any(), any());
        verify(finalization, never()).confirmBooking(any());
    }

    @Test
    void malformedEventsGoToDeadLetterTopicAndDoNotBlockFollowingEvents() {
        UUID nextEventId = UUID.randomUUID();
        when(inbox.tryRecordKafkaEvent(eq(nextEventId), any(), any(), any(), any(), any())).thenReturn(true);

        // 같은 키는 같은 파티션에 들어가므로 뒤 이벤트는 앞 이벤트가 끝난 다음에 처리된다.
        kafkaTemplate.send(KafkaErrorHandlingConfig.PAYMENT_EVENTS_TOPIC, "malformed", "{not json");
        kafkaTemplate.send(KafkaErrorHandlingConfig.PAYMENT_EVENTS_TOPIC, "malformed", event(nextEventId));

        verify(finalization, timeout(10_000)).confirmBooking(any());
        ConsumerRecord<String, String> deadLetter = deadLetter("malformed", Duration.ofSeconds(10));
        assertThat(deadLetter).isNotNull();
        assertThat(deadLetter.value()).isEqualTo("{not json");
    }

    @Test
    void missingBookingIsNotRetried() {
        UUID eventId = UUID.randomUUID();
        when(inbox.tryRecordKafkaEvent(eq(eventId), any(), any(), any(), any(), any())).thenReturn(true);
        when(finalization.confirmBooking(any())).thenThrow(new EntityNotFoundException("no booking"));

        kafkaTemplate.send(KafkaErrorHandlingConfig.PAYMENT_EVENTS_TOPIC, "missing-booking", event(eventId));

        assertThat(deadLetter("missing-booking", Duration.ofSeconds(10))).isNotNull();
        verify(finalization, times(1)).confirmBooking(any());
    }

    private String event(UUID eventId) {
        return """
                {"eventId":"%s","eventType":"PAYMENT_CONFIRMED","bookingId":"%s","paymentId":"%s"}"""
                .formatted(eventId, eventId, eventId);
    }

    /** 다른 테스트의 레코드가 섞일 수 있으므로 키로 찾는다. 시간 안에 없으면 null이다. */
    private ConsumerRecord<String, String> deadLetter(String key, Duration wait) {
        var props = KafkaTestUtils.consumerProps(UUID.randomUUID().toString(), "false", broker);
        var factory = new DefaultKafkaConsumerFactory<>(props,
                new StringDeserializer(),
                new StringDeserializer());
        try (Consumer<String, String> consumer = factory.createConsumer()) {
            consumer.subscribe(List.of(DEAD_LETTER_TOPIC));
            long deadline = System.nanoTime() + wait.toNanos();
            while (System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200))) {
                    if (key.equals(record.key())) {
                        return record;
                    }
                }
            }
            return null;
        }
    }
}
