package com.example.SKALA_Mini_Project_1.modules.payments.integration.toss;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.SKALA_Mini_Project_1.modules.payments.exception.TossPaymentsException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

/** The client against a local HTTP server that answers like the Toss API. */
class TossPaymentsClientTest {
    HttpServer server;
    TossPaymentsClient client;
    volatile int status = 200;
    volatile String body = "{}";
    volatile String path;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path = exchange.getRequestURI().getPath();
            byte[] raw = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, raw.length);
            exchange.getResponseBody().write(raw);
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/payments";
        client = new TossPaymentsClient(WebClient.builder(), "test", url + "/confirm", url);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsPaymentByOrderId() {
        body = "{\"paymentKey\":\"key\",\"orderId\":\"PAY_1\",\"status\":\"DONE\",\"totalAmount\":10000,\"method\":\"카드\"}";
        assertThat(client.findByOrderId("PAY_1")).contains(new TossPayment("key", "PAY_1", "DONE", 10000L, null));
        assertThat(path).isEqualTo("/v1/payments/orders/PAY_1");
    }

    @Test
    void onlyTheTossErrorCodeMeansThatThereIsNoPayment() {
        status = 404;
        body = "{\"code\":\"NOT_FOUND_PAYMENT\",\"message\":\"존재하지 않는 결제 입니다.\"}";
        assertThat(client.findByOrderId("PAY_1")).isEmpty();

        body = "{}";
        assertThatThrownBy(() -> client.findByOrderId("PAY_1")).isInstanceOf(TossPaymentsException.class);
    }

    @Test
    void serverErrorAndConnectionFailureLeaveTheResultUnknown() {
        status = 500;
        assertThatThrownBy(() -> client.findByOrderId("PAY_1")).isInstanceOf(TossPaymentsException.class);
        assertUnknown();
        server.stop(0);
        assertThatThrownBy(() -> client.findByOrderId("PAY_1")).isInstanceOf(TossPaymentsException.class);
        assertUnknown();
    }

    @Test
    void clientErrorMeansThatTheApprovalWasRejected() {
        status = 400;
        assertThatThrownBy(() -> client.confirm("key", "PAY_1", 10000L))
                .isInstanceOfSatisfying(TossPaymentsException.class, e -> assertThat(e.isRejected()).isTrue());
    }

    private void assertUnknown() {
        assertThatThrownBy(() -> client.confirm("key", "PAY_1", 10000L))
                .isInstanceOfSatisfying(TossPaymentsException.class, e -> assertThat(e.isRejected()).isFalse());
    }
}
