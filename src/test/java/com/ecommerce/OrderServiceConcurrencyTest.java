package com.ecommerce;

import com.ecommerce.dto.OrderResponse;
import com.ecommerce.entity.Cart;
import com.ecommerce.entity.CartItem;
import com.ecommerce.entity.Order;
import com.ecommerce.entity.OrderItem;
import com.ecommerce.entity.Product;
import com.ecommerce.entity.User;
import com.ecommerce.enums.OrderStatus;
import com.ecommerce.enums.Role;
import com.ecommerce.exception.GlobalExceptionHandler;
import com.ecommerce.exception.InsufficientStockException;
import com.ecommerce.repository.CartRepository;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.OrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionSystemException;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolated unit tests for OrderService stock concurrency control and exception handling.
 * Uses thread-safe in-memory repository proxies so it never touches ecommerce_db.
 */
public class OrderServiceConcurrencyTest {

    private OrderService orderService;
    private GlobalExceptionHandler exceptionHandler;

    private Map<String, User> usersByEmail;
    private Map<Long, Cart> cartsByUserId;
    private Map<Long, Product> productsById;
    private Map<Long, AtomicInteger> stockByProductId;
    private Map<Long, Order> ordersById;
    private AtomicLong orderIdSequence;
    private AtomicInteger productSaveCalls;

    private User buyer1;
    private User buyer2;
    private Product product;

    @BeforeEach
    void setUp() {
        usersByEmail = new ConcurrentHashMap<>();
        cartsByUserId = new ConcurrentHashMap<>();
        productsById = new ConcurrentHashMap<>();
        stockByProductId = new ConcurrentHashMap<>();
        ordersById = new ConcurrentHashMap<>();
        orderIdSequence = new AtomicLong(1L);
        productSaveCalls = new AtomicInteger(0);

        UserRepository userRepository = createProxy(UserRepository.class, (method, args) -> {
            if ("findByEmail".equals(method.getName())) {
                return Optional.ofNullable(usersByEmail.get((String) args[0]));
            }
            throw new UnsupportedOperationException("Unexpected UserRepository call: " + method.getName());
        });

        CartRepository cartRepository = createProxy(CartRepository.class, (method, args) -> {
            switch (method.getName()) {
                case "findByUserId":
                    return Optional.ofNullable(cartsByUserId.get((Long) args[0]));
                case "save":
                    Cart cart = (Cart) args[0];
                    cartsByUserId.put(cart.getUser().getId(), cart);
                    return cart;
                default:
                    throw new UnsupportedOperationException("Unexpected CartRepository call: " + method.getName());
            }
        });

        ProductRepository productRepository = createProxy(ProductRepository.class, (method, args) -> {
            switch (method.getName()) {
                case "findById":
                    return Optional.ofNullable(productsById.get((Long) args[0]));
                case "save":
                    productSaveCalls.incrementAndGet();
                    return args[0];
                case "deductStockIfAvailable": {
                    Long productId = (Long) args[0];
                    Integer qty = (Integer) args[1];
                    AtomicInteger stock = stockByProductId.get(productId);
                    if (stock == null || qty == null || qty <= 0) {
                        return 0;
                    }
                    while (true) {
                        int current = stock.get();
                        if (current < qty) {
                            return 0;
                        }
                        if (stock.compareAndSet(current, current - qty)) {
                            return 1;
                        }
                    }
                }
                case "restoreStock": {
                    Long productId = (Long) args[0];
                    Integer qty = (Integer) args[1];
                    AtomicInteger stock = stockByProductId.get(productId);
                    if (stock == null || qty == null || qty <= 0) {
                        return 0;
                    }
                    stock.addAndGet(qty);
                    return 1;
                }
                default:
                    throw new UnsupportedOperationException("Unexpected ProductRepository call: " + method.getName());
            }
        });

        OrderRepository orderRepository = createProxy(OrderRepository.class, (method, args) -> {
            switch (method.getName()) {
                case "save":
                    Order order = (Order) args[0];
                    if (order.getId() == null) {
                        order.setId(orderIdSequence.getAndIncrement());
                    }
                    ordersById.put(order.getId(), order);
                    return order;
                case "findById":
                    return Optional.ofNullable(ordersById.get((Long) args[0]));
                case "updateStatusIfCurrent": {
                    Long orderId = (Long) args[0];
                    OrderStatus expected = (OrderStatus) args[1];
                    OrderStatus next = (OrderStatus) args[2];
                    Order existing = ordersById.get(orderId);
                    if (existing == null) {
                        return 0;
                    }
                    synchronized (existing) {
                        if (existing.getStatus() != expected) {
                            return 0;
                        }
                        existing.setStatus(next);
                        return 1;
                    }
                }
                default:
                    throw new UnsupportedOperationException("Unexpected OrderRepository call: " + method.getName());
            }
        });

        orderService = new OrderService();
        ReflectionTestUtils.setField(orderService, "orderRepository", orderRepository);
        ReflectionTestUtils.setField(orderService, "cartRepository", cartRepository);
        ReflectionTestUtils.setField(orderService, "productRepository", productRepository);
        ReflectionTestUtils.setField(orderService, "userRepository", userRepository);

        exceptionHandler = new GlobalExceptionHandler();

        User seller = new User("Seller", "seller@demo.com", "hashed", Role.SELLER);
        seller.setId(1L);

        buyer1 = new User("Buyer One", "buyer1@demo.com", "hashed", Role.BUYER);
        buyer1.setId(10L);
        usersByEmail.put(buyer1.getEmail(), buyer1);

        buyer2 = new User("Buyer Two", "buyer2@demo.com", "hashed", Role.BUYER);
        buyer2.setId(11L);
        usersByEmail.put(buyer2.getEmail(), buyer2);

        product = new Product(
                "Limited Edition Headphones",
                "Wireless ANC",
                new BigDecimal("149.99"),
                5,
                "Electronics",
                "http://example.com/headphones.png",
                seller
        );
        product.setId(100L);
        productsById.put(product.getId(), product);
        stockByProductId.put(product.getId(), new AtomicInteger(5));
    }

