# 비밀번호 초기화 장애 재현·개선 자료

- `cover-letter-material.md` : 자기소개서 재료 (사실 자료)
- `interview-questions.md` : 예상 면접 질문 8개 (본인 답변 미작성)
- `decision-log.md` : [결정] 지점에서 본인이 고른 것과 발언 원문, git blame으로 확인한 작성자 정보
- `evidence/` : 테스트 실행 증거 (번호 순서 = 진행 순서)

| 번호 | 내용 | 결과 |
|---|---|---|
| 00 | 장애 1 첫 재현 시도 | **거짓 통과** (첫 메일 발송 지연 > 3초 관찰 시간) |
| 01 | 장애 1 재현 (워밍업 추가) | 실패: 롤백됐는데 메일 1통 수신 |
| 02 | 장애 1 수정 후 (AFTER_COMMIT) | 통과 |
| 03 | 장애 2-1·2-2·2-3 재현 | 3개 모두 실패 |
| 04 | 2-2 메일 실패 로그 수정 후 | 2-2만 통과 (2-1·2-3은 [결정] 전) |
| 05 | 요청 횟수 제한 재현 | 2개 모두 실패 |
| 06 | A + C 구현 후 | 인증·보안 테스트 24개 모두 통과 |
| 07 | 장애 3 (공유 풀 포화) 재현 | 실패: 초기화는 성공했지만 공유 풀 대기열 100 가득 참 |
| 08 | 메일 전용 풀 분리 후 | 인증·보안 테스트 34개 모두 통과 |

각 번호마다 `.png`(리포트 캡처), `.txt`(Gradle 실행 로그), `.xml`(JUnit 결과와 앱 로그), `-report-*/`(Gradle HTML 리포트)가 있다.
## 부하 측정 (`load-test/`)

느린 가짜 메일 서버(응답 2초)를 띄우고 k6로 비밀번호 초기화 초당 5건 + 팔로우 초당 1건을 3분간 보냈다. 개선 전후 각 3회.
횟수 제한은 측정을 위해 일부러 풀었다(실제 사용자 트래픽이 아닌 극단적 가정 부하).

| 지표 | 개선 전 (3회) | 개선 후 (3회) |
|---|---|---|
| 팔로우 알림 유실 (181건 중) | 110~115건 (약 62%) | 0건 |
| 알림 지연 평균 | 66,401~70,071ms | 11.1~19.9ms |
| 알림 지연 p95 | 87,590~91,270ms | 16.7~42.2ms |
| 공유 풀(eventExecutor) 대기열 최대 | 100 (가득 참) | 0 |
| 초기화 API 실패율 | 0% | 0% |
| 초기화 API p95 | 266~300ms | 140~210ms |
| 수신된 메일 | 290~313통 | 303~325통 |
| 버려진 메일 | 집계 불가 (예외가 삼켜짐) | 517~518통 (모두 로그·지표에 기록) |

- 원자료: `load-test/before|after/results.jsonl`, `run.log`, 반복별 앱 로그
- 한계: 메일 처리량(4스레드 × 2초 = 초당 약 2통)은 그대로다. 개선은 "유실을 알림 기능으로 번지지 않게, 그리고 보이게" 한 것이다. `mailExecutor` 대기열 지표는 측정 중 NaN으로 수집되지 않아 대기열 상한은 `MailExecutorConfigTest`로만 확인했다.

로컬 환경(i7-1165G7, RAM 15.7GB, Windows 11, JDK 17.0.10, Docker Desktop + Testcontainers)에서 실행했다.

## 테스트 다시 돌리기

dev 브랜치의 `S3ImageStorageTest`는 이미지 리팩토링 이후 컴파일되지 않는다(이미지 작업 범위라 수정하지 않음).
인증 테스트만 돌릴 때는 아래 init 스크립트로 이 파일을 제외한다.

```groovy
// exclude-broken-s3-test.gradle (저장소 밖에 두고 사용)
allprojects {
    plugins.withId('java') {
        sourceSets.test.java.exclude '**/global/s3/S3ImageStorageTest.java'
    }
}
```

```
./gradlew -I <경로>/exclude-broken-s3-test.gradle test --tests "com.codeit.weatherwear.domain.auth.*" --tests "com.codeit.weatherwear.domain.security.*"
```

Docker가 실행 중이어야 한다(Postgres, Kafka, Redis 컨테이너 사용).
