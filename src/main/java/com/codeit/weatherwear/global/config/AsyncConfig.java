package com.codeit.weatherwear.global.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.task.DelegatingSecurityContextAsyncTaskExecutor;

@Configuration
@EnableAsync
public class AsyncConfig {

  @Bean(name = "eventExecutor")
  public AsyncTaskExecutor eventExecutor(MeterRegistry meterRegistry) {
    ThreadPoolTaskExecutor delegate = new ThreadPoolTaskExecutor();
    delegate.setCorePoolSize(2);
    delegate.setMaxPoolSize(4);
    delegate.setQueueCapacity(100);
    delegate.setThreadNamePrefix("event-");
    delegate.initialize();
    // 계측: Security 래퍼로 감싸면 Actuator가 executor 지표를 자동 등록하지 못하므로 직접 등록한다.
    // (executor.queued, executor.active, executor.pool.size, executor.completed 등. 동작에는 영향 없음)
    new ExecutorServiceMetrics(delegate.getThreadPoolExecutor(), "eventExecutor", Tags.empty())
        .bindTo(meterRegistry);
    return new DelegatingSecurityContextAsyncTaskExecutor(delegate);
  }

}