    @FunctionalInterface
    private interface ProxyCallHandler {
        Object invoke(java.lang.reflect.Method method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private <T> T createProxy(Class<T> iface, ProxyCallHandler handler) {
        return (T) Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                (proxy, method, args) -> handler.invoke(method, args)
        );
    }

    private Cart createCartForBuyer(User buyer, Product itemProduct, int quantity) {
        Cart cart = new Cart(buyer);
        cart.setId(buyer.getId() + 1000L);
        List<CartItem> items = new ArrayList<>();
        CartItem cartItem = new CartItem(cart, itemProduct, quantity);
        cartItem.setId(buyer.getId() + 2000L);
        items.add(cartItem);
        cart.setItems(items);
        cartsByUserId.put(buyer.getId(), cart);
        return cart;
    }

    @Test
    @DisplayName("1. Successful purchase when stock is available deducts atomically and clears cart")
    void testPlaceOrderSuccessWhenStockAvailable() {
        Cart cart = createCartForBuyer(buyer1, product, 2);

        OrderResponse response = orderService.placeOrder("buyer1@demo.com");

        assertNotNull(response);
        assertEquals(OrderStatus.PLACED, response.getStatus());
        assertEquals(new BigDecimal("299.98"), response.getTotalAmount());
        assertEquals(2, response.getTotalItems());
        assertEquals(3, stockByProductId.get(product.getId()).get(), "Stock should decrease from 5 to 3");
        assertTrue(cart.getItems().isEmpty(), "Cart should be cleared after successful order");
        assertEquals(0, productSaveCalls.get(), "Stock deduction should use atomic update rather than entity save");
        assertEquals(1, ordersById.size());
    }

    @Test
    @DisplayName("2. Order is rejected with InsufficientStockException when stock is insufficient")
    void testPlaceOrderRejectedWhenStockInsufficient() {
        stockByProductId.get(product.getId()).set(2);
        Cart cart = createCartForBuyer(buyer1, product, 3);

        InsufficientStockException exception = assertThrows(
                InsufficientStockException.class,
                () -> orderService.placeOrder("buyer1@demo.com")
        );

        assertTrue(exception.getMessage().contains(product.getName()));
        assertEquals(2, stockByProductId.get(product.getId()).get(), "Stock must remain unchanged on failure");
        assertFalse(cart.getItems().isEmpty(), "Cart must remain intact when order fails");
        assertTrue(ordersById.isEmpty(), "No order should be persisted on insufficient stock");
    }

