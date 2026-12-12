package com.revertpay.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Base class for tests that exercise real SQL, real row locks and real transactions.
 *
 * <p><b>Why a base class:</b> every escrow/ledger test needs the same three things —
 * a Spring context, a schema, and (for anything asserting locking behaviour) a real
 * PostgreSQL. Duplicating the container declaration in each test would start one
 * container per class and make the suite minutes slower.
 *
 * <p><b>Docker requirement:</b> the static container below is started lazily by
 * Testcontainers on first use. Verify Docker is reachable before enabling this in CI:
 * <pre>docker info</pre>
 *
 * <p><b>Trade-off:</b> H2 is faster and needs no Docker, but it does NOT reproduce
 * PostgreSQL's {@code SELECT ... FOR UPDATE} blocking semantics. Any test whose point
 * is concurrency MUST run here, not on H2. See {@code application-test-postgres.properties}.
 */
@SpringBootTest
@ActiveProfiles("test-postgres")
public abstract class AbstractIntegrationTest {

    /**
     * A single PostgreSQL 16 container shared by all subclasses (static = one per JVM).
     *
     * <p>Spring Boot reads this container's JDBC URL/credentials through
     * {@code spring-boot-testcontainers} + {@code @ServiceConnection} in newer stacks.
     * Without {@code @ServiceConnection} on the field (which requires the boot
     * testcontainers integration to be enabled on the test class), we fall back to
     * {@code @DynamicPropertySource} — explicit and version-proof.
     */
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("revertpay")
                    .withUsername("revertpay")
                    .withPassword("revertpay");

    static {
        POSTGRES.start();
    }

    @org.springframework.test.context.DynamicPropertySource
    static void datasourceProperties(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }
}
