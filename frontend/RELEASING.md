# 프론트엔드 릴리스와 배포 복구

`dev`·`main` 변경은 검사·빌드 후 각각 개발·운영 EC2에 자동 배포합니다.

새 이미지의 시작 구간 상태 검사는 Docker Engine 25 이상에서 지원하는
`start-interval`을 사용합니다. 개발·운영 배포 호스트의 `docker version`을 확인합니다.
시작 유예 구간(최대 10초)에는 1초 간격으로 준비 상태를 확인하고,
정상 판정 후에는 30초 간격을 유지합니다.
정상 판정 전에 트래픽을 전환하지 않습니다.

일반 검사·환경별 빌드와 Docker 배포 검증은 병렬로 실행되며, 두 job의 성공 후에만
이미지를 발행합니다. 타입 검사는 이미지 재사용 여부와 관계없이 한 번 수행하고,
새 빌드는 Vite를 직접 호출해 타입 검사를 반복하지 않습니다.
Sentry 소스맵 업로드는 빌드 job에서 실행하고, 소스맵을 제거한
결과물만 아티팩트로 전달합니다. 발행 job 재실행은 빌드 job이 출력한 아티팩트 ID를
사용합니다. 아티팩트 보관 기간인 7일이 지난 경우에는 빌드 job부터 다시 실행합니다.

## 버전 릴리스

| 구분  | 증가할 때                                                |
| ----- | -------------------------------------------------------- |
| Major | 사용자·관리자 화면의 기존 사용 방식과 호환되지 않는 변경 |
| Minor | 기존 사용 방식을 유지하는 기능 추가                      |
| Patch | 기존 기능의 오류 수정                                    |

1. `dev` 기준의 작업 브랜치에서 `package.json`·`package-lock.json` 버전을 올리고
   [CHANGELOG.md](CHANGELOG.md)를 갱신합니다. 이번 릴리스 대상은 `2.0.11`입니다.

   ```bash
   cd frontend
   npm version 2.0.11 --no-git-tag-version
   ```

2. `dev`에서 확인한 뒤 `main`에 병합합니다. 포맷·린트·타입 검사·테스트·빌드와
   배포 검증이 모두 성공하면 해당 커밋에 `v2.0.11` Git tag를 생성합니다.
3. Git tag·이미지 버전·Sentry release가 일치하는지 확인하고 공개 기능을 직접 확인합니다.
   자동 검사는 프론트 HTML, `/api/news`, `/api/auth/csrf`, Google 로그인 리디렉션까지입니다.

실패하면 Git tag를 만들지 않습니다. 재시도 시 같은 커밋의 기존 버전 이미지를 재사용합니다.
버전은 개발자가 올리며, 이미 태그가 있는 버전의 후속 변경은 SHA 이미지로 배포합니다.

## v2.0.11 반영 순서

이번 버전 준비 작업은 이슈 #992와 `codex/chore/FE/#992-release-2.0.11` 브랜치에서 진행합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.11`인지 확인하고, `CHANGELOG.md`의 v2.0.11 기록을 검토합니다. `Unreleased`는 다음 릴리스용으로 유지합니다.
2. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 기존 릴리스 스크립트 검사를 완료하고, 버전 준비 PR을 `dev`에 먼저 반영합니다.
3. 운영 릴리스 #986의 범위는 #979의 포트폴리오 분석 공유 서비스 내부 구조 개선, #983의 뉴스 AI 작업 재시도·제한시간 및 취소 처리, #985의 이메일 스케줄러 종료 시 미래 예약 취소와 이번 버전 준비입니다. 공개 API 호환성을 유지하는 수정이며 DB 마이그레이션·JVM·메모리·배포 제어기는 변경하지 않습니다. 아직 dev에 머지하지 않은 PR은 포함하지 않습니다.
4. `dev → main` 릴리스 PR의 제목·본문을 `v2.0.11`과 최종 변경 범위로 갱신하고 새 head의 CI·팀원 승인을 확인합니다. 백엔드 변경이 포함되므로 같은 커밋의 운영 백엔드 CD가 성공한 뒤 프론트엔드를 전환합니다.
5. 운영 배포 성공 후 `v2.0.11` 태그·GHCR 이미지·Sentry release와 배포 커밋을 대조합니다. 이메일 스케줄러 종료 대기는 기존 운영 종료 요청→JVM 종료 약30.6초와 수정 버전의 실제 로그로 비교하며, 측정 전에는 개선 수치를 확정하지 않습니다. 실행 중 발송·배치를 중단해 측정하지 않습니다.

