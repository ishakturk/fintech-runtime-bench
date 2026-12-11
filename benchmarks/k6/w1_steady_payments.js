import http from 'k6/http';
import { check } from 'k6';
import { Trend, Counter } from 'k6/metrics';

// W1: Steady Mixed Payment Traffic (Open-Model — Coordinated Omission Protected)
// 70% multi-currency transfers (with inline sanctions, risk scoring, FX & outbox)
// 30% paginated account statement reads

const BASE_URL = (__ENV.SERVICE_URL || 'http://host.docker.internal:8080').replace(/\/$/, '');
const TARGET_RATE = parseInt(__ENV.TARGET_RATE || '150', 10);
const DURATION = __ENV.DURATION || '45s';
const WARMUP = __ENV.WARMUP || '15s';
const NUM_ACCOUNTS = parseInt(__ENV.NUM_ACCOUNTS || '120', 10);
const SUMMARY_OUT = __ENV.SUMMARY_OUT || '/results/w1_summary.json';

const transferLatency = new Trend('transfer_duration_ms', true);
const statementLatency = new Trend('statement_duration_ms', true);
const businessErrors = new Counter('business_errors');

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    warmup: {
      executor: 'constant-arrival-rate',
      rate: Math.max(20, Math.floor(TARGET_RATE * 0.5)),
      timeUnit: '1s',
      duration: WARMUP,
      preAllocatedVUs: 40,
      maxVUs: 150,
      exec: 'mixedTraffic',
      tags: { phase: 'warmup' },
    },
    steady: {
      executor: 'constant-arrival-rate',
      rate: TARGET_RATE,
      timeUnit: '1s',
      startTime: WARMUP,
      duration: DURATION,
      preAllocatedVUs: 60,
      maxVUs: 300,
      exec: 'mixedTraffic',
      tags: { phase: 'steady' },
    },
  },
};

const CURRENCIES = ['USD', 'EUR', 'GBP', 'TRY'];

export function setup() {
  const accounts = [];
  for (let i = 0; i < NUM_ACCOUNTS; i++) {
    const currency = CURRENCIES[i % CURRENCIES.length];
    const balance = currency === 'TRY' ? '50000000.00' : '2000000.00';
    const res = http.post(
      `${BASE_URL}/api/v1/accounts`,
      JSON.stringify({
        owner_name: `Bench Customer ${i}`,
        currency,
        initial_balance: balance,
        risk_tier: 'STANDARD',
      }),
      { headers: { 'Content-Type': 'application/json' }, tags: { phase: 'setup' } }
    );
    if (res.status === 201) {
      accounts.push(res.json());
    }
  }
  if (accounts.length < 10) {
    throw new Error(`Setup failed: only created ${accounts.length} accounts`);
  }
  return { accounts };
}

export function mixedTraffic(data) {
  const accounts = data.accounts;
  const r = Math.random();

  if (r < 0.70) {
    const srcIdx = Math.floor(Math.random() * accounts.length);
    let dstIdx = Math.floor(Math.random() * accounts.length);
    if (dstIdx === srcIdx) {
      dstIdx = (srcIdx + 1) % accounts.length;
    }
    const src = accounts[srcIdx];
    const dst = accounts[dstIdx];
    const amount = (10 + Math.floor(Math.random() * 490) + Math.floor(Math.random() * 100) / 100).toFixed(2);
    const idemKey = `w1-${__VU}-${__ITER}-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;

    const res = http.post(
      `${BASE_URL}/api/v1/transfers`,
      JSON.stringify({
        from_account_id: src.id,
        to_account_id: dst.id,
        amount,
        description: 'W1 steady multi-currency payment',
      }),
      {
        headers: {
          'Content-Type': 'application/json',
          'Idempotency-Key': idemKey,
        },
        tags: { endpoint: 'transfer' },
      }
    );

    const ok = check(res, { 'transfer 201': (resp) => resp.status === 201 });
    if (!ok) {
      businessErrors.add(1);
    }
    transferLatency.add(res.timings.duration);
  } else {
    const acc = accounts[Math.floor(Math.random() * accounts.length)];
    const res = http.get(`${BASE_URL}/api/v1/accounts/${acc.id}/statement?limit=20&offset=0`, {
      tags: { endpoint: 'statement' },
    });
    const ok = check(res, { 'statement 200': (resp) => resp.status === 200 });
    if (!ok) {
      businessErrors.add(1);
    }
    statementLatency.add(res.timings.duration);
  }
}

export function handleSummary(data) {
  const out = {};
  out[SUMMARY_OUT] = JSON.stringify(data, null, 2);
  return out;
}
