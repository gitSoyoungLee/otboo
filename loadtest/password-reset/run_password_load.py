"""
비밀번호 초기화 공유 풀 포화 실험 실행기.

반복(rep)마다:
  1) 느린 가짜 SMTP 서버(지연 --smtp-delay 초)와 앱을 새로 띄운다
  2) 가벼운 부하로 30초 워밍업 → 비동기 대기열이 빌 때까지 대기 → 팔로우/알림 데이터 정리
  3) 본 부하(초기화 RESET_RATE/s + 팔로우 FOLLOW_RATE/s)를 --measure 동안 실행, 2초 간격 지표 수집
  4) 대기열이 다 빠질 때까지 기다린 뒤 DB에서 "팔로우 → 알림 저장" 지연을 계산

주의: 요청 횟수 제한(C안)은 이 실험에서 풀 동작만 보기 위해 매우 크게 완화한다.

사용법: python -I loadtest/password-reset/run_password_load.py --label before --reps 3
"""
import argparse
import csv
import json
import os
import re
import statistics
import subprocess
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
JAR = os.path.join(ROOT, 'build', 'libs', 'weatherwear-0.0.1-SNAPSHOT.jar')
K6 = r'C:\Program Files\k6\k6.exe'
BASE = 'http://localhost:8080'
SMTP_PORT = 2525
USER_COUNT = 400
TARGET = ('notify-target@example.test', 'Target!2345', 'notify-target')

JVM_OPTS = ['-Xmx384m', '-Xms256m']
APP_ARGS = [
    '--spring.profiles.active=local',
    f'--spring.mail.host=127.0.0.1', f'--spring.mail.port={SMTP_PORT}',
    '--spring.mail.username=', '--spring.mail.password=',
    '--spring.mail.properties.mail.smtp.auth=false',
    '--spring.mail.properties.mail.smtp.starttls.enable=false',
    '--resetpassword.rate-limit.email.max-requests=100000000',
    '--resetpassword.rate-limit.ip.max-requests=100000000',
    '--management.endpoints.web.exposure.include=health,metrics',
    '--logging.level.com.codeit.weatherwear=info', '--logging.level.org.hibernate.SQL=info',
]
APP_ENV = {
    'SPRING_DATASOURCE_USERNAME': 'otboo',
    'SPRING_DATASOURCE_URL': 'jdbc:postgresql://localhost:15432/otboo',
}

EXECUTORS = ['eventExecutor', 'mailExecutor']
METRICS = [('heap_used', 'jvm.memory.used?tag=area:heap', 'VALUE'),
           ('process_cpu', 'process.cpu.usage', 'VALUE')]
for ex in EXECUTORS:
    METRICS += [(f'{ex}_queued', f'executor.queued?tag=name:{ex}', 'VALUE'),
                (f'{ex}_active', f'executor.active?tag=name:{ex}', 'VALUE'),
                (f'{ex}_pool', f'executor.pool.size?tag=name:{ex}', 'VALUE'),
                (f'{ex}_completed', f'executor.completed?tag=name:{ex}', 'COUNT')]


def psql(sql):
    out = subprocess.run(['docker', 'exec', 'otboo-db', 'psql', '-U', 'otboo', '-d', 'otboo', '-tAc', sql],
                         capture_output=True, text=True, encoding='utf-8')
    if out.returncode != 0:
        raise RuntimeError(out.stderr)
    return out.stdout.strip()


def metric(path, stat):
    try:
        with urllib.request.urlopen(f'{BASE}/actuator/metrics/{path}', timeout=3) as r:
            for m in json.loads(r.read())['measurements']:
                if m['statistic'] == stat:
                    try:
                        return float(m['value'])
                    except (TypeError, ValueError):
                        print(f'[metric] non-numeric {path} {stat}: {m["value"]!r}', flush=True)
                        return None
    except Exception:
        return None


def sample():
    with ThreadPoolExecutor(len(METRICS)) as ex:
        return dict(zip([m[0] for m in METRICS], ex.map(lambda m: metric(m[1], m[2]), METRICS)))


def sampler(path, stop_evt):
    with open(path, 'w', newline='') as f:
        w = csv.writer(f)
        w.writerow(['t'] + [m[0] for m in METRICS])
        while not stop_evt.is_set():
            t = round(time.time(), 1)
            s = sample()
            w.writerow([t] + [s[m[0]] for m in METRICS])
            f.flush()
            stop_evt.wait(2)


