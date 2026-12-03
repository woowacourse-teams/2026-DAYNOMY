import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

const baseUrl = (__ENV.BASE_URL || '').replace(/\/+$/, '');
const targetRps = Number(__ENV.RPS || 100);
const vus = Number(__ENV.VUS || Math.ceil(targetRps * 0.5));
const maxVus = Number(__ENV.MAX_VUS || Math.max(vus, targetRps));
const duration = (__ENV.DURATION || '5m').trim();
const runLabel = (__ENV.RUN || '1').trim();
const query = (__ENV.QUERY || '').trim();

function durationSeconds(value) {
  const match = /^(\d+)(s|m)$/.exec(value);
  if (!match)
    throw new Error(
      'DURATION must use seconds or minutes, for example 30s or 5m.',
    );
  const seconds = Number(match[1]) * (match[2] === 'm' ? 60 : 1);
  if (!Number.isSafeInteger(seconds) || seconds < 10 || seconds > 1800) {
    throw new Error('DURATION must be between 10 seconds and 30 minutes.');
  }
  return seconds;
}

if (!/^https?:\/\/[^\s/@?#]+$/.test(baseUrl)) {
  throw new Error(
    'Set BASE_URL to an HTTP(S) origin without credentials, path or query.',
  );
}
if (![targetRps, vus, maxVus].every(Number.isSafeInteger)) {
  throw new Error('RPS, VUS and MAX_VUS must be integers.');
}
if (targetRps <= 0 || vus <= 0 || maxVus < vus) {
  throw new Error(
    'Use positive parameters and MAX_VUS greater than or equal to VUS.',
  );
}
if (!/^[A-Za-z0-9._-]+$/.test(runLabel)) {
  throw new Error(
    'RUN may contain only letters, numbers, dot, underscore and hyphen.',
  );
}
if (!query || query.length > 100) {
  throw new Error(
    'Set QUERY to a search keyword of 1 to 100 characters with matching content.',
  );
}

const measurementSeconds = durationSeconds(duration);
const plannedRequests = targetRps * measurementSeconds;
const url = `${baseUrl}/api/search/contents?q=${encodeURIComponent(query)}&source=ALL&page=1&size=12&sort=LATEST`;
const latency = new Trend('content_search_load_target_duration_ms', true);

export const options = {
  scenarios: {
    content_search_load: {
      executor: 'constant-arrival-rate',
      rate: targetRps,
      duration,
      timeUnit: '1s',
      preAllocatedVUs: vus,
      maxVUs: maxVus,
      gracefulStop: '10s',
    },
  },
  setupTimeout: '15s',
  maxRedirects: 0,
  tags: { test_type: 'load', api: 'content_search', run: runLabel },
  summaryTrendStats: ['avg', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_req_failed{phase:target}': ['rate==0'],
    checks: ['rate==1'],
    dropped_iterations: ['count==0'],
    content_search_load_target_duration_ms: ['p(95)<=300', 'p(99)<=500'],
    'http_reqs{phase:target}': [`count==${plannedRequests}`],
  },
};

function request(phase) {
  return http.get(url, {
    timeout: '10s',
    tags: { name: 'content_search', phase },
  });
}

function readSearch(response) {
  try {
    const body = response.json();
    if (
      response.status === 200 &&
      body?.page === 1 &&
      body.size === 12 &&
      Number.isSafeInteger(body.totalElements) &&
      body.totalElements > 0 &&
      body.totalPages === Math.ceil(body.totalElements / 12) &&
      Array.isArray(body.items) &&
      body.items.length === Math.min(12, body.totalElements) &&
      body.items.every(
        (item) =>
          Number.isSafeInteger(item?.id) &&
          item.id > 0 &&
          typeof item.title === 'string' &&
          ['NEWS', 'PERSON_POST', 'ASSET_CONTENT'].includes(item.kind),
      )
    )
      return body;
  } catch (_) {
    // HTTP/JSON/contract failures are recorded as failed checks during the load phase.
  }
  return null;
}

export function setup() {
  const body = readSearch(request('preflight'));
  if (!body) {
    throw new Error(
      'Preflight failed: verify HTTP 200 and matching search results for QUERY.',
    );
  }
  return { query, totalElements: body.totalElements };
}

export default function () {
  if (exec.scenario.iterationInTest >= plannedRequests) return;
  const response = request('target');
  const body = readSearch(response);
  latency.add(response.timings.duration);
  check(response, {
    'content search HTTP 200': (value) => value.status === 200,
    'nonempty search results': () => body !== null,
  });
}

export function handleSummary(data) {
  const requests = data.metrics['http_reqs{phase:target}']?.values.count || 0;
  const latencyValues =
    data.metrics.content_search_load_target_duration_ms?.values || {};
  const errorRate =
    data.metrics['http_req_failed{phase:target}']?.values.rate ?? null;
  const checkRate = data.metrics.checks?.values.rate ?? null;
  const dropped = data.metrics.dropped_iterations?.values.count || 0;
  const result = {
    api: 'GET /api/search/contents',
    query,
    run: runLabel,
    targetRps,
    duration,
    vus,
    maxVus,
    plannedRequests,
    actualRequests: requests,
    achievedRps: requests / measurementSeconds,
    latency: latencyValues,
    errorRate,
    checkRate,
    droppedIterations: dropped,
  };
  const filename = `result-content-search-${targetRps}rps-${runLabel}.json`;
  return {
    stdout:
      `Content search load: ${vus}-${maxVus} VUs, ${duration}, target=${targetRps} RPS\n` +
      `target: requests=${requests}/${plannedRequests}, RPS=${result.achievedRps.toFixed(2)}, ` +
      `p95=${latencyValues['p(95)'] ?? 'n/a'}ms (<=300), p99=${latencyValues['p(99)'] ?? 'n/a'}ms (<=500)\n` +
      `HTTP error rate=${errorRate}, checks=${checkRate}, dropped=${dropped}\n` +
      `result: ${filename}\n`,
    [filename]: JSON.stringify(result, null, 2),
  };
}
