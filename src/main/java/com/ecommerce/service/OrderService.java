package com.ecommerce.service;

import com.ecommerce.dto.OrderResponse;
import com.ecommerce.entity.*;
import com.ecommerce.enums.OrderStatus;
import com.ecommerce.enums.Role;
import com.ecommerce.exception.InsufficientStockException;
import com.ecommerce.exception.ResourceNotFoundException;
import com.ecommerce.repository.CartRepository;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.ecommerce.service.async.OrderNotificationService;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Service managing order operations:
 * - Placing orders from active buyer carts
 * - Viewing order history and details
 * - Order cancellation with inventory stock restoration
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private CartRepository cartRepository;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired(required = false)
    private OrderNotificationService orderNotificationService;

    /**
     * Place a new order from the authenticated buyer's cart.
     * Validates that:
     * - User is a BUYER
     * - Cart is non-empty
     * - Every item has a positive quantity and sufficient stock (enforced atomically in the DB)
     * Deducts stock atomically, calculates totalAmount with BigDecimal, clears cart, and sets status PLACED.
     * All executed within a single transaction so any stock failure rolls back prior deductions.
     */
    @Transactional
    public OrderResponse placeOrder(String buyerEmail) {
        User user = getBuyer(buyerEmail);

        Cart cart = cartRepository.findByUserId(user.getId())
                .orElseThrow(() -> new IllegalArgumentException("Cannot place order. Cart is empty."));

        if (cart.getItems() == null || cart.getItems().isEmpty()) {
            throw new IllegalArgumentException("Cannot place order. Cart is empty.");
        }

        // Validate quantities and sort by product ID to acquire row locks in deterministic order
        // and avoid circular deadlocks across concurrent multi-item orders.
        List<CartItem> sortedItems = new ArrayList<>(cart.getItems());
        for (CartItem cartItem : sortedItems) {
            if (cartItem.getQuantity() == null || cartItem.getQuantity() <= 0) {
                throw new IllegalArgumentException("Order item quantity must be greater than 0.");
            }
            if (cartItem.getProduct() == null || cartItem.getProduct().getId() == null) {
                throw new ResourceNotFoundException("Product not found for cart item.");
            }
        }
        sortedItems.sort(Comparator.comparing(item -> item.getProduct().getId()));

        // Create Order and atomically deduct inventory
        Order order = new Order();
        order.setBuyer(user);
        LocalDateTime now = LocalDateTime.now();
        order.setOrderDate(now);
        order.setStatus(OrderStatus.PLACED);

        BigDecimal totalAmount = BigDecimal.ZERO;
        List<OrderItem> orderItems = new ArrayList<>();

        for (CartItem cartItem : sortedItems) {
            Long productId = cartItem.getProduct().getId();
            Product product = productRepository.findById(productId)
                    .orElseThrow(() -> new ResourceNotFoundException("Product not found with id: " + productId));

            int requestedQuantity = cartItem.getQuantity();
            int updatedRows = productRepository.deductStockIfAvailable(productId, requestedQuantity, now);
            if (updatedRows == 0) {
                throw new InsufficientStockException("Insufficient stock for product '" + product.getName()
                        + "'. Requested quantity: " + requestedQuantity + ".");
            }

            // Create OrderItem snapshotting current product unit price
            OrderItem orderItem = new OrderItem(order, product, requestedQuantity, product.getPrice());
            orderItems.add(orderItem);

            BigDecimal itemSubtotal = product.getPrice().multiply(BigDecimal.valueOf(requestedQuantity));
            totalAmount = totalAmount.add(itemSubtotal);
        }

        order.setTotalAmount(totalAmount);
        order.setItems(orderItems);

        Order savedOrder = orderRepository.save(order);

        // Clear the buyer's cart
        cart.getItems().clear();
        cartRepository.save(cart);

        // Asynchronous background notification dispatch strictly after transaction commit
        if (orderNotificationService != null) {
            final Long orderId = savedOrder.getId();
            final String recipientEmail = user.getEmail();
            executeAfterCommit(
                    () -> orderNotificationService.sendOrderConfirmationAsync(orderId, recipientEmail),
                    orderId
            );
        }

        return OrderResponse.fromEntity(savedOrder);
    }

    /**
     * Retrieve order history for the authenticated buyer, newest first.
     */
    @Transactional(readOnly = true)
    public List<OrderResponse> getBuyerOrders(String buyerEmail) {
        User user = getBuyer(buyerEmail);
        List<Order> orders = orderRepository.findByBuyerIdOrderByOrderDateDesc(user.getId());
        return orders.stream()
                .map(OrderResponse::fromEntity)
                .collect(Collectors.toList());
    }

    /**
     * Retrieve single order details by ID for the authenticated buyer.
     * Ensures buyers can only view their own orders.
     */
    @Transactional(readOnly = true)
    public OrderResponse getOrderById(Long orderId, String buyerEmail) {
        User user = getBuyer(buyerEmail);

        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found with id: " + orderId));

        if (!order.getBuyer().getId().equals(user.getId())) {
            throw new AccessDeniedException("Access denied: You do not have permission to view this order.");
        }

        return OrderResponse.fromEntity(order);
    }

    /**
     * Cancel an existing order.
     * Allowed only if current status is PLACED (enforced atomically in the DB).
     * Atomically restores ordered quantities back to product stock and marks status CANCELLED.
     */
    @Transactional
    public OrderResponse cancelOrder(Long orderId, String buyerEmail) {
        User user = getBuyer(buyerEmail);

        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found with id: " + orderId));

        if (!order.getBuyer().getId().equals(user.getId())) {
            throw new AccessDeniedException("Access denied: You can only cancel your own orders.");
        }

        if (order.getStatus() != OrderStatus.PLACED) {
            throw new IllegalArgumentException("Only orders with status 'PLACED' can be cancelled. Current status: " + order.getStatus());
        }

        int updatedOrderRows = orderRepository.updateStatusIfCurrent(orderId, OrderStatus.PLACED, OrderStatus.CANCELLED);
        if (updatedOrderRows == 0) {
            throw new IllegalArgumentException("Only orders with status 'PLACED' can be cancelled.");
        }

        // Restore product stock atomically in deterministic product ID order
        if (order.getItems() != null && !order.getItems().isEmpty()) {
            List<OrderItem> sortedItems = new ArrayList<>(order.getItems());
            sortedItems.sort(Comparator.comparing(item -> item.getProduct().getId()));
            LocalDateTime now = LocalDateTime.now();

            for (OrderItem item : sortedItems) {
                Long productId = item.getProduct().getId();
                int restoredRows = productRepository.restoreStock(productId, item.getQuantity(), now);
                if (restoredRows == 0) {
                    throw new ResourceNotFoundException("Product not found with id: " + productId);
                }
            }
        }

        order.setStatus(OrderStatus.CANCELLED);

        // Asynchronous background notification dispatch strictly after transaction commit
        if (orderNotificationService != null) {
            final Long cancelledOrderId = order.getId();
            final String recipientEmail = user.getEmail();
            executeAfterCommit(
                    () -> orderNotificationService.sendOrderCancellationAsync(cancelledOrderId, recipientEmail),
                    cancelledOrderId
            );
        }

        return OrderResponse.fromEntity(order);
    }

    /**
     * Registers a Spring transaction synchronization so notifications are only scheduled
     * after an actual database transaction commits successfully.
     * If no active Spring transaction exists, skips dispatch safely instead of firing pre-commit.
     */
    private void executeAfterCommit(Runnable action, Long orderId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchNotificationSafely(action, orderId);
                }
            });
        } else {
            log.warn("Skipping order notification for order #{} because no active Spring transaction is present.", orderId);
        }
    }

    private void dispatchNotificationSafely(Runnable action, Long orderId) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            log.error("Failed to dispatch asynchronous notification for order #{}", orderId, ex);
        }
    }

    /**
     * Helper to authenticate and verify user has BUYER role.
     */
    private User getBuyer(String email) {
        User user = userRepository.findByEmail(email.trim().toLowerCase())
                .orElseThrow(() -> new ResourceNotFoundException("User not found with email: " + email));

        if (user.getRole() != Role.BUYER) {
            throw new AccessDeniedException("Only buyers can access order operations.");
        }

        return user;
    }
}
