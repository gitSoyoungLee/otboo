"""
이미지 업로드 부하 실험 실행기.

반복(rep)마다 앱을 새로 띄우고, 동시 업로드 사용자 단계별로
  워밍업 k6(결과 버림) -> 측정 k6 + 지표 수집(2초 간격) 을 수행한다.
앱이 죽으면 기록하고 다음 단계 전에 다시 띄운다.

사용법:
  python -I loadtest/run_image_load.py --label baseline --reps 3 --stages 1,2,4,8,16,32
결과:
  loadtest/results/<label>/results.jsonl  (단계·반복별 1줄)
  loadtest/results/<label>/rep<r>/...      (k6 요약 JSON, 지표 CSV, GC 로그, 앱 로그)
"""
import argparse
import csv
import json
import os
import re
import subprocess
import threading
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
JAR = os.path.join(ROOT, 'build', 'libs', 'weatherwear-0.0.1-SNAPSHOT.jar')
K6 = r'C:\Program Files\k6\k6.exe'
BASE = 'http://localhost:8080'

JVM_OPTS = ['-Xmx384m', '-Xms256m']  # 팀 Docker 배포 설정(.env.docker JVM_OPTS)과 동일
APP_ARGS = [
    '--spring.profiles.active=local',
    # 실제 메일이 나가지 않도록 닫힌 로컬 포트 사용
    '--spring.mail.host=127.0.0.1', '--spring.mail.port=2599',
    '--management.endpoints.web.exposure.include=health,metrics',
    # dev 프로필의 SQL/디버그 로그가 디스크 I/O로 측정을 흔들지 않게 info로 낮춘다 (전후 동일 조건)
    '--logging.level.com.codeit.weatherwear=info', '--logging.level.org.hibernate.SQL=info',
]
APP_ENV = {
    'SPRING_DATASOURCE_USERNAME': 'otboo',
    'SPRING_DATASOURCE_URL': 'jdbc:postgresql://localhost:15432/otboo',
}

METRICS = [
    ('heap_used', 'jvm.memory.used?tag=area:heap', 'VALUE'),
    ('hikari_active', 'hikaricp.connections.active', 'VALUE'),
    ('hikari_pending', 'hikaricp.connections.pending', 'VALUE'),
    ('process_cpu', 'process.cpu.usage', 'VALUE'),
    ('system_cpu', 'system.cpu.usage', 'VALUE'),
    ('threads', 'jvm.threads.live', 'VALUE'),
    ('gc_pause_count', 'jvm.gc.pause', 'COUNT'),
    ('gc_pause_total_s', 'jvm.gc.pause', 'TOTAL_TIME'),
    ('uptime_s', 'process.uptime', 'VALUE'),
]


def http_json(url, timeout=5):
    with urllib.request.urlopen(url, timeout=timeout) as r:
        return json.loads(r.read().decode('utf-8'))


def metric(path, stat):
    try:
        d = http_json(f'{BASE}/actuator/metrics/{path}', timeout=3)
        for m in d['measurements']:
            if m['statistic'] == stat:
                return m['value']
    except Exception:
        return None
    return None


class App:
    def __init__(self, outdir, tag):
        self.outdir, self.tag = outdir, tag
        self.log_path = os.path.join(outdir, f'app-{tag}.log')
        self.gc_path = os.path.join(outdir, f'gc-{tag}.log')
        self.proc = None

    def start(self):
        env = dict(os.environ, **APP_ENV)
        gc = self.gc_path.replace('\\', '/')
        cmd = ['java', *JVM_OPTS, f'-Xlog:gc:file={gc}:uptime', '-jar', JAR, *APP_ARGS]
        self.log = open(self.log_path, 'w', encoding='utf-8', errors='ignore')
        self.proc = subprocess.Popen(cmd, cwd=ROOT, env=env, stdout=self.log, stderr=subprocess.STDOUT)
        for _ in range(240):
            time.sleep(1)
            if self.proc.poll() is not None:
                raise RuntimeError('app exited during startup')
            try:
                if http_json(f'{BASE}/actuator/health', 2).get('status') in ('UP', 'DOWN'):
                    return
            except urllib.error.HTTPError as e:
                if e.code == 503:  # 메일 서버 등 일부 health DOWN이어도 기동은 완료
                    return
            except Exception:
                pass
        raise RuntimeError('app start timeout')

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(30)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        if self.proc:
            self.log.close()


