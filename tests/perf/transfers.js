// The customer journey under load: transfers and the reads around them, through the gateway.
//
// Thresholds are the SLOs (docs/slos.md), so a run passes only when the system would have kept
// its objectives at this load:
//   - transfers accepted or refused within 1 s (p99), reads within 500 ms (p99)
//   - fewer than 0.1% of requests fail
//
//   set -a; . .env; set +a; k6 run tests/perf/transfers.js        # PROFILE=ci by default
import http from 'k6/http'
import { check } from 'k6'
import { Counter } from 'k6/metrics'
import { GATEWAY } from './lib/config.js'
import { createUser } from './lib/keycloak.js'
import { onboard, sendTransfer } from './lib/bank.js'
import { signIn, withSession } from './lib/session.js'
import { byProfile } from './lib/profile.js'
import { between, pick } from './lib/util.js'

// The gateway allows a customer 120 requests a minute; at most one request a second per customer
// keeps the test inside that limit, as real traffic would be.
//
// 50 transfers and 150 reads a second overloaded the shared CI runner: seven of eight full runs
// failed (ADR 0014).
const TRANSFER_RATE = byProfile({ smoke: 1, ci: 10, full: 25 })
const READ_RATE = byProfile({ smoke: 2, ci: 30, full: 75 })
const CUSTOMERS = byProfile({ smoke: 3, ci: 40, full: 200 })
const DURATION = byProfile({ smoke: '20s', ci: '3m', full: '15m' })
// Load before the measured window: the first transfers are the first calls through payment, fraud
// (gRPC) and the ledger's reservations, so they pay for JIT compilation and cold connection pools.
// SLOs are about the steady state, so k6 does not judge the warm-up. scripts/check-slos.sh does
// count it, as Prometheus cannot tell the scenarios apart, so the full profile climbs to its rate
// instead of putting the full load on a cold system. Reads climb with them: started cold at 150 a
// second, they queued hundreds of requests in the first measured minute.
const WARMUP = byProfile({ smoke: '5s', ci: '30s', full: '3m' })
const WARMUP_START_RATE = byProfile({ smoke: 1, ci: 10, full: 5 })
const WARMUP_READ_START_RATE = byProfile({ smoke: 1, ci: 5, full: 15 })

const outcomes = new Counter('transfer_outcomes')

export const options = {
  setupTimeout: '20m',
  scenarios: {
    warmup: {
      executor: 'ramping-arrival-rate',
      exec: 'transfer',
      startRate: WARMUP_START_RATE,
      timeUnit: '1s',
      stages: [{ target: TRANSFER_RATE, duration: WARMUP }],
      preAllocatedVUs: TRANSFER_RATE * 2,
      maxVUs: TRANSFER_RATE * 10,
    },
    warmup_reads: {
      executor: 'ramping-arrival-rate',
      exec: 'read',
      startRate: WARMUP_READ_START_RATE,
      timeUnit: '1s',
      stages: [{ target: READ_RATE, duration: WARMUP }],
      preAllocatedVUs: READ_RATE,
      maxVUs: READ_RATE * 5,
    },
    transfers: {
      executor: 'constant-arrival-rate',
      exec: 'transfer',
      startTime: WARMUP,
      rate: TRANSFER_RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: TRANSFER_RATE * 2,
      maxVUs: TRANSFER_RATE * 10,
    },
    reads: {
      executor: 'constant-arrival-rate',
      exec: 'read',
      startTime: WARMUP,
      rate: READ_RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: READ_RATE,
      maxVUs: READ_RATE * 5,
    },
  },
  // Judged on the measured scenarios only, never on the warm-up.
  thresholds: {
    'http_req_duration{scenario:transfers,name:POST /v1/transfers}': ['p(99)<1000', 'p(95)<500'],
    'http_req_duration{scenario:reads}': ['p(99)<500', 'p(95)<250'],
    'http_req_failed{scenario:transfers}': ['rate<0.001'],
    'http_req_failed{scenario:reads}': ['rate<0.001'],
    'checks{scenario:transfers}': ['rate>0.999'],
    'checks{scenario:reads}': ['rate>0.999'],
    'dropped_iterations{scenario:transfers}': ['count==0'],
    'dropped_iterations{scenario:reads}': ['count==0'],
  },
}

export function setup() {
  const customers = []
  for (let i = 0; i < CUSTOMERS; i++) {
    const session = signIn(createUser('perf'))
    customers.push({ session, account: onboard(session) })
  }
  return { customers }
}

export function transfer({ customers }) {
  const customer = pick(customers)
  const res = sendTransfer(customer.session, customer.account, `${between(1, 5)}.${between(10, 99)}`)
  if (res.status === 202) outcomes.add(1, { state: String(res.json('state')) })
}

// The screens a customer reloads most. History is per account, as the contract requires.
const READS = [
  [() => '/v1/me', 'GET /v1/me'],
  [() => '/v1/accounts', 'GET /v1/accounts'],
  [() => '/v1/transfers?limit=20', 'GET /v1/transfers'],
  [(account) => `/v1/transactions?accountId=${account.source}&limit=20`, 'GET /v1/transactions'],
]

export function read({ customers }) {
  const customer = pick(customers)
  const [path, name] = pick(READS)
  const res = http.get(`${GATEWAY}${path(customer.account)}`, withSession(customer.session, name))
  check(res, { 'read answered': (r) => r.status === 200 })
}
