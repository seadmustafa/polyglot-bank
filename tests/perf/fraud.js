// fraud-service under load: ScoreTransfer over gRPC, straight to the service.
//
// The SLO is p99.9 under 25 ms (docs/slos.md); payment-service gives up after 50 ms and falls back
// to its rules (ADR 0005), so a slow scorer is a silent quality loss, not an error. The run also
// retries a share of transfers, as payment-service does after a timeout, to exercise the decision
// cache.
//
//   k6 run tests/perf/fraud.js                      # FRAUD_GRPC=localhost:9090, PROFILE=ci
import grpc from 'k6/net/grpc'
import { check } from 'k6'
import { Counter } from 'k6/metrics'
import { between, pick, uuid } from './lib/util.js'
import { byProfile } from './lib/profile.js'

const TARGET = __ENV.FRAUD_GRPC || 'localhost:9090'
const client = new grpc.Client()
client.load(['../../contracts/proto'], 'polyglotbank/fraud/v1/fraud.proto')

const decisions = new Counter('fraud_decisions')

// A fixed pool of customers so velocity and new-payee features see repeat behaviour. k6 runs this
// file once per VU, so the ids are derived from the index, not drawn at random: every VU then
// shares the same 2,000 customers instead of bringing a pool of its own.
const CUSTOMERS = Array.from(
  { length: 2000 },
  (_, i) => `00000000-0000-4000-8000-${i.toString(16).padStart(12, '0')}`,
)
const IBANS = Array.from({ length: 500 }, (_, i) => `TR${String(i).padStart(24, '0')}`)

export const options = {
  scenarios: {
    score: {
      executor: 'constant-arrival-rate',
      // 2,000 a second measured the shared CI runner rather than the service: p99.9 ranged from
      // 26 to 167 ms across nights, on unchanged code too (ADR 0014).
      rate: byProfile({ smoke: 20, ci: 500, full: 1000 }),
      timeUnit: '1s',
      duration: byProfile({ smoke: '10s', ci: '2m', full: '10m' }),
      preAllocatedVUs: byProfile({ smoke: 5, ci: 50, full: 200 }),
      maxVUs: byProfile({ smoke: 10, ci: 200, full: 600 }),
    },
  },
  thresholds: {
    // The fraud-latency SLO: 99.9% of calls within 25 ms. grpc_req_duration is measured by the
    // client, so it also holds the network hop on the runner and is the stricter of the two.
    'grpc_req_duration{method:ScoreTransfer}': ['p(99.9)<25'],
    checks: ['rate>0.999'],
    dropped_iterations: ['count==0'],
  },
}

let connected = false
let recent = []

export default function () {
  if (!connected) {
    client.connect(TARGET, { plaintext: true, timeout: '5s' })
    connected = true
  }
  // One in ten calls repeats a recent transfer id: payment-service retrying after a timeout.
  const retry = recent.length > 0 && between(1, 10) === 1
  const transferId = retry ? pick(recent) : uuid()
  const request = {
    transfer_id: transferId,
    customer_id: pick(CUSTOMERS),
    source_account_id: uuid(),
    destination_iban: pick(IBANS),
    amount: { amount: `${between(1, 20000)}.00`, currency: 'TRY' },
    submitted_at: new Date().toISOString(),
    device_hash: 'k6',
  }
  const response = client.invoke('polyglotbank.fraud.v1.FraudService/ScoreTransfer', request, {
    timeout: '1s',
  })
  const ok = check(response, {
    'scored': (r) => r && r.status === grpc.StatusOK,
  })
  if (ok) {
    decisions.add(1, { decision: response.message.decision })
    if (!retry) {
      recent.push(transferId)
      if (recent.length > 100) recent = recent.slice(-100)
    }
  }
}

export function teardown() {
  client.close()
}
