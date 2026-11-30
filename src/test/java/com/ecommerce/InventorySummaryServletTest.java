package com.ecommerce;

import com.ecommerce.config.ServletConfig;
import com.ecommerce.dao.ProductStatsJdbcDao;
import com.ecommerce.dto.InventorySummaryResponse;
import com.ecommerce.servlet.InventorySummaryServlet;
import com.ecommerce.servlet.ProjectInfoServlet;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.ServletComponentScan;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolated unit tests for InventorySummaryServlet and ProductStatsJdbcDao.getInventorySummary().
 * Uses an in-memory JDBC DataSource proxy so it never connects to ecommerce_db.
 */
public class InventorySummaryServletTest {

    private List<Integer> productStocks;
    private AtomicBoolean failOnQuery;
    private AtomicBoolean connectionClosed;
    private Map<Integer, Integer> capturedParams;

    private ProductStatsJdbcDao jdbcDao;
    private InventorySummaryServlet servlet;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        productStocks = new ArrayList<>();
        failOnQuery = new AtomicBoolean(false);
        connectionClosed = new AtomicBoolean(false);
        capturedParams = new HashMap<>();

        DataSource dataSource = createDataSourceProxy();
        jdbcDao = new ProductStatsJdbcDao(dataSource);
        objectMapper = new ObjectMapper();
        servlet = new InventorySummaryServlet(jdbcDao, objectMapper);
    }

    private DataSource createDataSourceProxy() {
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
                            return "ProxyInventoryDataSource";
                        default:
                            throw new UnsupportedOperationException("Unexpected DataSource call: " + method.getName());
                    }
                }
        );
    }

    private Connection createConnectionProxy() {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "prepareStatement":
                            return createPreparedStatementProxy((String) args[0]);
                        case "close":
                            connectionClosed.set(true);
                            return null;
                        case "isClosed":
                            return connectionClosed.get();
                        default:
                            throw new UnsupportedOperationException("Unexpected Connection call: " + method.getName());
                    }
                }
        );
    }

    private PreparedStatement createPreparedStatementProxy(String sql) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "setInt":
                            capturedParams.put((Integer) args[0], (Integer) args[1]);
                            return null;
                        case "executeQuery":
                            if (failOnQuery.get()) {
                                throw new SQLException(
                                        "Access denied for user 'root'@'localhost' to jdbc:mysql://localhost:3306/ecommerce_db; SQL [" + sql + "]"
                                );
                            }
                            return createResultSetProxy();
                        case "close":
                            return null;
                        default:
                            throw new UnsupportedOperationException("Unexpected PreparedStatement call: " + method.getName());
                    }
                }
        );
    }

    private ResultSet createResultSetProxy() {
        int outOfStockTarget = capturedParams.getOrDefault(1, 0);
        int lowMin = capturedParams.getOrDefault(2, 1);
        int lowMax = capturedParams.getOrDefault(3, 5);

        long totalProducts = productStocks.size();
        long totalStockQuantity = productStocks.stream().mapToLong(Integer::longValue).sum();
        long outOfStockProducts = productStocks.stream().filter(s -> s == outOfStockTarget).count();
        long lowStockProducts = productStocks.stream().filter(s -> s >= lowMin && s <= lowMax).count();

        AtomicBoolean beforeFirst = new AtomicBoolean(true);
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "next":
                            return beforeFirst.compareAndSet(true, false);
                        case "getLong": {
                            String col = (String) args[0];
                            switch (col) {
                                case "total_products":
                                    return totalProducts;
                                case "total_stock_quantity":
                                    return totalStockQuantity;
                                case "out_of_stock_products":
                                    return outOfStockProducts;
                                case "low_stock_products":
                                    return lowStockProducts;
                                default:
                                    throw new SQLException("Unknown column: " + col);
                            }
                        }
                        case "close":
                            return null;
                        default:
                            throw new UnsupportedOperationException("Unexpected ResultSet call: " + method.getName());
                    }
                }
        );
    }

    @Test
    @DisplayName("1. Inventory summary calculations correctly classify out-of-stock and low-stock (1..5) items")
    void testInventorySummaryCalculationsAndParameters() {
        // Boundary coverage: 0 (out), 1 (low), 3 (low), 5 (low), 6 (normal), 10 (normal), 0 (out)
        productStocks.addAll(Arrays.asList(0, 1, 3, 5, 6, 10, 0));

        InventorySummaryResponse summary = jdbcDao.getInventorySummary();

        assertEquals(0, capturedParams.get(1));
        assertEquals(1, capturedParams.get(2));
        assertEquals(5, capturedParams.get(3));

        assertEquals(7L, summary.getTotalProducts());
        assertEquals(25L, summary.getTotalStockQuantity());
        assertEquals(2L, summary.getOutOfStockProducts());
        assertEquals(3L, summary.getLowStockProducts());
        assertTrue(connectionClosed.get(), "JDBC connection should be closed after query");
    }

    @Test
    @DisplayName("2. Empty products table produces zero inventory summary counts")
    void testInventorySummaryWhenNoProductsExist() {
        InventorySummaryResponse summary = jdbcDao.getInventorySummary();

        assertEquals(0L, summary.getTotalProducts());
        assertEquals(0L, summary.getTotalStockQuantity());
        assertEquals(0L, summary.getOutOfStockProducts());
        assertEquals(0L, summary.getLowStockProducts());
    }

    @Test
    @DisplayName("3. InventorySummaryServlet returns JSON payload with expected fields and content type")
    void testInventorySummaryServletJsonResponse() throws Exception {
        productStocks.addAll(Arrays.asList(0, 2, 5, 12));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/servlet/inventory-summary");
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(request, response);

        assertEquals(200, response.getStatus());
        assertNotNull(response.getContentType());
        assertTrue(response.getContentType().startsWith("application/json"));
        assertEquals("UTF-8", response.getCharacterEncoding());

        JsonNode json = objectMapper.readTree(response.getContentAsString());
        assertEquals(4L, json.get("totalProducts").asLong());
        assertEquals(19L, json.get("totalStockQuantity").asLong());
        assertEquals(1L, json.get("outOfStockProducts").asLong());
        assertEquals(2L, json.get("lowStockProducts").asLong());
    }

    @Test
    @DisplayName("4. Database errors return HTTP 500 JSON without exposing SQL, URLs, or credentials")
    void testDatabaseErrorHandledSafely() throws Exception {
        failOnQuery.set(true);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/servlet/inventory-summary");
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(request, response);

        assertEquals(500, response.getStatus());
        assertTrue(response.getContentType().startsWith("application/json"));

        String body = response.getContentAsString();
        assertFalse(body.contains("SQL"), "Response must not leak SQL query");
        assertFalse(body.contains("jdbc:mysql"), "Response must not leak JDBC URL");
        assertFalse(body.contains("root"), "Response must not leak DB credentials");
        assertFalse(body.contains("ecommerce_db"), "Response must not leak schema internals");

        JsonNode json = objectMapper.readTree(body);
        assertEquals(500, json.get("status").asInt());
        assertEquals("Internal Server Error", json.get("error").asText());
        assertTrue(json.hasNonNull("message") && !json.get("message").asText().isBlank());
    }

    @Test
    @DisplayName("5. Servlet mappings, ProjectInfoServlet behavior, and ServletConfig security configuration are valid")
    void testServletMappingsAndSecurityConfig() throws Exception {
        assertTrue(HttpServlet.class.isAssignableFrom(InventorySummaryServlet.class));

        WebServlet inventoryMapping = InventorySummaryServlet.class.getAnnotation(WebServlet.class);
        assertNotNull(inventoryMapping);
        assertArrayEquals(new String[]{"/api/servlet/inventory-summary"}, inventoryMapping.urlPatterns());

        WebServlet projectInfoMapping = ProjectInfoServlet.class.getAnnotation(WebServlet.class);
        assertNotNull(projectInfoMapping);
        assertArrayEquals(new String[]{"/api/servlet/project-info"}, projectInfoMapping.urlPatterns());

        ServletComponentScan scan = ServletConfig.class.getAnnotation(ServletComponentScan.class);
        assertNotNull(scan);
        assertArrayEquals(new String[]{"com.ecommerce.servlet"}, scan.basePackages());

        for (Method m : ServletConfig.class.getDeclaredMethods()) {
            assertNotEquals(WebSecurityCustomizer.class, m.getReturnType(),
                    "ServletConfig must not bypass Spring Security for /api/servlet/**");
        }

        // Verify existing ProjectInfoServlet behavior remains intact
        ProjectInfoServlet projectInfoServlet = new ProjectInfoServlet();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/servlet/project-info");
        MockHttpServletResponse res = new MockHttpServletResponse();
        projectInfoServlet.service(req, res);

        assertEquals(200, res.getStatus());
        assertEquals("E-Commerce Platform - Java Web Project", res.getContentAsString());
    }
}
