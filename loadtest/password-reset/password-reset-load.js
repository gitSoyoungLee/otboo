// 비밀번호 초기화 + 알림(팔로우) 동시 부하 시나리오
//
//  (a) reset  : 비밀번호 초기화 요청을 초당 RESET_RATE건 (느린 메일 서버로 메일 발송이 쌓이게 함)
//  (b) follow : 팔로우 요청을 초당 FOLLOW_RATE건 (알림 생성 경로: AFTER_COMMIT → Kafka → 리스너, 모두 eventExecutor 사용)
//
// 알림 지연(팔로우 → 알림 저장)은 실행 후 DB에서 created_at 차이로 계산한다 (run_password_load.py).
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { Trend, Rate } from 'k6/metrics';
import encoding from 'k6/encoding';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const DURATION = __ENV.DURATION || '3m';
const RESET_RATE = parseInt(__ENV.RESET_RATE || '5');
const FOLLOW_RATE = parseInt(__ENV.FOLLOW_RATE || '1');
const USER_COUNT = parseInt(__ENV.USER_COUNT || '300');
const FOLLOWER_OFFSET = parseInt(__ENV.FOLLOWER_OFFSET || '0');
// 실행기가 만든 팔로워 id 목록 (각 팔로워는 대상 사용자를 한 번만 팔로우)
const FOLLOWER_IDS = JSON.parse(open(__ENV.IDS_FILE || './follower-ids.json'));

const resetDuration = new Trend('reset_duration', true);
const resetErrors = new Rate('reset_errors');
const followDuration = new Trend('follow_duration', true);
const followErrors = new Rate('follow_errors');

export const options = {
  scenarios: {
    reset: {
      executor: 'constant-arrival-rate', rate: RESET_RATE, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 20, maxVUs: 200, exec: 'reset',
    },
    follow: {
      executor: 'constant-arrival-rate', rate: FOLLOW_RATE, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 5, maxVUs: 50, exec: 'follow',
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '300s',
};

function signIn(email, password) {
  const res = http.post(`${BASE}/api/auth/sign-in`, JSON.stringify({ email, password }),
    { headers: { 'Content-Type': 'application/json' } });
  if (res.status !== 200) throw new Error(`sign-in failed ${email}: ${res.status}`);
  return JSON.parse(res.body);
}

const userId = (token) => JSON.parse(encoding.b64decode(token.split('.')[1], 'rawurl', 's')).userId;

export function setup() {
  const xsrf = http.get(`${BASE}/api/auth/csrf-token`).cookies['XSRF-TOKEN'][0].value;
  const targetToken = signIn('notify-target@example.test', 'Target!2345');
  return { xsrf, targetToken, targetId: userId(targetToken) };
}

export function reset(data) {
  const i = exec.scenario.iterationInTest % USER_COUNT;
  const res = http.post(`${BASE}/api/auth/reset-password`,
    JSON.stringify({ email: `pwload-${i}@example.test` }), {
      headers: {
        'Content-Type': 'application/json',
        'X-XSRF-TOKEN': data.xsrf,
        Cookie: `XSRF-TOKEN=${data.xsrf}`,
      },
      timeout: '60s',
      tags: { name: 'reset' },
    });
  const ok = check(res, { 'reset 204': (r) => r.status === 204 });
  resetDuration.add(res.timings.duration);
  resetErrors.add(!ok);
}

export function follow(data) {
  const i = FOLLOWER_OFFSET + exec.scenario.iterationInTest;
  const followerId = FOLLOWER_IDS[i % FOLLOWER_IDS.length];
  const res = http.post(`${BASE}/api/follows`,
    JSON.stringify({ followeeId: data.targetId, followerId }), {
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${data.targetToken}`,
        'X-XSRF-TOKEN': data.xsrf,
        Cookie: `XSRF-TOKEN=${data.xsrf}`,
      },
      timeout: '60s',
      tags: { name: 'follow' },
    });
  const ok = check(res, { 'follow 201': (r) => r.status === 201 });
  followDuration.add(res.timings.duration);
  followErrors.add(!ok);
}

export function handleSummary(data) {
  const out = {};
  if (__ENV.SUMMARY) out[__ENV.SUMMARY] = JSON.stringify(data, null, 2);
  return out;
}
