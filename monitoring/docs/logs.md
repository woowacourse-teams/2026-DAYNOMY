# 로그 수집과 조회

이 문서는 서버·DB 로그가 Loki로 들어오는 경로와 Grafana에서 원인을 찾는 방법을
설명한다. 로그는 장애 원인 확인에 사용하며 메트릭 알림을 대신하지 않는다.

## 수집 경로

```text
server EC2
  ├─ Spring Boot systemd journal ─┐
  ├─ /var/log/nginx/access.log ───┼─ Alloy ─> Loki
  └─ /var/log/nginx/error.log ────┘

database EC2
  └─ /var/log/postgresql/*.log ───── Alloy ─> Loki
```

서버 설정은 `alloy/config-server.alloy`, DB 설정은 `alloy/config-database.alloy`에 있다.
각 Alloy 인스턴스는 `LOKI_PUSH_URL`로 중앙 Loki에 전송한다.

## 로그 라벨과 필드

| 대상 | 고정 라벨 | 추가 정보 |
| --- | --- | --- |
| 백엔드 | `environment`, `instance`, `service="backend"`, `level` | `request_id`, `trace_id` structured metadata |
| Nginx access | `environment`, `instance`, `service="nginx"`, `log_type="access"` | 원문 access log |
| Nginx error | `environment`, `instance`, `service="nginx"`, `log_type="error"` | 원문 error log |
| PostgreSQL | `environment`, `instance`, `service="postgres"` | 원문 PostgreSQL log |

백엔드는 JSON 구조화 로그를 stdout으로 남긴다. Alloy는 JSON의 `level`을 라벨로 만들고,
`requestId`, `traceId`를 각각 `request_id`, `trace_id` structured metadata로 저장한다.
필드 이름의 대소문자와 underscore 차이에 주의한다.

사용자 ID, 이메일, 인증 토큰, 요청·응답 본문, 포트폴리오 금액과 AI 판단 원문을 검색
조건이나 장애 기록에 복사하지 않는다.

## Grafana에서 찾는 순서

1. 알림이나 사용자 제보 시각을 기준으로 조회 범위를 좁힌다.
2. 환경과 `service`를 먼저 선택한다.
3. `ERROR`에서 시작하고 같은 요청의 `WARN`, `INFO`로 넓힌다.
4. `requestId`가 있으면 요청 시작·완료·실패 로그를 연결한다.
5. `traceId`가 있으면 Tempo에서 같은 trace를 확인한다.
6. 백엔드 오류와 같은 시각의 Nginx·PostgreSQL 로그를 대조한다.

## LogQL 예시

다음 예시는 Grafana Explore의 Loki 데이터소스에서 사용한다. 환경은 반드시 명시한다.

### 백엔드 오류

```logql
{environment="prod", service="backend", level="ERROR"}
```

JSON 필드로 이벤트와 오류 코드를 좁힐 때:

```logql
{environment="prod", service="backend"}
| json
| event="http.request.failed"
| errorCode!=""
```

### 요청 ID와 trace ID

structured metadata로 수집된 값을 사용할 때:

```logql
{environment="prod", service="backend"} | request_id="<request-id>"
```

```logql
{environment="prod", service="backend"} | trace_id="<trace-id>"
```

JSON 원문 필드로도 확인할 수 있다.

```logql
{environment="prod", service="backend"}
| json
| requestId="<request-id>"
```

### 배치·외부 연동 이벤트

```logql
{environment="prod", service="backend"}
| json
| event=~"stock-price\\.sync\\.(completed|failed)"
```

정확한 `event` 이름을 모르면 먼저 문자열로 좁힌다.

```logql
{environment="prod", service="backend"} |= "stock-price"
```

### Nginx와 PostgreSQL

```logql
{environment="prod", service="nginx", log_type="error"}
```

```logql
{environment="prod", service="postgres"} |~ "(?i)(error|fatal|deadlock)"
```

PostgreSQL 쿼리 원문에는 개인정보나 업무 데이터가 포함될 수 있다. 결과를 이슈나 공개
채널에 붙이지 않고 필요한 오류 유형과 시각만 기록한다.

## 대시보드 검색과 Explore의 차이

`DAYNOMY · 개발 서버 로그`와 `DAYNOMY · 운영 서버 로그`의 검색 입력은 로그 한 줄에
정규식을 적용한다. 빠른 탐색에는 편하지만 라벨·JSON 필드·structured metadata를 정확히
조합할 때는 Explore의 LogQL을 사용한다.

| 목적 | 권장 방법 |
| --- | --- |
| 오류가 있는지 빠르게 확인 | 로그 대시보드의 ERROR 테이블 |
| 문자열·예외 이름 찾기 | 대시보드 검색 또는 `|=` |
| `event`, `errorCode` 등 JSON 필드 검색 | Explore에서 `| json` |
| `requestId`, `traceId` 정확히 연결 | Explore의 structured metadata 필터 |
| Nginx·PostgreSQL 로그 확인 | Explore에서 `service`, `log_type` 선택 |

## 로그가 없을 때

1. 조회 시간과 환경, `service` 라벨을 확인한다.
2. 백엔드 로그라면 systemd unit 이름과 `DAYNOMY_BACKEND_UNIT`이 일치하는지 확인한다.
3. Nginx·PostgreSQL 로그라면 Alloy 프로세스가 파일을 읽을 권한이 있는지 확인한다.
4. Alloy 로그에서 파일 tail, journal, Loki push 오류를 확인한다.
5. `LOKI_PUSH_URL` 접근 경로와 중앙 Loki 상태를 확인한다.
6. 로그가 없다는 이유만으로 애플리케이션이 정상이라고 판단하지 말고 메트릭과 실제 API를
   함께 확인한다.

Alloy의 journal 입력은 설정상 최근 24시간부터 읽는다. 장기간 중단 후 재시작한 경우
그보다 오래된 journal 로그가 Loki에 새로 들어오지 않을 수 있다.

## 코드에서 로그를 추가할 때

- 사람이 읽는 메시지와 검색 가능한 고정 `event`를 함께 남긴다.
- 예외 종류, 외부 API, 처리 단계와 결과처럼 원인 파악에 필요한 값만 구조화한다.
- 사용자·요청마다 값이 달라지는 정보를 Loki 라벨로 승격하지 않는다.
- 토큰, 비밀번호, 쿠키, 요청·응답 본문과 개인정보를 기록하지 않는다.
- 같은 실패를 여러 계층에서 중복 ERROR로 남기지 않는다.
- 새 이벤트가 운영 대응에 필요하면 대시보드·Runbook의 검색어도 같이 갱신한다.

## 참고

- [Grafana Loki structured metadata](https://grafana.com/docs/loki/latest/get-started/labels/structured-metadata/)
- [Grafana Loki log queries](https://grafana.com/docs/loki/latest/query/log_queries/)
