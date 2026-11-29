package com.codeit.weatherwear.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 메일 전용 풀의 상한(스레드 수, 대기열 크기)과 꽉 찼을 때의 처리 방식을 검증한다.
 */
class MailExecutorConfigTest {

  private static final int POOL_SIZE = 2;
  private static final int QUEUE_CAPACITY = 3;
  private static final int OVERFLOW = 5;

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final CountDownLatch release = new CountDownLatch(1);
  private ThreadPoolTaskExecutor executor;

  @AfterEach
  void tearDown() {
    release.countDown();
    if (executor != null) {
      executor.shutdown();
    }
  }

  @Test
  @DisplayName("메일 서버가 막혀 작업이 끝나지 않아도, 스레드와 대기열은 상한을 넘지 않고 초과분은 예외 없이 버려지며 기록된다")
  void queueShouldNeverExceedCapacity() {
    executor = new MailExecutorConfig().mailExecutor(registry, POOL_SIZE, QUEUE_CAPACITY);
    Runnable blockedMail = () -> {
      try {
        release.await(10, TimeUnit.SECONDS); // 느린(막힌) 메일 서버
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    };

    // when: 처리 가능량(스레드 + 대기열)보다 OVERFLOW개 많은 작업 제출
    int total = POOL_SIZE + QUEUE_CAPACITY + OVERFLOW;
    for (int i = 0; i < total; i++) {
      // 꽉 찼을 때 호출한 쪽(커밋 이후 리스너 제출 지점)으로 예외가 전파되면 안 된다
      assertThatCode(() -> executor.execute(blockedMail)).doesNotThrowAnyException();
    }

    // then
    await().atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(executor.getActiveCount()).isEqualTo(POOL_SIZE));
    assertThat(executor.getPoolSize()).isLessThanOrEqualTo(POOL_SIZE);
    assertThat(executor.getThreadPoolExecutor().getQueue().size()).isEqualTo(QUEUE_CAPACITY);
    assertThat(registry.get("mail.executor.rejected").counter().count()).isEqualTo(OVERFLOW);
  }
}
