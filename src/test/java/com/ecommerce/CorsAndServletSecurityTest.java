package com.ecommerce;

import com.ecommerce.config.SecurityConfig;
import com.ecommerce.config.ServletConfig;
import com.ecommerce.entity.User;
import com.ecommerce.enums.Role;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.security.CustomUserDetailsService;
import com.ecommerce.security.JwtAuthenticationFilter;
import com.ecommerce.security.JwtTokenProvider;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Isolated tests for SecurityConfig CORS rules and Servlet security enforcement.
 * Boots only an in-memory WebApplicationContext (no DataSource, no JPA, no ecommerce_db).
 */
public class CorsAndServletSecurityTest {

    private static final String TEST_JWT_SECRET =
            "EcommercePlatformSecretKeyMustBeAtLeast256BitsLongForSecurity2026";

    private AnnotationConfigWebApplicationContext context;
    private MockMvc mockMvc;
    private JwtTokenProvider jwtTokenProvider;

    @Configuration
    @EnableWebMvc
    static class TestSecuritySetup {

        @Bean
        public UserRepository userRepository() {
            User admin = new User("Admin", "admin@demo.com", "hashed", Role.ADMIN);
            admin.setId(1L);
            User buyer = new User("Buyer", "buyer@demo.com", "hashed", Role.BUYER);
            buyer.setId(2L);

            return (UserRepository) Proxy.newProxyInstance(
                    UserRepository.class.getClassLoader(),
                    new Class<?>[]{UserRepository.class},
                    (proxy, method, args) -> {
                        if ("findByEmail".equals(method.getName())) {
                            String email = (String) args[0];
                            if ("admin@demo.com".equals(email)) {
                                return Optional.of(admin);
                            }
                            if ("buyer@demo.com".equals(email)) {
                                return Optional.of(buyer);
                            }
                            return Optional.empty();
                        }
                        if ("hashCode".equals(method.getName())) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(method.getName())) {
                            return proxy == args[0];
                        }
                        if ("toString".equals(method.getName())) {
                            return "ProxyUserRepository";
                        }
                        throw new UnsupportedOperationException("Unexpected UserRepository call: " + method.getName());
                    }
            );
        }

