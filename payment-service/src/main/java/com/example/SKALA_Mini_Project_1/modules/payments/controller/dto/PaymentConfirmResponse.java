package com.example.SKALA_Mini_Project_1.modules.payments.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@AllArgsConstructor
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PaymentConfirmResponse {
    private UUID paymentId;
    private UUID bookingId;
    private String status;
    /** Filled only while the payment waits for the deposit to a virtual account. */
    private Deposit deposit;

    public PaymentConfirmResponse(UUID paymentId, UUID bookingId, String status) {
        this(paymentId, bookingId, status, null);
    }

    /** {@code dueAt} is the deadline of this service, which is earlier than the one Toss sets for the account. */
    public record Deposit(String bankCode, String accountNumber, Long amount, OffsetDateTime dueAt) {
    }
}
