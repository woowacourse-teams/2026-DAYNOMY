import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const load = async file => import(`data:text/javascript;base64,${Buffer.from(readFileSync(new URL(`../${file}`, import.meta.url), 'utf8')).toString('base64')}`);
const { admission, assertInitial, observe, unchanged, validState } = await load('portfolio-analysis-async-state.js');
const { asyncConfig, reportAsync, summarizeAsync } = await load('portfolio-analysis-async-config.js');
const beforeTime = '2026-12-22T00:00:00.123001Z';
const afterTime = '2026-12-22T00:00:00.123002Z';
const result = () => ({ totalAssetCount: 1, analyzedAssetCount: 1, coverage: 'COMPLETE', overallImpact: '설명',
  impacts: [{ assetName: 'A', weight: 100, direction: 'POSITIVE' }] });
const empty = () => ({ status: 'EMPTY', analysisId: null, analysis: null, summaryStatus: null, lastSucceededAt: null,
  lastFailedAt: null, lastCheckOutcome: null, remainingRefreshCount: 3, matchesCurrentPortfolio: false });
const ready = () => ({ ...empty(), status: 'READY', analysisId: 1, analysis: result(), summaryStatus: 'READY',
  lastSucceededAt: beforeTime, lastCheckOutcome: 'UPDATED', matchesCurrentPortfolio: true });
const updated = overrides => ({ ...ready(), lastSucceededAt: afterTime, ...overrides });

