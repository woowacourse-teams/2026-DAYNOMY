import { appendFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { buildPlan as buildNewsPlan } from './news/run-news-load.mjs';

const PROFILES = {
  smoke: { rps: 10, duration: '30s' },
  1: { rps: 1, duration: '5m' },
  10: { rps: 10, duration: '5m' },
  20: { rps: 20, duration: '5m' },
  50: { rps: 50, duration: '5m' },
  100: { rps: 100, duration: '5m' },
  200: { rps: 200, duration: '5m' },
  300: { rps: 300, duration: '5m' },
  500: { rps: 500, duration: '5m' },
};

const NUMERIC_PROFILES = ['1', '10', '20', '50', '100', '200', '300', '500'];
const COMMON_PROFILES = ['smoke', ...NUMERIC_PROFILES];

function news(newsScenario) {
  return { adapter: 'news', newsScenario, profiles: COMMON_PROFILES };
}

function k6(script, sizing, options = {}) {
  return {
    adapter: 'k6',
    script,
    sizing,
    profiles: options.profiles || COMMON_PROFILES,
    warmup: options.warmup || 'internal',
    write: options.write || false,
    ...options,
  };
}

const SCENARIOS = {
  'news-popular-feed': news('popular-feed'),
  'news-list': news('news-list'),
  'news-detail': news('news-detail'),
  'news-contents': news('news-contents'),
  'news-asset-contents': news('asset-contents'),
  'news-content-rankings': news('content-rankings'),
  'news-people': news('people'),
  'news-content-search': news('content-search'),
  'league-rankings': k6('loadtest/league-rankings-load.js', 'read', {
    profiles: NUMERIC_PROFILES,
    warmup: 'external',
  }),
  'league-investor-details': k6(
    'loadtest/league-investor-details-load.js',
    'read',
    { profiles: NUMERIC_PROFILES, warmup: 'external', targetKey: 'PUBLIC_ID' },
  ),
  'league-follow-summary': k6(
    'loadtest/league-follow-summary-load.js',
    'read',
    {
      profiles: NUMERIC_PROFILES,
      warmup: 'external',
      fixtureKey: 'LEAGUE_FIXTURE_FILE',
    },
  ),
  'auth-google': k6('loadtest/auth-v1-load.js', 'auth', {
    fixed: { API: 'google' },
  }),
  'auth-refresh': k6('loadtest/auth-v1-load.js', 'auth', {
    fixed: { API: 'refresh' },
    fixtureKey: 'AUTH_ACCOUNTS_FILE',
    write: true,
  }),
  'auth-logout': k6('loadtest/auth-v1-load.js', 'auth', {
    fixed: { API: 'logout' },
    fixtureKey: 'AUTH_ACCOUNTS_FILE',
    write: true,
  }),
  'member-get': k6('loadtest/member-v1-load.js', 'member', {
    fixed: { API: 'get' },
    fixtureKey: 'MEMBER_ACCOUNTS_FILE',
  }),
  'member-patch': k6('loadtest/member-v1-load.js', 'member', {
    fixed: { API: 'patch' },
    fixtureKey: 'MEMBER_ACCOUNTS_FILE',
    write: true,
  }),
  'member-delete': k6('loadtest/member-v1-load.js', 'member', {
    fixed: { API: 'delete' },
    fixtureKey: 'MEMBER_ACCOUNTS_FILE',
    write: true,
  }),
  'feedback-create': k6('loadtest/feedback-load.js', 'write', { write: true }),
  'content-interaction-create': k6(
    'loadtest/news/content-interactions-load.js',
    'write',
    {
      write: true,
      targetKey: 'CONTENT_ID',
      integerTarget: true,
      fixed: { CONTENT_TYPE: 'ASSET_CONTENT', INTERACTION_TYPE: 'OPEN' },
    },
  ),
  'portfolio-get': k6('loadtest/portfolio/api/get-portfolio.js', 'portfolio', {
    fixture: 'portfolio1000',
  }),
  'portfolio-calculate': k6(
    'loadtest/portfolio/api/calculate.js',
    'portfolio',
    { fixture: 'portfolio1000', write: true },
  ),
  'portfolio-performance': k6(
    'loadtest/portfolio/api/performance.js',
    'portfolio',
    { fixture: 'portfolio1000' },
  ),
  'portfolio-transaction-v2': k6(
    'loadtest/portfolio/api/transactions-v2.js',
    'portfolio',
    { fixture: 'portfolio1000', write: true },
  ),
  'portfolio-analysis-v1': k6(
    'loadtest/portfolio-analysis-v1-rps.js',
    'analysis',
    {
      profiles: ['1', '10', '20'],
      fixture: 'analysis',
      write: true,
    },
  ),
  'portfolio-analysis-v2': k6(
    'loadtest/portfolio-analysis-v2-rps.js',
    'analysis',
    {
      profiles: ['1', '10', '20'],
      fixture: 'analysis',
      write: true,
    },
  ),
  'portfolio-transactions-v1': k6(
    'backend/loadtest/transactions-v1.js',
    'transactions',
    {
      profiles: ['smoke', '10', '20', '50', '100', '200'],
      fixture: 'portfolio53',
      write: true,
    },
  ),
  'portfolio-transactions-v2': k6(
    'backend/loadtest/transactions-v2.js',
    'transactions',
    {
      profiles: ['smoke', '10', '20', '50', '100', '200'],
      fixture: 'portfolio53',
      write: true,
    },
  ),
};

function clean(value, name, maximum = 200) {
  const result = String(value || '').trim();
  if (result.length > maximum || /[\r\n]/.test(result)) {
    throw new Error(`${name} is too long or contains a newline.`);
  }
  return result;
}

function positiveInteger(value, name) {
  const number = Number(value);
  if (!Number.isSafeInteger(number) || number <= 0) {
    throw new Error(`${name} must be a positive integer.`);
  }
  return number;
}

function runLabel(input) {
  const label = clean(
    input.runLabel || `gh-${input.runId || 'local'}-${input.runAttempt || '1'}`,
    'RUN_LABEL',
    64,
  );
  if (!/^[A-Za-z0-9._-]+$/.test(label)) {
    throw new Error('RUN_LABEL contains unsupported characters.');
  }
  return label;
}

function commonParams(profile, label) {
  return {
    RPS: profile.rps,
    DURATION: profile.duration,
    RUN: label,
  };
}

function k6Params(definition, input, profile, label) {
  const params = {
    ...commonParams(profile, label),
    ...(definition.fixed || {}),
  };
  if (definition.sizing === 'read') {
    params.VUS = Math.max(1, Math.ceil(profile.rps * 0.5));
    delete params.DURATION;
    delete params.RUN;
  } else if (definition.sizing === 'auth') {
    params.VUS = Math.max(1, Math.ceil(profile.rps * 0.5));
    params.MAX_VUS = Math.max(params.VUS, profile.rps);
  } else if (definition.sizing === 'member') {
    params.VUS = Math.max(1, Math.ceil(profile.rps * 0.5));
    params.MAX_VUS = params.VUS;
  } else if (definition.sizing === 'write') {
    params.VUS = Math.max(1, profile.rps);
    params.MAX_VUS = Math.max(params.VUS, Math.ceil(profile.rps * 1.5));
  } else if (definition.sizing === 'portfolio') {
    params.VUS = Math.max(100, profile.rps * 2);
    params.WARMUP_DURATION = input.profile === 'smoke' ? '10s' : '1m';
    params.TRADE_MONTHS_AGO = Number(input.tradeMonthsAgo || 1);
    params.PERFORMANCE_MONTHS = Number(input.performanceMonths || 1);
    if (![0, 1, 6].includes(params.TRADE_MONTHS_AGO)) {
      throw new Error('TRADE_MONTHS_AGO must be 0, 1 or 6.');
    }
    if (![1, 6, 12].includes(params.PERFORMANCE_MONTHS)) {
      throw new Error('PERFORMANCE_MONTHS must be 1, 6 or 12.');
    }
  } else if (definition.sizing === 'analysis') {
    params.DURATION = '30s';
    params.VUS = Math.min(profile.rps * 30, 50);
    params.CASE = clean(input.variant || 'B1', 'VARIANT');
    params.API_MODE = clean(input.apiMode || 'fake', 'API_MODE');
    if (!['B1', 'B2', 'B3', 'B4'].includes(params.CASE)) {
      throw new Error('Portfolio analysis requires VARIANT B1, B2, B3 or B4.');
    }
    if (!['real', 'fake'].includes(params.API_MODE)) {
      throw new Error('Portfolio analysis requires API_MODE real or fake.');
    }
  } else if (definition.sizing === 'transactions') {
    const referenceDate = clean(input.referenceDate, 'REFERENCE_DATE');
    if (!/^\d{4}-\d{2}-\d{2}$/.test(referenceDate)) {
      throw new Error(
        'Portfolio transactions require REFERENCE_DATE in YYYY-MM-DD.',
      );
    }
    params.REFERENCE_DATE = referenceDate;
    params.TRADE_MONTHS_AGO = Number(input.tradeMonthsAgo || 1);
    params.WARMUP_DURATION = '2m';
    params.TARGET_P95_MS = 3000;
    if (input.profile === 'smoke') {
      params.RPS = 0.1;
      params.DURATION = '2m';
      params.VUS = 50;
      params.MODE = 'sequential';
    } else {
      params.DURATION = '2m';
      params.VUS = 500;
      params.MODE = 'stress';
    }
  }

  if (definition.targetKey) {
    const target = clean(input.target, 'TARGET');
    if (!target) throw new Error(`${input.scenario} requires TARGET.`);
    params[definition.targetKey] = definition.integerTarget
      ? positiveInteger(target, 'TARGET')
      : target;
  }
  if (definition.fixtureKey) {
    const fixture = clean(input.fixtureFile, 'FIXTURE_FILE', 500);
    if (!fixture) throw new Error(`${input.scenario} requires FIXTURE_FILE.`);
    params[definition.fixtureKey] = fixture;
  }
  return params;
}

function newsEnvironment(definition, input, label) {
  const target = clean(input.target, 'TARGET');
  const newsInput = {
    scenario: definition.newsScenario,
    profile: input.profile,
    execution: 'warmup-and-measure',
    targetId: ['news-detail', 'asset-contents'].includes(
      definition.newsScenario,
    )
      ? target
      : '',
    testCase: input.variant || 'FIRST',
    query: definition.newsScenario === 'content-search' ? target : '',
    periodDays: input.periodDays || 7,
    cacheStart: input.cacheStart || 'UNKNOWN',
    runLabel: label,
    runId: input.runId,
    runAttempt: input.runAttempt,
  };
  buildNewsPlan(newsInput);
  return {
    LOAD_ADAPTER: 'news',
    LOAD_SCENARIO: input.scenario,
    NEWS_SCENARIO: newsInput.scenario,
    NEWS_PROFILE: newsInput.profile,
    NEWS_EXECUTION: newsInput.execution,
    NEWS_TARGET_ID: newsInput.targetId,
    NEWS_CASE: newsInput.testCase,
    NEWS_QUERY: newsInput.query,
    NEWS_PERIOD_DAYS: newsInput.periodDays,
    NEWS_CACHE_START: newsInput.cacheStart,
    NEWS_RUN_LABEL: newsInput.runLabel,
  };
}

export function resolveLoadtest(input) {
  const scenario = clean(input.scenario, 'SCENARIO');
  const definition = SCENARIOS[scenario];
  if (!definition) throw new Error(`Unknown load test scenario: ${scenario}`);
  const profileName = clean(input.profile, 'PROFILE');
  const profile = PROFILES[profileName];
  if (!profile || !definition.profiles.includes(profileName)) {
    throw new Error(`${scenario} does not support profile ${profileName}.`);
  }
  const label = runLabel(input);
  const normalizedInput = { ...input, scenario, profile: profileName };
  if (definition.write && input.confirmWrite !== true) {
    throw new Error(
      `${scenario} changes data; enable CONFIRM_WRITE to continue.`,
    );
  }
  if (definition.adapter === 'news') {
    return newsEnvironment(definition, normalizedInput, label);
  }
  const params = k6Params(definition, normalizedInput, profile, label);
  return {
    LOAD_ADAPTER: 'k6',
    LOAD_SCENARIO: scenario,
    LOAD_PROFILE: profileName,
    LOAD_WARMUP: definition.warmup === 'external' ? 'true' : 'false',
    LOAD_FIXTURE_KIND: definition.fixture || 'none',
    K6_SCRIPT: definition.script,
    K6_PARAMS_JSON: JSON.stringify(params),
  };
}

function environmentInput(environment) {
  return {
    scenario: environment.LOAD_SCENARIO,
    profile: environment.LOAD_PROFILE,
    target: environment.LOAD_TARGET,
    variant: environment.LOAD_VARIANT,
    periodDays: environment.LOAD_PERIOD_DAYS,
    cacheStart: environment.LOAD_CACHE_START,
    fixtureFile: environment.LOAD_FIXTURE_FILE,
    referenceDate: environment.LOAD_REFERENCE_DATE,
    tradeMonthsAgo: environment.LOAD_TRADE_MONTHS_AGO,
    performanceMonths: environment.LOAD_PERFORMANCE_MONTHS,
    apiMode: environment.LOAD_API_MODE,
    confirmWrite: environment.LOAD_CONFIRM_WRITE === 'true',
    runLabel: environment.LOAD_RUN_LABEL,
    runId: environment.GITHUB_RUN_ID,
    runAttempt: environment.GITHUB_RUN_ATTEMPT,
  };
}

function writeEnvironment(path, values) {
  for (const [key, value] of Object.entries(values)) {
    const text = String(value);
    if (/[\r\n]/.test(text)) throw new Error(`${key} contains a newline.`);
    appendFileSync(path, `${key}=${text}\n`);
  }
}

const invokedPath = process.argv[1]
  ? pathToFileURL(resolve(process.argv[1])).href
  : null;
if (invokedPath === import.meta.url) {
  try {
    if (!process.env.GITHUB_ENV) throw new Error('GITHUB_ENV is required.');
    writeEnvironment(
      process.env.GITHUB_ENV,
      resolveLoadtest(environmentInput(process.env)),
    );
  } catch (error) {
    console.error(error instanceof Error ? error.message : String(error));
    process.exitCode = 1;
  }
}

export const LOADTEST_SCENARIOS = Object.freeze(Object.keys(SCENARIOS));
export const LOADTEST_PROFILES = Object.freeze(Object.keys(PROFILES));
