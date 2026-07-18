package dev.fantinel.obslab.payment;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

/**
 * Downstream call goes through Toxiproxy (payment.base-url), which is where the
 * chaos scenarios inject latency, timeouts and connection failures.
 * Timeouts are deliberately tight so the latency toxic surfaces as errors.
 */
@Component
public class PaymentClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentClient.class);

    private final RestClient restClient;
    private final Timer chargeTimer;

    public PaymentClient(RestClient.Builder builder,
                         MeterRegistry meterRegistry,
                         @Value("${payment.base-url}") String baseUrl) {
        var settings = ClientHttpRequestFactorySettings.DEFAULTS
                .withConnectTimeout(Duration.ofSeconds(2))
                .withReadTimeout(Duration.ofSeconds(3));
        this.restClient = builder
                .baseUrl(baseUrl)
                .requestFactory(ClientHttpRequestFactories.get(settings))
                .build();
        this.chargeTimer = Timer.builder("payment.charge")
                .description("Latency of calls to the payment service")
                .publishPercentileHistogram()
                .register(meterRegistry);
    }

    public PaymentResult charge(String orderId, BigDecimal amount) {
        return chargeTimer.record(() -> {
            log.info("Charging payment for order {} amount {}", orderId, amount);
            var response = restClient.post()
                    .uri("/payments")
                    .body(Map.of("orderId", orderId, "amount", amount))
                    .retrieve()
                    .body(PaymentResult.class);
            log.info("Payment for order {} returned status {}", orderId,
                    response != null ? response.status() : "null");
            return response;
        });
    }

    public record PaymentResult(String status) {
    }
}