## v2.0.10 반영 순서

이번 버전 준비 작업은 이슈 #970과 `chore/FE/#970` 브랜치에서 진행합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.10`인지 확인하고, `CHANGELOG.md`의 v2.0.10 변경 내용을 검토합니다. `Unreleased`는 다음 릴리스용으로 유지합니다.
2. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/FE/#970 → dev` PR의 CI 결과를 확인합니다.
3. 백엔드 API와 DB 마이그레이션 `V90~V99`를 프론트엔드보다 먼저 반영합니다. 공유 링크를 재발급·복구할 수 있도록 `PORTFOLIO_SHARE_TOKEN_ENCRYPTION_SECRET`이 배포 간 동일하게 유지되는지 확인합니다.
   운영 push에 백엔드 변경이 있으면 프론트 전환은 같은 커밋의 운영 백엔드 CD 성공을 기다립니다.
   최초 Blue/Green 설치 전에는 백엔드 CD가 JAR만 준비하고 중단하며, 기존 프론트는 유지됩니다.
   승인된 최초 설치 후 백엔드 실패 job을 재실행하고, 성공한 뒤 프론트 실패 job을 재실행합니다.
   백엔드 변경이 없는 프론트 단독 push에는 이 대기를 적용하지 않습니다.
4. 개발 환경에서 포트폴리오 분석 공유·추가 설명·비공개 의견과 답글·구성 변경안 분석·검토안 저장 흐름을 확인합니다. 공유 페이지가 검색 결과에 노출되지 않고 만료·철회된 링크가 차단되는지도 확인합니다.
5. 관리자 업종·종목 연결과 수집 소식 일괄 승인, 영문 콘텐츠 제목 번역과 종목 자동 연결을 확인합니다. 거래 등록 중 연결이 끊긴 뒤 재시도해도 동일 거래가 한 번만 반영되는지 확인합니다.
6. `dev → main` 릴리스 PR에 실제 검증 결과를 적고 운영 배포 후 `v2.0.10` 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인합니다.

## v2.0.9 반영 순서

이번 버전 준비 작업은 이슈 #895와 `chore/FE/#895` 브랜치에서 진행합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.9`인지 확인하고, `CHANGELOG.md`의 v2.0.9 변경 내용을 검토합니다. `Unreleased`는 다음 릴리스용으로 유지합니다.
2. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/FE/#895 → dev` PR의 CI 결과를 확인합니다.
3. 포트폴리오 분석의 반대 근거·가격 흐름·최신 사실과 정정 근거가 응답에 반영되고, 분석 갱신 상태가 화면에 표시되는지 확인합니다. 거래 이력이 없는 계정에서는 시작 화면과 예시 분석 체험을 확인합니다.
4. 소식 홈의 최신순·인기순 전환과 종목·출처별 빈 화면을 확인하고, 검색의 빈 결과와 오류 안내를 확인합니다.
5. 투자 리그의 주차 이동·날짜 표시·빈 순위·잠정 순위를 확인하고, NYSE 공식 거래일 동기화와 달력 재집계가 정상 동작하는지 확인합니다.
6. `dev → main` 릴리스 PR에 실제 검증 결과를 적고 운영 배포 후 `v2.0.9` 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인합니다.

## v2.0.8 반영 순서

