import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const RUN_ID = __ENV.RUN_ID || String(Date.now());
const TOTAL_TRANSACTIONS = Number(__ENV.TOTAL_TX || 50000);
const VUS = Number(__ENV.VUS || 20);

const CHANNELS = ['ATM', 'MOBILE', 'WEB', 'BRANCH'];

// Treat expected business outcomes (200 SUCCESS/REPLAY, 409 CONFLICT, 422 REJECTED) as non-transport failures.
http.setResponseCallback(http.expectedStatuses(200, 409, 422));

const outcomeSuccess = new Counter('tx_outcome_success');
const outcomeReplay = new Counter('tx_outcome_replay');
const outcomeRejected = new Counter('tx_outcome_rejected');
const outcomeConflict = new Counter('tx_outcome_conflict');
const outcomeFailed = new Counter('tx_outcome_failed');
const outcomeOther = new Counter('tx_outcome_other');
const txDurationMs = new Trend('tx_http_duration_ms', true);

export const options = {
  scenarios: {
    transactions_50k: {
      executor: 'shared-iterations',
      vus: VUS,
      iterations: TOTAL_TRANSACTIONS,
      maxDuration: '20m',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    checks: ['rate>0.99'],
  },
};

// Per-VU last request cache so replay iterations resend an exact prior request.
let lastPayloadByVu = null;

export function setup() {
  const healthRes = http.get(`${BASE_URL}/api/health`);
  check(healthRes, {
    'health endpoint returns 200': (r) => r.status === 200,
    'database is initialized': (r) => r.json('initialized') === true,
  });
  return { runId: RUN_ID };
}

function buildTransactionPayload(iter, vuId, runId) {
  // Every 20th request per VU replays the previous request from that VU.
  if (iter % 20 === 19 && lastPayloadByVu !== null) {
    return lastPayloadByVu;
  }

  const txId = `K6-${runId}-${iter}`;
  const channel = CHANNELS[iter % CHANNELS.length];
  const amount = ((iter % 150) + 1).toFixed(2);

  // Every 25th request exercises an expected business/validation rejection.
  if (iter % 25 === 24) {
    const rejectPayload =
      iter % 50 === 24
        ? {
            id: txId,
            operation: 'DEPOSIT',
            source: null,
            destination: 'ACC-INACTIVE',
            amount: '25.00',
            channel,
          }
        : {
            id: txId,
            operation: 'WITHDRAWAL',
            source: 'ACC-A',
            destination: null,
            amount: '9999999.00',
            channel,
          };
    lastPayloadByVu = rejectPayload;
    return rejectPayload;
  }

  const mod = iter % 10;
  let payload;
  if (mod < 4) {
    // 40% DEPOSIT
    const dest = iter % 2 === 0 ? 'ACC-A' : 'ACC-B';
    payload = {
      id: txId,
      operation: 'DEPOSIT',
      source: null,
      destination: dest,
      amount,
      channel,
    };
  } else if (mod < 7) {
    // 30% WITHDRAWAL (small amounts so accounts remain funded)
    const src = iter % 2 === 0 ? 'ACC-A' : 'ACC-B';
    const smallAmount = ((iter % 25) + 1).toFixed(2);
    payload = {
      id: txId,
      operation: 'WITHDRAWAL',
      source: src,
      destination: null,
      amount: smallAmount,
      channel,
    };
  } else {
    // 30% TRANSFER (alternating directions to exercise ordered row locking)
    const forward = iter % 2 === 0;
    payload = {
      id: txId,
      operation: 'TRANSFER',
      source: forward ? 'ACC-A' : 'ACC-B',
      destination: forward ? 'ACC-B' : 'ACC-A',
      amount: ((iter % 40) + 1).toFixed(2),
      channel,
    };
  }

  lastPayloadByVu = payload;
  return payload;
}

export default function (data) {
  const iter = exec.scenario.iterationInTest;
  const vuId = exec.vu.idInTest;
  const payload = buildTransactionPayload(iter, vuId, data.runId);

  const res = http.post(`${BASE_URL}/api/transactions`, JSON.stringify(payload), {
    headers: { 'Content-Type': 'application/json' },
    tags: { operation: payload.operation },
  });

  txDurationMs.add(res.timings.duration);

  let outcome = 'UNKNOWN';
  try {
    const body = res.json();
    if (body && body.outcome) {
      outcome = body.outcome;
    }
  } catch (_) {
    outcome = 'PARSE_ERROR';
  }

  switch (outcome) {
    case 'SUCCESS':
      outcomeSuccess.add(1);
      break;
    case 'REPLAY':
      outcomeReplay.add(1);
      break;
    case 'REJECTED':
      outcomeRejected.add(1);
      break;
    case 'CONFLICT':
      outcomeConflict.add(1);
      break;
    case 'FAILED':
      outcomeFailed.add(1);
      break;
    default:
      outcomeOther.add(1);
      break;
  }

  check(res, {
    'valid API status (200/409/422)': (r) => r.status === 200 || r.status === 409 || r.status === 422,
    'has outcome field': () => outcome !== 'UNKNOWN' && outcome !== 'PARSE_ERROR',
  });
}
