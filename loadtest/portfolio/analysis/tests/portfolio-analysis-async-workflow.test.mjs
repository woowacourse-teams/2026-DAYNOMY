import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
const root = new URL('../../../../', import.meta.url);
const read = file => readFileSync(new URL(file, root), 'utf8');
test('dedicated async workflow forwards its inputs and reuses existing private accounts and results', () => {
  const workflow = read('.github/workflows/k6-portfolio-analysis-async-dev.yml');
  const core = read('.github/workflows/k6-dev.yml');
  assert.match(workflow, /scenario: portfolio-analysis-async/);
  assert.match(workflow, /options: \[read, create, reuse, refresh, burst\]/);
  for (const key of ['async_rate', 'async_vus', 'async_duration', 'async_observe_seconds', 'cache_condition', 'exclusive_accounts']) {
    assert.ok(workflow.includes(`${key}:`));
    assert.ok(core.includes(`inputs.${key}`));
  }
  assert.match(core, /decode-accounts\.py/);
  assert.match(core, /path: loadtest\/result-\*\.json/);
});
