package com.ecommerce.service.async;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Core Java Multithreading Task.
 * Implements java.lang.Runnable to represent an asynchronous background unit of work
 * for sending order notifications (order confirmation, cancellation, status updates).
 */
public class OrderNotificationTask implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(OrderNotificationTask.class);

    private final Long orderId;
    private final String recipientEmail;
    private final String notificationType;
    private final OrderNotificationService notificationService;

    public OrderNotificationTask(Long orderId, String recipientEmail, String notificationType, OrderNotificationService notificationService) {
        this.orderId = orderId;
        this.recipientEmail = recipientEmail;
        this.notificationType = notificationType;
        this.notificationService = notificationService;
    }

    @Override
    public void run() {
        try {
            // Asynchronously process the notification and record into thread-safe shared state
            notificationService.recordNotification(orderId, recipientEmail, notificationType);
        } catch (RuntimeException ex) {
            log.error("Error processing async {} notification for order #{}", notificationType, orderId, ex);
        }
    }

    public Long getOrderId() {
        return orderId;
    }

    public String getRecipientEmail() {
        return recipientEmail;
    }

    public String getNotificationType() {
        return notificationType;
    }
}
