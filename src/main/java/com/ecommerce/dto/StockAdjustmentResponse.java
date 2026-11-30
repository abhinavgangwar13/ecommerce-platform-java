package com.ecommerce.dto;

/**
 * Response payload returning the result of a transactional JDBC stock adjustment.
 */
public class StockAdjustmentResponse {

    private Long productId;
    private Integer previousStock;
    private Integer updatedStock;
    private Integer adjustment;
    private String executionMechanism;

    public StockAdjustmentResponse() {
    }

    public StockAdjustmentResponse(Long productId, Integer previousStock, Integer updatedStock,
                                   Integer adjustment, String executionMechanism) {
        this.productId = productId;
        this.previousStock = previousStock;
        this.updatedStock = updatedStock;
        this.adjustment = adjustment;
        this.executionMechanism = executionMechanism;
    }

    public Long getProductId() {
        return productId;
    }

    public void setProductId(Long productId) {
        this.productId = productId;
    }

    public Integer getPreviousStock() {
        return previousStock;
    }

    public void setPreviousStock(Integer previousStock) {
        this.previousStock = previousStock;
    }

    public Integer getUpdatedStock() {
        return updatedStock;
    }

    public void setUpdatedStock(Integer updatedStock) {
        this.updatedStock = updatedStock;
    }

    public Integer getAdjustment() {
        return adjustment;
    }

    public void setAdjustment(Integer adjustment) {
        this.adjustment = adjustment;
    }

    public String getExecutionMechanism() {
        return executionMechanism;
    }

    public void setExecutionMechanism(String executionMechanism) {
        this.executionMechanism = executionMechanism;
    }
}
