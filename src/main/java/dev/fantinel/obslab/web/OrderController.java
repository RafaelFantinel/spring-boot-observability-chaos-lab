package dev.fantinel.obslab.web;

import dev.fantinel.obslab.payment.PaymentClient;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private static final Logger log = LoggerFactory.getLogger(OrderController.class);

    private final PaymentClient paymentClient;
    private final Counter ordersCreated;
    private final Counter ordersFailed;
    private final Map<String, Order> store = new ConcurrentHashMap<>();

    public OrderController(PaymentClient paymentClient, MeterRegistry meterRegistry) {
        this.paymentClient = paymentClient;
        this.ordersCreated = Counter.builder("orders.created")
                .description("Orders successfully created")
                .register(meterRegistry);
        this.ordersFailed = Counter.builder("orders.failed")
                .description("Orders rejected because the payment service was unavailable")
                .register(meterRegistry);
    }

    public record CreateOrderRequest(String item, BigDecimal amount) {
    }

    public record Order(String id, String item, BigDecimal amount, String paymentStatus) {
    }

    @PostMapping
    public ResponseEntity<?> create(@RequestBody CreateOrderRequest request) {
        if (request.item() == null || request.item().isBlank()
                || request.amount() == null || request.amount().signum() <= 0) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "item and a positive amount are required"));
        }

        String id = UUID.randomUUID().toString();
        try {
            var payment = paymentClient.charge(id, request.amount());
            var order = new Order(id, request.item(), request.amount(), payment.status());
            store.put(id, order);
            ordersCreated.increment();
            log.info("Order {} created with payment status {}", id, payment.status());
            return ResponseEntity.status(HttpStatus.CREATED).body(order);
        } catch (RestClientException e) {
            ordersFailed.increment();
            log.error("Payment service unavailable for order {}: {}", id, e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "payment service unavailable", "orderId", id));
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Order> get(@PathVariable String id) {
        Order order = store.get(id);
        return order != null ? ResponseEntity.ok(order) : ResponseEntity.notFound().build();
    }
}
