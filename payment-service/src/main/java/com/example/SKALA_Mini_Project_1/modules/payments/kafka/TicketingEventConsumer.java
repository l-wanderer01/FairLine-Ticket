package com.example.SKALA_Mini_Project_1.modules.payments.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.example.SKALA_Mini_Project_1.modules.payments.service.CanceledBookingRefundService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 예매 서비스의 환불 요청을 소비한다. 예외로 이벤트를 건너뛰어도
 * 예매 서비스의 정합성 작업이 응답을 받을 때까지 요청을 다시 보내므로 환불이 누락되지 않는다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class TicketingEventConsumer {

    private static final String REFUND_REQUESTED = "booking.refund_requested";

    private final CanceledBookingRefundService canceledBookingRefundService;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "ticketing.events.v1", groupId = "payment-service")
    public void consume(String message) {
        try {
            TicketingEventMessage event = objectMapper.readValue(message, TicketingEventMessage.class);
            if (!REFUND_REQUESTED.equals(event.eventType())) {
                return;
            }
            if (event.eventId() == null || event.paymentId() == null || event.bookingId() == null) {
                log.error("Refund request without required ids. raw={}", message);
                return;
            }
            String reason = objectMapper.readTree(event.payloadJson()).path("reason").asText();
            canceledBookingRefundService.refund(event.eventId(), event.paymentId(), event.bookingId(), reason);
        } catch (JsonProcessingException e) {
            log.error("Failed to deserialize ticketing event message. raw={}", message, e);
        }
    }
}
