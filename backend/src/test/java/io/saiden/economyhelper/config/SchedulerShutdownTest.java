package io.saiden.economyhelper.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** 종료 설정이 스케줄러에 <b>실제로 닿는지</b> 본다 — 설정 키가 틀리면 조용히 안 기다린다. */
class SchedulerShutdownTest {

    @Test
    @DisplayName("종료는 돌고 있는 발송을 기다린다 — 안 기다리면 슬롯만 잡힌 채 그날 브리핑이 사라진다")
    void waitsForTheRunningJob() {
        AtomicBoolean finishedBeforeClose = new AtomicBoolean();
        AtomicBoolean redisWasUp = new AtomicBoolean();

        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(SchedulingConfig.class, SlowJob.class)
                .withBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class))
                .withBean(FakeRedis.class)
                .run(context -> {
                    SlowJob job = context.getBean(SlowJob.class);
                    assertThat(job.started.await(5, TimeUnit.SECONDS)).isTrue();
                    context.getSourceApplicationContext().close();
                    finishedBeforeClose.set(job.finished.get());
                    redisWasUp.set(job.redisWasUp.get());
                });

        assertThat(finishedBeforeClose).isTrue();
        assertThat(redisWasUp).as("Redis가 먼저 닫히면 슬롯을 되돌리지도 락을 풀지도 못한다").isTrue();
    }

    /** 실제 Redis 연결 팩토리와 같은 순서(phase 0)로 닫힌다. */
    static class FakeRedis implements SmartLifecycle {

        private volatile boolean running;

        @Override
        public void start() {
            running = true;
        }

        @Override
        public void stop() {
            running = false;
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public int getPhase() {
            return 0;
        }
    }

    @Configuration
    @EnableScheduling
    static class SlowJob {

        final CountDownLatch started = new CountDownLatch(1);
        final AtomicBoolean finished = new AtomicBoolean();
        final AtomicBoolean redisWasUp = new AtomicBoolean();
        private final FakeRedis redis;

        SlowJob(FakeRedis redis) {
            this.redis = redis;
        }

        // 실제 잡과 같은 cron이어야 한다 — fixedDelay는 다른 스레드에서 돌아 설정이 없어도 기다린다
        @Scheduled(cron = "* * * * * *")
        void run() throws InterruptedException {
            started.countDown();
            Thread.sleep(300);
            redisWasUp.set(redis.isRunning());
            finished.set(true);
        }
    }
}
