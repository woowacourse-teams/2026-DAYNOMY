export function asyncConfig(env) {
  const integer = (key, fallback, max) => {
    const n = Number(env[key] ?? fallback);
    if (!Number.isSafeInteger(n) || n < 1 || n > max) throw new Error(`Invalid ${key}`);
    return n;
  };
  const mode = env.MODE || 'read';
  if (!['read', 'create', 'reuse', 'refresh', 'burst'].includes(mode)) throw new Error('Invalid MODE');
  const match = /^(\d+)(s|m)$/.exec(env.DURATION || '1m');
  const seconds = match ? Number(match[1]) * (match[2] === 'm' ? 60 : 1) : 0;
  if (!Number.isSafeInteger(seconds) || seconds < 1 || seconds > 300) throw new Error('DURATION must be 1s..5m');
  const rps = integer('RPS', 1, 500);
  const startsPerMinute = integer('STARTS_PER_MINUTE', 6, 120);
  const burst = integer('BURST_USERS', 10, 100);
  const observeSeconds = integer('OBSERVE_SECONDS', 330, 600);
  const requestSeconds = integer('REQUEST_TIMEOUT_SECONDS', 10, 30);
  const expected = mode === 'burst' ? burst : Math.ceil(seconds * (mode === 'read' ? rps : startsPerMinute / 60));
  const vus = integer('VUS', mode === 'read' ? Math.max(2, rps * 2) : expected, 1000);
  const run = env.RUN || 'local';
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(run)) throw new Error('Invalid RUN');
  const cache = env.CACHE_CONDITION || 'unknown';
  const apiMode = env.API_MODE || 'fake';
  if (!['unknown', 'warm', 'cold', 'mixed'].includes(cache) || !['fake', 'real'].includes(apiMode)) throw new Error('Invalid cache/API condition');
  return { mode, seconds, rps, startsPerMinute, burst, observeSeconds, requestSeconds, expected, vus, run, cache, apiMode };
}

export function reportAsync(data, config) {
  const count = name => data.metrics[`async_${name}`]?.values?.count || 0;
  const max = name => data.metrics[`async_${name}`]?.values?.max || 0;
  const attempted = count('attempts');
  const finished = count('finished');
  const interrupted = Math.max(0, attempted - finished);
  const arrivalSeconds = config.mode === 'burst' ? max('dispatch_offset_ms') / 1000 : config.seconds;
  const observedSeconds = Math.max(arrivalSeconds, max('end_offset_ms') / 1000);
  const observationComplete = interrupted === 0;
  const perMinute = (n, seconds) => seconds > 0 ? n * 60 / seconds : null;
  const counters = Object.fromEntries(Object.entries(data.metrics)
    .filter(([key, metric]) => key.startsWith('async_') && metric.type === 'counter')
    .map(([key, metric]) => [key.slice(6), metric.values.count]));
  const latencies = Object.fromEntries(Object.entries(data.metrics)
    .filter(([key, metric]) => key.startsWith('async_') && metric.type === 'trend' && !key.includes('offset'))
    .map(([key, metric]) => [key.slice(6), { ...metric.values, samples: count(`${key.slice(6)}_samples`) }]));
  const api = {};
  for (const name of ['read', 'submit', 'refresh', 'poll']) {
    const requests = count(`${name}_requests`);
    const generating = count(`${name}_arrival_requests`);
    api[name] = {
      requests, failures: count(`${name}_errors`), errorRate: requests ? count(`${name}_errors`) / requests : null,
      targetRps: name === 'poll' || config.mode === 'burst' ? null :
        name === 'read' ? (config.mode === 'read' ? config.rps : 0) :
          name === (config.mode === 'refresh' ? 'refresh' : 'submit') && config.mode !== 'read' ? config.startsPerMinute / 60 : 0,
      arrivalRps: config.mode !== 'burst' && arrivalSeconds > 0 ? generating / arrivalSeconds : null,
      observationRps: observationComplete && observedSeconds > 0 ? requests / observedSeconds : null,
    };
  }
  return {
    outcome: attempted === 0 ? 'not_measured' : 'baseline_only', performancePassed: null,
    config, expected: config.expected, attempted, finished, interrupted,
    incomplete: count('incomplete') + interrupted,
    droppedIterations: data.metrics.dropped_iterations?.values?.count || 0,
    windows: { arrivalSeconds, observedSeconds, observationComplete,
      drainSeconds: Math.max(0, observedSeconds - arrivalSeconds), recoveryExcluded: true },
    throughput: {
      observedStartsPerMinuteDuringArrival: config.mode === 'burst' ? null : perMinute(count('started_arrival'), arrivalSeconds),
      confirmedStartsPerMinuteOverObservation: observationComplete ? perMinute(count('started'), observedSeconds) : null,
      completionsPerMinuteDuringArrival: config.mode === 'burst' ? null : perMinute(count('complete_arrival'), arrivalSeconds),
      completionsPerMinuteOverObservation: observationComplete ? perMinute(count('complete'), observedSeconds) : null,
    },
    ratios: {
      busyPerAttempt: attempted ? count('busy') / attempted : null,
      acceptedPerAttempt: attempted ? count('accepted') / attempted : null,
      refresh: Object.fromEntries(['UPDATED', 'UNCHANGED', 'UNCONFIRMED'].map(key => [key,
        count('refresh_terminal') ? count(`outcome_${key}`) / count('refresh_terminal') : null])),
    },
    counters, latencies, api,
    timing: 'Client observed milliseconds including polling delay; GET completion + 1 second between polls.',
  };
}

