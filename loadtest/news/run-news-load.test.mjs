import assert from 'node:assert/strict';
import test from 'node:test';
import {
  NEWS_LOAD_PROFILES,
  NEWS_LOAD_SCENARIOS,
  buildK6Invocation,
  buildPlan,
} from './run-news-load.mjs';

const defaults = {
  scenario: 'popular-feed',
  profile: '100',
  execution: 'warmup-and-measure',
  testCase: 'FIRST',
  periodDays: 7,
  runId: '123',
  runAttempt: '2',
};

test('supported scenarios and profiles are fixed', () => {
  assert.deepEqual(NEWS_LOAD_SCENARIOS, [
    'popular-feed',
    'news-list',
    'news-detail',
    'news-contents',
    'asset-contents',
    'content-rankings',
    'people',
    'content-search',
  ]);
  assert.deepEqual(NEWS_LOAD_PROFILES, [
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

test('warmup and measurement use the same profile with distinct runs', () => {
  const plan = buildPlan(defaults);
  assert.equal(plan.script, 'news/news-feed-popular-load.js');
  assert.equal(plan.runLabel, 'gh-123-2');
  assert.deepEqual(
    plan.phases.map(({ phase }) => phase),
    ['warmup', 'measure'],
  );
  assert.deepEqual(plan.phases[0].params, {
    RPS: 100,
    VUS: 75,
    MAX_VUS: 100,
    DURATION: '5m',
    RUN: 'gh-123-2-warmup',
  });
  assert.equal(plan.phases[1].params.RUN, 'gh-123-2-measure');
});

test('custom RPS receives automatic VU sizing', () => {
  const plan = buildPlan({ ...defaults, customRps: 150 });
  assert.equal(plan.profile, 'custom-150');
  assert.deepEqual(plan.phases[0].params, {
    RPS: 150,
    VUS: 113,
    MAX_VUS: 150,
    DURATION: '5m',
    RUN: 'gh-123-2-warmup',
  });
  assert.throws(
    () => buildPlan({ ...defaults, customRps: 501 }),
    /CUSTOM_RPS must be an integer from 0 to 500/,
  );
});

test('scenario-specific inputs are mapped and validated', () => {
  assert.equal(
    buildPlan({
      ...defaults,
      scenario: 'news-detail',
      execution: 'measure-only',
      targetId: '42',
    }).phases[0].params.NEWS_ID,
    42,
  );
  assert.equal(
    buildPlan({
      ...defaults,
      scenario: 'content-search',
      execution: 'measure-only',
      query: '금리',
    }).phases[0].params.QUERY,
    '금리',
  );
  assert.equal(
    buildPlan({
      ...defaults,
      scenario: 'news-list',
      execution: 'measure-only',
      testCase: 'LAST',
    }).phases[0].params.CASE,
    'LAST',
  );

  assert.throws(
    () => buildPlan({ ...defaults, scenario: 'news-detail' }),
    /TARGET_ID/,
  );
  assert.throws(() => buildPlan({ ...defaults, targetId: '42' }), /not used/);
  assert.throws(
    () => buildPlan({ ...defaults, scenario: 'content-search' }),
    /requires QUERY/,
  );
  assert.throws(
    () =>
      buildPlan({
        ...defaults,
        scenario: 'content-rankings',
        periodDays: 0,
      }),
    /PERIOD_DAYS must be a positive integer/,
  );
  assert.throws(
    () => buildPlan({ ...defaults, runLabel: 'bad label' }),
    /letters, numbers/,
  );
  assert.throws(
    () => buildPlan({ ...defaults, runLabel: 'review.1' }),
    /letters, numbers/,
  );
  assert.throws(
    () => buildPlan({ ...defaults, runLabel: 'a'.repeat(65) }),
    /64 characters/,
  );
});

test('k6 invocation contains managed parameters and trace tags', () => {
  const plan = buildPlan({ ...defaults, execution: 'measure-only' });
  const invocation = buildK6Invocation(plan, plan.phases[0], {
    BASE_URL: 'https://dev.daynomy.test',
    K6_PROMETHEUS_RW_SERVER_URL: 'https://prometheus.test',
    GITHUB_RUN_ID: '123',
    GITHUB_RUN_ATTEMPT: '2',
  });
  assert.equal(invocation.command, 'k6');
  assert.equal(invocation.testId, '123-2-measure');
  assert.equal(invocation.args.at(-1), 'news/news-feed-popular-load.js');
  assert.ok(invocation.args.includes('BASE_URL=https://dev.daynomy.test'));
  assert.ok(invocation.args.includes('RPS=100'));
  assert.ok(invocation.args.includes('testid=123-2-measure'));
});
