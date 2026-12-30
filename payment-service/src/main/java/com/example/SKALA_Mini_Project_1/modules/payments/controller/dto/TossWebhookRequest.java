package com.example.SKALA_Mini_Project_1.modules.payments.controller.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A Toss webhook. PAYMENT_STATUS_CHANGED carries the payment in {@code data}, DEPOSIT_CALLBACK has its fields at the
 * top level. Only the order id is used: the state and the amount are read from Toss, as its webhook guide advises.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TossWebhookRequest(String orderId, Data data) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Data(String orderId) {
    }

    public String resolveOrderId() {
        return data != null && data.orderId() != null ? data.orderId() : orderId;
    }
}
