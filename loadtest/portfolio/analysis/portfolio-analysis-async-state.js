// Pure contract checks: no HTTP, account identifiers, or k6 dependencies.
const statuses = ['EMPTY', 'READY', 'PORTFOLIO_CHANGED', 'RECHECK_REQUIRED', 'PROCESSING', 'FAILED'];
const outcomes = ['UPDATED', 'UNCHANGED', 'UNCONFIRMED'];

function timestamp(value) {
  if (value === null) return null;
  if (typeof value !== 'string') return undefined;
  const match = /^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d{1,9}))?Z$/.exec(value);
  if (!match || !Number.isFinite(Date.parse(value))) return undefined;
  // Java persists microseconds. Date.parse alone loses changes within a millisecond.
  return `${match[1]}.${(match[2] || '').padEnd(9, '0')}Z`;
}

export function validState(value) {
  return !!value && statuses.includes(value.status) &&
    [value.lastSucceededAt, value.lastFailedAt].every(v => timestamp(v) !== undefined) &&
    (value.lastCheckOutcome === null || outcomes.includes(value.lastCheckOutcome)) &&
    typeof value.matchesCurrentPortfolio === 'boolean' &&
    Number.isInteger(value.remainingRefreshCount) && value.remainingRefreshCount >= 0 && value.remainingRefreshCount <= 3 &&
    (value.analysisId === null
      ? value.analysis === null && value.summaryStatus === null
      : Number.isSafeInteger(value.analysisId) && value.analysisId > 0 &&
        value.analysis !== null && typeof value.analysis === 'object' &&
        ['PENDING', 'READY', 'FAILED'].includes(value.summaryStatus));
}

// Same full-portfolio asset/weight/coverage checks as the V1 script; the async
// service analyzes all assets, so the V2 selected-five validator does not apply.
export function validResult(state, names) {
  const a = state?.analysis;
  const impacts = a?.impacts;
  if (!Array.isArray(impacts) || impacts.length !== names.length ||
      new Set(impacts.map(i => i?.assetName)).size !== names.length ||
      !impacts.every(i => i && names.includes(i.assetName) &&
        typeof i.weight === 'number' && Number.isFinite(i.weight) && i.weight > 0 &&
        [null, 'POSITIVE', 'NEGATIVE', 'NEUTRAL'].includes(i.direction)) ||
      Math.abs(impacts.reduce((s, i) => s + i.weight, 0) - 100) >= 0.02) return false;
  const count = impacts.filter(i => i.direction !== null).length;
  const coverage = count === 0 ? 'INSUFFICIENT' : count === names.length ? 'COMPLETE' : 'PARTIAL';
  return a.totalAssetCount === names.length && a.analyzedAssetCount === count && a.coverage === coverage &&
    (state.summaryStatus !== 'READY' || (typeof a.overallImpact === 'string' && a.overallImpact.trim().length > 0));
}

export function assertInitial(mode, state, names) {
  if (!validState(state) || state.status === 'PROCESSING' || state.summaryStatus === 'PENDING') {
    throw new Error('Invalid or processing initial analysis state');
  }
  if (['create', 'burst'].includes(mode)) {
    if (state.status !== 'EMPTY' || state.analysisId !== null || state.lastSucceededAt !== null || state.lastFailedAt !== null) {
      throw new Error('Create/burst requires a first-analysis account');
    }
  } else if (!validResult(state, names) || state.status !== 'READY' ||
      state.summaryStatus !== 'READY' || !state.matchesCurrentPortfolio || !state.lastSucceededAt) {
    throw new Error('Read/reuse/refresh requires a valid READY saved result');
  }
  if (mode === 'refresh' && state.remainingRefreshCount < 1) throw new Error('Refresh allowance exhausted');
}

export function unchanged(before, after) {
  return validState(after) && after.status === before.status &&
    after.analysisId === before.analysisId && timestamp(after.lastSucceededAt) === timestamp(before.lastSucceededAt) &&
    timestamp(after.lastFailedAt) === timestamp(before.lastFailedAt) &&
    after.summaryStatus === before.summaryStatus && after.lastCheckOutcome === before.lastCheckOutcome &&
    after.matchesCurrentPortfolio === before.matchesCurrentPortfolio &&
    after.remainingRefreshCount === before.remainingRefreshCount &&
    equalJson(after.analysis, before.analysis);
}

function equalJson(a, b) {
  if (a === b) return true;
  if (!a || !b || typeof a !== 'object' || typeof b !== 'object' || Array.isArray(a) !== Array.isArray(b)) return false;
  const keys = Object.keys(a);
  return keys.length === Object.keys(b).length && keys.every(key =>
    Object.prototype.hasOwnProperty.call(b, key) && equalJson(a[key], b[key]));
}

export function observe(before, current, names) {
  if (!validState(current)) return { state: 'invalid', core: false };
  const succeeded = timestamp(current.lastSucceededAt);
  const failed = timestamp(current.lastFailedAt);
  const newSuccess = succeeded !== null && (before.lastSucceededAt === null || succeeded > timestamp(before.lastSucceededAt));
  const newFailure = failed !== null && (before.lastFailedAt === null || failed > timestamp(before.lastFailedAt));
  const core = newSuccess && outcomes.includes(current.lastCheckOutcome) && current.matchesCurrentPortfolio && validResult(current, names);
  if (newFailure && (succeeded === null || failed > succeeded) && current.status !== 'PROCESSING') {
    return { state: 'failed', core };
  }
  if (newSuccess && !core) return { state: 'invalid', core: false };
  if (core && current.status !== 'PROCESSING') {
    if (current.summaryStatus === 'FAILED') return { state: 'partial', core: true };
    if (current.summaryStatus === 'READY' && ['READY', 'RECHECK_REQUIRED'].includes(current.status)) {
      return { state: 'complete', core: true };
    }
  }
  return { state: 'pending', core };
}

export function admission(status, body) {
  if (status === 503 && body?.code === 'PORTFOLIO_ANALYSIS_BUSY') return 'busy';
  if (status === 429 && body?.code === 'PORTFOLIO_ANALYSIS_REFRESH_LIMIT_EXCEEDED') return 'limit';
  if (status === 202 && validState(body) && body.status === 'PROCESSING') return 'accepted';
  if (status === 200 && validState(body)) return 'returned';
  // A lost response or server error may have happened after the task started.
  if (status === 0 || status >= 500) return 'uncertain';
  return 'invalid';
}
