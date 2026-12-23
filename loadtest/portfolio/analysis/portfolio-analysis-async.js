import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { admission, assertInitial, observe, unchanged, validResult, validState } from './portfolio-analysis-async-state.js';
import { asyncConfig, reportAsync, summarizeAsync } from './portfolio-analysis-async-config.js';

const config = asyncConfig(__ENV);
const origin = (__ENV.BASE_URL || '').replace(/\/$/, '');
if (!/^https:\/\/[a-z0-9.-]*\bdev\b[a-z0-9.-]*(?::\d+)?$/.test(origin) &&
    !(__ENV.ALLOW_LOCAL === 'true' && /^http:\/\/(localhost|127\.0\.0\.1):\d+$/.test(origin))) {
  throw new Error('Use the HTTPS dev origin (or explicit ALLOW_LOCAL for a local fixture)');
}
if (__ENV.EXCLUSIVE_ACCOUNTS !== 'true') throw new Error('Confirm EXCLUSIVE_ACCOUNTS=true; no shared runs or automatic analyses');
if (config.mode !== 'read' && __ENV.CONFIRM_WRITE !== 'true') throw new Error('Set CONFIRM_WRITE=true');
const path = '/api/users/me/portfolio/analysis';
let accounts;
try { accounts = JSON.parse(open(__ENV.ACCOUNTS_FILE || '../../.local/accounts.json')); }
catch (_) { throw new Error('Unable to read private account fixture'); }
if (!Array.isArray(accounts) || accounts.length === 0 || accounts.some(a =>
  !a || !Number.isSafeInteger(a.memberId) || a.memberId < 1 ||
  typeof a.accessToken !== 'string' || a.accessToken.split('.').length !== 3 ||
  !Array.isArray(a.assetNames) || !a.assetNames.length ||
  a.assetNames.some(n => typeof n !== 'string' || !n.trim()) || new Set(a.assetNames).size !== a.assetNames.length ||
  (a.warmup === true && a.recovery === true)) ||
  new Set(accounts.map(a => a.memberId)).size !== accounts.length ||
  new Set(accounts.map(a => a.accessToken)).size !== accounts.length) throw new Error('Invalid or duplicate accounts');
const warmup = accounts.filter(a => a.warmup === true);
const recovery = accounts.filter(a => a.recovery === true);
const participants = accounts.filter(a => a.warmup !== true && a.recovery !== true);
if (warmup.length !== 1 || !participants.length ||
    (config.mode !== 'read' && participants.length < config.expected) ||
    (config.mode === 'burst' && recovery.length !== 1)) throw new Error('Prepare one warmup, sufficient measurement accounts, and one recovery account for burst');
const selected = config.mode === 'read' ? participants : participants.slice(0, config.expected);

const counters = {};
const trends = {};
const events = ['attempts', 'finished', 'outside_window', 'accepted', 'busy', 'limit', 'uncertain', 'invalid', 'failed', 'partial', 'incomplete',
  'reused', 'read_ok', 'started', 'started_arrival', 'core', 'complete', 'complete_arrival', 'refresh_terminal',
  'outcome_UPDATED', 'outcome_UNCHANGED', 'outcome_UNCONFIRMED', 'coverage_COMPLETE', 'coverage_PARTIAL', 'coverage_INSUFFICIENT'];
const latencyNames = ['admission_ok_ms', 'admission_busy_ms', 'admission_error_ms', 'read_ok_ms', 'read_error_ms',
  'poll_ok_ms', 'poll_error_ms', 'core_ms', 'complete_ms'];
for (const prefix of ['', 'recovery_']) {
  for (const name of [...events, ...['read', 'submit', 'refresh', 'poll'].flatMap(api => [`${api}_requests`, `${api}_arrival_requests`, `${api}_errors`])]) {
    counters[prefix + name] = new Counter(`async_${prefix}${name}`);
  }
  for (const name of latencyNames) {
    trends[prefix + name] = new Trend(`async_${prefix}${name}`, true);
    counters[`${prefix}${name}_samples`] = new Counter(`async_${prefix}${name}_samples`);
  }
}
trends.dispatch_offset_ms = new Trend('async_dispatch_offset_ms', true);
trends.end_offset_ms = new Trend('async_end_offset_ms', true);
const grace = config.observeSeconds + config.requestSeconds + 5;
const recoveryStart = config.observeSeconds + config.requestSeconds + 10;
const scenario = config.mode === 'burst'
  ? { executor: 'per-vu-iterations', vus: config.burst, iterations: 1, maxDuration: `${grace}s` }
  : { executor: 'constant-arrival-rate', rate: config.mode === 'read' ? config.rps : config.startsPerMinute,
    timeUnit: config.mode === 'read' ? '1s' : '1m', duration: `${config.seconds}s`,
    preAllocatedVUs: config.vus, maxVUs: config.vus, gracefulStop: `${grace}s` };