test('previous result including READY summary does not complete a new refresh', () => {
  assert.deepEqual(observe(ready(), { ...ready(), status: 'PROCESSING' }, ['A']), { state: 'pending', core: false });
  assert.deepEqual(observe(ready(), ready(), ['A']), { state: 'pending', core: false });
  assert.deepEqual(observe(ready(), { ...ready(), analysisId: 2 }, ['A']), { state: 'pending', core: false });
});
test('same ID with microsecond success change completes UNCHANGED and UNCONFIRMED refresh', () => {
  for (const lastCheckOutcome of ['UPDATED', 'UNCHANGED', 'UNCONFIRMED']) {
    assert.deepEqual(observe(ready(), updated({ lastCheckOutcome, status: 'RECHECK_REQUIRED' }), ['A']), { state: 'complete', core: true });
  }
});
test('core, full completion and summary failure are separate', () => {
  assert.deepEqual(observe(empty(), updated({ status: 'PROCESSING', summaryStatus: 'PENDING' }), ['A']), { state: 'pending', core: true });
  assert.deepEqual(observe(empty(), updated({ summaryStatus: 'FAILED' }), ['A']), { state: 'partial', core: true });
  assert.deepEqual(observe(empty(), updated({}), ['A']), { state: 'complete', core: true });
  assert.deepEqual(observe(ready(), { ...ready(), status: 'FAILED', lastFailedAt: afterTime }, ['A']), { state: 'failed', core: false });
});
test('invalid external states and mismatched assets cannot produce success', () => {
  for (const invalid of [null, {}, { ...ready(), remainingRefreshCount: '3' }, { ...ready(), lastSucceededAt: 'bad' },
    { ...ready(), status: 'UNKNOWN' }, { ...ready(), summaryStatus: undefined }, { ...ready(), lastFailedAt: undefined }]) {
    assert.equal(validState(invalid), false);
    assert.throws(() => assertInitial('read', invalid, ['A']));
  }
  assert.equal(observe(empty(), updated({}), ['B']).state, 'invalid');
  assert.equal(observe(empty(), updated({ lastCheckOutcome: null }), ['A']).state, 'invalid');
});
test('scenario prerequisites and unchanged reuse include result/time/quota', () => {
  assert.doesNotThrow(() => assertInitial('create', empty(), ['A']));
  assert.throws(() => assertInitial('create', ready(), ['A']));
  assert.throws(() => assertInitial('refresh', { ...ready(), remainingRefreshCount: 0 }, ['A']));
  assert.throws(() => assertInitial('reuse', { ...ready(), status: 'PROCESSING' }, ['A']));
  assert.equal(unchanged(ready(), ready()), true);
  assert.equal(unchanged(ready(), updated({})), false);
  assert.equal(unchanged(ready(), { ...ready(), remainingRefreshCount: 2 }), false);
  const changed = ready(); changed.analysis.overallImpact = 'changed';
  assert.equal(unchanged(ready(), changed), false);
});
test('BUSY, refresh limit, ambiguous transport/server errors and invalid POSTs are distinct', () => {
  assert.equal(admission(503, { code: 'PORTFOLIO_ANALYSIS_BUSY' }), 'busy');
  assert.equal(admission(429, { code: 'PORTFOLIO_ANALYSIS_REFRESH_LIMIT_EXCEEDED' }), 'limit');
  assert.equal(admission(0, null), 'uncertain');
  assert.equal(admission(500, null), 'uncertain');
  assert.equal(admission(202, { ...empty(), status: 'PROCESSING' }), 'accepted');
  assert.equal(admission(202, ready()), 'invalid');
  assert.equal(admission(401, {}), 'invalid');
});
test('workload configuration distinguishes RPS, starts/minute and simultaneous users', () => {
  assert.equal(asyncConfig({ MODE: 'create', STARTS_PER_MINUTE: '6', DURATION: '30s' }).expected, 3);
  assert.equal(asyncConfig({ MODE: 'read', RPS: '6', DURATION: '30s' }).expected, 180);
  assert.equal(asyncConfig({ MODE: 'burst', BURST_USERS: '7' }).expected, 7);
  for (const invalid of [{ MODE: 'bad' }, { DURATION: '0s' }, { DURATION: '6m' }, { STARTS_PER_MINUTE: 'NaN' },
    { RUN: '../x' }, { OBSERVE_SECONDS: '0' }, { CACHE_CONDITION: 'automatic' }]) assert.throws(() => asyncConfig(invalid));
});
test('report uses measurement windows, preserves sample counts and treats interruption as incomplete', () => {
  const metrics = {};
  for (const [key, count] of Object.entries({ attempts: 5, finished: 4, complete: 2, complete_arrival: 1,
    incomplete: 1, started: 4, started_arrival: 3, core_ms_samples: 3, recovery_complete: 1,
    poll_requests: 20, poll_arrival_requests: 10, poll_errors: 2 })) metrics[`async_${key}`] = { type: 'counter', values: { count } };
  metrics.async_end_offset_ms = { type: 'trend', values: { max: 90000 } };
  metrics.async_core_ms = { type: 'trend', values: { avg: 10, 'p(95)': 20, 'p(99)': 22, max: 23 } };
  metrics.dropped_iterations = { type: 'counter', values: { count: 1 } };
  const report = reportAsync({ metrics }, asyncConfig({ MODE: 'create' }));
  assert.equal(report.incomplete, 2);
  assert.equal(report.windows.drainSeconds, 30);
  assert.equal(report.throughput.completionsPerMinuteDuringArrival, 1);
  assert.equal(report.throughput.completionsPerMinuteOverObservation, null);
  assert.equal(report.windows.observationComplete, false);
  assert.equal(report.latencies.core_ms.samples, 3);
  assert.equal(report.api.poll.targetRps, null);
  assert.equal(report.api.poll.errorRate, 0.1);
  assert.equal(report.performancePassed, null);
  const text = summarizeAsync(report, 'result.json');
  assert.match(text, /기준선 측정/); assert.match(text, /p99 22.00ms/); assert.match(text, /표본 3건/);
  assert.match(text, /결과 파일: result.json/);
  assert.equal(reportAsync({ metrics: {} }, asyncConfig({})).outcome, 'not_measured');
  metrics.async_finished.values.count = 5;
  const finishedReport = reportAsync({ metrics }, asyncConfig({ MODE: 'create' }));
  assert.equal(finishedReport.throughput.completionsPerMinuteOverObservation, 2 / 1.5);
  assert.equal(finishedReport.windows.observationComplete, true);
});

