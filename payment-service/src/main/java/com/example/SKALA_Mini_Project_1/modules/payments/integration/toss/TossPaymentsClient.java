package com.example.SKALA_Mini_Project_1.modules.payments.integration.toss;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.example.SKALA_Mini_Project_1.modules.payments.exception.TossPaymentsException;

@Component
public class TossPaymentsClient {

    private static final Duration CHANGE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);
    private static final Set<String> ALREADY_CANCELED_CODES = Set.of("ALREADY_CANCELED_PAYMENT", "ALREADY_REFUND_PAYMENT");

    private final WebClient webClient;
    private final String confirmUrl;
    private final String cancelBaseUrl;

    public TossPaymentsClient(
            WebClient.Builder webClientBuilder,
            @Value("${toss.secret-key}") String secretKey,
            @Value("${toss.confirm-url}") String confirmUrl,
            @Value("${toss.cancel-base-url:https://api.tosspayments.com/v1/payments}") String cancelBaseUrl
    ) {
        this.confirmUrl = confirmUrl;
        this.cancelBaseUrl = cancelBaseUrl;

        String credential = Base64.getEncoder()
                .encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));

        this.webClient = webClientBuilder
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Basic " + credential)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    /**
     * @throws TossPaymentsException if Toss rejected the approval or its answer was not received. In the second case
     *         Toss may have approved the payment: check with {@link #findByOrderId}.
     */
    public TossPayment confirm(String paymentKey, String orderId, Long amount) {
        try {
            return webClient.post()
                    .uri(confirmUrl)
                    .bodyValue(new TossConfirmRequest(paymentKey, orderId, amount))
                    .retrieve()
                    .bodyToMono(TossPayment.class)
                    .block(CHANGE_TIMEOUT);

        } catch (WebClientResponseException e) {
            throw new TossPaymentsException(
                    "Toss confirm failed: " + e.getStatusCode() + " " + e.getResponseBodyAsString(),
                    e
            );
        } catch (RuntimeException e) {
            throw new TossPaymentsException("Toss confirm got no answer: " + e.getMessage(), e);
        }
    }

    /**
     * The state of the payment at Toss, or empty if Toss has no payment with this order id.
     *
     * @throws TossPaymentsException if the state could not be read. It says nothing about the payment.
     */
    public Optional<TossPayment> findByOrderId(String orderId) {
        try {
            return webClient.get()
                    .uri(cancelBaseUrl + "/orders/{orderId}", orderId)
                    .retrieve()
                    .bodyToMono(TossPayment.class)
                    .blockOptional(QUERY_TIMEOUT);
        } catch (WebClientResponseException e) {
            TossErrorResponse error = parseError(e);
            // A 404 without this code can come from a wrong URL or a proxy, so it does not prove that nothing was paid.
            if (e.getStatusCode() == HttpStatus.NOT_FOUND && error != null && "NOT_FOUND_PAYMENT".equals(error.code())) {
                return Optional.empty();
            }
            throw new TossPaymentsException("Toss query failed: " + e.getStatusCode(), e);
        } catch (RuntimeException e) {
            throw new TossPaymentsException("Toss query got no answer: " + e.getMessage(), e);
        }
    }

    /**
     * Cancels the full payment. A payment that Toss has already canceled counts as success,
     * so repeating the call after a lost response is safe.
     */
    public void cancelFully(String paymentKey, String cancelReason, String idempotencyKey) {
        try {
            webClient.post()
                    .uri(cancelBaseUrl + "/" + paymentKey + "/cancel")
                    .header("Idempotency-Key", idempotencyKey)
                    .bodyValue(Map.of("cancelReason", cancelReason))
                    .retrieve()
                    .toBodilessEntity()
                    .block(CHANGE_TIMEOUT);
        } catch (WebClientResponseException e) {
            TossErrorResponse error = parseError(e);
            if (error != null && ALREADY_CANCELED_CODES.contains(error.code())) {
                return;
            }
            throw new TossPaymentsException(
                    "Toss cancel failed: " + e.getStatusCode() + " " + e.getResponseBodyAsString(),
                    e
            );
        } catch (RuntimeException e) {
            throw new TossPaymentsException("Toss cancel got no answer: " + e.getMessage(), e);
        }
    }

    private TossErrorResponse parseError(WebClientResponseException e) {
        try {
            return e.getResponseBodyAs(TossErrorResponse.class);
        } catch (RuntimeException unreadableBody) {
            return null;
        }
    }

    private record TossErrorResponse(String code, String message) {
    }

    public TossCancelResponse cancel(String paymentKey, Long cancelAmount, String cancelReason) {
        try {
            return webClient.post()
                    .uri(cancelBaseUrl + "/" + paymentKey + "/cancel")
                    .bodyValue(new TossCancelRequest(cancelReason, cancelAmount))
                    .retrieve()
                    .bodyToMono(TossCancelResponse.class)
                    .block(CHANGE_TIMEOUT);

        } catch (WebClientResponseException e) {
            throw new TossPaymentsException(
                    "Toss cancel failed: " + e.getStatusCode() + " " + e.getResponseBodyAsString(),
                    e
            );
        }
    }
}