    @Test
    @DisplayName("3. Two concurrent purchases competing for the last item allow only one winner and never go negative")
    void testTwoConcurrentPurchasesForLastItem() throws Exception {
        stockByProductId.get(product.getId()).set(1);
        product.setStockQuantity(1);

        createCartForBuyer(buyer1, product, 1);
        createCartForBuyer(buyer2, product, 1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);

        Callable<Object> buyAsBuyer1 = () -> {
            readyLatch.countDown();
            startLatch.await(5, TimeUnit.SECONDS);
            try {
                return orderService.placeOrder("buyer1@demo.com");
            } catch (Exception ex) {
                return ex;
            }
        };

        Callable<Object> buyAsBuyer2 = () -> {
            readyLatch.countDown();
            startLatch.await(5, TimeUnit.SECONDS);
            try {
                return orderService.placeOrder("buyer2@demo.com");
            } catch (Exception ex) {
                return ex;
            }
        };

        Future<Object> future1 = pool.submit(buyAsBuyer1);
        Future<Object> future2 = pool.submit(buyAsBuyer2);

        assertTrue(readyLatch.await(5, TimeUnit.SECONDS));
        startLatch.countDown();

        Object result1 = future1.get(5, TimeUnit.SECONDS);
        Object result2 = future2.get(5, TimeUnit.SECONDS);
        pool.shutdown();

        List<Object> results = List.of(result1, result2);
        long successCount = results.stream().filter(OrderResponse.class::isInstance).count();
        long failureCount = results.stream().filter(InsufficientStockException.class::isInstance).count();

        assertEquals(1, successCount, "Exactly one concurrent buyer must win the last item");
        assertEquals(1, failureCount, "The second concurrent buyer must receive InsufficientStockException");
        assertEquals(0, stockByProductId.get(product.getId()).get(), "Stock must be exactly 0 and never negative");
        assertEquals(1, ordersById.size(), "Exactly one order should be created");
    }

    @Test
    @DisplayName("4. Order cancellation atomically restores stock and prevents double restoration")
    void testCancelOrderRestoresStockAtomically() {
        createCartForBuyer(buyer1, product, 2);
        OrderResponse placed = orderService.placeOrder("buyer1@demo.com");
        assertEquals(3, stockByProductId.get(product.getId()).get());

        OrderResponse cancelled = orderService.cancelOrder(placed.getId(), "buyer1@demo.com");
        assertEquals(OrderStatus.CANCELLED, cancelled.getStatus());
        assertEquals(5, stockByProductId.get(product.getId()).get(), "Stock must be restored back to 5");

        // Second cancel attempt must fail and never double-restore stock
        assertThrows(IllegalArgumentException.class, () -> orderService.cancelOrder(placed.getId(), "buyer1@demo.com"));
        assertEquals(5, stockByProductId.get(product.getId()).get(), "Duplicate cancel must not double-restore stock");
    }

    @Test
    @DisplayName("5. Exception handler returns clean application errors without exposing raw DB details")
    void testGlobalExceptionHandlerMasksDatabaseErrors() {
        ResponseEntity<Map<String, Object>> stockResp = exceptionHandler.handleInsufficientStock(
                new InsufficientStockException("Insufficient stock for product 'Phone'. Requested quantity: 1.")
        );
        assertEquals(HttpStatus.BAD_REQUEST, stockResp.getStatusCode());
        assertEquals("Insufficient Stock", stockResp.getBody().get("error"));
        assertTrue(stockResp.getBody().get("message").toString().contains("Phone"));

        ResponseEntity<Map<String, Object>> conflictResp = exceptionHandler.handleConcurrencyFailure(
                new CannotAcquireLockException("Deadlock found when trying to get lock; SQL [UPDATE products...]")
        );
        assertEquals(HttpStatus.CONFLICT, conflictResp.getStatusCode());
        assertEquals("Conflict", conflictResp.getBody().get("error"));
        assertFalse(conflictResp.getBody().get("message").toString().contains("SQL"));

        ResponseEntity<Map<String, Object>> dbResp = exceptionHandler.handleDataAccessException(
                new DataAccessResourceFailureException("Unknown column 'secret' in 'ecommerce_db.products'")
        );
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, dbResp.getStatusCode());
        assertFalse(dbResp.getBody().get("message").toString().contains("ecommerce_db"));

        ResponseEntity<Map<String, Object>> txResp = exceptionHandler.handleDataAccessException(
                new TransactionSystemException("Could not commit JPA transaction; SQL [UPDATE products...]")
        );
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, txResp.getStatusCode());
        assertFalse(txResp.getBody().get("message").toString().contains("SQL"));
    }
}