이번 버전 준비 작업은 이슈 #874와 `chore/EF/#874` 브랜치에서 진행합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.8`인지 확인하고, `CHANGELOG.md`의 v2.0.8 변경 내용을 검토합니다. `Unreleased`는 다음 릴리스용으로 유지합니다.
2. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/EF/#874 → dev` PR의 CI 결과를 확인합니다.
3. 소식 피드·키워드 이슈 생성·AI 이미지 후보·리그 집계 안내·지연 시세 API를 함께 반영하고, DB 마이그레이션 `V88~V89` 적용을 확인합니다. 지연 시세는 백엔드 설정 `PORTFOLIO_DELAYED_QUOTES_ENABLED`가 활성화된 환경에서 확인합니다.
4. 개발 환경에서 소식 페이지 이동, 관리자 이슈·이미지 생성, 대시보드 시세와 갱신 상태, 리그 집계 안내, 시장 분석 오류 복구를 확인합니다.
5. `dev → main` 릴리스 PR에 실제 검증 결과를 적고 운영 배포 후 `v2.0.8` 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인합니다.

## v2.0.7 반영 순서

이번 버전 준비 작업은 이슈 #825와 `chore/FE/#825` 브랜치에서 진행합니다. 버전 파일·CHANGELOG만으로 운영 배포 완료를
판단하지 않으며 다음 순서로 확인합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.7`인지 확인합니다. 이미 변경되었다면 `npm version`을 다시 실행하지 않습니다.
2. `CHANGELOG.md`의 `## v2.0.7`에 v2.0.6 이후 변경이 정리되어 있는지 확인하고, `Unreleased`는 다음 릴리스용으로 유지합니다.
3. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/FE/#825 → dev` PR의 CI 결과를 확인합니다.
4. 백엔드의 외부 영문 종목 소식 번역·수정 API와 AI 뉴스 주제 중복 방지·생성 이력 관리를 함께 반영합니다. 뉴스 생성 주제 저장을 위한 DB 마이그레이션 `V87`의 적용을 확인합니다.
5. 개발 환경에서 예정된 일정의 이전 달 이동 제한과 비활성화 표시를 확인합니다. 관리자 API로 영문 소식의 번역·수정과 동일 시장 뉴스 생성의 동시 실행 차단·최근 주제 중복 방지를 확인합니다.
6. `dev → main` 릴리스 PR에 버전·변경 내용·실제 검증 결과를 적습니다.
7. 운영 프론트 배포와 자동 `v2.0.7` 태그 발행을 확인합니다. 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인하고 운영 기능을 직접 점검합니다.

## v2.0.6 반영 순서

이번 버전 준비 작업은 이슈 #784와 `chore/FE/#784` 브랜치에서 진행합니다. 버전 파일·CHANGELOG만으로 운영 배포 완료를
판단하지 않으며 다음 순서로 확인합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.6`인지 확인합니다. 이미 변경되었다면 `npm version`을 다시 실행하지 않습니다.
2. `CHANGELOG.md`의 `## v2.0.6`에 v2.0.5 이후 변경이 정리되어 있는지 확인하고, `Unreleased`는 다음 릴리스용으로 유지합니다.
3. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/FE/#784 → dev` PR의 CI 결과를 확인합니다.
4. 백엔드의 투자 복기 질문·알림 API, PMF 설문 제출·집계 API, 미국 거래일 달력 복구와 종목 자동 연결 보완을 함께 반영합니다. 복기 알림과 PMF 설문 저장을 위한 DB 마이그레이션 `V85~V86`의 적용을 확인합니다.
5. 개발 환경에서 복기 작성 도우미·알림 주기·초안 보존, PMF 설문 표시·제출·오늘 숨김, 서비스 소개, 트렌딩 썸네일, 투자 리그 주간 수익률과 관리자 미국 종목 검색을 확인합니다.
6. `dev → main` 릴리스 PR에 버전·변경 내용·실제 검증 결과를 적습니다. 복기·PMF 설문의 GA4·PostHog 수신과 개인정보 제외 여부는 로컬 모의 전송 결과와 별도로 확인합니다.
7. 운영 프론트 배포와 자동 `v2.0.6` 태그 발행을 확인합니다. 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인하고 운영 기능을 직접 점검합니다.

## v2.0.5 반영 순서