export const options = {
  scenarios: { measure: scenario, ...(config.mode === 'burst' ? {
    recovery: { executor: 'per-vu-iterations', exec: 'recover', vus: 1, iterations: 1,
      startTime: `${recoveryStart}s`, maxDuration: `${grace}s` },
  } : {}) },
  setupTimeout: '15m', maxRedirects: 0,
  tags: { mode: config.mode, run: config.run, cache_condition: config.cache, api_mode: config.apiMode },
  summaryTrendStats: ['avg', 'min', 'med', 'p(95)', 'p(99)', 'max'],
  // No performance thresholds until a baseline and acceptance criteria exist.
};

function prefix(phase) { return phase === 'recovery' ? 'recovery_' : ''; }
function add(name, phase, value = 1) {
  if (phase !== 'prepare' && phase !== 'warmup') counters[prefix(phase) + name].add(value);
}
function latency(name, value, phase) {
  if (phase !== 'prepare' && phase !== 'warmup') {
    trends[prefix(phase) + name].add(value);
    add(`${name}_samples`, phase);
  }
}
function elapsed() { return Date.now() - exec.scenario.startTime; }
function arrival(phase) { return phase === 'measure' && config.mode !== 'burst' && elapsed() < config.seconds * 1000; }
function request(method, suffix, account, csrf, phase, api, timeout = config.requestSeconds) {
  const start = Date.now();
  const inArrival = arrival(phase);
  const params = {
    jar: new http.CookieJar(), cookies: { access_token: account.accessToken },
    headers: {}, timeout: `${Math.max(0.001, timeout)}s`,
    tags: { name: api, phase }, redirects: 0,
  };
  if (csrf) {
    params.cookies['XSRF-TOKEN'] = csrf.cookie;
    params.headers[csrf.headerName] = csrf.token;
  }
  const response = method === 'GET' ? http.get(origin + suffix, params) : http.post(origin + suffix, null, params);
  let body = null;
  try { body = response.json(); } catch (_) { /* Count malformed/transport responses without printing bodies. */ }
  if (api !== 'csrf') {
    const ok = (response.status === 200 || response.status === 202) && validState(body);
    const busy = admission(response.status, body) === 'busy';
    add(`${api}_requests`, phase);
    if (inArrival) add(`${api}_arrival_requests`, phase);
    if (!ok) add(`${api}_errors`, phase);
    const metric = api === 'read' || api === 'poll' ? `${api}_${ok ? 'ok' : 'error'}_ms`
      : `admission_${ok ? 'ok' : busy ? 'busy' : 'error'}_ms`;
    latency(metric, Date.now() - start, phase);
  }
  return { status: response.status, body };
}

function prepare(account, mode) {
  const initial = request('GET', path, account, null, 'prepare', 'read');
  if (initial.status !== 200) throw new Error('Initial analysis lookup failed');
  assertInitial(mode, initial.body, account.assetNames);
  let csrf = null;
  if (mode !== 'read') {
    // Same cookie + header contract used by the existing analysis scripts.
    const response = http.get(`${origin}/api/auth/csrf`, {
      jar: new http.CookieJar(), cookies: { access_token: account.accessToken },
      timeout: `${config.requestSeconds}s`, tags: { name: 'csrf', phase: 'prepare' }, redirects: 0,
    });
    let body;
    try { body = response.json(); } catch (_) { throw new Error('CSRF preparation failed'); }
    const cookie = response.cookies['XSRF-TOKEN']?.[0]?.value;
    if (response.status !== 200 || typeof body?.token !== 'string' || !body.token ||
        typeof body?.headerName !== 'string' || !body.headerName || !cookie) throw new Error('CSRF preparation failed');
    csrf = { token: body.token, headerName: body.headerName, cookie };
  }
  return { before: initial.body, csrf };
}

export function setup() {
  const prepared = selected.map(a => prepare(a, config.mode));
  const recoveryPrepared = config.mode === 'burst' ? prepare(recovery[0], 'create') : null;
  const warm = prepare(warmup[0], config.mode);
  const result = run(warmup[0], warm, 'warmup', config.mode);
  if (!['complete', 'reused', 'read_ok'].includes(result)) throw new Error('Warmup failed; measurement not started');
  // Recheck after warmup: catch overlapping automation and invalidated reuse results.
  const current = selected.map(a => prepare(a, config.mode));
  if (prepared.some((p, i) => !unchanged(p.before, current[i].before))) throw new Error('Account state changed during preparation');
  return { prepared: current, recovery: recoveryPrepared };
}

