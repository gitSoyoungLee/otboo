// 이미지 업로드 부하 실험 k6 시나리오
//
// 두 시나리오를 동시에 돌린다.
//  (a) upload : 동시 업로드 사용자 UPLOAD_VUS명이 쉬지 않고 의상 등록(이미지 포함)을 반복
//  (b) read   : 업로드와 무관한 의상 목록 조회를 초당 READ_RATE건 일정하게 호출
//
// 실행 예) k6 run -e UPLOAD_VUS=4 -e DURATION=3m -e SUMMARY=out.json loadtest/image-upload.js
import http from 'k6/http';
import { check } from 'k6';
import { Trend, Rate, Counter } from 'k6/metrics';
import encoding from 'k6/encoding';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const UPLOAD_VUS = parseInt(__ENV.UPLOAD_VUS || '1');
const DURATION = __ENV.DURATION || '3m';
const READ_RATE = parseInt(__ENV.READ_RATE || '10');

const UPLOADER = { email: 'loadtest01@example.test', password: 'LoadTest!2345' };
const READER = { email: 'reader01@example.test', password: 'Reader!2345' };

const images = [
  open('./images/photo_1.jpg', 'b'),
  open('./images/photo_2.jpg', 'b'),
  open('./images/photo_3.jpg', 'b'),
];

const uploadDuration = new Trend('upload_duration', true);
const uploadErrors = new Rate('upload_errors');
const uploadCount = new Counter('upload_count');
const readDuration = new Trend('read_duration', true);
const readErrors = new Rate('read_errors');

export const options = {
  scenarios: {
    upload: { executor: 'constant-vus', vus: UPLOAD_VUS, duration: DURATION, exec: 'upload' },
    read: {
      executor: 'constant-arrival-rate', rate: READ_RATE, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 20, maxVUs: 200, exec: 'read',
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '120s',
};

function signIn(user) {
  const res = http.post(`${BASE}/api/auth/sign-in`, JSON.stringify(user),
    { headers: { 'Content-Type': 'application/json' } });
  if (res.status !== 200) throw new Error(`sign-in failed ${user.email}: ${res.status}`);
  return JSON.parse(res.body);
}

function userIdFromJwt(token) {
  // JWT payload(base64url)에서 userId 추출
  return JSON.parse(encoding.b64decode(token.split('.')[1], 'rawurl', 's')).userId;
}

export function setup() {
  const csrf = http.get(`${BASE}/api/auth/csrf-token`);
  const xsrf = csrf.cookies['XSRF-TOKEN'][0].value;
  const upToken = signIn(UPLOADER);
  const readToken = signIn(READER);
  return {
    xsrf,
    upToken,
    uploaderId: userIdFromJwt(upToken),
    readToken,
    readerId: userIdFromJwt(readToken),
  };
}

export function upload(data) {
  const request = JSON.stringify({
    ownerId: data.uploaderId, name: `load-${__VU}-${__ITER}`, type: 'TOP', attributes: [],
  });
  const body = {
    request: http.file(request, 'request.json', 'application/json'),
    image: http.file(images[(__VU + __ITER) % images.length], 'photo.jpg', 'image/jpeg'),
  };
  const res = http.post(`${BASE}/api/clothes`, body, {
    headers: {
      Authorization: `Bearer ${data.upToken}`,
      'X-XSRF-TOKEN': data.xsrf,
      Cookie: `XSRF-TOKEN=${data.xsrf}`,
    },
    timeout: '60s',
    tags: { name: 'upload' },
  });
  const ok = check(res, { 'upload 201': (r) => r.status === 201 });
  uploadDuration.add(res.timings.duration);
  uploadErrors.add(!ok);
  uploadCount.add(1);
}

export function read(data) {
  const res = http.get(`${BASE}/api/clothes?ownerId=${data.readerId}&limit=10`, {
    headers: { Authorization: `Bearer ${data.readToken}` },
    timeout: '60s',
    tags: { name: 'read' },
  });
  const ok = check(res, { 'read 200': (r) => r.status === 200 });
  readDuration.add(res.timings.duration);
  readErrors.add(!ok);
}

export function handleSummary(data) {
  const out = {};
  if (__ENV.SUMMARY) out[__ENV.SUMMARY] = JSON.stringify(data, null, 2);
  return out;
}
