package com.ecommerce;

import com.ecommerce.dto.OrderResponse;
import com.ecommerce.entity.Cart;
import com.ecommerce.entity.CartItem;
import com.ecommerce.entity.Order;
import com.ecommerce.entity.Product;
import com.ecommerce.entity.User;
import com.ecommerce.enums.OrderStatus;
import com.ecommerce.enums.Role;
import com.ecommerce.exception.InsufficientStockException;
import com.ecommerce.repository.CartRepository;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.OrderService;
import com.ecommerce.service.async.OrderNotificationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolated tests for after-commit order notifications (Part A) and test DB safety guard (Part B).
 * Runs completely in-memory without touching any MySQL database.
 */
public class AfterCommitNotificationAndTestGuardTest {

    private OrderService orderService;
    private OrderNotificationService notificationService;
    private TransactionTemplate transactionTemplate;

    private Map<Long, Cart> cartsByUserId;
    private Map<Long, AtomicInteger> stockByProductId;
    private Map<Long, Order> ordersById;
    private User buyer;
    private Product product;

    private static class StubInMemoryTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    @BeforeEach
    void setUp() {
        Map<String, User> usersByEmail = new ConcurrentHashMap<>();
        cartsByUserId = new ConcurrentHashMap<>();
        Map<Long, Product> productsById = new ConcurrentHashMap<>();
        stockByProductId = new ConcurrentHashMap<>();
        ordersById = new ConcurrentHashMap<>();
        AtomicLong orderIdSeq = new AtomicLong(100L);

        User seller = new User("Seller", "seller@demo.com", "hashed", Role.SELLER);
        seller.setId(1L);

        buyer = new User("Buyer", "buyer@demo.com", "hashed", Role.BUYER);
        buyer.setId(10L);
        usersByEmail.put(buyer.getEmail(), buyer);

        product = new Product("Mechanical Keyboard", "RGB", new BigDecimal("80.00"), 5, "Electronics", null, seller);
        product.setId(50L);
        productsById.put(product.getId(), product);
        stockByProductId.put(product.getId(), new AtomicInteger(5));

        Cart cart = new Cart(buyer);
        cart.setId(20L);
        List<CartItem> items = new ArrayList<>();
        items.add(new CartItem(cart, product, 2));
        cart.setItems(items);
        cartsByUserId.put(buyer.getId(), cart);

        UserRepository userRepository = createProxy(UserRepository.class, (method, args) ->
                "findByEmail".equals(method.getName()) ? Optional.ofNullable(usersByEmail.get((String) args[0])) : null);

        CartRepository cartRepository = createProxy(CartRepository.class, (method, args) -> {
            if ("findByUserId".equals(method.getName())) {
                return Optional.ofNullable(cartsByUserId.get((Long) args[0]));
            }
            if ("save".equals(method.getName())) {
                Cart c = (Cart) args[0];
                cartsByUserId.put(c.getUser().getId(), c);
                return c;
            }
            return null;
        });

        ProductRepository productRepository = createProxy(ProductRepository.class, (method, args) -> {
            switch (method.getName()) {
                case "findById":
                    return Optional.ofNullable(productsById.get((Long) args[0]));
                case "deductStockIfAvailable": {
                    Long pid = (Long) args[0];
                    int qty = (Integer) args[1];
                    AtomicInteger stock = stockByProductId.get(pid);
                    while (true) {
                        int cur = stock.get();
                        if (cur < qty) {
                            return 0;
                        }
                        if (stock.compareAndSet(cur, cur - qty)) {
                            return 1;
                        }
                    }
                }
                case "restoreStock": {
                    Long pid = (Long) args[0];
                    int qty = (Integer) args[1];
                    stockByProductId.get(pid).addAndGet(qty);
                    return 1;
                }
                default:
                    return null;
            }
        });

        OrderRepository orderRepository = createProxy(OrderRepository.class, (method, args) -> {
            switch (method.getName()) {
                case "save":
                    Order o = (Order) args[0];
                    if (o.getId() == null) {
                        o.setId(orderIdSeq.getAndIncrement());
                    }
                    ordersById.put(o.getId(), o);
                    return o;
                case "findById":
                    return Optional.ofNullable(ordersById.get((Long) args[0]));
                case "updateStatusIfCurrent": {
                    Order existing = ordersById.get((Long) args[0]);
                    if (existing == null || existing.getStatus() != args[1]) {
                        return 0;
                    }
                    existing.setStatus((OrderStatus) args[2]);
                    return 1;
                }
                default:
                    return null;
            }
        });

        notificationService = new OrderNotificationService();
        notificationService.reset();

        orderService = new OrderService();
        ReflectionTestUtils.setField(orderService, "orderRepository", orderRepository);
        ReflectionTestUtils.setField(orderService, "cartRepository", cartRepository);
        ReflectionTestUtils.setField(orderService, "productRepository", productRepository);
        ReflectionTestUtils.setField(orderService, "userRepository", userRepository);
        ReflectionTestUtils.setField(orderService, "orderNotificationService", notificationService);

        transactionTemplate = new TransactionTemplate(new StubInMemoryTransactionManager());
    }

