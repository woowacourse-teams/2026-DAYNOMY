import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import {
  LOADTEST_PROFILE_OPTIONS,
  LOADTEST_SCENARIOS,
} from '../resolve-loadtest.mjs';

function workflow(name) {
  return readFileSync(
    new URL(`../../.github/workflows/${name}`, import.meta.url),
    'utf8',
  );
}

const core = workflow('k6-dev.yml');
const wrappers = {
  news: workflow('k6-news-dev.yml'),
  league: workflow('k6-league-dev.yml'),
  userWrite: workflow('k6-user-write-dev.yml'),
  portfolio: workflow('k6-portfolio-dev.yml'),
};

function optionsBetween(source, start, end) {
  const block = source.split(`      ${start}:`)[1].split(`      ${end}:`)[0];
  return [...block.matchAll(/^          - ['"]?([^'"\n]+)['"]?$/gm)].map(
    (match) => match[1],
  );
}

function hasInput(source, input) {
  const inputBlock = source.split('    inputs:')[1].split('\npermissions:')[0];
  return new RegExp(`^      ${input}:$`, 'm').test(inputBlock);
}

test('manual workflows partition the scenario catalog and reuse one core', () => {
  assert.match(core, /^name: k6 development load test core$/m);
  assert.match(core, /^  workflow_call:$/m);
  assert.doesNotMatch(core, /^  workflow_dispatch:$/m);

  const scenarios = Object.values(wrappers).flatMap((source) =>
    optionsBetween(source, 'scenario', 'profile'),
  );
  assert.equal(new Set(scenarios).size, scenarios.length);
  assert.deepEqual(new Set(scenarios), new Set(LOADTEST_SCENARIOS));

  for (const source of Object.values(wrappers)) {
    assert.match(source, /^  workflow_dispatch:$/m);
    assert.match(source, /uses: \.\/\.github\/workflows\/k6-dev\.yml/);
    assert.match(source, /secrets: inherit/);
    assert.doesNotMatch(source, /K6_SCRIPT|params|news_scenario/);
  }
});

test('each manual workflow exposes only its domain inputs', () => {
  assert.deepEqual(
    optionsBetween(wrappers.news, 'profile', 'custom_rps'),
    LOADTEST_PROFILE_OPTIONS,
  );
  assert.deepEqual(
    optionsBetween(wrappers.league, 'profile', 'custom_rps'),
    LOADTEST_PROFILE_OPTIONS.slice(1),
  );
  assert.deepEqual(
    optionsBetween(wrappers.userWrite, 'profile', 'custom_rps'),
    LOADTEST_PROFILE_OPTIONS,
  );
  assert.deepEqual(
    optionsBetween(wrappers.portfolio, 'profile', 'custom_rps'),
    LOADTEST_PROFILE_OPTIONS,
  );

  for (const input of ['target', 'variant', 'period_days']) {
    assert.equal(hasInput(wrappers.news, input), true);
  }
  for (const input of ['fixture_file', 'reference_date', 'confirm_write']) {
    assert.equal(hasInput(wrappers.news, input), false);
  }

  for (const input of ['target', 'fixture_file']) {
    assert.equal(hasInput(wrappers.league, input), true);
  }
  for (const input of ['variant', 'period_days', 'confirm_write']) {
    assert.equal(hasInput(wrappers.league, input), false);
  }

  for (const input of ['target', 'fixture_file', 'confirm_write']) {
    assert.equal(hasInput(wrappers.userWrite, input), true);
  }
  for (const input of ['variant', 'period_days', 'reference_date']) {
    assert.equal(hasInput(wrappers.userWrite, input), false);
  }

  for (const input of [
    'variant',
    'reference_date',
    'trade_months_ago',
    'performance_months',
    'api_mode',
    'confirm_write',
  ]) {
    assert.equal(hasInput(wrappers.portfolio, input), true);
  }
  for (const input of ['target', 'fixture_file', 'period_days']) {
    assert.equal(hasInput(wrappers.portfolio, input), false);
  }
});

test('the reusable core resolves adapters and keeps result artifacts', () => {
  assert.match(core, /run: node loadtest\/resolve-loadtest\.mjs/);
  assert.match(core, /if: env\.LOAD_ADAPTER == 'k6'/);
  assert.match(core, /if: env\.LOAD_ADAPTER == 'news'/);
  assert.match(core, /LOAD_CONFIRM_WRITE: \$\{\{ inputs\.confirm_write \}\}/);
  assert.match(core, /run: node loadtest\/news\/run-news-load\.mjs/);
  assert.match(
    core,
    /if: always\(\) && startsWith\(inputs\.scenario, 'news-'\)/,
  );
  assert.match(core, /loadtest\/result-\*\.json/);
  assert.match(core, /backend\/loadtest\/result-\*\.json/);
  assert.match(core, /K6_ACCOUNTS_JSON_GZ_BASE64/);
  assert.match(core, /PORTFOLIO_ACCOUNTS_JSON_GZ_BASE64/);
});
