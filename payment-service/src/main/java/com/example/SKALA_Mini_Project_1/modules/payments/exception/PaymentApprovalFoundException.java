package com.example.SKALA_Mini_Project_1.modules.payments.exception;

/**
 * The request cannot be carried out because of what Toss reported about the payment. What was learned
 * (e.g. that the payment is approved) is kept: transactions must not roll back for this exception.
 */
public class PaymentApprovalFoundException extends IllegalStateException {
    public PaymentApprovalFoundException(String message) {
        super(message);
    }
}