export function summarizeAsync(report, filename) {
  const c = report.counters;
  const number = value => typeof value === 'number' && Number.isFinite(value) ? value.toFixed(2) : 'N/A';
  const percent = value => typeof value === 'number' ? `${number(value * 100)}%` : 'N/A';
  const time = (label, key) => {
    const value = report.latencies[key];
    const ms = n => typeof n === 'number' && Number.isFinite(n) ? `${number(n)}ms` : 'N/A';
    return `${label}: 평균 ${ms(value?.avg)} / p95 ${ms(value?.['p(95)'])} / p99 ${ms(value?.['p(99)'])} / 최대 ${ms(value?.max)} (표본 ${value?.samples || 0}건)`;
  };
  return [
    `포트폴리오 비동기 분석 / ${report.config.mode} / ${report.config.apiMode} / 캐시 ${report.config.cache} / 실행 ${report.config.run}`,
    `판정: ${report.outcome === 'not_measured' ? '본 측정 미실행' : '기준선 측정 — 성능 통과 판정 없음'}`,
    '준비·워밍업·복구 확인 요청은 본 측정 집계에서 제외됩니다.',
    `설정 부하: ${report.config.mode === 'read' ? `${report.config.rps} RPS` : report.config.mode === 'burst' ? `${report.config.burst}명 동시 1회` : `${report.config.startsPerMinute} 시작 요청/분`}`,
    `실행: ${report.attempted} / 예정 ${report.expected}건, dropped_iterations ${report.droppedIterations}건`,
    `접수 수락(202): ${c.accepted || 0}건 (${percent(report.ratios.acceptedPerAttempt)}) / BUSY ${c.busy || 0}건 (${percent(report.ratios.busyPerAttempt)}) / 갱신 한도 초과 ${c.limit || 0}건 / 접수 불명확 ${c.uncertain || 0}건`,
    `신규 작업 시작 확인: ${c.started || 0}건 / 핵심 결과 ${c.core || 0}건 / 전체 완료 ${c.complete || 0}건`,
    `저장 결과 조회 성공: ${c.read_ok || 0}건 / 기존 결과 재사용 ${c.reused || 0}건`,
    `실패: ${c.failed || 0}건 / 설명 부분 실패 ${c.partial || 0}건 / 계약·결과 검증 실패 ${c.invalid || 0}건 / 미완료 ${report.incomplete}건 (중단 ${report.interrupted}건 포함)`,
    `근거 범위: 전체 ${c.coverage_COMPLETE || 0}건 / 일부 ${c.coverage_PARTIAL || 0}건 / 부족 ${c.coverage_INSUFFICIENT || 0}건 (신규 핵심 결과 기준)`,
    ...Object.entries(report.api).filter(([, value]) => value.requests > 0).map(([name, value]) =>
      `API ${name}: 목표 ${number(value.targetRps)} RPS / 발생 구간 ${number(value.arrivalRps)} RPS / 전체 관측 ${number(value.observationRps)} RPS / HTTP·형식 오류율 ${percent(value.errorRate)} (${value.requests}건)`),
    time('접수 정상 응답', 'admission_ok_ms'), time('BUSY 응답', 'admission_busy_ms'), time('접수 오류 응답', 'admission_error_ms'),
    time('저장 결과 조회 정상 응답', 'read_ok_ms'), time('폴링 정상 응답', 'poll_ok_ms'),
    time('저장 결과 조회 오류 응답', 'read_error_ms'), time('폴링 오류 응답', 'poll_error_ms'),
    time('핵심 결과 도착', 'core_ms'), time('전체 완료', 'complete_ms'),
    '핵심·전체 완료 시간은 폴링 지연을 포함한 클라이언트 관측 시간입니다.',
    `측정 구간: 요청 발생 ${number(report.windows.arrivalSeconds)}초 / 이후 대기 ${number(report.windows.drainSeconds)}초 / 전체 관측 ${number(report.windows.observedSeconds)}초`,
    ...(!report.windows.observationComplete ? ['중단된 반복이 있어 관측 시간은 하한값이며 전체 관측 처리량은 계산하지 않습니다.'] : []),
    `완료 처리량: 발생 구간 ${number(report.throughput.completionsPerMinuteDuringArrival)}건/분 / 전체 관측 구간 ${number(report.throughput.completionsPerMinuteOverObservation)}건/분`,
    `시작 확인 처리량: 발생 구간 ${number(report.throughput.observedStartsPerMinuteDuringArrival)}건/분 / 전체 관측 구간 ${number(report.throughput.confirmedStartsPerMinuteOverObservation)}건/분`,
    ...(report.config.mode === 'refresh' ? [`갱신 결과: UPDATED ${percent(report.ratios.refresh.UPDATED)} / UNCHANGED ${percent(report.ratios.refresh.UNCHANGED)} / UNCONFIRMED ${percent(report.ratios.refresh.UNCONFIRMED)} (종료 확인된 갱신 기준)`] : []),
    ...(report.config.mode === 'burst' ? [`복구 확인: 전체 완료 ${c.recovery_complete || 0}건 / BUSY ${c.recovery_busy || 0}건 / 실패 ${c.recovery_failed || 0}건 / 미완료 ${c.recovery_incomplete || 0}건 (별도 신규 회원 1명)`] : []),
    `결과 파일: ${filename}`, '',
  ].join('\n');
}
