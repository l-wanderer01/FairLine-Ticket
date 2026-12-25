package com.example.incident.detector.kafka;

/**
 * 메시지 형식이 잘못되어 다시 처리해도 성공할 수 없는 이벤트.
 * 재시도하지 않고 바로 Dead Letter Topic으로 보낸다.
 */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message) {
        super(message);
    }

    public InvalidEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
