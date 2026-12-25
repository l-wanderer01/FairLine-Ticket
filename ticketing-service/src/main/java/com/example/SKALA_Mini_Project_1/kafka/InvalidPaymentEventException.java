package com.example.SKALA_Mini_Project_1.kafka;

/**
 * 메시지 형식이 잘못되어 다시 처리해도 성공할 수 없는 결제 이벤트.
 * 재시도하지 않고 바로 Dead Letter Topic으로 보낸다.
 */
public class InvalidPaymentEventException extends RuntimeException {

    public InvalidPaymentEventException(String message) {
        super(message);
    }

    public InvalidPaymentEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
