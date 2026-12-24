import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import test from 'node:test';

const workflow = readFileSync(
  new URL('../.github/workflows/k6-dev.yml', import.meta.url),
  'utf8',
);
const source = workflow
  .split("python3 - <<'PY'\n")[1]
  .split('\n          PY')[0]
  .split('\n')
  .map((line) => line.slice(10))
  .join('\n');

function runWorkflow(
  script,
  returnCodes,
  params = { RPS: 100, VUS: 50 },
  warmup = false,
) {
  const harness = `
import json, os, subprocess
from unittest.mock import patch
source, script, return_codes, params, warmup = json.loads(input())
calls = []
def run(args):
    calls.append(args)
    return subprocess.CompletedProcess(args, return_codes[len(calls) - 1])
with patch.dict(os.environ, {
    "K6_SCRIPT_NAME": script, "LOADTEST_ID": "123-1", "PORTFOLIO_TEST": "false",
    "K6_PARAMS_JSON": json.dumps(params), "BASE_URL": "https://loadtest.invalid",
    "LOAD_WARMUP": "true" if warmup else "false"
}), patch("subprocess.run", run), patch("os.path.isfile", return_value=False):
    try:
        exec(source)
    except SystemExit as result:
        print(json.dumps({"code": result.code, "calls": calls}))
`;
  const result = spawnSync('python3', ['-c', harness], {
    input: JSON.stringify([source, script, returnCodes, params, warmup]),
    encoding: 'utf8',
  });
  assert.equal(result.status, 0, result.stderr);
  return JSON.parse(result.stdout.trim().split('\n').at(-1));
}

for (const script of [
  'league-rankings-load.js',
  'league-investor-details-load.js',
  'news/content-search-load.js',
]) {
  test(`${script}: the original workflow runs the selected script once with its parameters`, () => {
    const params = { RPS: 100, VUS: 50 };
    if (script === 'news/content-search-load.js') params.QUERY = '금리';
    const result = runWorkflow(script, [0], params);
    assert.equal(result.code, 0);
    assert.equal(result.calls.length, 1);
    const [args] = result.calls;
    assert.ok(args.includes('testid=123-1'));
    assert.ok(args.includes('RPS=100'));
    assert.ok(args.includes('VUS=50'));
    if (params.QUERY) assert.ok(args.includes('QUERY=금리'));
    assert.equal(args.at(-1), script);
  });

  test(`${script}: HTTP threshold and runtime failures propagate without an automatic retry`, () => {
    for (const code of [1, 99, 107, -15]) {
      const result = runWorkflow(script, [code]);
      assert.equal(result.code, code);
      assert.equal(result.calls.length, 1);
    }
  });
}

test('other scripts still run once and propagate threshold failures', () => {
  const result = runWorkflow('league-rankings-smoke.js', [99]);
  assert.equal(result.code, 99);
  assert.equal(result.calls.length, 1);
});

test('read scenarios can run warmup and measurement without retrying failures', () => {
  const result = runWorkflow(
    'league-rankings-load.js',
    [99, 0],
    { RPS: 100, VUS: 50 },
    true,
  );
  assert.equal(result.code, 0);
  assert.equal(result.calls.length, 2);
  assert.ok(result.calls[0].includes('testid=123-1-warmup'));
  assert.ok(result.calls[0].includes('load_phase=warmup'));
  assert.ok(result.calls[1].includes('testid=123-1-measure'));
  assert.ok(result.calls[1].includes('load_phase=measure'));

  const failed = runWorkflow(
    'league-rankings-load.js',
    [1],
    { RPS: 100, VUS: 50 },
    true,
  );
  assert.equal(failed.code, 1);
  assert.equal(failed.calls.length, 1);
});

test('invalid parameters stop before running k6', () => {
  const result = runWorkflow('league-rankings-load.js', [], {
    BASE_URL: 'https://other.invalid',
  });
  assert.equal(result.calls.length, 0);
  assert.equal(
    result.code,
    'BASE_URL and ACCOUNTS_FILE are managed by the workflow.',
  );
});
