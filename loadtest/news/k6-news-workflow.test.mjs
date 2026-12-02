import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import test from 'node:test';

const workflow = readFileSync(
  new URL('../../.github/workflows/k6-dev.yml', import.meta.url),
  'utf8',
);

test('the unified workflow exposes custom and news modes', () => {
  assert.match(workflow, /^name: k6 development load test$/m);
  assert.match(workflow, /^      mode:$/m);
  assert.match(
    workflow,
    /mode:\n        description: '실행 방식'\n        required: false\n        type: choice\n        default: custom-script/,
  );
  assert.match(workflow, /          - custom-script\n          - news/);
  for (const input of [
    'news_scenario:',
    'news_profile:',
    'news_execution:',
    'news_target_id:',
    'news_case:',
    'news_query:',
    'news_period_days:',
    'news_cache_start:',
    'news_run_label:',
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
  assert.match(
    workflow,
    /name: Run selected news load test\n        if: inputs\.mode == 'news'/,
  );
  assert.match(workflow, /run: node loadtest\/news\/run-news-load\.mjs/);
  assert.match(
    workflow,
    /if: always\(\) && inputs\.mode == 'news'\n        run: node loadtest\/news\/summarize-news-results\.mjs loadtest/,
  );
  assert.match(workflow, /loadtest\/result-\*\.json/);
  assert.match(workflow, /if: inputs\.mode == 'custom-script'/);
  assert.match(workflow, /K6_PARAMS_JSON: \$\{\{ inputs\.params \}\}/);
  assert.equal(
    existsSync(
      new URL('../../.github/workflows/k6-news-dev.yml', import.meta.url),
    ),
    false,
  );
});
