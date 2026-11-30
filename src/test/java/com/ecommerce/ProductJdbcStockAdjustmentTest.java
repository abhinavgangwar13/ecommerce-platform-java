package com.ecommerce;

import com.ecommerce.controller.AdminJdbcController;
import com.ecommerce.dao.ProductStatsJdbcDao;
import com.ecommerce.dto.StockAdjustmentResponse;
import com.ecommerce.exception.GlobalExceptionHandler;
import com.ecommerce.exception.ResourceNotFoundException;
import com.ecommerce.service.ProductStatsJdbcService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Isolated unit tests for transactional JDBC stock adjustments.
 * Uses an in-memory JDBC proxy DataSource so it never connects to ecommerce_db.
 */
public class ProductJdbcStockAdjustmentTest {

    private Map<Long, Integer> committedStock;
    private AtomicInteger commitCount;
    private AtomicInteger rollbackCount;
    private AtomicInteger closeCount;
    private AtomicBoolean autoCommitState;
    private AtomicBoolean failOnUpdateSql;

    private DataSource dataSource;
    private ProductStatsJdbcDao jdbcDao;
    private ProductStatsJdbcService jdbcService;
    private AdminJdbcController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        committedStock = new ConcurrentHashMap<>();
        committedStock.put(1L, 10);
        committedStock.put(2L, 5);

        commitCount = new AtomicInteger(0);
        rollbackCount = new AtomicInteger(0);
        closeCount = new AtomicInteger(0);
        autoCommitState = new AtomicBoolean(true);
        failOnUpdateSql = new AtomicBoolean(false);

        dataSource = createTransactionalDataSourceProxy();
        jdbcDao = new ProductStatsJdbcDao(dataSource);
        jdbcService = new ProductStatsJdbcService(jdbcDao);

