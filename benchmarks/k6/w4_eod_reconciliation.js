import http from 'k6/http';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

// W4: End-of-Day (EOD) Reconciliation Batch Stress Test
// Loads up to 100k+ immutable ledger entries into application memory per call,
// directly testing heap density, Java 25 Compact Object Headers, and GC pressure.

const BASE_URL = (__ENV.SERVICE_URL || 'http://host.docker.internal:8080').replace(/\/$/, '');
const MAX_ENTRIES = parseInt(__ENV.MAX_ENTRIES || '100000', 10);
const ITERATIONS = parseInt(__ENV.ITERATIONS || '10', 10);
const SUMMARY_OUT = __ENV.SUMMARY_OUT || '/results/w4_summary.json';

const reconcileLatency = new Trend('reconcile_duration_ms', true);
const serverDuration = new Trend('reconcile_server_ms', true);

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    eod_batch: {
      executor: 'shared-iterations',
      vus: 2,
      iterations: ITERATIONS,
      maxDuration: '5m',
    },
  },
};

export default function () {
  const res = http.post(
    `${BASE_URL}/api/v1/reconciliation/run`,
    JSON.stringify({ max_entries: MAX_ENTRIES }),
    {
      headers: { 'Content-Type': 'application/json' },
      timeout: '120s',
    }
  );

  const ok = check(res, {
    'reconcile 200': (r) => r.status === 200,
    'ledger all_balanced': (r) => r.status === 200 && r.json('all_balanced') === true,
    'zero mismatched accounts': (r) => r.status === 200 && r.json('mismatched_accounts') === 0,
  });

  reconcileLatency.add(res.timings.duration);
  if (ok) {
    serverDuration.add(res.json('duration_ms'));
  }
}

export function handleSummary(data) {
  const out = {};
  out[SUMMARY_OUT] = JSON.stringify(data, null, 2);
  return out;
}