        @RestController
        static class DummyProbeController {
            @GetMapping({
                    "/api/servlet/project-info",
                    "/api/servlet/inventory-summary",
                    "/api/servlet/other",
                    "/api/products"
            })
            public String ok() {
                return "ok";
            }
        }
    }

    private void startContext(String allowedOrigins) {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("testCorsProps", Map.of(
                "app.jwt.secret", TEST_JWT_SECRET,
                "app.cors.allowed-origins", allowedOrigins
        )));
        context.register(
                TestSecuritySetup.class,
                JwtTokenProvider.class,
                CustomUserDetailsService.class,
                JwtAuthenticationFilter.class,
                SecurityConfig.class
        );
        context.refresh();

        jwtTokenProvider = context.getBean(JwtTokenProvider.class);
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @BeforeEach
    void setUpDefault() {
        // Individual tests call startContext(...) with the desired allowedOrigins configuration
    }

    @Test
    @DisplayName("1. Explicitly configured trusted origin receives CORS headers and credentials")
    void testTrustedOriginAllowed() throws Exception {
        startContext("http://localhost:3000, https://trusted.example.com");

        mockMvc.perform(get("/api/products")
                        .header("Origin", "http://localhost:3000"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:3000"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
    }

    @Test
    @DisplayName("2. Untrusted origins are rejected with 403 and receive no CORS allow headers")
    void testUntrustedOriginRejected() throws Exception {
        startContext("http://localhost:3000");

        mockMvc.perform(get("/api/products")
                        .header("Origin", "https://evil.example.com"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));
    }

    @Test
    @DisplayName("3. CORS preflight succeeds for trusted origins and rejects untrusted origins")
    void testCorsPreflightBehavior() throws Exception {
        startContext("http://localhost:3000");

        mockMvc.perform(options("/api/admin/jdbc/products/1/stock-adjustment")
                        .header("Origin", "http://localhost:3000")
                        .header("Access-Control-Request-Method", "PATCH")
                        .header("Access-Control-Request-Headers", "Authorization, Content-Type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:3000"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));

        mockMvc.perform(options("/api/admin/jdbc/products/1/stock-adjustment")
                        .header("Origin", "https://evil.example.com")
                        .header("Access-Control-Request-Method", "PATCH"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    @DisplayName("4. Same-origin requests remain functional when cross-origin list is empty")
    void testSameOriginRequestsRemainFunctional() throws Exception {
        startContext("");

        // Request without Origin header (standard same-origin navigation/GET)
        mockMvc.perform(get("/api/products"))
                .andExpect(status().isOk());

        // Request with matching same-origin Origin header (http://localhost:8080 -> http://localhost:8080)
        SecurityConfig securityConfig = context.getBean(SecurityConfig.class);
        CorsConfigurationSource source = securityConfig.corsConfigurationSource();
        CorsFilter corsFilter = new CorsFilter(source);

        MockHttpServletRequest sameOriginReq = new MockHttpServletRequest("POST", "/api/orders");
        sameOriginReq.setScheme("http");
        sameOriginReq.setServerName("localhost");
        sameOriginReq.setServerPort(8080);
        sameOriginReq.addHeader("Origin", "http://localhost:8080");
        MockHttpServletResponse sameOriginRes = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> chainCalled.set(true);

        corsFilter.doFilter(sameOriginReq, sameOriginRes, chain);

        assertTrue(chainCalled.get(), "Same-origin request must pass through CorsFilter");
        assertNotEquals(403, sameOriginRes.getStatus());

        // Cross-origin request must still be rejected when allowed-origins is empty
        MockHttpServletRequest crossOriginReq = new MockHttpServletRequest("GET", "/api/products");
        crossOriginReq.setScheme("http");
        crossOriginReq.setServerName("localhost");
        crossOriginReq.setServerPort(8080);
        crossOriginReq.addHeader("Origin", "https://evil.example.com");
        MockHttpServletResponse crossOriginRes = new MockHttpServletResponse();

        corsFilter.doFilter(crossOriginReq, crossOriginRes, new MockFilterChain());

        assertEquals(403, crossOriginRes.getStatus());
        assertNull(crossOriginRes.getHeader("Access-Control-Allow-Origin"));
    }

    @Test
    @DisplayName("5. Wildcard CORS origins are explicitly rejected and never paired with credentials")
    void testWildcardOriginsRejected() {
        SecurityConfig securityConfig = new SecurityConfig();
        ReflectionTestUtils.setField(securityConfig, "allowedOriginsProperty", "*");

        assertThrows(IllegalStateException.class, securityConfig::corsConfigurationSource);

        ReflectionTestUtils.setField(securityConfig, "allowedOriginsProperty", "");
        CorsConfiguration config = securityConfig.corsConfigurationSource()
                .getCorsConfiguration(new MockHttpServletRequest("GET", "/api/products"));
        assertNotNull(config);
        assertNull(config.getAllowedOriginPatterns());
        assertFalse(Boolean.TRUE.equals(config.getAllowCredentials()));
    }

    @Test
    @DisplayName("6. Servlet endpoints enforce SecurityConfig authorization and cannot bypass Spring Security")
    void testServletSecurityConfigurationNotBypassed() throws Exception {
        for (Method method : ServletConfig.class.getDeclaredMethods()) {
            assertNotEquals(WebSecurityCustomizer.class, method.getReturnType(),
                    "ServletConfig must not define WebSecurityCustomizer ignoring /api/servlet/**");
        }

        startContext("");

        String adminToken = "Bearer " + jwtTokenProvider.generateToken("admin@demo.com", "ADMIN");
        String buyerToken = "Bearer " + jwtTokenProvider.generateToken("buyer@demo.com", "BUYER");

        // /api/servlet/project-info remains publicly accessible
        mockMvc.perform(get("/api/servlet/project-info"))
                .andExpect(status().isOk());

        // /api/servlet/inventory-summary requires ADMIN role
        mockMvc.perform(get("/api/servlet/inventory-summary"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/servlet/inventory-summary")
                        .header("Authorization", buyerToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/servlet/inventory-summary")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk());

        // Other /api/servlet/** paths require authentication
        mockMvc.perform(get("/api/servlet/other"))
                .andExpect(status().isForbidden());
    }
}