async function harness({ mode = 'create', responses = [], initial = empty(), observeSeconds = 4 } = {}) {
  let now = 10000;
  let posts = 0;
  const calls = [];
  const metrics = {};
  const accounts = [1, 2, 3].map((memberId, i) => ({ memberId, accessToken: `${i}.b.c`, assetNames: ['A'],
    ...(i === 1 ? { warmup: true } : i === 2 ? { recovery: true } : {}) }));
  class Clock extends Date { static now() { return now; } }
  class Metric {
    constructor(name) { this.name = name; metrics[name] = []; }
    add(value) { metrics[this.name].push(value); }
  }
  const context = vm.createContext({ __ENV: { BASE_URL: 'http://localhost:9000', ALLOW_LOCAL: 'true', MODE: mode,
    EXCLUSIVE_ACCOUNTS: 'true', CONFIRM_WRITE: 'true', DURATION: '1s', RPS: '1', STARTS_PER_MINUTE: '1',
    BURST_USERS: '1', OBSERVE_SECONDS: String(observeSeconds) },
  open: () => JSON.stringify(accounts), Date: Clock, console });
  const reply = (method, url) => {
    calls.push({ method, url, at: now });
    if (method === 'POST') posts++;
    if (!responses.length) throw new Error('Unexpected extra HTTP request');
    const next = responses.shift();
    now += next.delay || 0;
    return { status: next.status, json: () => next.body, cookies: next.cookies || {} };
  };
  const imports = {
    'k6/http': { default: { CookieJar: class {}, get: url => reply('GET', url), post: url => reply('POST', url) } },
    k6: { sleep: seconds => { now += seconds * 1000; } },
    'k6/execution': { default: { scenario: { startTime: 10000, iterationInTest: 0 } } },
    'k6/metrics': { Counter: Metric, Trend: Metric },
  };
  const entry = new vm.SourceTextModule(readFileSync(new URL('../portfolio-analysis-async.js', import.meta.url), 'utf8'), { context });
  await entry.link(async name => {
    if (name.startsWith('./')) {
      const helper = new vm.SourceTextModule(readFileSync(new URL(`../${name.slice(2)}`, import.meta.url), 'utf8'), { context });
      await helper.link(() => {}); return helper;
    }
    return new vm.SyntheticModule(Object.keys(imports[name]), function () {
      for (const [key, value] of Object.entries(imports[name])) this.setExport(key, value);
    }, { context });
  });
  await entry.evaluate();
  const prepared = { before: initial, csrf: { cookie: 'x', token: 't', headerName: 'X-XSRF-TOKEN' } };
  return { entry, metrics, calls, advance: milliseconds => { now += milliseconds; },
    posts: () => posts, execute: () => entry.namespace.default({ prepared: [prepared] }),
    recover: () => entry.namespace.recover({ recovery: prepared }) };
}