def post_json(url, body):
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method='POST',
                                 headers={'Content-Type': 'application/json'})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return e.code


def ensure_users(ids_file):
    have = int(psql("select count(*) from users where email like 'pwload-%@example.test'"))
    if have < USER_COUNT:
        with ThreadPoolExecutor(8) as ex:
            list(ex.map(lambda i: post_json(f'{BASE}/api/users', {
                'name': f'pwload-{i}', 'email': f'pwload-{i}@example.test', 'password': 'PwLoad!2345'}),
                range(USER_COUNT)))
    post_json(f'{BASE}/api/users', {'name': TARGET[2], 'email': TARGET[0], 'password': TARGET[1]})
    rows = psql("select id, email from users where email like 'pwload-%@example.test'").splitlines()
    by_idx = {int(re.search(r'pwload-(\d+)@', r).group(1)): r.split('|')[0] for r in rows}
    json.dump([by_idx[i] for i in range(USER_COUNT)], open(ids_file, 'w'))


def clean_follow_data():
    tid = psql(f"select id from users where email='{TARGET[0]}'")
    psql(f"delete from notifications where receiver_id='{tid}'")
    psql(f"delete from follows where followee_id='{tid}'")
    return tid


def wait_drain(max_s=300):
    """비동기 풀의 대기열·실행 중 작업이 모두 0이 될 때까지 대기 (연속 2회)."""
    zero = 0
    t0 = time.time()
    while time.time() - t0 < max_s:
        s = sample()
        busy = sum((s.get(f'{ex}_queued') or 0) + (s.get(f'{ex}_active') or 0) for ex in EXECUTORS)
        zero = zero + 1 if busy == 0 else 0
        if zero >= 2:
            return round(time.time() - t0, 1)
        time.sleep(2)
    return None


def notification_latency(tid, since_epoch):
    rows = psql(
        "select extract(epoch from (n.created_at - f.created_at))*1000 "
        "from follows f join users u on u.id = f.follower_id "
        "left join notifications n on n.receiver_id = f.followee_id "
        "  and n.title = u.name || '님이 나를 팔로우 했어요.' "
        f"where f.followee_id = '{tid}' and f.created_at >= to_timestamp({since_epoch})").splitlines()
    vals = [float(r) for r in rows if r.strip()]
    missing = sum(1 for r in rows if not r.strip())
    if not vals:
        return {'follows_saved': len(rows), 'notifications_missing': missing}
    vals.sort()
    p95 = vals[min(len(vals) - 1, int(round(0.95 * len(vals))) - 1)]
    return {'follows_saved': len(rows), 'notifications_missing': missing,
            'notif_latency_avg_ms': round(statistics.mean(vals), 1),
            'notif_latency_p95_ms': round(p95, 1), 'notif_latency_max_ms': round(vals[-1], 1)}


def run_k6(env, summary, log_path):
    cmd = [K6, 'run', '--quiet', '-e', f'SUMMARY={summary}']
    for k, v in env.items():
        cmd += ['-e', f'{k}={v}']
    cmd.append(os.path.join(HERE, 'password-reset-load.js'))
    with open(log_path, 'w', encoding='utf-8', errors='ignore') as lf:
        return subprocess.run(cmd, cwd=HERE, stdout=lf, stderr=subprocess.STDOUT).returncode


