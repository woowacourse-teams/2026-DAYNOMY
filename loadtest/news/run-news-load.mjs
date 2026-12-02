import { spawnSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const PROFILES = {
  smoke: { RPS: 10, VUS: 10, MAX_VUS: 10, DURATION: '30s' },
  1: { RPS: 1, VUS: 1, MAX_VUS: 1, DURATION: '5m' },
  10: { RPS: 10, VUS: 8, MAX_VUS: 10, DURATION: '5m' },
  20: { RPS: 20, VUS: 15, MAX_VUS: 20, DURATION: '5m' },
  50: { RPS: 50, VUS: 38, MAX_VUS: 50, DURATION: '5m' },
  100: { RPS: 100, VUS: 75, MAX_VUS: 100, DURATION: '5m' },
  200: { RPS: 200, VUS: 150, MAX_VUS: 200, DURATION: '5m' },
  300: { RPS: 300, VUS: 225, MAX_VUS: 300, DURATION: '5m' },
  500: { RPS: 500, VUS: 375, MAX_VUS: 500, DURATION: '5m' },
};

const SCENARIOS = {
  'popular-feed': { script: 'news/news-feed-popular-load.js' },
  'news-list': { script: 'news/news-list-load.js', usesCase: true },
  'news-detail': { script: 'news/news-detail-load.js', idParameter: 'NEWS_ID' },
  'news-contents': { script: 'news/news-contents-load.js', usesCase: true },
  'asset-contents': {
    script: 'news/asset-contents-load.js',
    idParameter: 'ASSET_ID',
  },
  'content-rankings': {
    script: 'news/content-rankings-load.js',
    usesPeriodDays: true,
  },
  people: { script: 'news/people-load.js' },
  'content-search': { script: 'news/content-search-load.js', usesQuery: true },
};

function positiveInteger(value, name) {
  const number = Number(value);
  if (!Number.isSafeInteger(number) || number <= 0) {
    throw new Error(`${name} must be a positive integer.`);
  }
  return number;
}

function normalizedRunLabel(value, runId, runAttempt) {
  const label = (value || `gh-${runId || 'local'}-${runAttempt || '1'}`).trim();
  if (label.length > 64) {
    throw new Error('RUN_LABEL must not exceed 64 characters.');
  }
  if (!/^[A-Za-z0-9._-]+$/.test(label)) {
    throw new Error(
      'RUN_LABEL may contain only letters, numbers, dot, underscore and hyphen.',
    );
  }
  return label;
}

export function buildPlan(input) {
  const scenarioName = (input.scenario || '').trim();
  const scenario = SCENARIOS[scenarioName];
  if (!scenario) throw new Error(`Unknown news load scenario: ${scenarioName}`);

  const profileName = String(input.profile || '').trim();
  const profile = PROFILES[profileName];
  if (!profile) throw new Error(`Unknown news load profile: ${profileName}`);

  const execution = (input.execution || '').trim();
  if (!['warmup-and-measure', 'measure-only'].includes(execution)) {
    throw new Error('EXECUTION must be warmup-and-measure or measure-only.');
  }

  const cacheStart = (input.cacheStart || 'UNKNOWN').trim().toUpperCase();
  if (!['UNKNOWN', 'COLD', 'WARM'].includes(cacheStart)) {
    throw new Error('CACHE_START must be UNKNOWN, COLD or WARM.');
  }
  if (scenarioName !== 'popular-feed' && cacheStart !== 'UNKNOWN') {
    throw new Error('CACHE_START is supported only by popular-feed.');
  }

  const targetId = String(input.targetId || '').trim();
  if (scenario.idParameter && !targetId) {
    throw new Error(`${scenario.idParameter} requires TARGET_ID.`);
  }
  if (!scenario.idParameter && targetId) {
    throw new Error('TARGET_ID is not used by the selected scenario.');
  }

  const query = String(input.query || '').trim();
  if (scenario.usesQuery && (!query || query.length > 100)) {
    throw new Error('content-search requires QUERY with 1 to 100 characters.');
  }
  if (!scenario.usesQuery && query) {
    throw new Error('QUERY is not used by the selected scenario.');
  }

  const testCase = String(input.testCase || 'FIRST')
    .trim()
    .toUpperCase();
  if (scenario.usesCase && !['FIRST', 'MIDDLE', 'LAST'].includes(testCase)) {
    throw new Error('CASE must be FIRST, MIDDLE or LAST.');
  }

  const periodDays = positiveInteger(input.periodDays || 7, 'PERIOD_DAYS');
  if (periodDays > 30) throw new Error('PERIOD_DAYS must not exceed 30.');

  const runLabel = normalizedRunLabel(
    input.runLabel,
    input.runId,
    input.runAttempt,
  );
  const common = { ...profile };
  if (scenario.idParameter) {
    common[scenario.idParameter] = positiveInteger(targetId, 'TARGET_ID');
  }
  if (scenario.usesCase) common.CASE = testCase;
  if (scenario.usesPeriodDays) common.PERIOD_DAYS = periodDays;
  if (scenario.usesQuery) common.QUERY = query;

  const phaseNames =
    execution === 'warmup-and-measure' ? ['warmup', 'measure'] : ['measure'];
  const phases = phaseNames.map((phase) => {
    const params = { ...common, RUN: `${runLabel}-${phase}` };
    if (scenarioName === 'popular-feed') {
      params.CACHE_START =
        phase === 'measure' && execution === 'warmup-and-measure'
          ? 'WARM'
          : cacheStart;
    }
    return { phase, params };
  });

  return {
    scenario: scenarioName,
    profile: profileName,
    execution,
    script: scenario.script,
    runLabel,
    phases,
    cacheNotice:
      scenarioName === 'popular-feed' && cacheStart === 'COLD'
        ? 'COLD is declared only; clear the development cache before this run.'
        : null,
  };
}

export function buildK6Invocation(plan, phase, environment) {
  const baseUrl = (environment.BASE_URL || '').replace(/\/+$/, '');
  if (!/^https?:\/\/[^\s/@?#]+$/.test(baseUrl)) {
    throw new Error(
      'BASE_URL must be an HTTP(S) origin without credentials or path.',
    );
  }
  if (!environment.K6_PROMETHEUS_RW_SERVER_URL) {
    throw new Error('K6_PROMETHEUS_RW_SERVER_URL is required.');
  }
  const testId = `${environment.GITHUB_RUN_ID || 'local'}-${environment.GITHUB_RUN_ATTEMPT || '1'}-${phase.phase}`;
  const args = [
    'run',
    '-o',
    'experimental-prometheus-rw',
    '--tag',
    `testid=${testId}`,
    '--tag',
    `load_phase=${phase.phase}`,
  ];
  const params = { ...phase.params, BASE_URL: baseUrl };
  for (const [key, value] of Object.entries(params)) {
    args.push('-e', `${key}=${value}`);
  }
  args.push(plan.script);
  return { command: 'k6', args, cwd: resolve('loadtest'), testId };
}

export function executePlan(plan, environment = process.env) {
  const planPath = resolve(
    'loadtest',
    `result-news-plan-${plan.runLabel}.json`,
  );
  writeFileSync(
    planPath,
    JSON.stringify(
      {
        ...plan,
        gitSha: environment.GITHUB_SHA || null,
        githubRunId: environment.GITHUB_RUN_ID || null,
        createdAt: new Date().toISOString(),
      },
      null,
      2,
    ),
  );

  for (const phase of plan.phases) {
    const invocation = buildK6Invocation(plan, phase, environment);
    const result = spawnSync(invocation.command, invocation.args, {
      cwd: invocation.cwd,
      env: environment,
      stdio: 'inherit',
    });
    if (result.error) throw result.error;
    if (result.signal) {
      throw new Error(`k6 ${phase.phase} terminated by ${result.signal}.`);
    }
    if (phase.phase === 'warmup' && result.status === 99) {
      console.warn('Warmup exceeded thresholds; continuing to measurement.');
      continue;
    }
    if (result.status !== 0) return result.status ?? 1;
  }
  return 0;
}

function environmentInput(environment) {
  return {
    scenario: environment.NEWS_SCENARIO,
    profile: environment.NEWS_PROFILE,
    execution: environment.NEWS_EXECUTION,
    targetId: environment.NEWS_TARGET_ID,
    testCase: environment.NEWS_CASE,
    query: environment.NEWS_QUERY,
    periodDays: environment.NEWS_PERIOD_DAYS,
    cacheStart: environment.NEWS_CACHE_START,
    runLabel: environment.NEWS_RUN_LABEL,
    runId: environment.GITHUB_RUN_ID,
    runAttempt: environment.GITHUB_RUN_ATTEMPT,
  };
}

const invokedPath = process.argv[1]
  ? pathToFileURL(resolve(process.argv[1])).href
  : null;
if (invokedPath === import.meta.url) {
  try {
    const plan = buildPlan(environmentInput(process.env));
    if (plan.cacheNotice) console.warn(plan.cacheNotice);
    process.exitCode = executePlan(plan, process.env);
  } catch (error) {
    console.error(error instanceof Error ? error.message : String(error));
    process.exitCode = 1;
  }
}

export const NEWS_LOAD_SCENARIOS = Object.freeze(Object.keys(SCENARIOS));
export const NEWS_LOAD_PROFILES = Object.freeze(Object.keys(PROFILES));