이번 버전 준비 작업은 이슈 #777과 `chore/FE/#777` 브랜치에서 진행합니다. 버전 파일·CHANGELOG만으로 운영 배포 완료를
판단하지 않으며 다음 순서로 확인합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.5`인지 확인합니다. 이미 변경되었다면 `npm version`을 다시 실행하지 않습니다.
2. `CHANGELOG.md`의 `## v2.0.5`에 v2.0.4 이후 변경이 정리되어 있는지 확인하고, `Unreleased`는 다음 릴리스용으로 유지합니다.
3. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/FE/#777 → dev` PR의 CI 결과를 확인합니다.
4. 백엔드의 일괄 보유잔고 등록·정정·CSV 거래 가져오기, 이메일 구독·분석 관리·자동 분석·수동 확인 제한, 미국 종목 리그·자동 동기화와 인물 페이지네이션 API를 함께 반영합니다. v2.0.4 이후 DB 마이그레이션 `V69~V84`의 적용을 확인합니다. V69는 로그아웃 세션 폐기, `V70~V71`은 CSV 중복 방지·외화 평단가, `V72~V73`은 리그 보유 이유·미국 거래일, `V74~V84`는 이메일 구독·발송·자동 분석·수동 확인 제한을 지원합니다.
5. 개발 환경에서 일괄편집·CSV 미리보기·중복 방지, 이메일 구독·해지·재구독, 분석 진행·잔여 횟수, 관리자 분석 검토, 미국 종목 리그·집계 기준일, 인물 페이지 이동과 서비스 소개를 확인합니다. 개발 도메인의 비회원·일반 회원 접근 제한과 관리자 접근도 확인합니다. 이메일은 백엔드 발송 설정·예약 작업 상태를 확인한 뒤 구독 계정의 실제 수신·해지까지 점검합니다.
6. `dev → main` 릴리스 PR에 버전·변경 내용·실제 검증 결과를 적습니다. 운영의 GA4·PostHog 수신과 개인정보 제외 여부는 로컬 모의 전송 결과와 별도로 확인합니다.
7. 운영 프론트 배포와 자동 `v2.0.5` 태그 발행을 확인합니다. 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인하고 운영 기능을 직접 점검합니다.

## v2.0.4 반영 순서

이번 버전 준비 작업은 이슈 #734와 `chore/FE/#734` 브랜치에서 진행합니다. 버전 파일·CHANGELOG만으로 운영 배포 완료를
판단하지 않으며 다음 순서로 확인합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.4`인지 확인합니다. 이미 변경되었다면 `npm version`을 다시 실행하지 않습니다.
2. `CHANGELOG.md`의 `## v2.0.4`에 v2.0.3 이후 변경이 정리되어 있는지 확인하고, `Unreleased`는 다음 릴리스용으로 유지합니다.
3. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/FE/#734 → dev` PR의 CI 결과를 확인합니다.
4. 개발·운영 배포에서 포트폴리오 검색·간편 매수·보유 자산 필터, 소식 홈·상세, 관리자 피드백·미국 종목 동기화와 공개 페이지 초기 화면을 확인합니다.
5. `dev → main` 릴리스 PR에 버전·변경 내용·실제 검증 결과를 적습니다. 피드백 상세 정보, 미국 종목 한글명과 거래 시각을 위한 백엔드 API·DB 마이그레이션 V64~V66이 함께 반영되는지 확인합니다.
6. 운영 프론트 배포와 자동 `v2.0.4` 태그 발행을 확인합니다. 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인하고 운영 기능을 직접 점검합니다.

## v2.0.3 반영 순서

이번 버전 준비 작업은 이슈 #722와 `chore/FE/#722` 브랜치에서 진행합니다. 버전 파일·CHANGELOG만으로 운영 배포 완료를
판단하지 않으며 다음 순서로 확인합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.3`인지 확인합니다. 이미 변경되었다면 `npm version`을 다시 실행하지 않습니다.
2. `CHANGELOG.md`의 `## v2.0.3`을 확인하고, `Unreleased`는 다음 릴리스용으로 유지합니다.
3. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/FE/#722 → dev` PR의 CI 결과를 확인합니다.
4. `dev → main` 릴리스 PR에 버전·변경 내용·실제 검증 결과를 적습니다.
5. 운영 프론트 배포와 자동 `v2.0.3` 태그 발행을 확인합니다. 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인하고 운영 기능을 직접 점검합니다.

## v2.0.2 반영 순서

