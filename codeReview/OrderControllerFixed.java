import forCompile.Order;
import forCompile.OrderRepository;
import forCompile.Product;
import forCompile.ProductRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.util.UUID;

/**
 * Исправленная версия OrderController. Номера в квадратных скобках — замечания из README.md.
 * Что сознательно не исправлено в рамках одного класса — см. раздел README «Что не исправлено».
 */
@RestController
@RequestMapping("/orders")
public class OrderControllerFixed {

    private static final Logger log = LoggerFactory.getLogger(OrderControllerFixed.class);

    // [23] внедрение через конструктор, поля final
    private final OrderRepository orderRepository;
    private final ProductRepository productRepository;
    private final RabbitOperations rabbitTemplate;
    private final String exchange;
    private final String routingKey;

    public OrderControllerFixed(
            OrderRepository orderRepository,
            ProductRepository productRepository,
            RabbitOperations rabbitTemplate,
            // [16] имена exchange и routing key — из конфигурации
            @Value("${orders.exchange:orders.exchange}") String exchange,
            @Value("${orders.routing-key.created:order.created}") String routingKey) {

        this.orderRepository = orderRepository;
        this.productRepository = productRepository;
        this.rabbitTemplate = rabbitTemplate;
        this.exchange = exchange;
        this.routingKey = routingKey;
    }

    // TODO [22]: перенести бизнес-логику и границы транзакции в сервисный слой (OrderService)
    @PostMapping
    @Transactional
    public ResponseEntity<OrderResponse> createOrder(
            @Valid @RequestBody CreateOrderRequest request, // [3][4]
            Principal principal) {

        // [2] клиент определяется по аутентификации, а не по телу запроса
        if (principal == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется аутентификация");
        }

        final Long customerId;
        try {
            customerId = Long.valueOf(principal.getName());
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Некорректный идентификатор клиента");
        }
        // TODO [2]: типизированный Principal, если провайдер идентификации не гарантирует числовой id в getName()

        // [17] нет товара — 404, а не NoSuchElementException и 500
        Product product = productRepository.findById(request.productId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Товар не найден"));

        // [1] цена берётся на сервере, а не из запроса; [5] деньги — BigDecimal
        BigDecimal price = product.getPrice();
        // TODO [1]: индивидуальная цена клиента из прайс-листа и подтверждение суммы клиентом (expectedTotal)

        // [6] проверка и списание одним UPDATE — гонки нет; [8] NULL и минус невозможны; [25] save() не нужен
        // TODO [9]: мастер остатков — SAP; локальная проверка предварительная, подтверждение количества — от SAP
        if (productRepository.decreaseStock(product.getId(), request.quantity()) == 0) {
            // [18] бизнес-отказ — 409, а не 500
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Недостаточно остатка");
        }

        Order order = new Order();
        order.setCustomerId(customerId);
        order.setProductId(product.getId());
        order.setQuantity(request.quantity());
        order.setPrice(price);
        order.setStatus("CREATED");
        orderRepository.save(order);

        // [11] публикация после commit; [12] блокировки уже сняты, но соединение с БД ещё удерживается (см. README)
        // [13][14] событие — отдельный DTO
        publishAfterCommit(OrderCreatedEvent.from(order));

        // [26]
        log.info("Заказ {} создан: клиент={}, товар={}, количество={}",
                order.getId(), customerId, product.getId(), request.quantity());

        // [19] DTO вместо entity; [20] 201 Created + Location
        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(order.getId())
                .toUri();
        return ResponseEntity.created(location).body(OrderResponse.from(order));
    }

    private void publishAfterCommit(OrderCreatedEvent event) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    rabbitTemplate.convertAndSend(exchange, routingKey, event);
                } catch (AmqpException e) {
                    // [10] заказ уже сохранён, событие потеряно.
                    // Надёжную доставку даёт только transactional outbox (см. README).
                    log.error("Не удалось опубликовать событие {} для заказа {}",
                            event.eventId(), event.orderId(), e);
                }
            }
        });
    }

    // [3][4] валидация входа; ни цены [1], ни customerId [2] в запросе нет
    public record CreateOrderRequest(
            @NotNull @Positive Long productId,
            @NotNull @Positive Integer quantity) {
    }

    public record OrderResponse(Long id, String status, Long productId, Integer quantity, BigDecimal price) {
        static OrderResponse from(Order order) {
            return new OrderResponse(order.getId(), order.getStatus(), order.getProductId(),
                    order.getQuantity(), order.getPrice());
        }
    }

    // [14] контракт события: eventId для дедупликации у потребителей и версия схемы
    public record OrderCreatedEvent(UUID eventId, int version, Instant occurredAt,
                                    Long orderId, Long customerId, Long productId,
                                    Integer quantity, BigDecimal price) {
        static OrderCreatedEvent from(Order order) {
            return new OrderCreatedEvent(UUID.randomUUID(), 1, Instant.now(),
                    order.getId(), order.getCustomerId(), order.getProductId(),
                    order.getQuantity(), order.getPrice());
        }
    }
}
