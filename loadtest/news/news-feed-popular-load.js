import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { Gauge, Trend } from 'k6/metrics';

const baseUrl = (__ENV.BASE_URL || '').replace(/\/+$/, '');
const targetRps = Number(__ENV.RPS || 100);
const vus = Number(__ENV.VUS || Math.ceil(targetRps * 0.5));
const maxVus = Number(__ENV.MAX_VUS || Math.max(vus, targetRps));
const duration = (__ENV.DURATION || '5m').trim();
const runLabel = (__ENV.RUN || '1').trim();
const minimumTotalElements = Number(__ENV.MIN_TOTAL_ELEMENTS || 1);
const cacheStart = (__ENV.CACHE_START || 'UNKNOWN').trim().toUpperCase();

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
if (
  ![targetRps, vus, maxVus, minimumTotalElements].every(Number.isSafeInteger)
) {
  throw new Error('RPS, VUS, MAX_VUS and MIN_TOTAL_ELEMENTS must be integers.');
}
if (targetRps <= 0 || vus <= 0 || maxVus < vus || minimumTotalElements <= 0) {
  throw new Error(
    'Use positive parameters and MAX_VUS greater than or equal to VUS.',
  );
}
if (!/^[A-Za-z0-9._-]+$/.test(runLabel)) {
  throw new Error(
    'RUN may contain only letters, numbers, dot, underscore and hyphen.',
  );
}
if (!['UNKNOWN', 'COLD', 'WARM'].includes(cacheStart)) {
  throw new Error('CACHE_START must be UNKNOWN, COLD or WARM.');
}

const measurementSeconds = durationSeconds(duration);
const plannedRequests = targetRps * measurementSeconds;
const targetLatency = new Trend(
  'news_feed_popular_load_target_duration_ms',
  true,
);
const firstProbeLatency = new Trend(
  'news_feed_popular_first_probe_duration_ms',
  true,
);
const repeatProbeLatency = new Trend(
  'news_feed_popular_repeat_probe_duration_ms',
  true,
);
const datasetTotalElements = new Gauge(
  'news_feed_popular_dataset_total_elements',
);
const url = `${baseUrl}/api/news/feed?source=DAYNOMY&page=1&size=4&sort=POPULAR`;