이번 버전 준비 작업은 이슈 #651과 `chore/FE/#651` 브랜치에서 진행합니다. 버전 파일·CHANGELOG만으로 운영 배포 완료를
판단하지 않으며 다음 순서로 확인합니다.

1. `package.json`과 `package-lock.json`의 최상위·루트 패키지 버전이 모두 `2.0.2`인지 확인합니다. 이미 변경되었다면 `npm version`을 다시 실행하지 않습니다.
2. `CHANGELOG.md`의 `## v2.0.2`에 v2.0.1 이후 변경을 정리하고, `Unreleased`는 다음 릴리스용으로 유지합니다.
3. 작업 브랜치에서 포맷·린트·타입 검사·테스트·빌드와 릴리스 스크립트 검사를 완료하고, `chore/FE/#651 → dev` PR의 CI 결과를 확인합니다.
4. 개발·운영 배포에서 포트폴리오 분석·자산 요약·자산 추이·소식 패널의 배치와 사용자 도메인의 관리자 경로 이동, 팀원 도메인의 로그인·권한 확인, 사용자 화면, `/admin/**`, 분석 수집 제외를 확인합니다.
5. `dev → main` 릴리스 PR에 버전·변경 내용·실제 검증 결과를 적습니다. 운영 DNS·TLS 인증서와 Nginx가 `staff.daynomy.com`을 지원하고, 백엔드의 사용자·팀원 도메인별 Google OAuth 리디렉션 설정이 대상 환경에 반영되어 있는지 확인합니다.
6. 운영 프론트 배포·두 도메인 라우팅 검증과 자동 `v2.0.2` 태그 발행을 확인합니다. 태그·GHCR 이미지·Sentry release가 같은 배포 커밋을 가리키는지 확인하고 운영 기능을 직접 점검합니다.

