package com.example.SKALA_Mini_Project_1.modules.payments.kafka;

import java.util.UUID;

/** ticketing.events.v1 토픽 메시지 중 결제 서비스가 사용하는 필드. */
public record TicketingEventMessage(
        UUID eventId,
        String eventType,
        UUID bookingId,
        UUID paymentId,
        String payloadJson
) {
}
