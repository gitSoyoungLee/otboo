"""
results.jsonl(단계·반복별 1줄)을 단계별로 묶어 평균과 범위(최소~최대)를 마크다운 표로 출력한다.

주의: p95는 반복별 p95의 평균이다(전체 요청을 합쳐 다시 계산한 p95가 아님).
사용법: python -I loadtest/aggregate.py loadtest/results/baseline/results.jsonl [비교용 results.jsonl]
"""
import json
import sys
from collections import defaultdict

COLS = [
    ('upload_avg_ms', '업로드 평균(ms)', 0),
    ('upload_p95_ms', '업로드 p95(ms)', 0),
    ('upload_error_rate', '업로드 실패율(%)', 'pct'),
    ('upload_count', '업로드 완료 수(3분)', 0),
    ('read_p95_ms', '조회 p95(ms)', 0),
    ('read_error_rate', '조회 실패율(%)', 'pct'),
    ('heap_before_gc_peak_mb', 'GC 직전 힙 최대(MB)', 0),
    ('gc_count', 'GC 일시정지 횟수', 0),
    ('full_gc_count', 'Full GC 횟수', 0),
    ('hikari_pending_max', '커넥션 대기 최대', 0),
    ('process_cpu_avg', '앱 CPU 평균(%)', 'pct'),
    ('system_cpu_avg', '전체 CPU 평균(%)', 'pct'),
]


def load(path):
    by_stage = defaultdict(list)
    for line in open(path, encoding='utf-8'):
        r = json.loads(line)
        by_stage[r['upload_vus']].append(r)
    return by_stage


def fmt(vals, kind):
    vals = [v for v in vals if v is not None]
    if not vals:
        return '-'
    k = 100 if kind == 'pct' else 1
    mean = sum(vals) / len(vals) * k
    lo, hi = min(vals) * k, max(vals) * k
    d = 1 if kind == 'pct' else 0
    if len(vals) == 1 or round(lo, d) == round(hi, d):
        return f'{mean:,.{d}f}'
    return f'{mean:,.{d}f} ({lo:,.{d}f}~{hi:,.{d}f})'


def table(by_stage):
    head = '| 동시 업로드 | 반복 | ' + ' | '.join(c[1] for c in COLS) + ' | OOM 발생 반복 수 |'
    lines = [head, '|' + '---|' * (len(COLS) + 3)]
    for vus in sorted(by_stage):
        rs = by_stage[vus]
        oom = sum(1 for r in rs if r.get('oom_in_log', 0) > 0)
        cells = [fmt([r.get(c[0]) for r in rs], c[2]) for c in COLS]
        lines.append(f'| {vus} | {len(rs)} | ' + ' | '.join(cells) + f' | {oom}/{len(rs)} |')
    return '\n'.join(lines)


if __name__ == '__main__':
    for p in sys.argv[1:]:
        print(f'### {p}\n')
        print(table(load(p)))
        print()
