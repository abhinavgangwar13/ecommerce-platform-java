package com.ecommerce.repository;

import com.ecommerce.entity.Product;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Spring Data JPA Repository for Product entity operations against ecommerce_db.
 */
@Repository
public interface ProductRepository extends JpaRepository<Product, Long>, JpaSpecificationExecutor<Product> {

    List<Product> findBySellerId(Long sellerId);

    List<Product> findByCategoryIgnoreCase(String category);

    List<Product> findByNameContainingIgnoreCase(String name);

    List<Product> findByNameContainingIgnoreCaseOrCategoryContainingIgnoreCase(String name, String category);

    /**
     * Atomically deducts stock only if sufficient inventory is available.
     * Prevents race conditions and guarantees stock never drops below zero.
     *
     * @return number of updated rows (1 if stock was deducted, 0 if insufficient stock or product missing)
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE Product p SET p.stockQuantity = p.stockQuantity - :quantity, p.updatedAt = :updatedAt " +
           "WHERE p.id = :productId AND :quantity > 0 AND p.stockQuantity >= :quantity")
    int deductStockIfAvailable(@Param("productId") Long productId,
                               @Param("quantity") Integer quantity,
                               @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Atomically restores stock during order cancellation.
     *
     * @return number of updated rows (1 if restored, 0 if product missing)
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE Product p SET p.stockQuantity = p.stockQuantity + :quantity, p.updatedAt = :updatedAt " +
           "WHERE p.id = :productId AND :quantity > 0")
    int restoreStock(@Param("productId") Long productId,
                     @Param("quantity") Integer quantity,
                     @Param("updatedAt") LocalDateTime updatedAt);
}
