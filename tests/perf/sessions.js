// The gateway holding many signed-in customers at once (Phase 5: 10,000 sessions).
//
// Every session is a real sign-in through Keycloak, stored encrypted in Valkey (ADR 0008). Once
// signed in, each virtual user keeps browsing with its sessions at an even pace, so the gateway
// reads, decrypts and refreshes sessions across the whole set while answering within its SLO.
//
//   k6 run tests/perf/sessions.js                                  # PROFILE=ci by default
import http from 'k6/http'
import { check, sleep } from 'k6'
import exec from 'k6/execution'
import { Counter } from 'k6/metrics'
import { GATEWAY } from './lib/config.js'
import { createUser } from './lib/keycloak.js'
import { signIn, withSession } from './lib/session.js'
import { byProfile } from './lib/profile.js'
import { pick } from './lib/util.js'

const SESSIONS = byProfile({ smoke: 20, ci: 500, full: 10000 })
const VUS = byProfile({ smoke: 2, ci: 25, full: 200 })
// Requests a second across all sessions once everyone is signed in.
const BROWSE_RATE = byProfile({ smoke: 4, ci: 50, full: 500 })
const DURATION = byProfile({ smoke: '1m', ci: '6m', full: '30m' })
// Several sessions per customer, as if each used a few devices, but enough customers that none
// sends more than one request a second: the gateway allows a customer 120 a minute.
const CUSTOMERS = Math.max(Math.ceil(SESSIONS / 20), BROWSE_RATE)
const SESSIONS_PER_CUSTOMER = Math.ceil(SESSIONS / CUSTOMERS)

const signedIn = new Counter('sessions_signed_in')
const signInFailures = new Counter('sign_in_failures')

export const options = {
  setupTimeout: '20m',
  scenarios: {
    sessions: { executor: 'constant-vus', vus: VUS, duration: DURATION, gracefulStop: '10s' },
  },
  thresholds: {
    sessions_signed_in: [`count>=${SESSIONS}`],
    sign_in_failures: ['count==0'],
    'http_req_duration{phase:browse}': ['p(99)<500', 'p(95)<250'],
    'http_req_failed{phase:browse}': ['rate<0.001'],
    checks: ['rate>0.999'],
  },
}

export function setup() {
  const customers = []
  for (let i = 0; i < CUSTOMERS; i++) customers.push(createUser('sessions'))
  return { customers }
}

const mine = []
const target = Math.ceil(SESSIONS / VUS)

export default function ({ customers }) {
  if (mine.length < target) {
    // Sign-in phase: this virtual user's share of sessions, spread over the customers.
    const index = (exec.vu.idInTest - 1) * target + mine.length
    if (index >= SESSIONS) {
      mine.push(null)
      return
    }
    try {
      mine.push(signIn(customers[Math.floor(index / SESSIONS_PER_CUSTOMER)]))
      signedIn.add(1)
    } catch (e) {
      signInFailures.add(1)
      console.error(String(e))
      sleep(1)
    }
    return
  }
  const sessions = mine.filter(Boolean)
  if (sessions.length === 0) return sleep(1)
  const res = http.get(
    `${GATEWAY}${pick(['/v1/accounts', '/v1/me'])}`,
    withSession(pick(sessions), 'browse', { tags: { phase: 'browse' } }),
  )
  check(res, { 'session still signed in': (r) => r.status === 200 })
  sleep(VUS / BROWSE_RATE)
}
