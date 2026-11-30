package com.ecommerce.repository;

import com.ecommerce.entity.Order;
import com.ecommerce.enums.OrderStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Spring Data JPA Repository for Order operations in ecommerce_db.
 */
@Repository
public interface OrderRepository extends JpaRepository<Order, Long> {

    List<Order> findByBuyerIdOrderByOrderDateDesc(Long buyerId);

    List<Order> findByBuyerEmailOrderByOrderDateDesc(String email);

    Optional<Order> findByIdAndBuyerId(Long id, Long buyerId);

    @Query("SELECT o FROM Order o JOIN FETCH o.buyer ORDER BY o.orderDate DESC")
    List<Order> findAllWithBuyerOrderByOrderDateDesc();

    List<Order> findAllByOrderByOrderDateDesc();

    /**
     * Atomically transitions order status only if it matches the expected current status.
     * Prevents concurrent duplicate cancellations from restoring stock multiple times.
     *
     * @return number of updated rows (1 if transitioned, 0 if status already changed)
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE Order o SET o.status = :newStatus WHERE o.id = :orderId AND o.status = :currentStatus")
    int updateStatusIfCurrent(@Param("orderId") Long orderId,
                              @Param("currentStatus") OrderStatus currentStatus,
                              @Param("newStatus") OrderStatus newStatus);
}
