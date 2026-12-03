# DAYNOMY 모니터링

이 문서는 DAYNOMY 모니터링의 시작점이다. 장애를 확인할 때는 먼저 이 문서에서
관측 신호와 담당 도구를 고른 뒤, 세부 문서와 설정 파일로 이동한다.

## 빠른 찾기

| 확인하려는 내용 | 먼저 볼 곳 | 세부 문서 |
| --- | --- | --- |
| API 오류율·응답시간, JVM, EC2, DB 풀 | Grafana 서버 운영 대시보드 | [대시보드 안내](docs/dashboards.md) |
| PostgreSQL 연결·트랜잭션·느린 쿼리 | Grafana DB 대시보드 | [대시보드 안내](docs/dashboards.md#db-대시보드) |
| 백엔드·Nginx·PostgreSQL 로그 | Grafana 로그 대시보드 또는 Explore | [로그 조회](docs/logs.md) |
| 요청 하나의 처리 경로 | Grafana Explore의 Tempo | [트레이싱](docs/tempo.md) |
| Slack 경보 기준과 재알림 주기 | Prometheus·Alertmanager | [알림 정책](docs/alert-policy.md) |
| 경보가 왔을 때 조치 순서 | Grafana·Loki·호스트 | [알림 대응 Runbook](docs/runbook.md) |
| 메트릭 수집 구조와 환경 변수 | Alloy·Prometheus | [메트릭 운영](METRICS.md) |

프론트엔드 브라우저 오류와 성능은 Sentry에서 확인한다. 이 저장소의
`monitoring/` 설정은 백엔드, EC2, PostgreSQL과 공개 엔드포인트 관측을 담당한다.

## 전체 흐름

```text
사용자 요청
  └─> Nginx ─> Spring Boot ─> PostgreSQL
        │           │              │
        │           ├─ JSON 로그   ├─ PostgreSQL 로그
        │           ├─ Actuator    └─ PostgreSQL 지표
        │           └─ OTLP trace
        │
        └─ access/error 로그

server EC2 Alloy ── 로그 ───────────────> Loki ───────┐
                  └─ 호스트·Actuator 지표 ─┐          │
database EC2 Alloy ─ 로그 ───────────────> Loki       ├─> Grafana
                    └─ 호스트·DB 지표 ─────┼─> Prometheus
public URL ──> Blackbox Exporter ──────────┘      │   │
Spring Boot ── OTLP ─────────────────────────> Tempo ─┘

Prometheus rules ─> Alertmanager ─> Slack
브라우저 오류·성능 ─> Sentry
```

Alloy는 각 서버에서 데이터를 수집해 중앙 모니터링 EC2로 보낸다. Grafana는
저장소가 아니라 조회 화면이므로, 패널이 비었다고 애플리케이션 장애라고 바로 결론 내리지
않는다. 수집기, 네트워크, 데이터소스와 조회 시간 범위를 함께 확인한다.

## 관측 신호별 역할

| 신호 | 답하는 질문 | 저장·조회 | 주요 설정 |
| --- | --- | --- | --- |
| 메트릭 | 지금 얼마나 느리고, 얼마나 사용하며, 임계값을 넘었는가? | Prometheus·Grafana | `alloy/metrics-*.alloy`, `prometheus/` |
| 로그 | 어떤 요청과 작업이 어떤 이유로 실패했는가? | Loki·Grafana | `alloy/config-*.alloy` |
| 트레이스 | 요청이 어느 구간에서 시간을 썼는가? | Tempo·Grafana | `docs/tempo.md`, 백엔드 OTLP 설정 |
| 알림 | 지금 사람이 확인해야 하는 상태인가? | Prometheus·Alertmanager·Slack | `prometheus/rules/`, `alertmanager/` |
| 브라우저 오류 | 사용자 브라우저에서 어떤 오류와 성능 저하가 발생했는가? | Sentry | 프론트엔드 배포 설정 |

메트릭은 증상과 범위를 좁히고, 로그는 원인을 찾고, 트레이스는 요청 안의 지연 구간을
연결하는 데 사용한다. 한 신호만으로 장애 원인을 확정하지 않는다.

## 공통 라벨 규칙

메트릭과 로그를 같은 환경·서버로 연결하려면 다음 라벨을 유지해야 한다.

| 라벨 | 값의 예 | 용도 |
| --- | --- | --- |
| `environment` | `dev`, `prod` | 개발·운영 환경 구분 |
| `service` | `backend`, `host`, `postgres`, `nginx` | 수집 대상 구분 |
| `instance` | 서버를 식별하는 논리 이름 | 같은 서비스의 서버 구분 |
| `job` | `backend`, `node`, `postgres`, `blackbox-http` | Prometheus 수집 작업 구분 |

`environment`, `service`, `instance`에는 사용자 ID, 닉네임, 종목명, 금액이나 요청
본문을 넣지 않는다. 값의 종류가 계속 늘어나는 데이터는 메트릭 라벨로 사용하지 않는다.

## 호스트별 환경 변수

실제 값과 비밀번호는 서버의 권한이 제한된 환경 파일 또는 systemd credential로 주입하고
저장소에 커밋하지 않는다.

| 대상 | 필요한 값 | 사용 목적 |
| --- | --- | --- |
| server EC2 Alloy | `DAYNOMY_ENVIRONMENT`, `DAYNOMY_INSTANCE` | 메트릭·로그 공통 라벨 |
| server EC2 Alloy | `PROMETHEUS_REMOTE_WRITE_URL` | 중앙 Prometheus로 지표 전송 |
| server EC2 Alloy | `LOKI_PUSH_URL`, `DAYNOMY_BACKEND_UNIT` | Loki 전송과 journal 대상 선택 |
| database EC2 Alloy | `DAYNOMY_ENVIRONMENT`, `DAYNOMY_INSTANCE` | 메트릭·로그 공통 라벨 |
| database EC2 Alloy | `PROMETHEUS_REMOTE_WRITE_URL`, `LOKI_PUSH_URL` | 중앙 저장소로 지표·로그 전송 |
| database EC2 Alloy | `POSTGRES_EXPORTER_DSN` | 모니터링 전용 계정으로 DB 지표 수집 |
| 개발 백엔드 | `TEMPO_OTEL_ENABLED`, `TEMPO_OTLP_ENDPOINT` | Tempo trace 전송 |

환경별 값과 네트워크 제한은 [메트릭 운영](METRICS.md)과
[Tempo 문서](docs/tempo.md)를 따른다. 운영 백엔드의 trace export는 현재 비활성화한다.

## 장애 확인 순서

1. Slack 알림의 환경, 상태(`FIRING` 또는 `RESOLVED`), 알림 이름과 발생 시각을 확인한다.
2. 서버 운영 대시보드에서 공개 엔드포인트, 백엔드 수집, 요청량·오류율·지연을 함께 본다.
3. 같은 시간 범위의 EC2, JVM, DB 풀과 DB 대시보드를 확인해 영향 범위를 좁힌다.
4. 로그 대시보드에서 환경과 시간 범위를 맞추고 `ERROR`, `WARN`, `requestId`를 찾는다.
5. `traceId`가 있으면 Tempo에서 같은 요청의 느린 구간을 확인한다.
6. [Runbook](docs/runbook.md)의 알림별 절차로 복구하고, 지표와 사용자 흐름이 함께
   정상화됐는지 확인한다.

`RESOLVED`는 해당 Prometheus 조건이 해제됐다는 뜻이다. 사용자 기능과 누락 데이터가
자동으로 복구됐다는 뜻은 아니므로 핵심 흐름을 별도로 확인한다.

## 설정 파일 지도

```text
monitoring/
├── README.md                         # 이 문서: 전체 구조와 시작점
├── METRICS.md                        # 메트릭 수집·운영·검증
├── alloy/
│   ├── metrics-server.alloy          # 서버 EC2 호스트·Actuator 메트릭
│   ├── metrics-database.alloy        # DB EC2 호스트·PostgreSQL 메트릭
│   ├── config-server.alloy           # 백엔드 journal·Nginx 로그
│   └── config-database.alloy         # PostgreSQL 로그
├── prometheus/
│   ├── prometheus.yml                # 자체·Blackbox 수집과 Alertmanager 연결
│   ├── rules/                         # 애플리케이션·인프라·리그 경보
│   └── tests/                         # Prometheus 규칙 테스트
├── alertmanager/alertmanager.yml      # Slack 라우팅·그룹·재알림 주기
├── blackbox/blackbox.yml              # 공개 HTTPS 검사 방식
├── grafana/dashboards/                # 저장소에서 관리하는 대시보드 기준본
└── docs/
    ├── dashboards.md                  # 서버·DB·로그 대시보드 사용법
    ├── logs.md                        # Loki 라벨과 LogQL 예시
    ├── tempo.md                       # 개발 환경 trace 설정과 조회
    ├── alert-policy.md                # 경보 기준과 정책
    └── runbook.md                     # 장애별 대응 절차
```

Grafana UI에서만 수정한 대시보드는 저장소 설정과 달라질 수 있다. 대시보드 변경 시에는
민감한 데이터소스 식별자와 서버 정보를 제거한 export를 검토한 뒤 저장소 기준본과 문서를
같이 갱신한다.

## 변경 전 확인

- 알림 임계값을 바꾸기 전에 정상 범위와 실제 장애 사례를 확인한다.
- 대시보드 색상 임계값과 Prometheus 알림 규칙은 별개다. 색상을 바꿔도 Slack 알림은
  바뀌지 않는다.
- `0`과 데이터 없음은 다르다. 예를 들어 `pg_up=0`은 연결 실패지만 값이 없으면 exporter
  또는 데이터소스 수집부터 확인해야 한다.
- 운영 장애를 만들기 위한 검증은 하지 않는다. 통제된 장애 훈련은 dev에서만 수행한다.
- Webhook, DSN 비밀번호, 내부 주소와 인증 정보는 커밋·로그·스크린샷에 남기지 않는다.

## 저장소 검증

Prometheus 규칙은 Backend CI에서도 검사한다. 로컬에서는 저장소 루트에서 다음을 실행한다.

```bash
docker run --rm --entrypoint /bin/promtool \
  -v "$PWD/monitoring/prometheus:/rules:ro" -w /rules \
  prom/prometheus:v3.5.0 \
  check rules rules/application.yml rules/infrastructure.yml rules/league.yml

docker run --rm --entrypoint /bin/promtool \
  -v "$PWD/monitoring/prometheus:/rules:ro" -w /rules \
  prom/prometheus:v3.5.0 \
  test rules tests/league.test.yml
```

문서만 변경했다면 상대 링크와 실제 설정의 라벨·포트·파일명을 대조하고
`git diff --check`를 통과시킨다.

## 운영 반영 경계

저장소의 파일을 수정했다고 실행 중인 Prometheus, Alertmanager, Alloy, Grafana와 Tempo에
자동 반영되는 것은 아니다. 변경한 구성 요소의 배포·reload 또는 재시작 절차와 실제
적용 결과를 별도로 확인한다. 저장소에 설치 자동화가 없는 구성 요소의 systemd unit 이름,
경로와 권한은 대상 호스트에서 확인하며 문서의 예시를 그대로 가정하지 않는다.