        controller = new AdminJdbcController();
        ReflectionTestUtils.setField(controller, "productStatsJdbcService", jdbcService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private DataSource createTransactionalDataSourceProxy() {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getConnection":
                            return createConnectionProxy();
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "ProxyDataSource";
                        default:
                            throw new UnsupportedOperationException("Unexpected DataSource call: " + method.getName());
                    }
                }
        );
    }

    private Connection createConnectionProxy() {
        Map<Long, Integer> txWorkingCopy = new HashMap<>(committedStock);
        AtomicBoolean inTx = new AtomicBoolean(false);

        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getAutoCommit":
                            return autoCommitState.get();
                        case "setAutoCommit":
                            boolean autoCommit = (Boolean) args[0];
                            autoCommitState.set(autoCommit);
                            inTx.set(!autoCommit);
                            return null;
                        case "prepareStatement":
                            return createPreparedStatementProxy((String) args[0], txWorkingCopy, inTx);
                        case "commit":
                            commitCount.incrementAndGet();
                            committedStock.clear();
                            committedStock.putAll(txWorkingCopy);
                            return null;
                        case "rollback":
                            rollbackCount.incrementAndGet();
                            txWorkingCopy.clear();
                            txWorkingCopy.putAll(committedStock);
                            return null;
                        case "close":
                            closeCount.incrementAndGet();
                            return null;
                        case "isClosed":
                            return false;
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "ProxyConnection";
                        default:
                            throw new UnsupportedOperationException("Unexpected Connection call: " + method.getName());
                    }
                }
        );
    }

    private PreparedStatement createPreparedStatementProxy(String sql,
                                                           Map<Long, Integer> workingStock,
                                                           AtomicBoolean inTx) {
        Map<Integer, Object> params = new HashMap<>();

        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "setInt":
                        case "setLong":
                        case "setTimestamp":
                            params.put((Integer) args[0], args[1]);
                            return null;
                        case "executeQuery": {
                            Long productId = ((Number) params.get(1)).longValue();
                            Integer stock = workingStock.get(productId);
                            return createResultSetProxy(stock);
                        }
                        case "executeUpdate": {
                            if (failOnUpdateSql.get()) {
                                throw new SQLException("Simulated database failure during stock update");
                            }
                            int delta1 = ((Number) params.get(1)).intValue();
                            Long productId = ((Number) params.get(3)).longValue();
                            int delta2 = ((Number) params.get(4)).intValue();
                            int delta3 = ((Number) params.get(5)).intValue();
                            long maxAllowed = ((Number) params.get(6)).longValue();
                            assertEquals(delta1, delta2, "Conditional UPDATE delta parameters must match");
                            assertEquals(delta1, delta3, "Conditional UPDATE upper-bound delta parameter must match");

                            Integer current = workingStock.get(productId);
                            if (current == null) {
                                return 0;
                            }
                            long candidate = (long) current + (long) delta1;
                            if (candidate < 0 || candidate > maxAllowed) {
                                return 0;
                            }
                            int updated = (int) candidate;
                            workingStock.put(productId, updated);
                            if (!inTx.get()) {
                                committedStock.put(productId, updated);
                            }
                            return 1;
                        }
                        case "close":
                            return null;
                        default:
                            throw new UnsupportedOperationException("Unexpected PreparedStatement call: " + method.getName());
                    }
                }
        );
    }

    private ResultSet createResultSetProxy(Integer stockValue) {
        AtomicBoolean beforeFirst = new AtomicBoolean(true);
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "next":
                            if (beforeFirst.compareAndSet(true, false)) {
                                return stockValue != null;
                            }
                            return false;
                        case "getInt":
                            return stockValue != null ? stockValue : 0;
                        case "close":
                            return null;
                        default:
                            throw new UnsupportedOperationException("Unexpected ResultSet call: " + method.getName());
                    }
                }
        );
    }

    @Test
    @DisplayName("1. Successful positive stock adjustment increases stock and commits transaction")
    void testSuccessfulStockIncrease() {
        StockAdjustmentResponse response = jdbcService.adjustProductStock(1L, 5);

        assertEquals(1L, response.getProductId());
        assertEquals(10, response.getPreviousStock());
        assertEquals(15, response.getUpdatedStock());
        assertEquals(5, response.getAdjustment());
        assertEquals(15, committedStock.get(1L));
        assertEquals(1, commitCount.get());
        assertEquals(0, rollbackCount.get());
        assertTrue(autoCommitState.get(), "autoCommit should be restored after transaction");
        assertEquals(1, closeCount.get(), "Connection should be closed/released");
    }

    @Test
    @DisplayName("2. Successful negative stock adjustment decreases stock down to zero and commits")
    void testSuccessfulStockDecrease() {
        StockAdjustmentResponse response = jdbcService.adjustProductStock(1L, -4);

        assertEquals(1L, response.getProductId());
        assertEquals(10, response.getPreviousStock());
        assertEquals(6, response.getUpdatedStock());
        assertEquals(-4, response.getAdjustment());
        assertEquals(6, committedStock.get(1L));
        assertEquals(1, commitCount.get());
        assertEquals(0, rollbackCount.get());

        // Exact remaining stock depletion should also succeed cleanly
        StockAdjustmentResponse zeroResponse = jdbcService.adjustProductStock(1L, -6);
        assertEquals(6, zeroResponse.getPreviousStock());
        assertEquals(0, zeroResponse.getUpdatedStock());
        assertEquals(0, committedStock.get(1L));
        assertEquals(2, commitCount.get());
    }

    @Test
    @DisplayName("3. Negative resulting stock is rejected and rolls back transaction")
    void testRejectAdjustmentProducingNegativeStock() {
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> jdbcService.adjustProductStock(2L, -8)
        );

        assertTrue(ex.getMessage().contains("negative"));
        assertEquals(5, committedStock.get(2L), "Stock must remain unchanged after rollback");
        assertEquals(0, commitCount.get());
        assertEquals(1, rollbackCount.get());
        assertTrue(autoCommitState.get());
        assertEquals(1, closeCount.get());
    }

    @Test
    @DisplayName("4. Database or validation failures roll back cleanly without partial changes")
    void testRollbackOnDatabaseFailureAndMissingProduct() {
        failOnUpdateSql.set(true);
        assertThrows(
                DataAccessResourceFailureException.class,
                () -> jdbcService.adjustProductStock(1L, 3)
        );
        assertEquals(10, committedStock.get(1L));
        assertEquals(0, commitCount.get());
        assertEquals(1, rollbackCount.get());
        assertTrue(autoCommitState.get());
        assertEquals(1, closeCount.get());

        failOnUpdateSql.set(false);
        assertThrows(
                ResourceNotFoundException.class,
                () -> jdbcService.adjustProductStock(999L, 3)
        );
        assertEquals(0, commitCount.get());
        assertEquals(2, rollbackCount.get());
        assertEquals(2, closeCount.get());

        assertThrows(IllegalArgumentException.class, () -> jdbcService.adjustProductStock(1L, 0));
    }

    @Test
    @DisplayName("5. AdminJdbcController enforces ADMIN role and returns clean HTTP responses")
    void testAdminControllerEndpointAndErrorResponses() throws Exception {
        PreAuthorize preAuthorize = AdminJdbcController.class.getAnnotation(PreAuthorize.class);
        assertNotNull(preAuthorize, "AdminJdbcController must declare @PreAuthorize");
        assertEquals("hasRole('ADMIN')", preAuthorize.value());

        mockMvc.perform(patch("/api/admin/jdbc/products/1/stock-adjustment")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adjustment\": 4}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.productId").value(1))
                .andExpect(jsonPath("$.previousStock").value(10))
                .andExpect(jsonPath("$.updatedStock").value(14))
                .andExpect(jsonPath("$.adjustment").value(4));

        mockMvc.perform(patch("/api/admin/jdbc/products/2/stock-adjustment")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adjustment\": -10}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").isNotEmpty());

        mockMvc.perform(patch("/api/admin/jdbc/products/1/stock-adjustment")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adjustment\": 0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Bad Request"));

        mockMvc.perform(patch("/api/admin/jdbc/products/1/stock-adjustment")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation Error"));

        mockMvc.perform(patch("/api/admin/jdbc/products/999/stock-adjustment")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adjustment\": 2}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Not Found"));
    }

    @Test
    @DisplayName("6. Positive adjustment overflow is rejected cleanly and rolls back transaction")
    void testRejectAdjustmentCausingIntegerOverflow() {
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> jdbcService.adjustProductStock(1L, Integer.MAX_VALUE)
        );

        assertTrue(ex.getMessage().contains("exceed"));
        assertEquals(10, committedStock.get(1L));
        assertEquals(0, commitCount.get());
        assertEquals(1, rollbackCount.get());
        assertTrue(autoCommitState.get());
        assertEquals(1, closeCount.get());
    }

    @Test
    @DisplayName("7. Spring-managed transactional connection is not manually committed, rolled back, or closed")
    void testSpringManagedTransactionDoesNotManuallyCommitOrRollback() throws Exception {
        Connection sharedConn = dataSource.getConnection();
        sharedConn.setAutoCommit(false);
        ConnectionHolder holder = new ConnectionHolder(sharedConn);
        holder.setSynchronizedWithTransaction(true);

        TransactionSynchronizationManager.initSynchronization();
        try {
            TransactionSynchronizationManager.bindResource(dataSource, holder);
            StockAdjustmentResponse response = jdbcDao.adjustStock(1L, 3);
            assertEquals(10, response.getPreviousStock());
            assertEquals(13, response.getUpdatedStock());
            assertEquals(0, commitCount.get(), "Spring transaction manager owns commit");
            assertEquals(0, rollbackCount.get(), "Spring transaction manager owns rollback");
            assertEquals(0, closeCount.get(), "Shared Spring connection must stay open until tx completion");
        } finally {
            if (TransactionSynchronizationManager.hasResource(dataSource)) {
                TransactionSynchronizationManager.unbindResource(dataSource);
            }
            TransactionSynchronizationManager.clearSynchronization();
            sharedConn.close();
        }
    }
}
