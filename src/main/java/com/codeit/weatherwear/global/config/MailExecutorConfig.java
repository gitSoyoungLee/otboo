package com.codeit.weatherwear.global.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 메일 발송 전용 스레드풀 (벌크헤드).
 *
 * <p>기존에는 메일 발송이 알림·SSE·Kafka 리스너와 같은 eventExecutor를 함께 썼다. 메일 서버가 느려지면
 * 메일 작업이 공유 풀을 점유해 알림까지 밀리거나 거절됐다(4단계 측정). 메일을 별도 풀로 격리해
 * 메일 쪽 문제가 다른 기능으로 번지지 않게 한다.
 *
 * <ul>
 *   <li>core = max: ThreadPoolExecutor는 대기열이 꽉 찬 뒤에야 max까지 스레드를 늘리므로,
 *       크기를 고정해 동작을 예측 가능하게 한다.</li>
 *   <li>대기열 상한: 무한정 쌓이면 메모리와 대기 시간이 끝없이 늘어난다.</li>
 *   <li>꽉 차면 버리고(로그 + 지표) 요청은 정상 응답: 메일은 AFTER_COMMIT 이후에 제출되므로 여기서 예외를 던지면
 *       DB는 이미 커밋됐는데 사용자는 500을 받는다. 기존 비밀번호가 유지되므로(A안) 메일 유실의 피해는
 *       "다시 요청하면 되는 것"으로 한정된다.</li>
 * </ul>
 */
@Slf4j
@Configuration
public class MailExecutorConfig {

  @Bean(name = "mailExecutor")
  public ThreadPoolTaskExecutor mailExecutor(MeterRegistry meterRegistry,
      @Value("${mail.executor.pool-size:4}") int poolSize,
      @Value("${mail.executor.queue-capacity:100}") int queueCapacity) {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(poolSize);
    executor.setMaxPoolSize(poolSize);
    executor.setQueueCapacity(queueCapacity);
    executor.setThreadNamePrefix("mail-");
    executor.setRejectedExecutionHandler(new DropAndRecordPolicy(
        Counter.builder("mail.executor.rejected")
            .description("대기열이 가득 차 버려진 메일 발송 작업 수")
            .register(meterRegistry)));
    // 종료 시 대기 중인 메일을 최대한 보내고 끝낸다
    executor.setWaitForTasksToCompleteOnShutdown(true);
    executor.setAwaitTerminationSeconds(10);
    executor.initialize();
    new ExecutorServiceMetrics(executor.getThreadPoolExecutor(), "mailExecutor", Tags.empty())
        .bindTo(meterRegistry);
    return executor;
  }

  /** 대기열이 꽉 차면 작업을 버리되, 로그와 지표로 반드시 남긴다. */
  static class DropAndRecordPolicy implements RejectedExecutionHandler {

    private final Counter rejected;

    DropAndRecordPolicy(Counter rejected) {
      this.rejected = rejected;
    }

    @Override
    public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
      rejected.increment();
      log.error("[Mail Rejected] mail executor queue is full. queued={}, active={}, poolSize={}",
          executor.getQueue().size(), executor.getActiveCount(), executor.getPoolSize());
    }
  }
}
