package com.ecommerce;

import com.ecommerce.entity.User;
import com.ecommerce.enums.Role;
import com.ecommerce.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;

/**
 * Test-only fixture runner active strictly under the 'test' profile.
 * Ensures integration tests are self-contained on a fresh ecommerce_test_db schema
 * after verifying the live database safety guard.
 */
@Component
@Profile("test")
public class TestFixtureSupport implements ApplicationRunner {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private Environment environment;

    @Autowired
    private DataSource dataSource;

    @Override
    public void run(ApplicationArguments args) throws Exception {
        TestDatabaseSafetyGuard.validateJdbcUrl(environment.getProperty("spring.datasource.url"));
        try (Connection connection = dataSource.getConnection()) {
            TestDatabaseSafetyGuard.validateSchemaName(connection.getCatalog(), "DataSource.getCatalog()");
        }

        ensureUserIfMissing("Test Admin", "admin@demo.com", "admin123", Role.ADMIN);
        ensureUserIfMissing("John Seller", "seller@demo.com", "seller123", Role.SELLER);
        ensureUserIfMissing("Test Buyer", "buyer@demo.com", "buyer123", Role.BUYER);
    }

    private void ensureUserIfMissing(String name, String email, String rawPassword, Role role) {
        if (userRepository.findByEmail(email).isEmpty()) {
            User user = new User(name, email, passwordEncoder.encode(rawPassword), role);
            userRepository.save(user);
        }
    }
}
