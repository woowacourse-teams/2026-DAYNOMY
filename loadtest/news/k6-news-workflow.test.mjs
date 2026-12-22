import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import {
  LOADTEST_PROFILE_OPTIONS,
  LOADTEST_SCENARIOS,
  resolveLoadtest,
} from '../resolve-loadtest.mjs';

function workflow(name) {
  return readFileSync(
    new URL(`../../.github/workflows/${name}`, import.meta.url),
    'utf8',
  );
}

const core = workflow('k6-dev.yml');
const asyncAnalysis = workflow('k6-portfolio-analysis-async-dev.yml');
const wrappers = {
  news: workflow('k6-news-dev.yml'),
  contentRanking: workflow('k6-content-ranking-dev.yml'),
  league: workflow('k6-league-dev.yml'),
  account: workflow('k6-account-dev.yml'),
  write: workflow('k6-write-dev.yml'),
  portfolioApi: workflow('k6-portfolio-api-dev.yml'),
  portfolioAnalysis: workflow('k6-portfolio-analysis-dev.yml'),
  portfolioTransactions: workflow('k6-portfolio-transactions-dev.yml'),
};

function optionsBetween(source, start, end) {
  const block = source.split(`      ${start}:`)[1].split(`      ${end}:`)[0];
  return [...block.matchAll(/^          - ['"]?([^'"\n]+)['"]?$/gm)].map(
    (match) => match[1],
  );
}

function inputNames(source) {
  const inputBlock = source.split('    inputs:')[1].split('\npermissions:')[0];
  return [...inputBlock.matchAll(/^      ([a-z_]+):$/gm)].map(
    (match) => match[1],
  );
}

test('task-specific workflows partition the scenario catalog and reuse one core', () => {
  assert.match(core, /^name: k6 development load test core$/m);
  assert.match(core, /^  workflow_call:$/m);
  assert.doesNotMatch(core, /^  workflow_dispatch:$/m);

  const scenarios = [
    ...optionsBetween(wrappers.news, 'scenario', 'profile'),
    'news-content-rankings',
    ...optionsBetween(wrappers.league, 'scenario', 'profile'),
    ...optionsBetween(wrappers.account, 'scenario', 'profile'),
    ...optionsBetween(wrappers.write, 'scenario', 'profile'),
    ...optionsBetween(wrappers.portfolioApi, 'scenario', 'profile'),
    ...optionsBetween(wrappers.portfolioAnalysis, 'scenario', 'profile'),
    'portfolio-analysis-async',
    ...optionsBetween(wrappers.portfolioTransactions, 'scenario', 'profile'),
  ];
  assert.equal(new Set(scenarios).size, scenarios.length);
  assert.deepEqual(new Set(scenarios), new Set(LOADTEST_SCENARIOS));
  assert.match(
    wrappers.contentRanking,
    /^      scenario: news-content-rankings$/m,
  );
  assert.match(asyncAnalysis, /^      scenario: portfolio-analysis-async$/m);

  for (const source of [...Object.values(wrappers), asyncAnalysis]) {
    assert.match(source, /^  workflow_dispatch:$/m);
    assert.match(source, /uses: \.\/\.github\/workflows\/k6-dev\.yml/);
    assert.match(source, /secrets: inherit/);
    assert.doesNotMatch(source, /K6_SCRIPT|params|news_scenario/);
  }
});

test('each workflow exposes only inputs used by its task', () => {
  assert.deepEqual(inputNames(wrappers.news), [
    'scenario',
    'profile',
    'custom_rps',
    'target',
    'variant',
    'run_label',
  ]);
  assert.deepEqual(inputNames(wrappers.contentRanking), [
    'profile',
    'custom_rps',
    'period_days',
    'run_label',
  ]);
  assert.deepEqual(inputNames(wrappers.league), [
    'scenario',
    'profile',
    'custom_rps',
    'target',
    'fixture_file',
    'run_label',
  ]);
  assert.deepEqual(inputNames(wrappers.account), [
    'scenario',
    'profile',
    'custom_rps',
    'fixture_file',
    'confirm_write',
    'run_label',
  ]);
  assert.deepEqual(inputNames(wrappers.write), [
    'scenario',
    'profile',
    'custom_rps',
    'target',
    'confirm_write',
    'run_label',
  ]);
  assert.deepEqual(inputNames(wrappers.portfolioApi), [
    'scenario',
    'profile',
    'custom_rps',
    'trade_months_ago',
    'performance_months',
    'confirm_write',
    'run_label',
  ]);
  assert.deepEqual(inputNames(wrappers.portfolioAnalysis), [
    'scenario',
    'profile',
    'custom_rps',
    'variant',
    'api_mode',
    'confirm_write',
    'run_label',
  ]);
  assert.deepEqual(inputNames(wrappers.portfolioTransactions), [
    'scenario',
    'profile',
    'custom_rps',
    'reference_date',
    'trade_months_ago',
    'confirm_write',
    'run_label',
  ]);
});