export const options = {
  scenarios: {
    news_feed_popular_load: {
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
  tags: {
    test_type: 'load',
    api: 'news_feed_popular',
    cache_start: cacheStart.toLowerCase(),
    run: runLabel,
  },
  summaryTrendStats: ['avg', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_req_failed{phase:target}': ['rate==0'],
    checks: ['rate==1'],
    dropped_iterations: ['count==0'],
    news_feed_popular_load_target_duration_ms: ['p(95)<=300', 'p(99)<=500'],
    'http_reqs{phase:target}': [`count==${plannedRequests}`],
  },
};

function request(phase) {
  return http.get(url, {
    timeout: '10s',
    tags: { name: 'news_feed_popular', phase },
  });
}

function readFeed(response) {
  try {
    const body = response.json();
    if (
      response.status === 200 &&
      body?.page === 1 &&
      body.size === 4 &&
      Number.isSafeInteger(body.totalElements) &&
      body.totalElements >= minimumTotalElements &&
      Number.isSafeInteger(body.totalPages) &&
      body.totalPages === Math.ceil(body.totalElements / body.size) &&
      Array.isArray(body.items) &&
      body.items.length === Math.min(body.size, body.totalElements) &&
      body.items.every(
        (item) =>
          Number.isSafeInteger(item?.id) &&
          item.id > 0 &&
          item.kind === 'NEWS' &&
          item.source === 'DAYNOMY' &&
          typeof item.title === 'string' &&
          typeof item.date === 'string',
      )
    ) {
      return body;
    }
  } catch (_) {
    // HTTP, JSON and response-contract failures are reported by preflight or checks.
  }
  return null;
}

export function setup() {
  const firstResponse = request('first_probe');
  firstProbeLatency.add(firstResponse.timings.duration);
  const first = readFeed(firstResponse);
  if (!first) {
    throw new Error(
      `Preflight failed: verify at least ${minimumTotalElements} published DAYNOMY news and the response contract.`,
    );
  }

  const repeatResponse = request('repeat_probe');
  repeatProbeLatency.add(repeatResponse.timings.duration);
  const repeat = readFeed(repeatResponse);
  if (!repeat) {
    throw new Error('Repeat probe failed: verify the response contract.');
  }
  datasetTotalElements.add(repeat.totalElements);
  return { totalElements: repeat.totalElements };
}

export default function () {
  if (exec.scenario.iterationInTest >= plannedRequests) return;
  const response = request('target');
  const body = readFeed(response);
  targetLatency.add(response.timings.duration);
  check(response, {
    'popular news feed HTTP 200': (value) => value.status === 200,
    'popular news feed response contract': () => body !== null,
  });
}

function values(data, metric) {
  return data.metrics[metric]?.values || {};
}

export function handleSummary(data) {
  const requests = values(data, 'http_reqs{phase:target}').count || 0;
  const latency = values(data, 'news_feed_popular_load_target_duration_ms');
  const firstProbe = values(data, 'news_feed_popular_first_probe_duration_ms');
  const repeatProbe = values(
    data,
    'news_feed_popular_repeat_probe_duration_ms',
  );
  const totalElements =
    values(data, 'news_feed_popular_dataset_total_elements').value ?? null;
  const errorRate = values(data, 'http_req_failed{phase:target}').rate ?? null;
  const checkRate = values(data, 'checks').rate ?? null;
  const dropped = values(data, 'dropped_iterations').count || 0;
  const cacheInterpretation =
    cacheStart === 'COLD'
      ? 'The first probe is a cold-cache candidate only if the cache was externally cleared before this run; the repeat probe is the warm-cache candidate.'
      : cacheStart === 'WARM'
        ? 'The cache was declared warm before this run; both probes are warm-cache candidates.'
        : 'Cache state was not declared; compare the first and repeat probes without labeling either as verified cold or warm.';
  const result = {
    api: 'GET /api/news/feed?source=DAYNOMY&page=1&size=4&sort=POPULAR',
    run: runLabel,
    cacheStart,
    cacheInterpretation,
    targetRps,
    duration,
    vus,
    maxVus,
    minimumTotalElements,
    datasetTotalElements: totalElements,
    plannedRequests,
    actualRequests: requests,
    achievedRps: requests / measurementSeconds,
    probeLatency: {
      first: firstProbe,
      repeat: repeatProbe,
    },
    targetLatency: latency,
    errorRate,
    checkRate,
    droppedIterations: dropped,
  };
  const filename = `result-news-feed-popular-${cacheStart.toLowerCase()}-${targetRps}rps-${runLabel}.json`;
  return {
    stdout:
      `Popular news feed: ${vus}-${maxVus} VUs, ${duration}, target=${targetRps} RPS\n` +
      `cache start=${cacheStart} (declared; the script does not clear the server cache)\n` +
      `probes: first=${firstProbe.avg ?? 'n/a'}ms, repeat=${repeatProbe.avg ?? 'n/a'}ms, dataset=${totalElements ?? 'n/a'}\n` +
      `target: requests=${requests}/${plannedRequests}, RPS=${result.achievedRps.toFixed(2)}, ` +
      `p95=${latency['p(95)'] ?? 'n/a'}ms (<=300), ` +
      `p99=${latency['p(99)'] ?? 'n/a'}ms (<=500)\n` +
      `HTTP error rate=${errorRate}, checks=${checkRate}, dropped=${dropped}\n` +
      `result: ${filename}\n`,
    [filename]: JSON.stringify(result, null, 2),
  };
}
