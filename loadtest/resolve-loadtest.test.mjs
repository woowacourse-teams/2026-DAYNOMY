import assert from 'node:assert/strict';
import test from 'node:test';
import {
  LOADTEST_PROFILE_OPTIONS,
  LOADTEST_PROFILES,
  LOADTEST_SCENARIOS,
  resolveLoadtest,
} from './resolve-loadtest.mjs';

const input = {
  scenario: 'league-rankings',
  profile: '100',
  variant: 'FIRST',
  periodDays: 7,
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
  assert.deepEqual(LOADTEST_PROFILE_OPTIONS, [
    '빠른 확인 (Smoke, 시나리오별 설정)',
    '1 RPS (초당 1건)',
    '10 RPS (초당 10건)',
    '20 RPS (초당 20건)',
    '50 RPS (초당 50건)',
    '100 RPS (초당 100건)',
    '200 RPS (초당 200건)',
    '300 RPS (초당 300건)',
    '500 RPS (초당 500건)',
  ]);
});

test('read scenarios receive automatic VU sizing and external warmup', () => {
  const resolved = resolveLoadtest({
    ...input,
    profile: '100 RPS (초당 100건)',
  });
  assert.equal(resolved.LOAD_ADAPTER, 'k6');
  assert.equal(resolved.K6_SCRIPT, 'loadtest/league/league-rankings-load.js');
  assert.equal(resolved.LOAD_WARMUP, 'true');
  assert.deepEqual(JSON.parse(resolved.K6_PARAMS_JSON), {
    RPS: 100,
    VUS: 50,
  });
});

test('custom RPS overrides the selected profile within the scenario limit', () => {
  const resolved = resolveLoadtest({
    ...input,
    profile: '100 RPS (초당 100건)',
    customRps: 150,
  });
  assert.equal(resolved.LOAD_PROFILE, 'custom-150');
  assert.deepEqual(JSON.parse(resolved.K6_PARAMS_JSON), {
    RPS: 150,
    VUS: 75,
  });

  assert.throws(
    () =>
      resolveLoadtest({
        ...input,
        scenario: 'portfolio-analysis-v2',
        customRps: 21,
        confirmWrite: true,
      }),
    /CUSTOM_RPS from 1 to 20/,
  );
  assert.throws(
    () => resolveLoadtest({ ...input, customRps: -1 }),
    /CUSTOM_RPS must be 0 or a positive integer/,
  );
});

test('news scenarios use the existing guided runner with mandatory warmup', () => {
  const resolved = resolveLoadtest({
    ...input,
    scenario: 'news-popular-feed',
    profile: '300',
  });
  assert.equal(resolved.LOAD_ADAPTER, 'news');
  assert.equal(resolved.NEWS_SCENARIO, 'popular-feed');
  assert.equal(resolved.NEWS_PROFILE, '300');
  assert.equal(resolved.NEWS_EXECUTION, 'warmup-and-measure');
  assert.equal(Object.hasOwn(resolved, 'NEWS_CACHE_START'), false);

  const custom = resolveLoadtest({
    ...input,
    scenario: 'news-popular-feed',
    customRps: 150,
  });
  assert.equal(custom.LOAD_PROFILE, 'custom-150');
  assert.equal(custom.NEWS_CUSTOM_RPS, 150);

  assert.throws(
    () =>
      resolveLoadtest({
        ...input,
        scenario: 'news-content-rankings',
        periodDays: 0,
      }),
    /PERIOD_DAYS must be a positive integer/,
  );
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
  assert.equal(resolved.K6_SCRIPT, 'loadtest/feedback/feedback-load.js');
  assert.equal(resolved.LOAD_WARMUP, 'false');
  assert.deepEqual(JSON.parse(resolved.K6_PARAMS_JSON), {
    RPS: 100,
    DURATION: '5m',
    RUN: 'gh-123-2',
    VUS: 100,
    MAX_VUS: 150,
  });
});

