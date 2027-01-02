package com.example.SKALA_Mini_Project_1.modules.payments.integration.toss;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** The parts of the Toss Payment object that decide the state of our payment. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TossPayment(
        String paymentKey,
        String orderId,
        String status,
        Long totalAmount,
        VirtualAccount virtualAccount
) {

    public static final String WAITING_FOR_DEPOSIT = "WAITING_FOR_DEPOSIT";

    /** Filled only for a virtual account payment. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VirtualAccount(String bankCode, String accountNumber) {
    }

    public boolean isApproved() {
        return "DONE".equals(status);
    }

    /** Approved by a later deposit to a virtual account. */
    public boolean isWaitingForDeposit() {
        return WAITING_FOR_DEPOSIT.equals(status);
    }

    /** The buyer has authenticated, and Toss may still be processing an approval. */
    public boolean isInProgress() {
        return "IN_PROGRESS".equals(status);
    }

    /** Toss will not approve this payment any more. */
    public boolean hasEnded() {
        return "ABORTED".equals(status) || "EXPIRED".equals(status) || "CANCELED".equals(status);
    }
}
