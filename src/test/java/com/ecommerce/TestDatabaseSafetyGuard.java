package com.ecommerce;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.Locale;

/**
 * Safety guard executed before Spring Boot initializes the DataSource or Hibernate.
 * Aborts test startup if the configured datasource targets live 'ecommerce_db',
 * 'companydb', or any schema other than the isolated 'ecommerce_test_db'.
 */
public class TestDatabaseSafetyGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    public static final String ALLOWED_TEST_SCHEMA = "ecommerce_test_db";

    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        ConfigurableEnvironment env = applicationContext.getEnvironment();
        String jndiName = env.getProperty("spring.datasource.jndi-name");
        if (jndiName != null && !jndiName.trim().isEmpty()) {
            throw new IllegalStateException(
                    "Test safety guard blocked execution: JNDI datasources are not permitted in tests."
            );
        }

        String jdbcUrl = env.getProperty("spring.datasource.url");
        validateJdbcUrl(jdbcUrl);

        String hikariUrl = env.getProperty("spring.datasource.hikari.jdbc-url");
        if (hikariUrl != null && !hikariUrl.trim().isEmpty()) {
            validateJdbcUrl(hikariUrl);
        }
    }

    public static void validateJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.trim().isEmpty()) {
            throw new IllegalStateException(
                    "Test safety guard blocked execution: spring.datasource.url is not configured."
            );
        }

        String schema = extractSchemaName(jdbcUrl);
        validateSchemaName(schema, jdbcUrl);
    }

    public static void validateSchemaName(String schema, String sourceDescription) {
        if (schema == null || schema.trim().isEmpty()) {
            throw new IllegalStateException(
                    "Test safety guard blocked execution: unable to determine target schema from '" + sourceDescription + "'."
            );
        }

        String normalized = schema.trim().toLowerCase(Locale.ROOT);
        if ("ecommerce_db".equals(normalized) || "companydb".equals(normalized)) {
            throw new IllegalStateException(
                    "Test safety guard blocked execution: refusing to run tests against protected database '" + schema + "'."
            );
        }

        if (!ALLOWED_TEST_SCHEMA.equals(normalized)) {
            throw new IllegalStateException(
                    "Test safety guard blocked execution: tests must target '" + ALLOWED_TEST_SCHEMA
                    + "', but found '" + schema + "'."
            );
        }
    }

    static String extractSchemaName(String jdbcUrl) {
        String trimmed = jdbcUrl.trim();
        int queryIdx = trimmed.indexOf('?');
        String withoutQuery = queryIdx >= 0 ? trimmed.substring(0, queryIdx) : trimmed;

        int schemeIdx = withoutQuery.indexOf("://");
        if (schemeIdx >= 0) {
            int pathStart = withoutQuery.indexOf('/', schemeIdx + 3);
            if (pathStart < 0 || pathStart == withoutQuery.length() - 1) {
                return "";
            }
            return withoutQuery.substring(pathStart + 1);
        }

        int lastSlash = withoutQuery.lastIndexOf('/');
        if (lastSlash >= 0 && lastSlash < withoutQuery.length() - 1) {
            return withoutQuery.substring(lastSlash + 1);
        }
        return "";
    }
}
