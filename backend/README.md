# DAYNOMY Backend

DAYNOMY의 **포트폴리오 기록과 AI 분석**을 처리하는 Spring Boot API 서버입니다.

사용자의 보유 자산과 거래 기록을 계산하고, 포트폴리오 분석의 생성·저장·재확인·변경 이력을 관리합니다. 인증, 경제 콘텐츠, 투자 리그와 관리자 기능도 함께 제공합니다.

> 전체 프로젝트 소개는 [루트 README](../README.md)를 확인해 주세요.

## 담당 영역

| 영역            | 주요 책임                                              |
| --------------- | ------------------------------------------------------ |
| 포트폴리오 분석 | 분석 생성·저장·재확인, 근거와 변경 이력 관리           |
| 자산과 거래     | 국내·미국 주식·ETF, 거래 원장, 종가·환율과 수익률 계산 |
| 콘텐츠          | 뉴스·인물·외부 자료 수집, 통합 검색과 관리자 검수      |
| 투자 리그       | 주간 순위, 공개 기록, 복기 알림과 기사 기반 AI 질문    |
| 투자 캘린더     | 주요 일정과 과거 종목 반응 조회                         |
| 이메일 알림     | 중요 종목 자동 분석, 구독·해지와 예약 발송             |
| 인증과 운영     | Google OIDC, JWT, 권한 관리와 관측 가능성              |

## 기술 스택

| 분류              | 기술                                              |
| ----------------- | ------------------------------------------------- |
| Language          | Java 21                                           |
| Framework         | Spring Boot 4.1                                   |
| Database          | PostgreSQL 17                                     |
| ORM               | Spring Data JPA                                   |
| Migration         | Flyway                                            |
| Security          | Spring Security, Google OIDC, JWT                 |
| API Documentation | Springdoc OpenAPI                                 |
| Test              | JUnit, RestAssured, Testcontainers, MockWebServer |
| Storage           | AWS S3                                            |
| Observability     | Actuator, Prometheus, OpenTelemetry               |
| Build             | Gradle 9.5.1                                      |

## 애플리케이션 구조

기본 흐름은 `Controller → Service → Domain → Repository`입니다.

```text
src/main/java/org/grit/daynomy/
├── auth/                 # 로그인, 토큰과 인증·인가
├── member/               # 회원과 프로필
├── portfolio/            # 포트폴리오, 거래와 AI 분석
├── asset/                # 자산 정보
├── market/               # 시장 정보와 종목 분석
├── keyword/              # 경제 키워드 분석
├── exchangerate/         # 환율
├── investmentcalendar/   # 투자 캘린더와 일정 수집
├── league/               # 투자 리그와 순위 집계
├── news/                 # 경제 뉴스
├── content/              # 외부 콘텐츠와 사용자 반응
├── person/               # 주요 인물과 게시물
├── search/               # 통합 검색
├── feedback/             # 사용자 피드백
├── emailsubscription/    # 포트폴리오 이메일 알림
├── external/             # 외부 API 연동
├── deployment/           # 배포 중 작업 소유권 관리
├── config/               # 애플리케이션 설정
└── common/               # 공통 응답, 예외와 로깅
```

계층별 책임은 다음과 같습니다.

- `Controller`: 요청 검증, HTTP 처리와 응답 변환
- `Service`: 트랜잭션과 객체 간 흐름 조율
- `Domain`: 핵심 비즈니스 규칙과 상태 변경
- `Repository`: 데이터 접근

요청 DTO, 응답 DTO와 Domain을 분리하며 Domain 객체를 API 응답으로 직접 노출하지 않습니다.

## 포트폴리오 대시보드 장중 지연 시세 (#683)

