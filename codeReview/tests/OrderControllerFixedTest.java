import forCompile.Order;
import forCompile.OrderRepository;
import forCompile.Product;
import forCompile.ProductRepository;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.security.Principal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OrderControllerFixedTest {

    private static final Principal CUSTOMER_42 = () -> "42";

    private final OrderRepository orderRepository = mock(OrderRepository.class);
    private final ProductRepository productRepository = mock(ProductRepository.class);
    private final RabbitOperations rabbitTemplate = mock(RabbitOperations.class);
    private final OrderControllerFixed controller = new OrderControllerFixed(
            orderRepository, productRepository, rabbitTemplate, "orders.exchange", "order.created");

    @BeforeEach
    void setUp() {
        // имитация транзакции и HTTP-запроса, которые в приложении создаёт Spring
        TransactionSynchronizationManager.initSynchronization();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/orders");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        Product product = new Product();
        product.setId(7L);
        product.setStock(10);
        product.setPrice(new BigDecimal("100.00"));
        when(productRepository.findById(7L)).thenReturn(Optional.of(product));
        when(orderRepository.save(any(Order.class))).thenAnswer(invocation -> {
            Order order = invocation.getArgument(0);
            order.setId(100L);
            return order;
        });
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void createsOrderWithCustomerFromPrincipalAndPriceFromProduct() {
        when(productRepository.decreaseStock(7L, 2)).thenReturn(1);

        ResponseEntity<OrderControllerFixed.OrderResponse> response =
                controller.createOrder(new OrderControllerFixed.CreateOrderRequest(7L, 2), CUSTOMER_42);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);           // [20]
        assertThat(response.getHeaders().getLocation()).hasPath("/orders/100");
        assertThat(response.getBody().price()).isEqualByComparingTo("100.00");

        ArgumentCaptor<Order> saved = ArgumentCaptor.forClass(Order.class);
        verify(orderRepository).save(saved.capture());
        assertThat(saved.getValue().getCustomerId()).isEqualTo(42L);                   // [2]
        assertThat(saved.getValue().getPrice()).isEqualByComparingTo("100.00");        // [1]
    }

    @Test
    void stockIsDecreasedAtomicallyWithoutSavingProduct() {
        when(productRepository.decreaseStock(7L, 2)).thenReturn(1);

        controller.createOrder(new OrderControllerFixed.CreateOrderRequest(7L, 2), CUSTOMER_42);

        verify(productRepository).decreaseStock(7L, 2);                                // [6]
        verify(productRepository, never()).save(any());                                // [25]
    }

    @Test
    void notEnoughStockReturns409AndCreatesNothing() {
        when(productRepository.decreaseStock(7L, 20)).thenReturn(0);

        assertThatThrownBy(() -> controller.createOrder(
                new OrderControllerFixed.CreateOrderRequest(7L, 20), CUSTOMER_42))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));    // [18]

        verify(orderRepository, never()).save(any());
        assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
    }

    @Test
    void unknownProductReturns404() {
        when(productRepository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> controller.createOrder(
                new OrderControllerFixed.CreateOrderRequest(999L, 1), CUSTOMER_42))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));   // [17]
    }

    @Test
    void missingAuthenticationReturns401() {
        assertThatThrownBy(() -> controller.createOrder(
                new OrderControllerFixed.CreateOrderRequest(7L, 1), null))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));   // [2]

        verifyNoInteractions(productRepository, orderRepository);
    }

    @Test
    void eventIsPublishedOnlyAfterCommit() {
        when(productRepository.decreaseStock(7L, 2)).thenReturn(1);

        controller.createOrder(new OrderControllerFixed.CreateOrderRequest(7L, 2), CUSTOMER_42);

        verifyNoInteractions(rabbitTemplate);                                          // [11]

        commit();

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(rabbitTemplate).convertAndSend(eq("orders.exchange"), eq("order.created"), event.capture());
        assertThat(event.getValue()).isInstanceOfSatisfying(OrderControllerFixed.OrderCreatedEvent.class, e -> {  // [14]
            assertThat(e.eventId()).isNotNull();
            assertThat(e.orderId()).isEqualTo(100L);
            assertThat(e.customerId()).isEqualTo(42L);
        });
    }

    @Test
    void brokerFailureAfterCommitDoesNotFailRequest() {
        when(productRepository.decreaseStock(7L, 2)).thenReturn(1);
        doThrow(new AmqpException("broker is down"))
                .when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class));

        controller.createOrder(new OrderControllerFixed.CreateOrderRequest(7L, 2), CUSTOMER_42);

        assertThatCode(this::commit).doesNotThrowAnyException();                       // [10]
    }

    @Test
    void requestValidationRejectsBadQuantityAndProductId() {                       // [3][4]
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        assertThat(validator.validate(new OrderControllerFixed.CreateOrderRequest(7L, 1))).isEmpty();
        assertThat(validator.validate(new OrderControllerFixed.CreateOrderRequest(7L, -100))).isNotEmpty();
        assertThat(validator.validate(new OrderControllerFixed.CreateOrderRequest(7L, 0))).isNotEmpty();
        assertThat(validator.validate(new OrderControllerFixed.CreateOrderRequest(null, 1))).isNotEmpty();
        assertThat(validator.validate(new OrderControllerFixed.CreateOrderRequest(-7L, 1))).isNotEmpty();
    }

    /** Имитирует успешный commit: Spring вызывает afterCommit у зарегистрированных синхронизаций. */
    private void commit() {
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
    }
}