    @AfterEach
    void tearDown() {
        if (notificationService != null) {
            notificationService.shutdown();
        }
    }

    @FunctionalInterface
    private interface ProxyHandler {
        Object invoke(java.lang.reflect.Method method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private <T> T createProxy(Class<T> iface, ProxyHandler handler) {
        return (T) Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                (proxy, method, args) -> handler.invoke(method, args)
        );
    }

    private void awaitNotificationCount(int expectedCount) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (notificationService.getTotalNotificationsSent() >= expectedCount) {
                return;
            }
            Thread.sleep(20);
        }
    }

    @Test
    @DisplayName("1. Notification is dispatched only after transaction commit for placeOrder and cancelOrder")
    void testNotificationDispatchedAfterCommitOnly() throws Exception {
        OrderResponse placed = transactionTemplate.execute(status -> {
            OrderResponse res = orderService.placeOrder("buyer@demo.com");
            assertEquals(0, notificationService.getTotalNotificationsSent(),
                    "Notification must NOT be dispatched before transaction commits");
            return res;
        });

        assertNotNull(placed);
        awaitNotificationCount(1);
        assertEquals(1, notificationService.getTotalNotificationsSent());
        assertTrue(notificationService.getNotificationAuditLog().get(0).contains("[CONFIRMATION]"));

        OrderResponse cancelled = transactionTemplate.execute(status -> {
            OrderResponse res = orderService.cancelOrder(placed.getId(), "buyer@demo.com");
            assertEquals(1, notificationService.getTotalNotificationsSent(),
                    "Cancellation notification must NOT be dispatched before transaction commits");
            return res;
        });

        assertNotNull(cancelled);
        awaitNotificationCount(2);
        assertEquals(2, notificationService.getTotalNotificationsSent());
        assertTrue(notificationService.getNotificationAuditLog().get(1).contains("[CANCELLATION]"));
    }

    @Test
    @DisplayName("2. Rollback suppresses order confirmation and cancellation notifications")
    void testRollbackSuppressesNotifications() throws Exception {
        // Case A: Transaction explicitly marked rollback-only after placeOrder
        transactionTemplate.executeWithoutResult(status -> {
            orderService.placeOrder("buyer@demo.com");
            status.setRollbackOnly();
        });

        Thread.sleep(150);
        assertEquals(0, notificationService.getTotalNotificationsSent(),
                "Rolled-back order must not schedule confirmation notification");

        // Case B: RuntimeException (InsufficientStockException) rolls back transaction
        Cart freshCart = new Cart(buyer);
        freshCart.setId(21L);
        List<CartItem> freshItems = new ArrayList<>();
        freshItems.add(new CartItem(freshCart, product, 2));
        freshCart.setItems(freshItems);
        cartsByUserId.put(buyer.getId(), freshCart);

        stockByProductId.get(product.getId()).set(0);
        assertThrows(InsufficientStockException.class, () ->
                transactionTemplate.executeWithoutResult(status -> orderService.placeOrder("buyer@demo.com")));

        Thread.sleep(150);
        assertEquals(0, notificationService.getTotalNotificationsSent(),
                "Failed order throwing exception must not schedule notification");

        // Case C: Rollback on cancelOrder suppresses cancellation notification
        Order placedOrder = new Order(buyer, java.time.LocalDateTime.now(), OrderStatus.PLACED, new BigDecimal("80.00"));
        placedOrder.setId(999L);
        ordersById.put(999L, placedOrder);
        transactionTemplate.executeWithoutResult(status -> {
            orderService.cancelOrder(999L, "buyer@demo.com");
            status.setRollbackOnly();
        });

        Thread.sleep(150);
        assertEquals(0, notificationService.getTotalNotificationsSent(),
                "Rolled-back cancellation must not schedule cancellation notification");
    }

    @Test
    @DisplayName("3. Async executor rejection after commit does not fail committed order")
    void testAsyncFailureDoesNotAffectCommittedOrder() {
        notificationService.shutdown();

        OrderResponse placed = transactionTemplate.execute(status -> orderService.placeOrder("buyer@demo.com"));
        assertNotNull(placed);
        assertEquals(OrderStatus.PLACED, placed.getStatus());
        assertEquals(0, notificationService.getTotalNotificationsSent());
    }

    @Test
    @DisplayName("4. TestDatabaseSafetyGuard rejects ecommerce_db, companydb, and non-test schemas")
    void testDatabaseSafetyGuardRejectsUnsafeTargets() throws Exception {
        assertDoesNotThrow(() -> TestDatabaseSafetyGuard.validateJdbcUrl(
                "jdbc:mysql://localhost:3306/ecommerce_test_db?useSSL=false&serverTimezone=UTC"));

        IllegalStateException liveEx = assertThrows(IllegalStateException.class, () ->
                TestDatabaseSafetyGuard.validateJdbcUrl("jdbc:mysql://localhost:3306/ecommerce_db?useSSL=false"));
        assertTrue(liveEx.getMessage().contains("ecommerce_db"));

        IllegalStateException companyEx = assertThrows(IllegalStateException.class, () ->
                TestDatabaseSafetyGuard.validateJdbcUrl("jdbc:mysql://localhost:3306/companydb?useSSL=false"));
        assertTrue(companyEx.getMessage().contains("companydb"));

        assertThrows(IllegalStateException.class, () ->
                TestDatabaseSafetyGuard.validateJdbcUrl("jdbc:mysql://localhost:3306/other_schema"));
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseSafetyGuard.validateJdbcUrl(""));
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseSafetyGuard.validateJdbcUrl(null));

        // Verify ApplicationContextInitializer behavior directly
        TestDatabaseSafetyGuard guard = new TestDatabaseSafetyGuard();
        GenericApplicationContext unsafeCtx = new GenericApplicationContext();
        unsafeCtx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("unsafe", Map.of(
                "spring.datasource.url", "jdbc:mysql://localhost:3306/ecommerce_db"
        )));
        assertThrows(IllegalStateException.class, () -> guard.initialize(unsafeCtx));
        unsafeCtx.close();

        GenericApplicationContext safeCtx = new GenericApplicationContext();
        safeCtx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("safe", Map.of(
                "spring.datasource.url", "jdbc:mysql://localhost:3306/ecommerce_test_db?useSSL=false"
        )));
        assertDoesNotThrow(() -> guard.initialize(safeCtx));
        safeCtx.close();

        GenericApplicationContext hikariUnsafeCtx = new GenericApplicationContext();
        hikariUnsafeCtx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("hikariUnsafe", Map.of(
                "spring.datasource.url", "jdbc:mysql://localhost:3306/ecommerce_test_db",
                "spring.datasource.hikari.jdbc-url", "jdbc:mysql://localhost:3306/ecommerce_db"
        )));
        assertThrows(IllegalStateException.class, () -> guard.initialize(hikariUnsafeCtx));
        hikariUnsafeCtx.close();

        GenericApplicationContext jndiCtx = new GenericApplicationContext();
        jndiCtx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("jndi", Map.of(
                "spring.datasource.url", "jdbc:mysql://localhost:3306/ecommerce_test_db",
                "spring.datasource.jndi-name", "java:comp/env/jdbc/live"
        )));
        assertThrows(IllegalStateException.class, () -> guard.initialize(jndiCtx));
        jndiCtx.close();

        // Verify test profile resource points strictly to ecommerce_test_db without hardcoded secrets
        Properties testProps = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application-test.properties"));
        String testUrl = testProps.getProperty("spring.datasource.url");
        assertNotNull(testUrl);
        assertTrue(testUrl.contains("ecommerce_test_db"));
        assertFalse(testUrl.contains("/ecommerce_db"));
        assertTrue(testProps.getProperty("spring.datasource.password").contains("${"));
        assertTrue(testProps.getProperty("app.jwt.secret").contains("${"));
    }

    @Test
    @DisplayName("5. Outside an active Spring transaction, notifications are skipped safely instead of firing pre-commit")
    void testNoNotificationDispatchedWithoutActiveTransaction() throws Exception {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());

        OrderResponse placed = orderService.placeOrder("buyer@demo.com");
        assertNotNull(placed);
        Thread.sleep(150);
        assertEquals(0, notificationService.getTotalNotificationsSent(),
                "Notification must not dispatch immediately when no active Spring transaction exists");

        // Even if synchronization is initialized without an actual transaction, do not register/dispatch
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            OrderResponse cancelled = orderService.cancelOrder(placed.getId(), "buyer@demo.com");
            assertEquals(OrderStatus.CANCELLED, cancelled.getStatus());
            assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty(),
                    "No synchronization should be registered without an actual active transaction");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        Thread.sleep(150);
        assertEquals(0, notificationService.getTotalNotificationsSent());
    }
}
