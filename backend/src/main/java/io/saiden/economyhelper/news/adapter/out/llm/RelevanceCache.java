package io.saiden.economyhelper.news.adapter.out.llm;

import io.saiden.economyhelper.config.CacheNames;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import io.saiden.economyhelper.shared.support.FailureReason;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 기사 관련도 캐시 — <b>후보 전체를 Redis 왕복 한 번에 읽고, 한 번에 쓴다.</b>
 *
 * <p>{@code CacheManager}는 키를 하나씩만 다뤄 후보 87건이면 왕복도 로그도 87번이었다(2026-12-22 실측).
 * 키와 값의 모양은 {@code CacheConfig}에 등록한 {@link CacheNames#RELEVANCE}와 같게 둔다 —
 * 그래야 이름으로 비우는 {@code CacheEvictEndpoint}가 이 값도 지운다.
 *
 * <p>Redis가 죽어도 채점은 된다. 못 읽으면 전부 미스로, 못 쓰면 건너뛰기로 본다.
 */
@Component
class RelevanceCache {

    private static final Logger log = LoggerFactory.getLogger(RelevanceCache.class);

    private static final String PREFIX = CacheNames.RELEVANCE + "::";

    private final StringRedisTemplate redis;
    private final Duration ttl;

    RelevanceCache(StringRedisTemplate redis, EconomyHelperProperties properties) {
        this.redis = redis;
        this.ttl = properties.cacheTtl().relevance();
    }

    /** @return 있는 키만 담는다 */
    Map<String, Double> findAll(List<String> keys) {
        try {
            List<String> values = redis.opsForValue().multiGet(keys.stream().map(PREFIX::concat).toList());
            Map<String, Double> found = new HashMap<>();
            for (int i = 0; i < keys.size(); i++) {
                if (values.get(i) != null) {
                    found.put(keys.get(i), Double.valueOf(values.get(i)));
                }
            }
            return found;
        } catch (RuntimeException e) {
            log.warn("[cache] {} 읽기 실패 — 다시 채점합니다: {}", CacheNames.RELEVANCE, FailureReason.of(e));
            return Map.of();
        }
    }

    void putAll(Map<String, Double> scores) {
        try {
            redis.executePipelined((RedisCallback<Object>) connection -> {
                scores.forEach((key, score) -> connection.stringCommands().setEx(
                        (PREFIX + key).getBytes(StandardCharsets.UTF_8), ttl.toSeconds(),
                        score.toString().getBytes(StandardCharsets.UTF_8)));
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("[cache] {} 쓰기 실패 — 담지 않습니다: {}", CacheNames.RELEVANCE, FailureReason.of(e));
        }
    }
}
