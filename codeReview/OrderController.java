import forCompile.Order;
import forCompile.OrderRepository;
import forCompile.OrderRequest;
import forCompile.Product;
import forCompile.ProductRepository;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/orders")
public class OrderController {
    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private RabbitTemplate rabbitTemplate;
    @PostMapping
    @Transactional
    public Order createOrder(
            @RequestBody OrderRequest request) {
        Product product = productRepository
                .findById(request.getProductId())
                .get();
        if (product.getStock() < request.getQuantity()) {
            throw new RuntimeException("Not enough stock");
        }
        product.setStock(
                product.getStock() - request.getQuantity()
        );
        productRepository.save(product);
        Order order = new Order();
        order.setCustomerId(request.getCustomerId());
        order.setProductId(request.getProductId());
        order.setQuantity(request.getQuantity());
        order.setPrice(request.getPrice());
        order.setStatus("CREATED");
        orderRepository.save(order);
        rabbitTemplate.convertAndSend(
                "orders.exchange",
                "order.created",
                order
        );
        return order;
    }
}
