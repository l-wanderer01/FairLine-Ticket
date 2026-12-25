package com.example.SKALA_Mini_Project_1.kafka;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;

/**
 * 결제 이벤트 소비 실패 처리.
 * 일시 오류는 간격을 늘려 가며 재시도하고, 끝내 실패한 이벤트는 Dead Letter Topic에 보관한다.
 * DefaultErrorHandler 빈은 Spring Boot가 만드는 kafkaListenerContainerFactory에 자동으로 적용된다.
 */
@Configuration
@ConditionalOnProperty(name = "ticketing.kafka.enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class KafkaErrorHandlingConfig {

    static final String PAYMENT_EVENTS_TOPIC = "payment.events.v1";
    // 같은 토픽을 여러 소비자 그룹이 읽으므로, 어느 그룹이 실패했는지 토픽 이름으로 구분한다.
    static final String DEAD_LETTER_SUFFIX = ".ticketing-service.DLT";

    @Bean
    public NewTopic paymentEventsDeadLetterTopic() {
        return TopicBuilder.name(PAYMENT_EVENTS_TOPIC + DEAD_LETTER_SUFFIX)
                // 사람이 확인하기 전에 보존 기간 만료로 사라지지 않게 한다.
                .config(TopicConfig.RETENTION_MS_CONFIG, "-1")
                .build();
    }

    @Bean
    public DefaultErrorHandler kafkaErrorHandler(
            KafkaOperations<?, ?> kafkaOperations,
            @Value("${ticketing.kafka.retry.initial-interval-ms:1000}") long initialIntervalMs,
            @Value("${ticketing.kafka.retry.max-interval-ms:30000}") long maxIntervalMs,
            @Value("${ticketing.kafka.retry.max-retries:14}") int maxRetries
    ) {
        // 파티션을 음수로 지정하면 레코드 키로 파티션이 정해지므로 원본 토픽과 파티션 수가 달라도 된다.
        DeadLetterPublishingRecoverer deadLetterRecoverer = new DeadLetterPublishingRecoverer(
                kafkaOperations,
                (record, exception) -> new TopicPartition(record.topic() + DEAD_LETTER_SUFFIX, -1));

        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(maxRetries);
        backOff.setInitialInterval(initialIntervalMs);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(maxIntervalMs);

        DefaultErrorHandler errorHandler = new DefaultErrorHandler((record, exception) -> {
            // 발행에 실패하면 예외가 전파되어 오프셋이 커밋되지 않고, 이벤트를 다시 처리한다.
            deadLetterRecoverer.accept(record, exception);
            log.error("Payment event moved to dead letter topic. source={}-{}@{}, key={}",
                    record.topic(), record.partition(), record.offset(), record.key(), exception);
        }, backOff);
        // 다시 시도해도 결과가 같은 실패는 파티션을 막지 않도록 바로 보관한다.
        errorHandler.addNotRetryableExceptions(InvalidPaymentEventException.class, EntityNotFoundException.class);
        return errorHandler;
    }
}
