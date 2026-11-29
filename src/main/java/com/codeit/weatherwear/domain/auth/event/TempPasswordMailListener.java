package com.codeit.weatherwear.domain.auth.event;

import com.codeit.weatherwear.domain.auth.service.EmailService;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 임시 비밀번호 메일 발송 리스너.
 *
 * <ul>
 *   <li>AFTER_COMMIT: 트랜잭션이 커밋된 뒤에만 실행된다. 롤백되면 이벤트는 버려지고 메일은 나가지 않는다.</li>
 *   <li>@Async("mailExecutor"): 커밋 후 메일 발송(SMTP 왕복)을 요청 스레드가 기다리지 않도록 메일 전용 풀에서 실행한다.
 *       메일 서버가 느려져도 알림 등 다른 비동기 작업이 쓰는 eventExecutor를 점유하지 않는다.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class TempPasswordMailListener {

  private final EmailService emailService;

  // 메일은 알림·SSE와 같은 eventExecutor가 아닌 전용 풀(mailExecutor)에서 보낸다 (4단계: 벌크헤드)
  @Async("mailExecutor")
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void handle(TempPasswordIssuedEvent event) {
    emailService.sendTempPasswordEmail(event.email(), event.tempPassword());
  }
}