개발·운영 GitHub Environment에는 `VITE_POSTHOG_PROJECT_TOKEN`·`VITE_POSTHOG_HOST`를 각각
설정할 수 있습니다. 두 값이 모두 있을 때만 PostHog를 사용하고, 값 변경 후 다시 빌드합니다.
설정 상세 내용은 [프론트 README](README.md#환경별-배포)를 따릅니다.

다음 명령은 로컬 검증이며 실제 개발·운영 배포 검증을 대신하지 않습니다.

```bash
cd frontend
npm run format:check
npm run lint
npm run typecheck
npm test
npm run build
bash scripts/test-release-version.sh
# 브라우저 흐름과 Docker 배포 검증은 해당 실행 환경에서 수행
npm run test:e2e
bash scripts/test-deploy-frontend.sh
```

일반 `npm run build`의 정적 파일에는 릴리스 버전이 별도로 표시되지 않습니다. 운영 CI는
`resolve-release-version.sh`의 `image_tag`를 Docker 이미지 태그·`org.opencontainers.image.version`
라벨과 `SENTRY_RELEASE`에 공통으로 사용합니다. 새 릴리스에서는 세 값이 `v2.0.11`인지 확인합니다.
HTML의 `daynomy-deployment` 메타 태그는 버전 대신 환경·커밋을 기록하므로 같은 이미지의
`org.opencontainers.image.revision`과 커밋이 일치하는지 대조합니다.

프론트 `v2.0.10` 버전은 백엔드 Gradle 버전, OpenAPI 버전, 분석 스키마·알고리즘 버전,
브라우저 저장 키 버전과 독립적입니다. 이 값들은 단순 릴리스 번호 변경에 맞춰 올리지 않습니다.

## 무중단 배포와 자동 롤백

각 EC2에서 `frontend-3000`·`frontend-3001`을 번갈아 사용합니다.
같은 환경은 한 번에 하나씩 배포하고 개발·운영은 독립적으로 실행합니다.

```text
현재 컨테이너 서비스 유지
└─ 이전 Nginx 요청 종료 확인 → 대기 포트에 새 컨테이너 실행
   └─ 상태·이미지 ID·환경·커밋 검증 → 해시 자산 보관
      └─ 호스트 Nginx upstream 변경·설정 검사·reload
         ├─ 공개 HTML 검증 성공 → 이전 컨테이너를 복구용으로 유지
         └─ 실패 → 이전 upstream으로 복구·재검증
```

- 전환·롤백에 노출된 컨테이너는 진행 중 요청 종료 후 재사용합니다. 120초를 넘으면 배포를 중단하고 재시도합니다.
- 복구해도 Actions는 실패이며 새 Git tag를 만들지 않습니다.
- API·OAuth 검사 실패는 프론트 롤백 대상이 아닙니다. 백엔드·DB는 변경하지 않습니다.
- 무중단 범위는 프론트 버전 교체입니다. 최초 배포에는 이전 컨테이너가 없으며 롤백 실패·서버 장애는 수동 복구합니다.

## EC2 최초 설정

개발·운영 EC2 각각의 저장소 `frontend` 디렉터리에서 **최초 한 번** 설정합니다.
이후 upstream 파일을 초기화하지 않습니다. 기존 인증서·API·OAuth 설정은 유지합니다.
Runner 사용자가 비대화형 `sudo`로 설정 설치·Nginx 검사·reload를 실행할 수 있어야 합니다.

```bash
sudo install -d -o "$(id -un)" -g "$(id -gn)" -m 755 /opt/daynomy/frontend/assets
if docker inspect frontend >/dev/null 2>&1; then
  docker cp frontend:/usr/share/nginx/html/assets/. /opt/daynomy/frontend/assets/
fi
sudo install -m 644 host-nginx.upstream.conf /etc/nginx/conf.d/daynomy-frontend-upstream.conf
```

기존 `server` 블록에 아래 화면·해시 자산 설정을 적용합니다. 기존 프록시 헤더는 유지하고,
`add_header`의 상속 변경을 고려해 기존 보안 헤더도 해당 location에 적용합니다.
진행 중 요청을 강제 종료하는 `worker_shutdown_timeout`은 설정하지 않습니다.

```nginx
location ~ "^/assets/([^/]+-[A-Za-z0-9_-]{8}\.[^/]+)$" {
    alias /opt/daynomy/frontend/assets/$1;
    add_header Cache-Control "public, max-age=31536000, immutable";
}

location / {
    proxy_pass http://daynomy_frontend;
    add_header X-Daynomy-Frontend $upstream_addr always;
    # 기존 proxy_set_header 설정 유지
}
```

```bash
sudo nginx -t && sudo systemctl reload nginx
```

운영 DNS에서 `staff.daynomy.com`이 같은 프론트엔드 호스트를 가리키고 TLS 인증서가 해당 이름을
포함하도록 설정합니다. 팀원 도메인의 `/api`, `/oauth2`, `/login/oauth2`도 사용자 도메인과 같은
백엔드로 전달하고, 원래 `Host`와 `X-Forwarded-Proto` 헤더를 유지해야 OAuth 콜백과 host-only
인증 쿠키가 팀원 도메인에 남습니다. `daynomy.com/admin/**`의 앱 라우팅은 사용자 홈으로
이동합니다. 팀원 도메인은 로그인과 `ADMIN` 역할을 확인한 뒤 사용자 도메인과 동일한 화면을
제공하고, `/admin/**`로 직접 접근하면 기존 관리자 화면을 제공합니다.

```nginx
server {
    server_name staff.daynomy.com;

    location /api/ { proxy_pass http://127.0.0.1:8080; }
    location /oauth2/ { proxy_pass http://127.0.0.1:8080; }
    location /login/oauth2/ { proxy_pass http://127.0.0.1:8080; }
    location / { proxy_pass http://daynomy_frontend; }
}
```

실제 설정에는 기존 사용자 도메인과 동일한 `proxy_set_header`, 보안 헤더, 인증서 설정을 함께
적용합니다. 설정 후 `staff.daynomy.com/`의 로그인·권한 확인과 일반 사용자 화면,
`staff.daynomy.com/admin`, Google 로그인 복귀, 관리자 API의 401·403·정상 응답을 확인합니다.
팀원 도메인에서는 GA4와 PostHog를 초기화하지 않으며 Sentry는 유지합니다.

`/etc/nginx/nginx.conf`가 `/etc/nginx/conf.d/*.conf`를 http 블록에서 include하는지 확인합니다.
첫 배포는 기존 `frontend:3000`을 유지한 채 3001로 전환하고,
다음 배포에서 진행 중 요청이 끝난 뒤 기존 단일 컨테이너를 정리합니다.
개발·운영 모두 저장소의 `compose.yml`을 사용합니다.

## 캐시와 이전 자산

| 대상                         | 정책                                  |
| ---------------------------- | ------------------------------------- |
| 공개 HTML·sitemap            | `no-store`                            |
| CSR 셸·해시 없는 public 파일 | `no-cache`                            |
| 콘텐츠 해시가 있는 정적 파일 | 호스트 Nginx에서 1년 `immutable` 캐시 |
| 없는 `/assets/` 파일         | 404 반환, 장기 캐시 미적용            |

이전 HTML에서도 파일을 읽을 수 있도록 해시 자산을 `/opt/daynomy/frontend/assets`에 누적 보관합니다.
디스크 사용량을 확인하고, 지원할 이전 버전 기간을 정하기 전에는 일괄 삭제하지 않습니다.

## 버전·실패 원인 확인

Actions의 **Frontend deployment** 요약에서 버전·커밋·복구 결과를 확인합니다.
**Frontend CD stages** 요약에는 GHCR 로그인·이미지 다운로드·배포·API/OAuth 검사의 결과가 표시됩니다.
로그인은 2분, 이미지 다운로드는 5분을 넘으면 실패하고 배포를 시작하지 않습니다.
배포 로그와 요약의 `Stage`에서 이미지·호스트 검사, 이전 버전 확인, 요청 종료 대기,
자산 보관, 후보 컨테이너 실행·검증, Nginx 전환, 공개 응답 검증 중 어디서 멈췄는지 확인합니다.

AWS IAM·SSH 없이 개발·운영 서버 상태를 확인하려면 Actions의 **Diagnose deployment runner**를
수동 실행하고 `target_environment`를 선택합니다. 기본값은 `development`이며 `frontend-dev` 러너를
사용합니다. `production`은 `frontend-prod` 러너를 사용합니다. 진단 코드가 반영된 브랜치에서
실행하며, 기본 브랜치에도 해당 workflow가 반영돼 있어야 합니다.
서버 자원·서비스 상태와 GitHub/GHCR/아티팩트 저장소 연결을 읽기 전용으로 조회합니다.
`log_period`의 기본값 `last-hour`는 진단 실행 시점부터 최근 1시간의 러너·시스템 로그를
조회하고 오류 유형·시각만 출력합니다. `incident-2026-10-06`은 기존 장애 시간대인
2026-10-06 06:00~10:00 UTC를 조회합니다. 배포 실패 후 진단을 실행해 해당 시간대의 기록을 확인합니다.
조회 권한 부족·로그 삭제·분류되지 않은 오류는 결과가 없을 수 있습니다.
익명 연결 검사는 인증된 이미지·아티팩트 다운로드 성공을 보장하지 않습니다.
진단과 시간 제한 추가 후에도 실제 배포 성공 여부와 별개로 당시 지연 원인을 확인해야 합니다.

### Runner OOM 자동 복구

`mode`의 기본값은 `diagnose`이며 서버를 변경하지 않습니다. OOM 또는 runner 종료가 확인되면,
진단에서 `Read runner service supervision`이 정확히 하나의 Actions runner systemd 서비스를 찾는지
먼저 확인한 뒤 같은 workflow를 `mode=repair`로 한 번 실행합니다. 복구 모드는 다음만 적용합니다.

- `/swapfile` 2 GiB를 만들고 `/etc/fstab`에 등록해 재부팅 뒤에도 사용합니다. 파일시스템 여유가
  3 GiB 미만이거나 기존 `/swapfile` 크기가 다르면 중단합니다.
- runner systemd 서비스에 `Restart=always`, 5초 재시작 간격, 부팅 시 활성화를 설정합니다.

실행 중인 runner 서비스는 재시작하지 않으므로 진행 중인 배포를 끊지 않습니다. 복구 완료 후
같은 workflow를 기본 `diagnose` 모드로 다시 실행해 `SwapTotal`, `Restart=always`,
`UnitFileState=enabled`를 확인합니다. 커널 자체가 중단되거나 swap을 반복 사용한다면 임시 복구가
아니라 EC2 메모리 증설이 필요합니다.

### GHCR 이미지 다운로드 거부

`docker login`이 성공한 뒤 `docker pull`이 `denied`로 끝나면 이미지가 없거나 EC2 네트워크가
끊긴 문제는 아닙니다. 먼저 GitHub 조직의 `2026-daynomy-frontend` package 설정에서
**Manage Actions access**의 `2026-DAYNOMY` 역할이 `Read` 이상인지 확인합니다. 이미 `Read`,
`Write`, `Admin`이면 권한을 변경하지 않습니다. workflow의 `GITHUB_TOKEN`과 `packages: read`
권한은 유지하며 장기 PAT로 대체하지 않습니다. 같은 이미지의 직전 성공 deployment와 비교한 뒤
실패한 deployment job을 재실행해 새 job token으로 pull 성공을 확인합니다. 배포 workflow는 pull
실패 시 GHCR에 다시 인증한 뒤 최대 세 번 시도합니다. 세 번 모두 실패하면 배포를 시작하지 않고,
실패 시각·이미지 태그·job 로그를 보존해 GitHub Packages 지원 또는 조직 권한 설정을 점검합니다.

EC2에서는 upstream·응답 포트·이미지 라벨·공개 HTML을 대조합니다. 운영은 도메인을 바꿉니다.

```bash
cat /etc/nginx/conf.d/daynomy-frontend-upstream.conf
curl -I https://dev.daynomy.com/ # X-Daynomy-Frontend와 upstream 포트 대조
curl -I https://dev.daynomy.com/assets/index-실제해시.js
docker ps --filter name=frontend
# upstream 포트가 3001인 경우
active_image="$(docker inspect frontend-3001 --format '{{.Image}}')"
docker image inspect "$active_image" --format 'version={{index .Config.Labels "org.opencontainers.image.version"}} commit={{index .Config.Labels "org.opencontainers.image.revision"}}'
curl --fail --silent --header 'Cache-Control: no-cache' https://dev.daynomy.com/ \
  | grep -o 'name="daynomy-deployment" content="[^"]*"'
```

실패하면 Actions의 첫 오류, `sudo nginx -t`, 해당 컨테이너의 `docker inspect`·`docker logs`를 확인합니다.
파일과 실제 연결 포트가 다르면 정상 컨테이너로 upstream을 수정하고 검사·reload합니다.
로그 공유 전 개인정보·인증 정보를 가립니다.

## 이전 버전 수동 재배포

운영 EC2의 저장소 `frontend` 디렉터리에서 현재 백엔드와 호환되는 GHCR 버전을 선택합니다.

```bash
export FRONTEND_IMAGE=ghcr.io/woowacourse-teams/2026-daynomy-frontend:v1.0.0
docker login ghcr.io
docker pull "$FRONTEND_IMAGE"
export COMPOSE_FILE="$PWD/compose.yml" DEPLOY_ENV=production DEPLOY_URL=https://daynomy.com
export DEPLOY_VERSION="$(docker image inspect "$FRONTEND_IMAGE" --format '{{index .Config.Labels "org.opencontainers.image.version"}}')"
export GITHUB_SHA="$(docker image inspect "$FRONTEND_IMAGE" --format '{{index .Config.Labels "org.opencontainers.image.revision"}}')"
bash scripts/deploy-frontend.sh
```

재배포 후 화면·API를 확인합니다. 다음 `main` 자동 배포가 실행되면 해당 커밋의 이미지로 전환합니다.

## 검증

Docker·Compose·Python 3 환경에서 연속 요청·진행 중 응답·이전 자산·롤백을 검증합니다.
테스트 응답은 전환·롤백과 슬롯 재사용 차단을 확인할 때까지 열린 상태로 유지한 뒤
명시적으로 완료시킵니다. 고정 전송 시간을 기다리지 않으며, 응답 본문이 온전히
도착하는지와 기존 자산이 계속 제공되는지를 함께 확인합니다.

```bash
cd frontend
bash scripts/test-deploy-frontend.sh
```

병합 후 개발 사이트에서 전환·롤백·캐시와 공개·관리자 기능을 확인한 뒤 운영에 적용합니다.
