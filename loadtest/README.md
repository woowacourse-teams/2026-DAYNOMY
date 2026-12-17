# DAYNOMY 부하 테스트

| 대상 | 실행 자료 |
| --- | --- |
| 포트폴리오 API 1,000계정 | [실행 및 계정 준비](portfolio/README.md), [k6 시나리오](portfolio/api), [RPS 설정](portfolio/params) |
| 포트폴리오 거래 V1·V2 53계정 | [실행 및 복원](portfolio/transactions/README.md), [스트레스 테스트](portfolio/transactions/STRESS_TEST_RUNBOOK.md) |
| 포트폴리오 분석 | [V1·V2 시나리오와 모의 OpenAI 서버](portfolio/analysis) |
| 리그 | [실행 방법](../docs/league/loadtest.md), [시나리오](league), [시드 SQL](league/sql) |
| 뉴스·콘텐츠 | [시나리오와 실행 도구](news), [뉴스 API 실행 방법](../docs/loadtest/news-user-apis.md) |
| 인증·회원·피드백 | [인증](auth-v1-load.js), [회원](member-v1-load.js), [피드백](feedback-load.js) |
| 배포 및 메모리 실험 | [실행 도구와 결과](experiments/deployment), [메모리 실험 자산](experiments/memory), [배포 실행 문서](../backend/docs/backend-bluegreen-runbook.md) |

GitHub Actions의 개발 k6 워크플로에서 시나리오와 프로필을 선택한다. [시나리오 선택기](resolve-loadtest.mjs)가 실행 파일과 설정을 연결한다. 일반 연결 확인용 스크립트는 `load-test.js`다.

체크아웃에서 Gradle로 생성한 계정과 복원 자료는 `loadtest/.local/`에 저장된다. 이 디렉터리와 로컬 측정 결과는 Git에서 제외한다.

저장소 루트에서 실제 트래픽 없이 회귀 테스트를 실행할 수 있다.

```bash
find loadtest -name .local -prune -o -name '*.test.mjs' -print0 |
  xargs -0 node --experimental-vm-modules --test
```
