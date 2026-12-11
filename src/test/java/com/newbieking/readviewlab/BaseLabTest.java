package com.newbieking.readviewlab;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest
public abstract class BaseLabTest {

    static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0.36"))
            .withDatabaseName("readview_lab")
            .withUsername("root")
            .withPassword("root")
            .withCommand(
                    "--character-set-server=utf8mb4",
                    "--collation-server=utf8mb4_0900_ai_ci",
                    "--transaction-isolation=REPEATABLE-READ",
                    "--innodb-lock-wait-timeout=5"
            );

    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine"))
            .withExposedPorts(6379);

    static {
        MYSQL.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void registerDynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("app.redis.address", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
    }

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetBaselineData() {
        jdbcTemplate.execute("DELETE FROM sys_config");
        jdbcTemplate.execute("DELETE FROM orders");
        jdbcTemplate.execute("DELETE FROM unique_orders");
        jdbcTemplate.execute("DELETE FROM account");
        jdbcTemplate.execute("DELETE FROM doctors");
        jdbcTemplate.execute("DELETE FROM shift_schedule");

        jdbcTemplate.update("INSERT INTO sys_config (cfg_key, cfg_value) VALUES ('cancel_enabled', 'true')");
        jdbcTemplate.update("INSERT INTO orders (id, user_id, status, amount, version) VALUES (100, 1, 'UNPAID', 100, 0)");
        jdbcTemplate.update("INSERT INTO account (id, balance, version) VALUES (1, 100, 0)");
        jdbcTemplate.update("INSERT INTO shift_schedule (shift_date, min_on_call) VALUES ('2026-12-11', 1)");
        jdbcTemplate.update("INSERT INTO doctors (id, shift_date, name, on_call, version) VALUES (1, '2026-12-11', 'Alice', 1, 0)");
        jdbcTemplate.update("INSERT INTO doctors (id, shift_date, name, on_call, version) VALUES (2, '2026-12-11', 'Bob', 1, 0)");
    }

    protected static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for concurrent latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
