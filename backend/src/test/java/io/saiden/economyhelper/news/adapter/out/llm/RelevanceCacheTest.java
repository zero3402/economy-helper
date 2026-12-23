package io.saiden.economyhelper.news.adapter.out.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.saiden.economyhelper.config.CacheConfig;
import io.saiden.economyhelper.config.CacheNames;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import io.saiden.economyhelper.testsupport.TestProperties;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheManager.RedisCacheManagerBuilder;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** 진짜 Redis로 왕복·수명·키 모양을 본다 — 파이프라인은 가짜로는 확인할 수 없다. */
@Testcontainers
class RelevanceCacheTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static final EconomyHelperProperties PROPERTIES =
            TestProperties.builder().cacheTtl(TestProperties.everyTtl(Duration.ofDays(7))).build();

    private static LettuceConnectionFactory connections;
    private static StringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        connections = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connections.afterPropertiesSet();
        connections.start();
        redis = new StringRedisTemplate(connections);
    }

    @AfterAll
    static void disconnect() {
        connections.destroy();
    }

    @Test
    @DisplayName("담은 점수를 그대로 읽고, 없는 키는 빠지며, 수명이 붙는다")
    void roundTripsWithTtl() {
        RelevanceCache cache = new RelevanceCache(redis, PROPERTIES);

        cache.putAll(Map.of("finance|a", 0.9, "finance|b", 0.0));

        assertThat(cache.findAll(List.of("finance|a", "finance|없음", "finance|b")))
                .containsOnly(Map.entry("finance|a", 0.9), Map.entry("finance|b", 0.0));
        assertThat(redis.getExpire("relevance-v2::finance|a", TimeUnit.HOURS))
                .as("수명이 없으면 영영 남는다").isBetween(167L, 168L);
    }

    @Test
    @DisplayName("Redis가 죽으면 전부 미스이고 쓰기는 건너뛴다 — 던지면 브리핑이 멈춘다")
    void survivesADeadRedis() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory("127.0.0.1", 1);
        dead.afterPropertiesSet();
        dead.start();
        try {
            RelevanceCache cache = new RelevanceCache(new StringRedisTemplate(dead), PROPERTIES);

            assertThat(cache.findAll(List.of("finance|a"))).isEmpty();
            assertThatCode(() -> cache.putAll(Map.of("finance|a", 0.9))).doesNotThrowAnyException();
        } finally {
            dead.destroy();
        }
    }

    @Test
    @DisplayName("이름으로 비우는 캐시 엔드포인트가 이 값도 지운다 — 키나 값의 모양이 갈리면 조용히 안 지워진다")
    void sharesItsShapeWithTheRegisteredCache() {
        RelevanceCache cache = new RelevanceCache(redis, PROPERTIES);
        RedisCacheManagerBuilder builder = RedisCacheManager.builder(connections);
        new CacheConfig().cacheCustomizer(PROPERTIES).customize(builder);
        RedisCacheManager manager = builder.build();
        manager.afterPropertiesSet();
        Cache registered = manager.getCache(CacheNames.RELEVANCE);
        cache.putAll(Map.of("search|금리|c", 0.4));

        assertThat(registered.get("search|금리|c", Double.class)).isEqualTo(0.4);
        registered.evictIfPresent("search|금리|c");   // evict는 지워질 때까지 기다리지 않는다

        assertThat(cache.findAll(List.of("search|금리|c"))).isEmpty();
    }
}
