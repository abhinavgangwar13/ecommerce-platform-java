package com.ecommerce.config;

import org.springframework.boot.web.servlet.ServletComponentScan;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration for classic Servlet integration.
 * Enables @ServletComponentScan to detect @WebServlet annotations in com.ecommerce.servlet.
 * Access rules for individual servlet endpoints are enforced in SecurityConfig.
 */
@Configuration
@ServletComponentScan(basePackages = "com.ecommerce.servlet")
public class ServletConfig {
}
