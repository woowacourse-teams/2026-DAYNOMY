import assert from 'node:assert/strict';
import test from 'node:test';
import { summarizeReports } from './summarize-news-results.mjs';

test('summary compares warmup and measurement results', () => {
  const summary = summarizeReports(
    [
      {
        api: 'GET /api/news/feed',
        run: 'cache-warmup',
        targetRps: 100,
        plannedRequests: 30000,
        actualRequests: 30000,
        targetLatency: { 'p(95)': 120, 'p(99)': 180 },
        probeLatency: { first: { avg: 90 }, repeat: { avg: 20 } },
        errorRate: 0,
        droppedIterations: 0,
      },
      {
        api: 'GET /api/news/feed',
        run: 'cache-measure',
        targetRps: 100,
        plannedRequests: 30000,
        actualRequests: 30000,
        targetLatency: { 'p(95)': 20, 'p(99)': 30 },
        probeLatency: { first: { avg: 21 }, repeat: { avg: 19 } },
        errorRate: 0,
        droppedIterations: 0,
      },
    ],
    {
      scenario: 'popular-feed',
      profile: '100',
      execution: 'warmup-and-measure',
      gitSha: 'abc123',
    },
  );
  assert.match(summary, /소식 k6 부하 테스트 결과/);
  assert.match(summary, /warmup.*120 ms/);
  assert.match(summary, /measure.*20 ms/);
  assert.match(summary, /abc123/);
  assert.match(summary, /인기순 피드 최초·반복 프로브/);
  assert.match(summary, /warmup.*90 ms.*20 ms/);
  assert.doesNotMatch(summary, /COLD|WARM|캐시 삭제/);
});
