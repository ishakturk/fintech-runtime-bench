import http from 'k6/http';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

// W2: Cold Start & 60s Payday Burst Warmup Curve
// Runs immediately after container restart to measure JIT warmup decay vs Go/Rust.

const BASE_URL = (__ENV.SERVICE_URL || 'http://host.docker.internal:8080').replace(/\/$/, '');
const BURST_RATE = parseInt(__ENV.BURST_RATE || '120', 10);
const SUMMARY_OUT = __ENV.SUMMARY_OUT || '/results/w2_summary.json';

// 12 buckets of 5 seconds each (0-5s, 5-10s, ..., 55-60s)
const bucketTrends = [];
for (let i = 0; i < 12; i++) {
  bucketTrends.push(new Trend(`warmup_bucket_${String(i * 5).padStart(2, '0')}s_ms`, true));
}

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    payday_burst: {
      executor: 'constant-arrival-rate',
      rate: BURST_RATE,
      timeUnit: '1s',
      duration: '60s',
      preAllocatedVUs: 60,
      maxVUs: 250,
    },
  },
};

export function setup() {
  const accounts = [];
  const currencies = ['USD', 'EUR', 'GBP', 'TRY'];
  for (let i = 0; i < 40; i++) {
    const currency = currencies[i % currencies.length];
    const res = http.post(
      `${BASE_URL}/api/v1/accounts`,
      JSON.stringify({
        owner_name: `Payday Account ${i}`,
        currency,
        initial_balance: '10000000.00',
      }),
      { headers: { 'Content-Type': 'application/json' } }
    );
    if (res.status === 201) {
      accounts.push(res.json());
    }
  }
  return { accounts, startMs: Date.now() };
}

export default function (data) {
  const accounts = data.accounts;
  const srcIdx = Math.floor(Math.random() * accounts.length);
  const dstIdx = (srcIdx + 1 + Math.floor(Math.random() * (accounts.length - 1))) % accounts.length;
  const elapsedSec = Math.floor((Date.now() - data.startMs) / 1000);
  const bucketIdx = Math.min(11, Math.max(0, Math.floor(elapsedSec / 5)));

  const res = http.post(
    `${BASE_URL}/api/v1/transfers`,
    JSON.stringify({
      from_account_id: accounts[srcIdx].id,
      to_account_id: accounts[dstIdx].id,
      amount: '125.00',
      description: 'W2 payday burst',
    }),
    {
      headers: {
        'Content-Type': 'application/json',
        'Idempotency-Key': `w2-${__VU}-${__ITER}-${Date.now()}-${Math.floor(Math.random() * 1e6)}`,
      },
    }
  );

  check(res, { 'burst transfer 201': (r) => r.status === 201 });
  bucketTrends[bucketIdx].add(res.timings.duration);
}

export function handleSummary(data) {
  const out = {};
  out[SUMMARY_OUT] = JSON.stringify(data, null, 2);
  return out;
}
