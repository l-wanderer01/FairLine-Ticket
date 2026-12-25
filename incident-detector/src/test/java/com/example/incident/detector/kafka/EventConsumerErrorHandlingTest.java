package com.example.incident.detector.kafka;

import com.example.incident.detector.config.KafkaConsumerConfig;
import com.example.incident.detector.inbox.DetectorInboxService;
import com.example.incident.detector.rules.DuplicatePaymentRule;
import com.example.incident.detector.rules.GhostOrderRule;
import com.example.incident.detector.rules.UnconfirmedPaymentRule;
import com.example.incident.detector.rules.ZombieHoldRule;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.Consumer;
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
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 이벤트 소비가 실패했을 때 재시도와 Dead Letter Topic 보관이 두 소비자에 적용되는지 확인한다. */
@SpringBootTest(
        classes = {PaymentEventConsumer.class, TicketingEventConsumer.class,
                KafkaConsumerConfig.class, KafkaErrorHandlingConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
                "detector.kafka.retry.initial-interval-ms=10",
                "detector.kafka.retry.max-interval-ms=20",
                "detector.kafka.retry.max-retries=3"
        })
@ImportAutoConfiguration({KafkaAutoConfiguration.class, JacksonAutoConfiguration.class})
@EmbeddedKafka(topics = {PaymentEventConsumer.TOPIC, TicketingEventConsumer.TOPIC}, partitions = 1)
@DirtiesContext
class EventConsumerErrorHandlingTest {

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @MockitoBean
    private DetectorInboxService inbox;
    @MockitoBean
    private DuplicatePaymentRule duplicatePaymentRule;
    @MockitoBean
    private GhostOrderRule ghostOrderRule;
    @MockitoBean
    private UnconfirmedPaymentRule unconfirmedPaymentRule;
    @MockitoBean
    private ZombieHoldRule zombieHoldRule;

    @Test
    void transientFailureIsRetriedUntilTheEventIsProcessed() {
        UUID eventId = UUID.randomUUID();
        when(inbox.tryRecord(eq("kafka:" + eventId), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("db down"))
                .thenReturn(true);

        kafkaTemplate.send(PaymentEventConsumer.TOPIC, "k",
                "{\"eventId\":\"%s\",\"eventType\":\"PAYMENT_CONFIRMED\"}".formatted(eventId));

        verify(ghostOrderRule, timeout(10_000)).onPaymentConfirmed(any());
    }

    @Test
    void failedTicketingEventIsKeptInDeadLetterTopic() {
        UUID eventId = UUID.randomUUID();
        when(inbox.tryRecord(eq("kafka:" + eventId), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("db down"));
        String message = "{\"eventId\":\"%s\",\"eventType\":\"booking.confirmed\"}".formatted(eventId);

        kafkaTemplate.send(TicketingEventConsumer.TOPIC, "k", message);

        assertThat(singleDeadLetter("ticketing.events.v1.incident-detector.DLT")).isEqualTo(message);
    }

    @Test
    void malformedPaymentEventIsKeptInDeadLetterTopic() {
        kafkaTemplate.send(PaymentEventConsumer.TOPIC, "k", "{not json");

        assertThat(singleDeadLetter("payment.events.v1.incident-detector.DLT")).isEqualTo("{not json");
    }

    private String singleDeadLetter(String topic) {
        var props = KafkaTestUtils.consumerProps(UUID.randomUUID().toString(), "false", broker);
        var factory = new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(), new StringDeserializer());
        try (Consumer<String, String> consumer = factory.createConsumer()) {
            consumer.subscribe(List.of(topic));
            return KafkaTestUtils.getSingleRecord(consumer, topic).value();
        }
    }
}