function run(account, prepared, phase, mode) {
  const start = Date.now();
  const deadline = start + config.observeSeconds * 1000;
  add('attempts', phase);
  if (phase === 'measure') trends.dispatch_offset_ms.add(elapsed());
  function finish(state) {
    add(state, phase);
    add('finished', phase);
    if (phase === 'measure') trends.end_offset_ms.add(elapsed());
    return state;
  }
  if (mode === 'read') {
    const response = request('GET', path, account, null, phase, 'read');
    return finish(response.status === 200 && unchanged(prepared.before, response.body) &&
      validResult(response.body, account.assetNames) ? 'read_ok' : 'invalid');
  }
  const response = request('POST', path + (mode === 'refresh' ? '/tasks/refresh' : '/tasks'),
    account, prepared.csrf, phase, mode === 'refresh' ? 'refresh' : 'submit', Math.min(config.requestSeconds, config.observeSeconds));
  const admitted = admission(response.status, response.body);
  if (['busy', 'limit', 'invalid'].includes(admitted)) return finish(admitted);
  if (admitted === 'accepted' || admitted === 'uncertain') add(admitted, phase);
  if (admitted === 'returned' && prepared.before.analysisId !== null &&
      mode !== 'refresh' && unchanged(prepared.before, response.body)) return finish('reused');
  if (mode === 'reuse' && admitted !== 'uncertain') return finish('invalid');
  let started = false;
  let coreSeen = false;
  let current = response.body;
  while (true) {
    if (validState(current)) {
      // After an ambiguous POST, an unchanged GET cannot prove that POST ran.
      // Keep observing; do not turn the old result into a successful reuse.
      const observed = observe(prepared.before, current, account.assetNames);
      if (!started && (current.status === 'PROCESSING' || observed.core || observed.state === 'failed')) {
        started = true;
        add('started', phase);
        if (arrival(phase)) add('started_arrival', phase);
      }
      if (observed.core && !coreSeen) {
        coreSeen = true;
        add('core', phase);
        add(`coverage_${current.analysis.coverage}`, phase);
        latency('core_ms', Date.now() - start, phase);
      }
      if (observed.state !== 'pending') {
        if (mode === 'reuse') return finish('invalid');
        if (observed.state === 'complete') {
          latency('complete_ms', Date.now() - start, phase);
          if (arrival(phase)) add('complete_arrival', phase);
        }
        if (mode === 'refresh' && ['complete', 'partial'].includes(observed.state)) {
          add('refresh_terminal', phase);
          add(`outcome_${current.lastCheckOutcome}`, phase);
        }
        return finish(observed.state);
      }
    }
    if (Date.now() >= deadline) return finish('incomplete');
    sleep(Math.min(1, (deadline - Date.now()) / 1000));
    if (Date.now() >= deadline) return finish('incomplete');
    const polled = request('GET', path, account, null, phase, 'poll',
      Math.min(config.requestSeconds, (deadline - Date.now()) / 1000));
    if (polled.status === 200 && !validState(polled.body)) return finish('invalid');
    current = polled.status === 200 ? polled.body : null;
    // Never resubmit after timeout. Continue observations until the bounded deadline.
  }
}

export default function (data) {
  const index = exec.scenario.iterationInTest;
  // k6 can dispatch a boundary iteration as duration expires. Do not send new
  // requests outside the configured window or consume an extra write account.
  if (config.mode !== 'burst' && (index >= config.expected || elapsed() >= config.seconds * 1000)) {
    add('outside_window', 'measure');
    return;
  }
  const selectedIndex = config.mode === 'read' ? index % selected.length : index;
  if (selectedIndex >= selected.length) throw new Error('Measurement account exhausted');
  run(selected[selectedIndex], data.prepared[selectedIndex], 'measure', config.mode);
}

export function recover(data) {
  // A fresh account, once, after the original burst observation window. This is
  // a recovery probe, not a retry of an ambiguously accepted request.
  run(recovery[0], data.recovery, 'recovery', 'create');
}

export function handleSummary(data) {
  const report = reportAsync(data, config);
  const filename = `result-portfolio-analysis-async-${config.mode}-${config.run}.json`;
  return {
    [filename]: JSON.stringify(report, null, 2),
    stdout: summarizeAsync(report, filename),
  };
}
