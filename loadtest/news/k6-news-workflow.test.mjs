import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

const workflow = readFileSync(
  new URL('../../.github/workflows/k6-news-dev.yml', import.meta.url),
  'utf8',
);

test('news workflow exposes managed scenario, profile and execution choices', () => {
  for (const input of [
    'scenario:',
    'profile:',
    'execution:',
    'target_id:',
    'case:',
    'query:',
    'period_days:',
    'cache_start:',
  ]) {
    assert.match(workflow, new RegExp(`^      ${input}`, 'm'));
  }
  for (const value of [
    'popular-feed',
    'news-list',
    'news-detail',
    'news-contents',
    'asset-contents',
    'content-rankings',
    'people',
    'content-search',
    'warmup-and-measure',
    'measure-only',
  ]) {
    assert.match(workflow, new RegExp(`          - ${value}`));
  }
});

test('news workflow uses the validated runner and always publishes a summary', () => {
  assert.match(workflow, /run: node loadtest\/news\/run-news-load\.mjs/);
  assert.match(
    workflow,
    /if: always\(\)\n        run: node loadtest\/news\/summarize-news-results\.mjs loadtest/,
  );
  assert.match(workflow, /path: loadtest\/result-\*\.json/);
  assert.doesNotMatch(workflow, /K6_PARAMS_JSON/);
});
