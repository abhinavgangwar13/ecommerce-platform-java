package com.ecommerce.exception;

/**
 * Exception thrown when a product does not have enough available stock to fulfill an order.
 */
public class InsufficientStockException extends RuntimeException {

    public InsufficientStockException(String message) {
        super(message);
    }
}