test('account scenarios resolve their domain scripts and keep the fixture parameter', () => {
  const fixtureFile = '/private/fixture.json';
  for (const [scenario, script, fixture] of [
    ['auth-refresh', 'auth/auth-v1-load.js', 'AUTH_ACCOUNTS_FILE'],
    ['member-get', 'member/member-v1-load.js', 'MEMBER_ACCOUNTS_FILE'],
  ]) {
    const resolved = resolveLoadtest({ ...input, scenario, fixtureFile, confirmWrite: true });
    assert.equal(resolved.K6_SCRIPT, `loadtest/${script}`);
    assert.equal(JSON.parse(resolved.K6_PARAMS_JSON)[fixture], fixtureFile);
  }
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

  const customTransactions = resolveLoadtest({
    ...input,
    scenario: 'portfolio-transactions-v2',
    customRps: 150,
    referenceDate: '2026-10-16',
    confirmWrite: true,
  });
  const customParams = JSON.parse(customTransactions.K6_PARAMS_JSON);
  assert.equal(customTransactions.LOAD_PROFILE, 'custom-150');
  assert.equal(customParams.MODE, 'stress');
  assert.equal(customParams.RPS, 150);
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
  assert.throws(
    () => resolveLoadtest({ ...input, runLabel: 'review.1' }),
    /RUN_LABEL contains unsupported characters/,
  );
});

test('async analysis keeps arrival units separate and requires exclusive accounts and write consent', () => {
  const base = { ...input, scenario: 'portfolio-analysis-async', profile: '1', variant: 'create',
    asyncRate: 6, asyncDuration: '30s', asyncObserveSeconds: 330, exclusiveAccounts: true, confirmWrite: true };
  const create = resolveLoadtest(base);
  const params = JSON.parse(create.K6_PARAMS_JSON);
  assert.equal(create.LOAD_FIXTURE_KIND, 'analysis');
  assert.equal(create.LOAD_WARMUP, 'false');
  assert.equal(params.STARTS_PER_MINUTE, 6);
  assert.equal(params.DURATION, '30s');
  assert.equal(params.RPS, undefined);
  assert.equal(params.EXCLUSIVE_ACCOUNTS, true);
  assert.equal(JSON.parse(resolveLoadtest({ ...base, variant: 'read', confirmWrite: false }).K6_PARAMS_JSON).RPS, 6);
  assert.equal(JSON.parse(resolveLoadtest({ ...base, variant: 'burst' }).K6_PARAMS_JSON).BURST_USERS, 6);
  for (const override of [{ confirmWrite: false }, { exclusiveAccounts: false }, { variant: 'B1' },
    { asyncRate: 0 }, { asyncRate: 121 }, { asyncDuration: '6m' }, { asyncObserveSeconds: 0 }, { asyncObserveSeconds: 601 }, { customRps: 1 },
    { cacheCondition: 'clear-cache' }]) assert.throws(() => resolveLoadtest({ ...base, ...override }));
});


test('async VU override preserves arrival load and existing defaults', async () => {
  const { readFileSync } = await import('node:fs');
  const source = readFileSync(new URL('./portfolio/analysis/portfolio-analysis-async-config.js', import.meta.url), 'utf8');
  const { asyncConfig } = await import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`);
  const base = { ...input, scenario: 'portfolio-analysis-async', profile: '1', variant: 'create',
    asyncRate: 96, asyncDuration: '300s', exclusiveAccounts: true, confirmWrite: true };
  const params = overrides => JSON.parse(resolveLoadtest({ ...base, ...overrides }).K6_PARAMS_JSON);
  assert.equal(params({}).VUS, undefined);
  assert.equal(params({ asyncVus: 0 }).VUS, undefined);
  assert.equal(asyncConfig(params({})).vus, 480);
  const explicit = params({ asyncVus: 20 });
  assert.equal(explicit.VUS, 20);
  assert.equal(explicit.STARTS_PER_MINUTE, 96);
  assert.equal(explicit.DURATION, '300s');
  assert.equal(asyncConfig(explicit).expected, 480);
  assert.equal(asyncConfig(explicit).vus, 20);
  assert.equal(params({ variant: 'burst', asyncVus: 20 }).VUS, undefined);
  assert.equal(params({ variant: 'burst', asyncVus: 20 }).BURST_USERS, 96);
  assert.equal(params({ variant: 'read', asyncVus: 12 }).VUS, 12);
  for (const asyncVus of [-1, 0.5, 1001, 'NaN']) {
    assert.throws(() => params({ asyncVus }), /ASYNC_VUS/);
  }
});
