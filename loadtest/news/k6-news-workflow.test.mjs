import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { LOADTEST_PROFILES, LOADTEST_SCENARIOS } from '../resolve-loadtest.mjs';

const workflow = readFileSync(
  new URL('../../.github/workflows/k6-dev.yml', import.meta.url),
  'utf8',
);

function optionsBetween(start, end) {
  const block = workflow.split(`      ${start}:`)[1].split(`      ${end}:`)[0];
  return [...block.matchAll(/^          - ['"]?([^'"\n]+)['"]?$/gm)].map(
    (match) => match[1],
  );
}

test('the workflow exposes one scenario catalog and no execution mode or script path', () => {
  assert.match(workflow, /^name: k6 development load test$/m);
  assert.deepEqual(optionsBetween('scenario', 'profile'), LOADTEST_SCENARIOS);
  assert.deepEqual(optionsBetween('profile', 'target'), [
    'smoke',
    '1',
    '10',
    '20',
    '50',
    '100',
    '200',
    '300',
    '500',
  ]);
  assert.deepEqual(
    new Set(optionsBetween('profile', 'target')),
    new Set(LOADTEST_PROFILES),
  );
  assert.doesNotMatch(workflow, /^      (mode|script|params|news_scenario):$/m);
  assert.doesNotMatch(workflow, /^      cache_start:$/m);
  assert.doesNotMatch(workflow, /LOAD_CACHE_START|NEWS_CACHE_START/);
});

test('the workflow resolves the selection before choosing an internal adapter', () => {
  assert.match(workflow, /run: node loadtest\/resolve-loadtest\.mjs/);
  assert.match(workflow, /if: env\.LOAD_ADAPTER == 'k6'/);
  assert.match(workflow, /if: env\.LOAD_ADAPTER == 'news'/);
  assert.match(
    workflow,
    /LOAD_CONFIRM_WRITE: \$\{\{ inputs\.confirm_write \}\}/,
  );
  assert.match(workflow, /run: node loadtest\/news\/run-news-load\.mjs/);
  assert.match(
    workflow,
    /if: always\(\) && startsWith\(inputs\.scenario, 'news-'\)/,
  );
});

test('the workflow keeps result artifacts and private fixture secrets', () => {
  assert.match(workflow, /loadtest\/result-\*\.json/);
  assert.match(workflow, /backend\/loadtest\/result-\*\.json/);
  assert.match(workflow, /K6_ACCOUNTS_JSON_GZ_BASE64/);
  assert.match(workflow, /PORTFOLIO_ACCOUNTS_JSON_GZ_BASE64/);
});