test('profile choices match each task supported range', () => {
  for (const source of [
    wrappers.news,
    wrappers.contentRanking,
    wrappers.account,
    wrappers.write,
    wrappers.portfolioApi,
  ]) {
    assert.deepEqual(
      optionsBetween(source, 'profile', 'custom_rps'),
      LOADTEST_PROFILE_OPTIONS,
    );
  }
  assert.deepEqual(
    optionsBetween(wrappers.league, 'profile', 'custom_rps'),
    LOADTEST_PROFILE_OPTIONS.slice(1),
  );
  assert.deepEqual(
    optionsBetween(wrappers.portfolioAnalysis, 'profile', 'custom_rps'),
    LOADTEST_PROFILE_OPTIONS.filter((label) =>
      ['1 RPS (초당 1건)', '10 RPS (초당 10건)', '20 RPS (초당 20건)'].includes(
        label,
      ),
    ),
  );
  assert.deepEqual(
    optionsBetween(wrappers.portfolioTransactions, 'profile', 'custom_rps'),
    LOADTEST_PROFILE_OPTIONS.filter((label) =>
      [
        '빠른 확인 (Smoke, 시나리오별 설정)',
        '10 RPS (초당 10건)',
        '20 RPS (초당 20건)',
        '50 RPS (초당 50건)',
        '100 RPS (초당 100건)',
        '200 RPS (초당 200건)',
      ].includes(label),
    ),
  );
});

test('numeric dispatch inputs keep their type when forwarded to the reusable workflow', () => {
  for (const source of Object.values(wrappers)) {
    assert.match(
      source,
      /^      custom_rps: \$\{\{ fromJSON\(inputs\.custom_rps\) \}\}$/m,
    );
    assert.doesNotMatch(
      source,
      /^      custom_rps: \$\{\{ inputs\.custom_rps \}\}$/m,
    );
  }
  assert.match(
    wrappers.contentRanking,
    /^      period_days: \$\{\{ fromJSON\(inputs\.period_days\) \}\}$/m,
  );
});

test('safe defaults and documented required inputs reach the resolver', () => {
  assert.doesNotThrow(() =>
    resolveLoadtest({
      scenario: 'auth-google',
      profile: '100 RPS (초당 100건)',
    }),
  );
  assert.doesNotThrow(() =>
    resolveLoadtest({
      scenario: 'portfolio-analysis-v2',
      profile: '10 RPS (초당 10건)',
      variant: 'B1',
      apiMode: 'fake',
      confirmWrite: true,
    }),
  );
  assert.doesNotThrow(() =>
    resolveLoadtest({
      scenario: 'portfolio-transactions-v2',
      profile: 'smoke',
      referenceDate: '2026-10-16',
      tradeMonthsAgo: 1,
      confirmWrite: true,
    }),
  );
});

test('the reusable core resolves adapters and keeps result artifacts', () => {
  assert.match(core, /run: node loadtest\/resolve-loadtest\.mjs/);
  assert.match(core, /if: env\.LOAD_ADAPTER == 'k6'/);
  assert.match(core, /if: env\.LOAD_ADAPTER == 'news'/);
  assert.match(core, /LOAD_CONFIRM_WRITE: \$\{\{ inputs\.confirm_write \}\}/);
  assert.match(core, /run: node loadtest\/news\/run-news-load\.mjs/);
  assert.match(core, /loadtest\/result-\*\.json/);
  assert.doesNotMatch(core, /backend\/loadtest\/result-\*\.json/);
  assert.match(core, /K6_ACCOUNTS_JSON_GZ_BASE64/);
  assert.match(core, /PORTFOLIO_ACCOUNTS_JSON_GZ_BASE64/);
});
