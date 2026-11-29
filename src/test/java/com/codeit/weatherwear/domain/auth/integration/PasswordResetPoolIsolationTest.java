package com.codeit.weatherwear.domain.auth.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.codeit.weatherwear.domain.auth.dto.ResetPasswordRequest;
import com.codeit.weatherwear.domain.auth.service.AuthService;
import com.codeit.weatherwear.domain.auth.service.EmailService;
import com.codeit.weatherwear.domain.user.entity.Role;
import com.codeit.weatherwear.domain.user.entity.User;
import com.codeit.weatherwear.domain.user.repository.UserRepository;
import com.codeit.weatherwear.global.config.ContainerInitializer;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 장애 3(4단계): 메일 서버가 느려지거나 막혔을 때 메일 작업이 공유 스레드풀(eventExecutor)을 채워
 * 비밀번호 초기화 요청이 실패하고, 같은 풀을 쓰는 알림·SSE·Kafka 처리까지 밀리는지 검증한다.
 */
@SpringBootTest
@ActiveProfiles("test-security")
@ContextConfiguration(initializers = ContainerInitializer.class)
@TestPropertySource(properties = {
    // 이 테스트는 스레드풀 동작만 보므로 요청 횟수 제한은 사실상 끈다
    "resetpassword.rate-limit.email.max-requests=100000",
    "resetpassword.rate-limit.ip.max-requests=100000"
})
class PasswordResetPoolIsolationTest {

  private static final String EMAIL = "pool-target@mail.com";
  // eventExecutor 수용량(최대 스레드 4 + 대기열 100)보다 많은 요청
  private static final int REQUESTS = 120;

  // 메일 서버가 막힌 상황: 메일 발송이 release 될 때까지 끝나지 않는다
  private final CountDownLatch release = new CountDownLatch(1);

  @MockitoBean
  private EmailService emailService;

  @Autowired
  private AuthService authService;
  @Autowired
  private UserRepository userRepository;
  @Autowired
  private PasswordEncoder passwordEncoder;
  @Autowired
  private MeterRegistry meterRegistry;
  @Autowired
  private StringRedisTemplate redisTemplate;

  @BeforeEach
  void setUp() {
    redisTemplate.getConnectionFactory().getConnection().serverCommands().flushDb();
    userRepository.save(User.builder()
        .email(EMAIL)
        .password(passwordEncoder.encode("original-password1!"))
        .name("pool-target")
        .role(Role.USER)
        .build());
    doAnswer(invocation -> {
      release.await(60, TimeUnit.SECONDS);
      return null;
    }).when(emailService).sendTempPasswordEmail(any(), any());
  }

  @AfterEach
  void tearDown() {
    release.countDown();
    userRepository.deleteAll();
  }

  @Test
  @DisplayName("[장애3] 메일 서버가 막혀도 비밀번호 초기화 요청은 실패하지 않고, 알림 등이 함께 쓰는 eventExecutor는 메일 작업으로 차지 않는다")
  void blockedMailShouldNotFailResetOrFillSharedPool() {
    List<String> failures = new ArrayList<>();
    for (int i = 0; i < REQUESTS; i++) {
      try {
        authService.resetPassword(new ResetPasswordRequest(EMAIL), "pool-test");
      } catch (Exception e) {
        failures.add(i + ": " + e.getClass().getSimpleName());
      }
    }

    double eventQueued = meterRegistry.get("executor.queued").tag("name", "eventExecutor")
        .gauge().value();

    assertThat(failures).as("초기화 요청 실패 (요청 %d건 중)", REQUESTS).isEmpty();
    assertThat(eventQueued).as("알림 등이 함께 쓰는 eventExecutor 대기열에 쌓인 작업 수").isZero();
  }
}