`PORTFOLIO_DELAYED_QUOTES_ENABLED=true`로 대시보드 계산에 장중 지연 시세를 활성화한다. 기본값은 `false`다.
`PORTFOLIO_DELAYED_QUOTES_MAX_AGE`의 기본값은 `30m`이며 환경 변수로 조정할 수 있다.
평가에 사용한 지연 시세와 종목별 기준 시각은 `delayedPrice`, `delayedPriceAsOf`로 제공한다.
저장된 당일 장중 시세가 유효 시간을 넘기면 가격을 유지하고 `quoteRefreshPending`을 반환한다.
당일 시세가 없으면 최근 확정 종가를 사용하고, 당일 확정 종가가 있으면 우선 사용한다.
미국 장중 가격에는 종목 현지 기준일 이내의 최근 저장 USD/KRW 환율을 적용한다. 가격이나 환율이 부족하면 해당 종목은 평가 대기 상태로 표시한다.

최근 5분 내 대시보드가 요청한 종목만 각 시장 정규장 중과 마감 후 20분까지 갱신한다.
한 번의 갱신에서 시장별 최대 600종목을 대기 시작 시각 순으로 배정한다.
현재 시장의 남은 회차에 회차당 300콜을 남긴 뒤, 그 회차에서 추가로 쓸 수 있는 예산을 계산한다.
미국장이 열리는 UTC 날짜에는 국내장이 미국에 25,000콜을 남기고, 미국장은 국내에서 쓰지 않은 예산도 사용할 수 있다.
활성 종목의 반복 요청은 순번을 바꾸지 않으며, 실제 조회를 시도한 종목은 뒤로 보낸다.
브라우저 갱신이 늦어져도 10분 이내에 다시 요청하면 기존 순번을 유지한다.
갱신 대상, 시세 캐시 및 일일 호출 예산은 PostgreSQL에서 공유한다. 20종목씩 묶어 요청하고 지연 시세 전용 예산은 UTC 날짜당 50,000종목 호출이다.
예산이 부족하거나 공급자가 조회를 제한하면 받아둔 당일 시세가 있으면 유지하고, 없으면 확정 종가로 평가한다.

