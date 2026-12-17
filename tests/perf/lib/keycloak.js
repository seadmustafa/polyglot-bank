// Creates load-test users through the Keycloak admin API, as tests/e2e/keycloak.ts does.
import http from 'k6/http'
import { KEYCLOAK, REALM } from './config.js'
import { uuid } from './util.js'

let token = null
let tokenExpiresAt = 0

function adminToken() {
  if (token && Date.now() < tokenExpiresAt) return token
  const password = __ENV.KEYCLOAK_ADMIN_PASSWORD
  if (!password) throw new Error('KEYCLOAK_ADMIN_PASSWORD is not set (see .env)')
  const res = http.post(
    `${KEYCLOAK}/realms/master/protocol/openid-connect/token`,
    { grant_type: 'password', client_id: 'admin-cli', username: 'admin', password },
    { tags: { name: 'keycloak admin token' } },
  )
  if (res.status !== 200) throw new Error(`admin token: ${res.status}`)
  const body = res.json()
  token = body.access_token
  // Renew ten seconds early; admin tokens live a minute by default.
  tokenExpiresAt = Date.now() + (body.expires_in - 10) * 1000
  return token
}

/** Creates a verified user with a password and no pending required actions such as OTP setup. */
export function createUser(prefix) {
  const headers = { Authorization: `Bearer ${adminToken()}`, 'Content-Type': 'application/json' }
  const username = `${prefix}-${uuid()}@example.com`
  const password = `Perf-${uuid()}`
  const created = http.post(
    `${KEYCLOAK}/admin/realms/${REALM}/users`,
    JSON.stringify({
      username,
      email: username,
      firstName: 'Load',
      lastName: 'Test',
      enabled: true,
      emailVerified: true,
      credentials: [{ type: 'password', value: password, temporary: false }],
    }),
    { headers, tags: { name: 'keycloak create user' } },
  )
  if (created.status !== 201) throw new Error(`create user: ${created.status} ${created.body}`)
  const id = created.headers.Location.split('/').pop()
  // The realm makes OTP enrolment a default required action; load-test users sign in with a
  // password only.
  const cleared = http.put(
    `${KEYCLOAK}/admin/realms/${REALM}/users/${id}`,
    JSON.stringify({ requiredActions: [] }),
    { headers, tags: { name: 'keycloak update user' } },
  )
  if (cleared.status !== 204) throw new Error(`clear required actions: ${cleared.status}`)
  return { username, password }
}
