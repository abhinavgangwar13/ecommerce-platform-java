package com.ecommerce.dto;

import jakarta.validation.constraints.NotNull;

/**
 * Request payload for adjusting product stock by a positive or negative delta.
 */
public class StockAdjustmentRequest {

    @NotNull(message = "Adjustment quantity is required")
    private Integer adjustment;

    public StockAdjustmentRequest() {
    }

    public StockAdjustmentRequest(Integer adjustment) {
        this.adjustment = adjustment;
    }

    public Integer getAdjustment() {
        return adjustment;
    }

    public void setAdjustment(Integer adjustment) {
        this.adjustment = adjustment;
    }
}