국내 휴장일은 저장된 KRX 거래일 달력 또는 KRX 공시를 사용하고, 장중 조회에는 국내 표준 정규장 시간을 적용한다.
미국 휴장일과 조기 마감은 [NYSE가 공개한 2026~2028년 달력](https://www.nyse.com/trade/hours-calendars)을 사용한다.
이후 연도의 거래 일정이나 임시 휴장·조기 마감이 공지되면 `UsQuoteCalendar`를 갱신한다.
운영 활성화 전 [EODHD의 사용자 화면 표시 권한](https://eodhd.com/help/commercial)을 확인한다.

## 로컬 실행

### 요구사항

- JDK 21
- PostgreSQL 17
- Git — Gradle은 저장소의 Wrapper를 사용합니다.

### 데이터베이스 생성

```sql
CREATE DATABASE daynomy;
```

### 환경 설정

`backend/.env` 파일을 생성합니다. 이 파일은 저장소에 커밋하지 않습니다.

```dotenv
DB_URL=jdbc:postgresql://localhost:5432/daynomy
DB_USERNAME=<database-username>
DB_PASSWORD=<database-password>

GOOGLE_CLIENT_ID=<google-client-id>
GOOGLE_CLIENT_SECRET=<google-client-secret>
JWT_SECRET=<jwt-secret>

AWS_S3_PUBLIC_BASE_URL=<public-image-base-url>
PUBLIC_DATA_SERVICE_KEY=<public-data-service-key>

FRONTEND_BASE_URL=http://localhost:5173
COOKIE_SECURE=false
```

AI, S3와 외부 콘텐츠 기능의 추가 설정은 `src/main/resources/application.yaml`을 기준으로 합니다.


### 실행

```bash
./gradlew bootRun
```

API는 `http://localhost:8080`, Swagger UI는 `http://localhost:8080/swagger-ui.html`, 관리 엔드포인트는 `http://localhost:8081`에서 제공합니다.

Google OAuth의 로컬 리디렉션 URI는 다음과 같습니다.

```text
http://localhost:8080/login/oauth2/code/google
```

로컬에서는 프론트엔드와 백엔드 모두 `localhost`를 사용하고 `127.0.0.1`과 혼용하지 않습니다.

## 데이터베이스 마이그레이션

스키마는 Flyway로 관리하며 JPA는 `ddl-auto: validate`로 검증합니다.

- 이미 배포된 마이그레이션 파일을 수정하지 않습니다.
- 변경은 `src/main/resources/db/migration/`에 다음 버전으로 추가합니다.
- 이력 불일치를 초기화나 `repair`로 우회하지 않습니다.

## 테스트와 검증

```bash
# 코드 포맷과 전체 테스트
./gradlew spotlessCheck test

# PR 수준 전체 검증
./gradlew clean build
```

핵심 비즈니스 규칙, API 계약, 인증 경계와 데이터 정합성을 우선 검증합니다. DB 테스트에는 PostgreSQL Testcontainers를 사용합니다.

## 백엔드 CI/CD

| 워크플로 | 실행 조건과 역할 |
| -------- | ---------------- |
| [backend-ci.yml](../.github/workflows/backend-ci.yml) | 지정 경로가 변경된 `dev`·`main` 대상 PR. 포맷·빌드와 `main`·`heavy` 테스트 묶음을 검증 |
| [backend-dev-cd.yml](../.github/workflows/backend-dev-cd.yml) | 지정 경로가 변경된 `dev` push 또는 수동 실행. 개발 빌드·테스트·배포와 명시적인 점검 작업 |
| [backend-cd.yml](../.github/workflows/backend-cd.yml) | 지정 경로가 변경된 `main` push 또는 수동 실행으로 운영 배포. 이 워크플로 자체를 바꾸는 `main` 대상 PR에서는 빌드 검증 |

개발 CD의 `verify_only`, 메모리 실험, 기존 릴리스 작업은 일반 신규 빌드·배포와 별도 경로입니다. 개발 CD는 `backend/docs/**`와 `backend/scripts/**`를 push 경로에서 제외합니다. [루트 부하 테스트](../loadtest/README.md)는 push 대상 경로에 포함되지 않으며, `backend/README.md` 변경은 배포를 시작합니다. 운영 CD의 push 경로에는 `backend/**`가 포함됩니다.

배포 절차와 실험 기록은 다음 문서를 용도에 맞게 확인합니다.

- [배포 전환 ADR](./docs/adr/261124-단일-EC2-백엔드-배포-전환.md): 두 JVM의 트래픽·작업 소유권 전환, 공유 상태와 적용 한계
- [백엔드 배포 절차](./docs/backend-bluegreen-runbook.md): 설치·전환·롤백 절차와 날짜별 개발 검증 기록
- [개발 서버 메모리 준비](./docs/development-memory-bluegreen.md): 개발 환경의 메모리 실험 조건과 수행 결과
- [운영 Blue/Green 적용·검증](./docs/production-bluegreen.md): 운영 최초 이관과 이후 배포, API 공백 비교 조건

최초 설치와 이후 전환을 구분합니다. 문서에 기록된 개발·로컬 실험 결과를 운영 환경의 검증 결과로 해석하지 않습니다.

## 관측 가능성

Actuator와 Prometheus 메트릭, OpenTelemetry 트레이싱, 요청 식별자를 포함한 구조화 로그를 제공합니다. 자세한 구성은 [모니터링 문서](../monitoring/docs)를 확인해 주세요.

## 관련 문서

- [백엔드 ADR](./docs/adr)
- [포트폴리오 일괄 편집](./docs/portfolio-bulk-edit.md)
- [투자리그 문서](../docs/league/README.md)
- [검색 문서](../docs/search/README.md)
- [부하 테스트](./loadtest/README.md)
- [공통 부하 테스트 문서](../docs/loadtest)
- [모니터링 운영 문서](../monitoring/docs)
- [팀 개발 규칙](../AGENTS.md)
