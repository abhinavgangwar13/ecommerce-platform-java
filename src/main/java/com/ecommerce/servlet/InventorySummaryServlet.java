package com.ecommerce.servlet;

import com.ecommerce.dao.ProductStatsJdbcDao;
import com.ecommerce.dto.InventorySummaryResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.support.WebApplicationContextUtils;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Classic Java HttpServlet returning a real-time database-backed inventory summary in JSON.
 * Protected as an ADMIN-only endpoint via Spring Security.
 */
@WebServlet(name = "InventorySummaryServlet", urlPatterns = "/api/servlet/inventory-summary")
public class InventorySummaryServlet extends HttpServlet {

    private static final Logger log = LoggerFactory.getLogger(InventorySummaryServlet.class);

    @Autowired(required = false)
    private ProductStatsJdbcDao productStatsJdbcDao;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    public InventorySummaryServlet() {
    }

    public InventorySummaryServlet(ProductStatsJdbcDao productStatsJdbcDao, ObjectMapper objectMapper) {
        this.productStatsJdbcDao = productStatsJdbcDao;
        this.objectMapper = objectMapper;
    }

    @Override
    public void init() throws ServletException {
        super.init();
        if (productStatsJdbcDao == null || objectMapper == null) {
            WebApplicationContext context = WebApplicationContextUtils.getWebApplicationContext(getServletContext());
            if (context != null) {
                if (productStatsJdbcDao == null) {
                    productStatsJdbcDao = context.getBean(ProductStatsJdbcDao.class);
                }
                if (objectMapper == null) {
                    objectMapper = context.getBean(ObjectMapper.class);
                }
            }
        }
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");

        ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();

        if (productStatsJdbcDao == null) {
            log.error("ProductStatsJdbcDao is not initialized for InventorySummaryServlet");
            writeErrorResponse(response, mapper);
            return;
        }

        try {
            InventorySummaryResponse summary = productStatsJdbcDao.getInventorySummary();
            response.setStatus(HttpServletResponse.SC_OK);
            mapper.writeValue(response.getWriter(), summary);
        } catch (RuntimeException ex) {
            log.error("Failed to retrieve inventory summary via JDBC servlet", ex);
            writeErrorResponse(response, mapper);
        }
    }

    private void writeErrorResponse(HttpServletResponse response, ObjectMapper mapper) throws IOException {
        response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        Map<String, Object> errorBody = new LinkedHashMap<>();
        errorBody.put("status", HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        errorBody.put("error", "Internal Server Error");
        errorBody.put("message", "Unable to retrieve inventory summary due to a database error.");
        mapper.writeValue(response.getWriter(), errorBody);
    }
}
