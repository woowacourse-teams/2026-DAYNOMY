# 소식 사용자 API 개별 부하 테스트

실제 `/news` 사용자 흐름을 한 번에 재현하지 않고 API를 하나씩 고정 RPS로 측정한다. 외부 API, 관리자 API, 콘텐츠 반응·피드백 쓰기는 포함하지 않는다.

공통 기준은 다음과 같다.

- 100 → 300 → 500 RPS를 각각 별도로 실행한다.
- 같은 조건의 첫 5분 실행은 워밍업으로 제외하고 두 번째 5분 실행을 기록한다.
- p95 300ms 이하, p99 500ms 이하
- HTTP 오류율 0%, 응답 검사 성공률 100%
- `dropped_iterations` 0건
- 실제 요청 수가 `RPS × 측정 시간`과 일치

| RPS | VUS | MAX_VUS | 5분 요청 수 |
| --: | --: | ------: | ----------: |
| 100 |  75 |     100 |      30,000 |
| 300 | 225 |     300 |      90,000 |
| 500 | 375 |     500 |     150,000 |

## 대상과 스크립트

| API                                  | script                                    | 필수·주요 입력                 |
| ------------------------------------ | ----------------------------------------- | ------------------------------ |
| `GET /api/news/feed?...sort=POPULAR` | `loadtest/news/news-feed-popular-load.js` | `CACHE_START`                  |
| `GET /api/contents`                  | `loadtest/news/news-contents-load.js`     | `CASE=FIRST\|MIDDLE\|LAST`     |
| `GET /api/assets/{assetId}/contents` | `loadtest/news/asset-contents-load.js`    | `ASSET_ID`, 기본 최소 500건    |
| `GET /api/content-rankings`          | `loadtest/news/content-rankings-load.js`  | `PERIOD_DAYS=7`, 기본 최소 1건 |
| `GET /api/news`                      | `loadtest/news/news-list-load.js`         | `CASE=FIRST\|MIDDLE\|LAST`     |
| `GET /api/news/{id}`                 | `loadtest/news/news-detail-load.js`       | 발행된 `NEWS_ID`               |
| `GET /api/people`                    | `loadtest/news/people-load.js`            | 기본 최소 1명                  |
| `GET /api/search/contents`           | `loadtest/news/content-search-load.js`    | 결과가 존재하는 `QUERY`        |

목록 API의 `MIDDLE`, `LAST`는 첫 페이지 preflight의 `totalPages`를 기준으로 실제 페이지를 계산한다. 데이터가 부족하거나 응답 계약이 다르면 본 측정을 시작하지 않는다.

## 입력 데이터 확인

인기 종목 ID:

```sql
SELECT asset_id, COUNT(*) AS content_count
FROM public.stock_related_contents
WHERE url LIKE 'https://loadtest.daynomy.invalid/skewed-v1/%'
GROUP BY asset_id
ORDER BY content_count DESC, asset_id
LIMIT 1;
```

발행 뉴스 ID:

```sql
SELECT id, title
FROM public.news
WHERE status = 'PUBLISHED'
ORDER BY published_at DESC NULLS LAST, id DESC
LIMIT 1;
```

인기 점수 API는 최근 측정 기간에 `content_interactions`가 최소 1건 있어야 한다. 쓰기 부하와 데이터 생성은 이번 범위에 포함하지 않는다.

## GitHub Actions 실행

`Actions → k6 development load test → Run workflow`에서 브랜치와 `mode=news`를 선택한다. 소식 모드에서는 스크립트 경로나 JSON 파라미터를 직접 작성하지 않는다.

| 입력               | 선택 기준                                                            |
| ------------------ | -------------------------------------------------------------------- |
| `news_scenario`    | 위 표의 API에 맞는 시나리오                                          |
| `news_profile`     | 빠른 연결 확인은 `smoke`, 실제 측정은 `100`, `300`, `500`            |
| `news_execution`   | 기본 `warmup-and-measure`; 이미 워밍업을 마쳤을 때만 `measure-only`  |
| `news_target_id`   | `news-detail`의 뉴스 ID 또는 `asset-contents`의 종목 ID              |
| `news_case`        | `news-list`, `news-contents`의 페이지 위치                           |
| `news_query`       | `content-search`에서 실제 결과가 존재하는 검색어                     |
| `news_period_days` | `content-rankings` 집계 기간(1~30일)                                 |
| `news_cache_start` | `popular-feed` 실행 시작 시 알고 있는 캐시 상태, 그 외에는 `UNKNOWN` |
| `news_run_label`   | 선택 입력. 비우면 GitHub 실행 ID로 자동 생성                         |

`warmup-and-measure`는 같은 프로필로 워밍업과 본 측정을 순서대로 실행한다. 워밍업이 성능 기준만 초과해 k6 종료 코드 99를 반환해도 본 측정은 계속하지만, 설정·네트워크·스크립트 오류는 즉시 중단한다. 결과는 실행 요약 표와 `loadtest/result-*.json` artifact에서 확인한다.

`CACHE_START=COLD`는 캐시를 비우는 명령이 아니라 실행 당시 상태를 기록하는 값이다. 콜드 캐시 측정 전에는 개발 환경의 대상 캐시를 외부에서 비우고 실행해야 한다. 자동 워밍업 뒤 본 측정은 `WARM`으로 기록된다.

각 API에서 300 RPS는 통과하고 500 RPS는 실패하면 별도 프로필을 코드에 추가하기 전에 이슈에 필요한 RPS를 합의한다. 현재 `news` 모드는 재현 가능한 공통 프로필만 제공한다.

## 스크립트 검증

실제 HTTP 요청 없이 실행한다.

```bash
node --test \
  loadtest/news/run-news-load.test.mjs \
  loadtest/news/summarize-news-results.test.mjs \
  loadtest/news/k6-news-workflow.test.mjs \
  loadtest/news/news-load.test.mjs \
  loadtest/news/news-user-api-load.test.mjs \
  loadtest/league-load.test.mjs
```
