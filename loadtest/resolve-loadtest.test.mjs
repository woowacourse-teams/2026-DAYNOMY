import assert from 'node:assert/strict';
import test from 'node:test';
import {
  LOADTEST_PROFILES,
  LOADTEST_SCENARIOS,
  resolveLoadtest,
} from './resolve-loadtest.mjs';

const input = {
  scenario: 'league-rankings',
  profile: '100',
  variant: 'FIRST',
  periodDays: 7,
  cacheStart: 'UNKNOWN',
  tradeMonthsAgo: 1,
  performanceMonths: 1,
  apiMode: 'fake',
  confirmWrite: false,
  runId: '123',
  runAttempt: '2',
};

test('catalog exposes one selectable scenario list and common profiles', () => {
  assert.ok(LOADTEST_SCENARIOS.includes('news-popular-feed'));
  assert.ok(LOADTEST_SCENARIOS.includes('league-rankings'));
  assert.ok(LOADTEST_SCENARIOS.includes('member-get'));
  assert.ok(LOADTEST_SCENARIOS.includes('feedback-create'));
  assert.ok(LOADTEST_SCENARIOS.includes('portfolio-get'));
  assert.ok(LOADTEST_SCENARIOS.includes('portfolio-transactions-v2'));
  assert.deepEqual(LOADTEST_PROFILES, [
    '1',
    '10',
    '20',
    '50',
    '100',
    '200',
    '300',
    '500',
    'smoke',
  ]);
});

test('read scenarios receive automatic VU sizing and external warmup', () => {
  const resolved = resolveLoadtest(input);
  assert.equal(resolved.LOAD_ADAPTER, 'k6');
  assert.equal(resolved.K6_SCRIPT, 'loadtest/league-rankings-load.js');
  assert.equal(resolved.LOAD_WARMUP, 'true');
  assert.deepEqual(JSON.parse(resolved.K6_PARAMS_JSON), {
    RPS: 100,
    VUS: 50,
  });
});

test('news scenarios use the existing guided runner with mandatory warmup', () => {
  const resolved = resolveLoadtest({
    ...input,
    scenario: 'news-popular-feed',
    profile: '300',
    cacheStart: 'COLD',
  });
  assert.equal(resolved.LOAD_ADAPTER, 'news');
  assert.equal(resolved.NEWS_SCENARIO, 'popular-feed');
  assert.equal(resolved.NEWS_PROFILE, '300');
  assert.equal(resolved.NEWS_EXECUTION, 'warmup-and-measure');
  assert.equal(resolved.NEWS_CACHE_START, 'COLD');
});

test('scenario-specific targets and fixtures are validated', () => {
  assert.throws(
    () => resolveLoadtest({ ...input, scenario: 'league-investor-details' }),
    /requires TARGET/,
  );
  const details = resolveLoadtest({
    ...input,
    scenario: 'league-investor-details',
    target: 'public-user',
  });
  assert.equal(JSON.parse(details.K6_PARAMS_JSON).PUBLIC_ID, 'public-user');
  assert.throws(
    () => resolveLoadtest({ ...input, scenario: 'member-get' }),
    /requires FIXTURE_FILE/,
  );
});

test('write scenarios require explicit confirmation and do not add external warmup', () => {
  assert.throws(
    () => resolveLoadtest({ ...input, scenario: 'feedback-create' }),
    /CONFIRM_WRITE/,
  );
  const resolved = resolveLoadtest({
    ...input,
    scenario: 'feedback-create',
    confirmWrite: true,
  });
  assert.equal(resolved.LOAD_WARMUP, 'false');
  assert.deepEqual(JSON.parse(resolved.K6_PARAMS_JSON), {
    RPS: 100,
    DURATION: '5m',
    RUN: 'gh-123-2',
    VUS: 100,
    MAX_VUS: 150,
  });
});

test('portfolio adapters preserve internal warmup and private fixture contracts', () => {
  const portfolio = resolveLoadtest({ ...input, scenario: 'portfolio-get' });
  assert.equal(portfolio.LOAD_FIXTURE_KIND, 'portfolio1000');
  assert.equal(portfolio.LOAD_WARMUP, 'false');
  assert.equal(JSON.parse(portfolio.K6_PARAMS_JSON).ACCOUNTS_FILE, undefined);
  assert.throws(
    () =>
      resolveLoadtest({
        ...input,
        scenario: 'portfolio-get',
        performanceMonths: 3,
      }),
    /PERFORMANCE_MONTHS/,
  );

  assert.throws(
    () =>
      resolveLoadtest({
        ...input,
        scenario: 'portfolio-transactions-v2',
        confirmWrite: true,
      }),
    /REFERENCE_DATE/,
  );
  const transactions = resolveLoadtest({
    ...input,
    scenario: 'portfolio-transactions-v2',
    profile: '50',
    referenceDate: '2026-10-16',
    confirmWrite: true,
  });
  const params = JSON.parse(transactions.K6_PARAMS_JSON);
  assert.equal(params.MODE, 'stress');
  assert.equal(params.RPS, 50);
  assert.equal(params.REFERENCE_DATE, '2026-10-16');
});

test('unsupported scenario and profile combinations stop before k6', () => {
  assert.throws(
    () => resolveLoadtest({ ...input, scenario: 'missing' }),
    /Unknown load test scenario/,
  );
  assert.throws(
    () =>
      resolveLoadtest({
        ...input,
        scenario: 'portfolio-analysis-v2',
        profile: '500',
        confirmWrite: true,
      }),
    /does not support profile/,
  );
});
