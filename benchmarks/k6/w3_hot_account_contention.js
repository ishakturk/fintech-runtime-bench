import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

// W3: Hot-Account Contention, Opposing Locks & 15% Idempotency Retry Storm
// Stress-tests database lock queueing, thread/virtual-thread scheduling, and Redis replay.

const BASE_URL = (__ENV.SERVICE_URL || 'http://host.docker.internal:8080').replace(/\/$/, '');
const TARGET_RATE = parseInt(__ENV.TARGET_RATE || '100', 10);
const DURATION = __ENV.DURATION || '30s';
const SUMMARY_OUT = __ENV.SUMMARY_OUT || '/results/w3_summary.json';

const deadlockOr5xx = new Counter('deadlock_or_5xx');
const replayedHits = new Counter('idempotency_replays');
const hotLatency = new Trend('hot_contention_ms', true);

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    contention: {
      executor: 'constant-arrival-rate',
      rate: TARGET_RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 80,
      maxVUs: 250,
    },
  },
};

export function setup() {
  const create = (name) => {
    const res = http.post(
      `${BASE_URL}/api/v1/accounts`,
      JSON.stringify({ owner_name: name, currency: 'USD', initial_balance: '50000000.00' }),
      { headers: { 'Content-Type': 'application/json' } }
    );
    return res.json();
  };

  const hotTreasury = create('Hot Treasury Core');
  const peers = [];
  for (let i = 0; i < 20; i++) {
    peers.push(create(`Merchant Peer ${i}`));
  }

  // Pre-create a small pool of replayable idempotency keys
  const replayKeys = [];
  for (let i = 0; i < 15; i++) {
    const k = `w3-replay-seed-${i}-${Date.now()}`;
    http.post(
      `${BASE_URL}/api/v1/transfers`,
      JSON.stringify({ from_account_id: peers[i].id, to_account_id: hotTreasury.id, amount: '25.00' }),
      { headers: { 'Content-Type': 'application/json', 'Idempotency-Key': k } }
    );
    replayKeys.push({ key: k, from: peers[i].id, to: hotTreasury.id });
  }

  return { hotTreasury, peers, replayKeys };
}

export default function (data) {
  let payload;
  let idemKey;

  if (Math.random() < 0.15) {
    // 15% duplicate idempotency retry storm
    const pick = data.replayKeys[Math.floor(Math.random() * data.replayKeys.length)];
    payload = { from_account_id: pick.from, to_account_id: pick.to, amount: '25.00' };
    idemKey = pick.key;
  } else {
    // 85% bidirectional hot-account contention (peer <-> hotTreasury)
    const peer = data.peers[Math.floor(Math.random() * data.peers.length)];
    const forward = Math.random() < 0.5;
    payload = {
      from_account_id: forward ? peer.id : data.hotTreasury.id,
      to_account_id: forward ? data.hotTreasury.id : peer.id,
      amount: '15.00',
      description: 'W3 hot treasury contention',
    };
    idemKey = `w3-${__VU}-${__ITER}-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;
  }

  const res = http.post(`${BASE_URL}/api/v1/transfers`, JSON.stringify(payload), {
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': idemKey },
  });

  if (res.status >= 500) {
    deadlockOr5xx.add(1);
  }
  if ((res.headers['X-Idempotency-Replayed'] || '').toLowerCase() === 'true') {
    replayedHits.add(1);
  }
  check(res, { 'contention status 201': (r) => r.status === 201 });
  hotLatency.add(res.timings.duration);
}

export function handleSummary(data) {
  const out = {};
  out[SUMMARY_OUT] = JSON.stringify(data, null, 2);
  return out;
}