def sampler(path, stop_evt):
    with open(path, 'w', newline='') as f:
        w = csv.writer(f)
        w.writerow(['t'] + [m[0] for m in METRICS])
        while not stop_evt.is_set():
            t = round(time.time(), 1)
            with ThreadPoolExecutor(len(METRICS)) as ex:  # 지표를 병렬로 가져와 수집 간격을 지킨다
                vals = list(ex.map(lambda m: metric(m[1], m[2]), METRICS))
            w.writerow([t] + vals)
            f.flush()
            stop_evt.wait(2)


def run_k6(vus, duration, summary_path, log_path):
    cmd = [K6, 'run', '--quiet', '-e', f'UPLOAD_VUS={vus}', '-e', f'DURATION={duration}',
           '-e', f'SUMMARY={summary_path}', os.path.join(HERE, 'image-upload.js')]
    with open(log_path, 'w', encoding='utf-8', errors='ignore') as lf:
        return subprocess.run(cmd, cwd=HERE, stdout=lf, stderr=subprocess.STDOUT).returncode


GC_LINE = re.compile(r'^\[(\d+\.\d+)s\].*GC\(\d+\) (Pause [^(]+(?:\([^)]*\) )*)(\d+)M->(\d+)M\((\d+)M\)')


def gc_stats(gc_path, t0, t1):
    """측정 구간(uptime t0~t1) 동안의 GC 횟수, Full GC 횟수, GC 직전 힙 최대치(MB)."""
    count = full = 0
    peak = 0
    if not os.path.exists(gc_path):
        return None
    for line in open(gc_path, encoding='utf-8', errors='ignore'):
        m = GC_LINE.match(line)
        if not m:
            continue
        t = float(m.group(1))
        if t0 <= t <= t1:
            count += 1
            if 'Full' in m.group(2):
                full += 1
            peak = max(peak, int(m.group(3)))
    return {'gc_count': count, 'full_gc_count': full, 'heap_before_gc_peak_mb': peak}


def k6_values(summary_path):
    d = json.load(open(summary_path, encoding='utf-8'))['metrics']
    g = lambda name, key: d.get(name, {}).get('values', {}).get(key)
    return {
        'upload_avg_ms': g('upload_duration', 'avg'), 'upload_p95_ms': g('upload_duration', 'p(95)'),
        'upload_max_ms': g('upload_duration', 'max'), 'upload_error_rate': g('upload_errors', 'rate'),
        'upload_count': g('upload_count', 'count'),
        'read_avg_ms': g('read_duration', 'avg'), 'read_p95_ms': g('read_duration', 'p(95)'),
        'read_error_rate': g('read_errors', 'rate'),
    }


