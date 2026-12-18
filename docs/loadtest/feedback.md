# 피드백 등록 API 부하 테스트

`POST /api/feedback`의 CSRF 처리와 PostgreSQL INSERT 경로를 고정 RPS로 측정한다. 공개 사용자 피드백 API이므로 로그인 계정은 사용하지 않는다.

## 주의사항

- 이 테스트는 실제 `feedbacks` 행을 생성한다.
- 100 RPS로 5분 실행하면 사전 검증 1건과 본 측정 최대 30,000건이 추가된다.
- 각 행의 `content`는 `[LOADTEST-FEEDBACK]`, `page_path`는 `/loadtest/feedback/{RUN}/{LOADTEST_ID}/` 접두어로 식별한다.
- 운영 환경에서는 실행하지 않는다.
- 스크립트는 데이터를 자동 삭제하지 않는다. 결과 확인 후 실행별 접두어로 대상 행을 조회하고 담당자가 범위를 확인한 뒤 정리한다.

## GitHub Actions 실행

`Actions → k6 쓰기 API 부하 테스트 → Run workflow`에서 다음 값을 선택한다.
새 수동 workflow를 `dev` 브랜치에 반영한 뒤 Actions에서 `dev`를 선택해 실행한다.

- `scenario`: `feedback-create`
- `profile`: 한국어 설명이 표시된 부하 수준
- `custom_rps`: 목록에 없는 RPS를 직접 입력할 때만 지정, 기본값 `0`
- `confirm_write`: 체크
- `run_label`: 선택 입력

RPS, VUS, MAX_VUS, 측정 시간과 스크립트 경로는 공통 실행기가 프로필에 맞춰 결정한다. 쓰기 테스트는 추가 외부 워밍업을 하지 않고 스크립트의 사전 검증 1건 후 본 측정을 한 번 실행한다.

## 판정 기준

- p95 300ms 이하
- p99 500ms 이하
- HTTP 204 응답 검사 성공률 100%
- HTTP 오류율 0%
- `dropped_iterations` 0건
- 실제 요청 수가 `RPS × 측정 시간`과 일치

## 생성 데이터 확인

Actions 결과 JSON의 `pagePathPrefix`를 사용한다.

```sql
SELECT
    COUNT(*) AS feedback_count,
    MIN(created_at) AS first_created_at,
    MAX(created_at) AS last_created_at
FROM public.feedbacks
WHERE page_path LIKE :page_path_prefix || '%';
```

테스트 데이터를 삭제할 때는 위 조회 결과와 Actions 실행을 먼저 대조하고, 결과 JSON에 기록된 정확한 `pagePathPrefix`를 조건으로 사용한다. 광범위한 `[LOADTEST-FEEDBACK]` 조건만으로 삭제하지 않는다.

## 스크립트 검증

실제 HTTP 요청과 DB 쓰기 없이 실행한다.

```bash
node --test loadtest/feedback/feedback-load.test.mjs
```
