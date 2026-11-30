package com.ecommerce.service;

import com.ecommerce.dao.ProductStatsJdbcDao;
import com.ecommerce.dto.ProductStatsJdbcResponse;
import com.ecommerce.dto.StockAdjustmentResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Service providing product analytics powered by the explicit JDBC DAO implementation.
 */
@Service
public class ProductStatsJdbcService {

    private final ProductStatsJdbcDao productStatsJdbcDao;

    @Autowired
    public ProductStatsJdbcService(ProductStatsJdbcDao productStatsJdbcDao) {
        this.productStatsJdbcDao = productStatsJdbcDao;
    }

    /**
     * Retrieve aggregated product statistics via explicit JDBC query execution.
     *
     * @param stockThreshold Minimum stock quantity for in-stock filtering
     * @return ProductStatsJdbcResponse with calculated metrics
     */
    public ProductStatsJdbcResponse getProductStatistics(int stockThreshold) {
        if (stockThreshold < 0) {
            throw new IllegalArgumentException("Stock threshold cannot be negative.");
        }
        return productStatsJdbcDao.getProductStatistics(stockThreshold);
    }

    /**
     * Count products having stock strictly greater than minStock via explicit JDBC.
     *
     * @param minStock Minimum stock value
     * @return Count of products matching criterion
     */
    public int countProductsWithStockGreaterThan(int minStock) {
        if (minStock < 0) {
            throw new IllegalArgumentException("Minimum stock cannot be negative.");
        }
        return productStatsJdbcDao.countProductsWithStockGreaterThan(minStock);
    }

    /**
     * Adjust product stock by a positive or negative delta within a Spring-managed transaction
     * coordinated with JPA/Hibernate via {@link org.springframework.jdbc.datasource.DataSourceUtils}.
     *
     * @param productId  Target product ID
     * @param adjustment Positive or negative stock delta
     * @return StockAdjustmentResponse containing previous, updated, and adjustment values
     */
    @Transactional
    public StockAdjustmentResponse adjustProductStock(Long productId, Integer adjustment) {
        if (productId == null || productId <= 0) {
            throw new IllegalArgumentException("Product ID must be a positive number.");
        }
        if (adjustment == null || adjustment == 0) {
            throw new IllegalArgumentException("Adjustment quantity must be non-zero.");
        }
        return productStatsJdbcDao.adjustStock(productId, adjustment);
    }
}