def ensure_data():
    """조회 시나리오용 사용자(reader01)와 의상 20벌을 준비한다 (이미 있으면 건너뜀)."""
    def post(url, body, headers=None):
        req = urllib.request.Request(url, data=json.dumps(body).encode(), method='POST',
                                     headers={'Content-Type': 'application/json', **(headers or {})})
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, r.read().decode()
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode()
    post(f'{BASE}/api/users', {'name': 'reader01', 'email': 'reader01@example.test', 'password': 'Reader!2345'})
    st, tok = post(f'{BASE}/api/auth/sign-in', {'email': 'reader01@example.test', 'password': 'Reader!2345'})
    tok = json.loads(tok)
    import base64
    payload = tok.split('.')[1]
    uid = json.loads(base64.urlsafe_b64decode(payload + '=' * (-len(payload) % 4)))['userId']
    req = urllib.request.Request(f'{BASE}/api/clothes?ownerId={uid}&limit=100',
                                 headers={'Authorization': f'Bearer {tok}'})
    existing = len(json.loads(urllib.request.urlopen(req, timeout=10).read())['data'])
    if existing >= 20:
        return
    # CSRF 토큰
    resp = urllib.request.urlopen(f'{BASE}/api/auth/csrf-token', timeout=10)
    xsrf = re.search(r'XSRF-TOKEN=([^;]+)', resp.headers.get('Set-Cookie')).group(1)
    boundary = 'loadtestboundary'
    for i in range(existing, 20):
        part = json.dumps({'ownerId': uid, 'name': f'reader-cloth-{i}', 'type': 'TOP', 'attributes': []})
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="request"; filename="r.json"\r\n'
                f'Content-Type: application/json\r\n\r\n{part}\r\n--{boundary}--\r\n').encode()
        r = urllib.request.Request(f'{BASE}/api/clothes', data=body, method='POST', headers={
            'Authorization': f'Bearer {tok}', 'X-XSRF-TOKEN': xsrf, 'Cookie': f'XSRF-TOKEN={xsrf}',
            'Content-Type': f'multipart/form-data; boundary={boundary}'})
        urllib.request.urlopen(r, timeout=10)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--label', required=True)
    ap.add_argument('--reps', type=int, default=3)
    ap.add_argument('--rep-start', type=int, default=1, help='중단된 반복부터 다시 시작')
    ap.add_argument('--stages', default='1,2,4,8,16,32')
    ap.add_argument('--warmup', default='1m')
    ap.add_argument('--measure', default='3m')
    a = ap.parse_args()
    stages = [int(s) for s in a.stages.split(',')]
    base_out = os.path.join(HERE, 'results', a.label)
    os.makedirs(base_out, exist_ok=True)
    results_path = os.path.join(base_out, 'results.jsonl')
    print(f'[{time.strftime("%H:%M:%S")}] start label={a.label} reps={a.reps} stages={stages}', flush=True)

    for rep in range(a.rep_start, a.reps + 1):
        out = os.path.join(base_out, f'rep{rep}')
        os.makedirs(out, exist_ok=True)
        app_no = 1
        app = App(out, f'{app_no}')
        app.start()
        if rep == 1:
            ensure_data()
        for vus in stages:
            if not app.alive():
                app.stop()
                app_no += 1
                app = App(out, f'{app_no}')
                app.start()
            tag = f'vus{vus}'
            run_k6(vus, a.warmup, os.path.join(out, f'{tag}-warmup.json'), os.path.join(out, f'{tag}-warmup-k6.log'))
            gc0 = metric('jvm.gc.pause', 'COUNT')
            up0 = metric('process.uptime', 'VALUE')
            log_offset = os.path.getsize(app.log_path)
            stop_evt = threading.Event()
            samp_path = os.path.join(out, f'{tag}-metrics.csv')
            th = threading.Thread(target=sampler, args=(samp_path, stop_evt))
            th.start()
            summary = os.path.join(out, f'{tag}.json')
            rc = run_k6(vus, a.measure, summary, os.path.join(out, f'{tag}-k6.log'))
            up1 = metric('process.uptime', 'VALUE')
            gc1 = metric('jvm.gc.pause', 'COUNT')
            stop_evt.set()
            th.join()

            rows = list(csv.DictReader(open(samp_path)))
            fnum = lambda k: [float(r[k]) for r in rows if r[k] not in ('', 'None')]
            with open(app.log_path, encoding='utf-8', errors='ignore') as lf:
                lf.seek(log_offset)
                new_log = lf.read()
            rec = {
                'label': a.label, 'rep': rep, 'upload_vus': vus, 'k6_exit': rc,
                'app_alive_after': app.alive(),
                'oom_in_log': new_log.count('OutOfMemoryError'),
                'heap_used_max_mb_sampled': round(max(fnum('heap_used') or [0]) / 1024 / 1024, 1),
                'hikari_active_max': max(fnum('hikari_active') or [0]),
                'hikari_pending_max': max(fnum('hikari_pending') or [0]),
                'process_cpu_avg': round(sum(fnum('process_cpu')) / max(len(fnum('process_cpu')), 1), 3),
                'system_cpu_avg': round(sum(fnum('system_cpu')) / max(len(fnum('system_cpu')), 1), 3),
                'gc_pause_count_actuator': (gc1 - gc0) if (gc0 is not None and gc1 is not None) else None,
            }
            if up0 is not None and up1 is not None:
                rec.update(gc_stats(app.gc_path, up0, up1) or {})
            if os.path.exists(summary):
                rec.update(k6_values(summary))
            with open(results_path, 'a', encoding='utf-8') as f:
                f.write(json.dumps(rec, ensure_ascii=False) + '\n')
            print(f'[{time.strftime("%H:%M:%S")}] rep{rep} vus{vus}: ' + json.dumps(
                {k: rec.get(k) for k in ('upload_avg_ms', 'upload_p95_ms', 'upload_error_rate', 'read_p95_ms',
                                         'heap_before_gc_peak_mb', 'gc_count', 'hikari_pending_max',
                                         'oom_in_log', 'app_alive_after')}), flush=True)
        app.stop()
    print(f'[{time.strftime("%H:%M:%S")}] done', flush=True)


if __name__ == '__main__':
    main()
