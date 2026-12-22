package io.saiden.economyhelper.config;

import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.redis.spring.RedisLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 정기 발송 스케줄과 분산 락.
 *
 * <p>인스턴스가 둘 이상이면 필요하다 — 스케줄러는 모든 인스턴스에서 같은 시각에 깨어난다. 락이 없으면 구독자는 같은 뉴스를 두 번 받는다.
 *
 * <p>{@code defaultLockAtMostFor}는 <b>인스턴스가 락을 쥔 채 죽었을 때</b>의 안전장치다.
 * 이 시간이 지나면 락이 강제로 풀린다. 잡의 최악 실행 시간(피드 수집 + 번역 + KIS 간격 대기)보다
 * 넉넉히 길어야 한다. 반대쪽 걱정은 없다 — 슬롯 키에 날짜가 들어 있어({@code DigestSlot})
 * 내일 키는 애초에 다른 키다. 그래서 이력이 오래 남아도 다음 발송을 막지 못한다.
 */
@Configuration
@EnableScheduling
@EnableSchedulerLock(defaultLockAtMostFor = "PT20M")
public class SchedulingConfig {

    /**
     * 가상 스레드를 켜면 Boot가 고르는 {@code SimpleAsyncTaskScheduler}를 대신한다. 그쪽은 도는 작업을 빈 파괴 때에야
     * 기다리는데, Redis 연결은 그보다 먼저 닫혀 잡이 슬롯도 락도 되돌리지 못한다. 이 스케줄러는 lifecycle 단계에서
     * 기다려 Redis가 살아 있는 동안 잡이 끝난다({@code SchedulerShutdownTest}).
     *
     * <p>⚠️ {@code spring.task.scheduling.shutdown.await-termination}을 켜지 않는다 — 켜면 이 스케줄러도 대기를
     * 빈 파괴 때로 미뤄 같은 문제가 돌아온다.
     */
    @Bean
    ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder) {
        return builder.build();
    }

    @Bean
    LockProvider lockProvider(RedisConnectionFactory connectionFactory) {
        return new RedisLockProvider.Builder(connectionFactory)
                .environment("economy-helper")
                .build();
    }
}
