# 이미지 업로드 부하 실험 자료

- `cover-letter-material.md` : 자기소개서 재료 (사실 자료)
- `interview-questions.md` : 예상 면접 질문 8개 (본인 답변 미작성)
- `decision-log.md` : [결정] 기록 (본인 선택 / Claude 결정 구분)
- `load-test/compare.md` : 개선 전후 단계별 비교표 (3회 평균과 최소~최대)
- `load-test/before|after/results.jsonl` : 단계·반복별 원자료, `run.log` : 실행 로그
- `load-test/evidence/` : 테스트 결과, 개선 전 OOM 로그 예시

반복별 원본(k6 요약, 지표 CSV, GC 로그, 앱 로그, 약 49MB)은 용량 때문에 저장소에 올리지 않았다(`loadtest/results/`, 로컬 보관).

## 다시 측정하기

```
python -I loadtest/gen_images.py loadtest/images
./gradlew bootJar
python -I loadtest/run_image_load.py --label after --reps 3 --stages 1,2,4,8,16,32
python -I loadtest/aggregate.py loadtest/results/baseline/results.jsonl loadtest/results/after/results.jsonl
```

Docker로 db(15432 포트), redis, minio, broker를 띄워야 하고, k6가 `C:\Program Files\k6\k6.exe`에 있어야 한다.
