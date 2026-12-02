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

| API                                  | script                                    | 주요 입력·측정                 |
| ------------------------------------ | ----------------------------------------- | ------------------------------ |
| `GET /api/news/feed?...sort=POPULAR` | `loadtest/news/news-feed-popular-load.js` | 최초·반복 preflight 응답 시간 |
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

일반 소식 API는 `Actions → k6 소식 부하 테스트 → Run workflow`에서 브랜치, `scenario`, `profile`을 선택한다. 콘텐츠 인기 랭킹은 `Actions → k6 콘텐츠 인기 랭킹 부하 테스트`에서 `period_days`를 함께 지정한다. 스크립트 경로, JSON 파라미터와 VUS는 직접 작성하지 않는다.
새 수동 workflow를 `dev` 브랜치에 반영한 뒤 Actions에서 `dev`를 선택해 실행한다.

| 입력          | 선택 기준                                                                 |
| ------------- | ------------------------------------------------------------------------- |
| `scenario`    | `news-popular-feed`, `news-list` 등 API에 맞는 시나리오                   |
| `profile`     | `빠른 확인` 또는 `100 RPS (초당 100건)`처럼 표시된 부하 수준              |
| `custom_rps`  | `0`이면 profile 사용, 1 이상이면 해당 RPS를 우선 적용                     |
| `target`      | 뉴스·종목 ID 또는 `news-content-search`의 검색어                          |
| `variant`     | `news-list`, `news-contents`의 `FIRST`, `MIDDLE`, `LAST`                  |
| `run_label`   | 선택 입력. 비우면 GitHub 실행 ID로 자동 생성                              |

`warmup-and-measure`는 같은 프로필로 워밍업과 본 측정을 순서대로 실행한다. 워밍업이 성능 기준만 초과해 k6 종료 코드 99를 반환해도 본 측정은 계속하지만, 설정·네트워크·스크립트 오류는 즉시 중단한다. 결과는 실행 요약 표와 `loadtest/result-*.json` artifact에서 확인한다.

목록에 없는 150 RPS 등을 측정하려면 `custom_rps=150`을 입력한다. 실행기는 직접 입력값으로 RPS와 VU를 계산하며, 시나리오별 최대 허용 RPS를 넘으면 k6 실행 전에 중단한다.

현재 인기순 API에는 애플리케이션 캐시가 없으므로 결과를 COLD/WARM으로 해석하지 않는다. 인기순 스크립트는 같은 실행의 최초·반복 preflight 응답 시간을 별도 기록해 캐시 적용 전 기준값으로 사용한다.

각 API에서 300 RPS는 통과하고 500 RPS는 실패하면 지원되는 중간 숫자 프로필로 최대 통과 구간을 좁힌다.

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