def k6_values(path):
    d = json.load(open(path, encoding='utf-8'))['metrics']
    g = lambda n, k: d.get(n, {}).get('values', {}).get(k)
    cnt = lambda n: (g(n, 'passes') or 0) + (g(n, 'fails') or 0)  # Rate 지표의 전체 건수
    return {'reset_count': cnt('reset_errors'), 'reset_failed': g('reset_errors', 'passes'),
            'follow_count': cnt('follow_errors'), 'follow_failed': g('follow_errors', 'passes'),
            'reset_error_rate': g('reset_errors', 'rate'), 'reset_p95_ms': g('reset_duration', 'p(95)'),
            'reset_avg_ms': g('reset_duration', 'avg'),
            'follow_error_rate': g('follow_errors', 'rate'), 'follow_p95_ms': g('follow_duration', 'p(95)'),
            'follow_avg_ms': g('follow_duration', 'avg')}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--label', required=True)
    ap.add_argument('--reps', type=int, default=3)
    ap.add_argument('--measure', default='3m')
    ap.add_argument('--reset-rate', type=int, default=5)
    ap.add_argument('--follow-rate', type=int, default=1)
    ap.add_argument('--smtp-delay', type=float, default=2.0)
    a = ap.parse_args()
    out_base = os.path.join(HERE, 'results', a.label)
    os.makedirs(out_base, exist_ok=True)
    ids_file = os.path.join(HERE, 'follower-ids.json')
    results = os.path.join(out_base, 'results.jsonl')
    print(f'[{time.strftime("%H:%M:%S")}] start {vars(a)}', flush=True)

    for rep in range(1, a.reps + 1):
        out = os.path.join(out_base, f'rep{rep}')
        os.makedirs(out, exist_ok=True)
        smtp_log = os.path.join(out, 'smtp-received.log')
        smtp = subprocess.Popen(['python', '-I', os.path.join(HERE, 'slow_smtp.py'), '--port', str(SMTP_PORT),
                                 '--delay', str(a.smtp_delay), '--log', smtp_log])
        app_log = os.path.join(out, 'app.log')
        lf = open(app_log, 'w', encoding='utf-8', errors='ignore')
        app = subprocess.Popen(['java', *JVM_OPTS, '-jar', JAR, *APP_ARGS], cwd=ROOT,
                               env=dict(os.environ, **APP_ENV), stdout=lf, stderr=subprocess.STDOUT)
        try:
            for _ in range(240):
                time.sleep(1)
                if metric('process.uptime', 'VALUE') is not None:
                    break
            ensure_users(ids_file)
            # 워밍업 (JIT, 커넥션 등). 결과는 버린다.
            run_k6({'DURATION': '30s', 'RESET_RATE': 1, 'FOLLOW_RATE': 1, 'USER_COUNT': USER_COUNT,
                    'FOLLOWER_OFFSET': 0, 'IDS_FILE': ids_file},
                   os.path.join(out, 'warmup.json'), os.path.join(out, 'warmup-k6.log'))
            wait_drain()
            tid = clean_follow_data()
            open(smtp_log, 'w').close()
            log_offset = os.path.getsize(app_log)
            t0 = time.time()
            stop_evt = threading.Event()
            samp = os.path.join(out, 'metrics.csv')
            th = threading.Thread(target=sampler, args=(samp, stop_evt))
            th.start()
            summary = os.path.join(out, 'k6.json')
            rc = run_k6({'DURATION': a.measure, 'RESET_RATE': a.reset_rate, 'FOLLOW_RATE': a.follow_rate,
                         'USER_COUNT': USER_COUNT, 'FOLLOWER_OFFSET': 0, 'IDS_FILE': ids_file},
                        summary, os.path.join(out, 'k6.log'))
            t_end = time.time()
            drain_s = wait_drain()
            stop_evt.set()
            th.join()
            rows = list(csv.DictReader(open(samp)))
            col = lambda k: [float(r[k]) for r in rows if r.get(k) not in (None, '', 'None')]
            with open(app_log, encoding='utf-8', errors='ignore') as f:
                f.seek(log_offset)
                log = f.read()
            mails = sum(1 for _ in open(smtp_log))
            rec = {'label': a.label, 'rep': rep, 'k6_exit': rc,
                   'reset_rate': a.reset_rate, 'follow_rate': a.follow_rate, 'smtp_delay_s': a.smtp_delay,
                   'drain_after_load_s': drain_s,
                   'mails_received': mails,
                   'rejected_in_log': log.count('RejectedExecutionException') + log.count('TaskRejectedException'),
                   'mail_dropped_in_log': log.count('[Mail Rejected]'),
                   'heap_used_max_mb': round(max(col('heap_used') or [0]) / 1048576, 1)}
            for ex in EXECUTORS:
                rec[f'{ex}_queued_max'] = max(col(f'{ex}_queued') or [0]) if col(f'{ex}_queued') else None
                rec[f'{ex}_active_max'] = max(col(f'{ex}_active') or [0]) if col(f'{ex}_active') else None
            rec.update(k6_values(summary))
            rec.update(notification_latency(tid, t0))
            with open(results, 'a', encoding='utf-8') as f:
                f.write(json.dumps(rec, ensure_ascii=False) + '\n')
            print(f'[{time.strftime("%H:%M:%S")}] rep{rep}: {json.dumps(rec, ensure_ascii=False)}', flush=True)
        finally:
            app.terminate()
            try:
                app.wait(30)
            except subprocess.TimeoutExpired:
                app.kill()
            lf.close()
            smtp.terminate()
    print(f'[{time.strftime("%H:%M:%S")}] done', flush=True)


if __name__ == '__main__':
    main()
