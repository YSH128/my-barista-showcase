package com.mybarista.api.global.support;

import com.mybarista.api.global.query.QueryCounter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.concurrent.atomic.AtomicReference;

@Tag("container")
@SpringBootTest
@ActiveProfiles("test")
public abstract class AbstractContainerBaseTest {

    // 최초 Flyway 시딩 직후의 마스터 cup_notes 최대 ID 스냅샷 (테스트에서 추가한 커스텀 컵노트만 제거)
    private static final AtomicReference<Long> SEEDED_MAX_CUP_NOTE_ID = new AtomicReference<>();

    static final MySQLContainer<?> MYSQL_CONTAINER;
    static final GenericContainer<?> REDIS_CONTAINER;

    static {
        MYSQL_CONTAINER = new MySQLContainer<>(DockerImageName.parse("mysql:8.0.36"))
            .withDatabaseName("mybarista_test")
            .withUsername("test")
            .withPassword("test")
            .withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_unicode_ci");
        MYSQL_CONTAINER.start();

        REDIS_CONTAINER = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);
        REDIS_CONTAINER.start();
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private RedisConnectionFactory redisConnectionFactory;

    @DynamicPropertySource
    static void overrideContainerProperties(DynamicPropertyRegistry registry) {
        ContainerTestPropertyConfigurer.register(
            registry,
            MYSQL_CONTAINER::getJdbcUrl,
            MYSQL_CONTAINER::getUsername,
            MYSQL_CONTAINER::getPassword,
            MYSQL_CONTAINER::getDriverClassName,
            REDIS_CONTAINER::getHost,
            () -> REDIS_CONTAINER.getMappedPort(6379)
        );
    }

    @BeforeEach
    void cleanUpContainerStateAndResetCounter() {
        captureInitialSeedWatermarkIfNeeded();
        cleanUpDatabase();
        cleanUpRedis();
        // 정리 쿼리가 측정치를 오염시키지 않도록 cleanup 직후 카운터 초기화
        QueryCounter.reset();
    }

    private void captureInitialSeedWatermarkIfNeeded() {
        if (SEEDED_MAX_CUP_NOTE_ID.get() == null) {
            Long maxId = jdbcTemplate.queryForObject("SELECT COALESCE(MAX(id), 0) FROM cup_notes", Long.class);
            SEEDED_MAX_CUP_NOTE_ID.compareAndSet(null, maxId != null ? maxId : 0L);
        }
    }

    private void cleanUpDatabase() {
        ContainerDatabaseCleanupPolicy.cleanUpInSingleConnection(jdbcTemplate, SEEDED_MAX_CUP_NOTE_ID.get());
    }

    private void cleanUpRedis() {
        if (redisConnectionFactory == null) {
            return;
        }
        try (RedisConnection connection = redisConnectionFactory.getConnection()) {
            connection.serverCommands().flushAll();
        }
    }
}
