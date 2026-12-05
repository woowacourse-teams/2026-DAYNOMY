import { appendFileSync, readdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

function text(value) {
  return value === null || value === undefined ? '-' : String(value);
}

function phaseOf(report) {
  if (report.run?.endsWith('-warmup')) return 'warmup';
  if (report.run?.endsWith('-measure')) return 'measure';
  return 'single';
}

export function summarizeReports(reports, plan = null) {
  const lines = ['## 소식 k6 부하 테스트 결과', ''];
  if (plan) {
    lines.push(
      `- 시나리오: \`${plan.scenario}\``,
      `- 프로필: \`${plan.profile}\``,
      `- 실행 방식: \`${plan.execution}\``,
      `- SHA: \`${plan.gitSha || '-'}\``,
      '',
    );
  }
  if (reports.length === 0) {
    lines.push('결과 JSON이 생성되지 않았습니다.', '');
    return lines.join('\n');
  }
  lines.push(
    '| 단계 | API | RPS | 요청 | p95 | p99 | 오류율 | 누락 |',
    '| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |',
  );
  for (const report of reports) {
    const latency = report.targetLatency || report.latency || {};
    lines.push(
      `| ${phaseOf(report)} | ${text(report.api)} | ${text(report.targetRps)} | ${text(report.actualRequests)}/${text(report.plannedRequests)} | ${text(latency['p(95)'])} ms | ${text(latency['p(99)'])} ms | ${text(report.errorRate)} | ${text(report.droppedIterations)} |`,
    );
  }
  lines.push('');
  const probeReports = reports.filter((report) => report.probeLatency);
  if (probeReports.length > 0) {
    lines.push(
      '### 인기순 피드 최초·반복 프로브',
      '',
      '| 단계 | 최초 프로브 평균 | 반복 프로브 평균 |',
      '| --- | ---: | ---: |',
    );
    for (const report of probeReports) {
      lines.push(
        `| ${phaseOf(report)} | ${text(report.probeLatency.first?.avg)} ms | ${text(report.probeLatency.repeat?.avg)} ms |`,
      );
    }
    lines.push('');
  }
  return lines.join('\n');
}

export function loadResultFiles(directory) {
  const names = readdirSync(directory).filter(
    (name) => name.startsWith('result-') && name.endsWith('.json'),
  );
  let plan = null;
  const reports = [];
  for (const name of names.sort()) {
    const value = JSON.parse(readFileSync(resolve(directory, name), 'utf8'));
    if (name.startsWith('result-news-plan-')) plan = value;
    else if (value.api && value.targetRps) reports.push(value);
  }
  return { plan, reports };
}

const invokedPath = process.argv[1]
  ? pathToFileURL(resolve(process.argv[1])).href
  : null;
if (invokedPath === import.meta.url) {
  try {
    const directory = resolve(process.argv[2] || 'loadtest');
    const { plan, reports } = loadResultFiles(directory);
    const summary = summarizeReports(reports, plan);
    if (process.env.GITHUB_STEP_SUMMARY) {
      appendFileSync(process.env.GITHUB_STEP_SUMMARY, `${summary}\n`);
    } else {
      console.log(summary);
    }
  } catch (error) {
    console.error(error instanceof Error ? error.message : String(error));
    process.exitCode = 1;
  }
}
