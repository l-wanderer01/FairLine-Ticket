package com.example.SKALA_Mini_Project_1.modules.payments.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.reactive.function.client.WebClientResponseException;

@ResponseStatus(HttpStatus.BAD_GATEWAY)
public class TossPaymentsException extends RuntimeException {
    public TossPaymentsException(String message) {
        super(message);
    }

    public TossPaymentsException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Toss answered that it did not process the request. Otherwise the result is unknown. */
    public boolean isRejected() {
        return getCause() instanceof WebClientResponseException response && response.getStatusCode().is4xxClientError();
    }
}
