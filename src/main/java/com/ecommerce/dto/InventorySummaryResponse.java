package com.ecommerce.dto;

/**
 * DTO representing inventory summary counts retrieved from the products table via JDBC.
 */
public class InventorySummaryResponse {

    private Long totalProducts;
    private Long totalStockQuantity;
    private Long outOfStockProducts;
    private Long lowStockProducts;

    public InventorySummaryResponse() {
    }

    public InventorySummaryResponse(Long totalProducts,
                                    Long totalStockQuantity,
                                    Long outOfStockProducts,
                                    Long lowStockProducts) {
        this.totalProducts = totalProducts;
        this.totalStockQuantity = totalStockQuantity;
        this.outOfStockProducts = outOfStockProducts;
        this.lowStockProducts = lowStockProducts;
    }

    public Long getTotalProducts() {
        return totalProducts;
    }

    public void setTotalProducts(Long totalProducts) {
        this.totalProducts = totalProducts;
    }

    public Long getTotalStockQuantity() {
        return totalStockQuantity;
    }

    public void setTotalStockQuantity(Long totalStockQuantity) {
        this.totalStockQuantity = totalStockQuantity;
    }

    public Long getOutOfStockProducts() {
        return outOfStockProducts;
    }

    public void setOutOfStockProducts(Long outOfStockProducts) {
        this.outOfStockProducts = outOfStockProducts;
    }

    public Long getLowStockProducts() {
        return lowStockProducts;
    }

    public void setLowStockProducts(Long lowStockProducts) {
        this.lowStockProducts = lowStockProducts;
    }
}
