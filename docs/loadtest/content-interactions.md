# 콘텐츠 반응 저장 API 부하 테스트

`POST /api/content-interactions`의 CSRF 처리, 익명 방문자 식별, 요청 제한, 공개 콘텐츠 검증, 중복 방지와 PostgreSQL INSERT 경로를 고정 RPS로 측정한다.

## 주의사항

- 이 테스트는 실제 `content_interactions` 행을 생성한다.
- 100 RPS로 5분 실행하면 사전 검증 1건과 본 측정 최대 30,000건이 추가된다.
- 각 요청은 새로운 익명 방문자로 전송한다. 동일 방문자를 재사용하면 분당 60회 제한과 일일 중복 제거 때문에 실제 INSERT 부하를 측정할 수 없기 때문이다.
- 결과는 콘텐츠 인기순위에 반영된다. 운영 환경에서는 실행하지 않는다.
- 테스트 전후 행 수와 테스트 시간을 기록하고, 결과 확인이 끝난 뒤 담당자가 범위를 확인해 데이터를 정리한다. 스크립트는 데이터를 자동 삭제하지 않는다.

## 테스트 콘텐츠 선택

실제 사용자 콘텐츠 대신 부하 테스트용으로 생성한 공개 종목 콘텐츠 하나를 사용한다.

```sql
SELECT id, asset_id, title, url
FROM public.stock_related_contents
WHERE url LIKE 'https://loadtest.daynomy.invalid/%'
ORDER BY id
LIMIT 10;
```

선택한 `id`를 `CONTENT_ID`에 입력한다. API가 공개 상태를 검증하므로 존재하지 않거나 공개되지 않은 콘텐츠는 사전 검증에서 중단된다.

테스트 전 행 수:

```sql
SELECT COUNT(*)
FROM public.content_interactions
WHERE content_type = 'ASSET_CONTENT'
  AND content_id = :content_id;
```

## GitHub Actions 실행

`Actions → k6 쓰기 API 부하 테스트 → Run workflow`에서 다음 값을 선택한다.
새 수동 workflow를 `dev` 브랜치에 반영한 뒤 Actions에서 `dev`를 선택해 실행한다.

- `scenario`: `content-interaction-create`
- `profile`: 한국어 설명이 표시된 부하 수준
- `custom_rps`: 목록에 없는 RPS를 직접 입력할 때만 지정, 기본값 `0`
- `target`: 테스트할 콘텐츠 ID
- `confirm_write`: 체크
- `run_label`: 선택 입력

공통 실행기가 `ASSET_CONTENT`, `OPEN`, RPS, VUS, MAX_VUS와 측정 시간을 자동으로 설정한다. 쓰기 테스트는 추가 외부 워밍업을 하지 않고 스크립트의 사전 검증 1건 후 본 측정을 한 번 실행한다.

## 판정 기준

- p95 300ms 이하
- p99 500ms 이하
- HTTP 204 응답과 익명 방문자 쿠키 검증 성공률 100%
- HTTP 오류율 0%
- `dropped_iterations` 0건
- 실제 요청 수가 `RPS × 측정 시간`과 일치

## 테스트 후 확인

```sql
SELECT
    COUNT(*) AS interaction_count,
    MIN(created_at) AS first_created_at,
    MAX(created_at) AS last_created_at
FROM public.content_interactions
WHERE content_type = 'ASSET_CONTENT'
  AND content_id = :content_id;
```

테스트 데이터를 삭제할 때는 위 결과와 실행 시간을 먼저 확인하고, 선택한 테스트 콘텐츠 ID와 생성 시간 범위를 모두 조건으로 사용한다. 다른 반응 데이터를 포함할 수 있는 광범위한 삭제 조건은 사용하지 않는다.

## 스크립트 검증

실제 HTTP 요청과 DB 쓰기 없이 실행한다.

```bash
node --test loadtest/news/content-interactions-load.test.mjs
```