test('timeout POST is never resubmitted, polls complete and core is counted once', async () => {
  const h = await harness({ responses: [
    { status: 0, body: null },
    { status: 200, body: updated({ status: 'PROCESSING', summaryStatus: 'PENDING' }), delay: 100 },
    { status: 200, body: updated({}), delay: 100 },
  ] });
  h.execute();
  assert.equal(h.posts(), 1);
  assert.equal(h.metrics.async_uncertain.length, 1);
  assert.equal(h.metrics.async_core.length, 1);
  assert.equal(h.metrics.async_complete.length, 1);
  assert.equal(h.calls[2].at - h.calls[1].at, 1100);
  assert.deepEqual(h.metrics.async_core_ms, [1100]);
  assert.deepEqual(h.metrics.async_complete_ms, [2200]);
});
test('old result after accepted refresh stays incomplete at deadline', async () => {
  const h = await harness({ mode: 'refresh', initial: ready(), observeSeconds: 3, responses: [
    { status: 202, body: { ...ready(), status: 'PROCESSING' } },
    { status: 200, body: ready() }, { status: 200, body: ready() },
  ] });
  h.execute();
  assert.equal(h.metrics.async_incomplete.length, 1);
  assert.equal(h.metrics.async_core.length, 0);
  assert.equal(h.metrics.async_complete.length, 0);
});
test('same ID refresh and description-only failure have correct outcome counters', async () => {
  for (const state of ['READY', 'FAILED']) {
    const h = await harness({ mode: 'refresh', initial: ready(), responses: [
      { status: 202, body: { ...ready(), status: 'PROCESSING' } },
      { status: 200, body: updated({ summaryStatus: state, lastCheckOutcome: 'UNCHANGED' }) },
    ] });
    h.execute();
    assert.equal(h.metrics.async_core.length, 1);
    assert.equal(h.metrics.async_outcome_UNCHANGED.length, 1);
    assert.equal(h.metrics[state === 'READY' ? 'async_complete' : 'async_partial'].length, 1);
  }
});
test('BUSY stops immediately; reuse is never a new completion', async () => {
  const busy = await harness({ responses: [{ status: 503, body: { code: 'PORTFOLIO_ANALYSIS_BUSY' } }] });
  busy.execute();
  assert.equal(busy.calls.length, 1);
  assert.equal(busy.metrics.async_busy.length, 1);
  assert.equal(busy.metrics.async_started.length, 0);
  assert.equal(busy.metrics.async_admission_busy_ms_samples.length, 1);
  const reuse = await harness({ mode: 'reuse', initial: ready(), responses: [{ status: 200, body: ready() }] });
  reuse.execute();
  assert.equal(reuse.metrics.async_reused.length, 1);
  assert.equal(reuse.metrics.async_complete.length, 0);
});
test('burst recovery has separate counters and no measurement offsets', async () => {
  const h = await harness({ mode: 'burst', responses: [{ status: 200, body: updated({}) }] });
  h.recover();
  assert.equal(h.metrics.async_recovery_complete.length, 1);
  assert.equal(h.metrics.async_complete.length, 0);
  assert.equal(h.metrics.async_end_offset_ms.length, 0);
  assert.ok(h.entry.namespace.options.scenarios.recovery.startTime);
});
test('invalid initial fixture aborts setup before sending a POST', async () => {
  const h = await harness({ responses: [{ status: 200, body: ready() }] });
  assert.throws(() => h.entry.namespace.setup(), /first-analysis/);
  assert.equal(h.posts(), 0);
});

test('lost reuse POST followed only by unchanged results is inconclusive, not successful reuse', async () => {
  const h = await harness({ mode: 'reuse', initial: ready(), observeSeconds: 2, responses: [
    { status: 0, body: null }, { status: 200, body: ready() },
  ] });
  h.execute();
  assert.equal(h.metrics.async_reused.length, 0);
  assert.equal(h.metrics.async_incomplete.length, 1);
  assert.equal(h.posts(), 1);
});

test('reuse compares JSON content independent of response property order', () => {
  const reordered = ready();
  reordered.analysis = Object.fromEntries(Object.entries(reordered.analysis).reverse());
  reordered.analysis.impacts = reordered.analysis.impacts.map(i => Object.fromEntries(Object.entries(i).reverse()));
  assert.equal(unchanged(ready(), reordered), true);
});

test('arrival window boundary never dispatches an additional write request', async () => {
  const h = await harness();
  h.advance(1000);
  h.execute();
  assert.equal(h.posts(), 0);
  assert.equal(h.metrics.async_attempts.length, 0);
  assert.equal(h.metrics.async_outside_window.length, 1);
});

test('malformed successful polling response is a contract failure, not a completion', async () => {
  const h = await harness({ responses: [
    { status: 202, body: { ...empty(), status: 'PROCESSING' } }, { status: 200, body: {} },
  ] });
  h.execute();
  assert.equal(h.metrics.async_invalid.length, 1);
  assert.equal(h.metrics.async_complete.length, 0);
  assert.equal(h.metrics.async_poll_errors.length, 1);
});
