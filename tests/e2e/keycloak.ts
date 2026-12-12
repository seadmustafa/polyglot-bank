/** Minimal Keycloak admin client for creating test users. */
const KEYCLOAK = process.env.KEYCLOAK_URL ?? 'http://localhost:8180'
const REALM = 'polyglot-bank'

async function adminToken(): Promise<string> {
  const password = process.env.KEYCLOAK_ADMIN_PASSWORD
  if (!password) throw new Error('KEYCLOAK_ADMIN_PASSWORD is not set (see .env)')
  const res = await fetch(`${KEYCLOAK}/realms/master/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ grant_type: 'password', client_id: 'admin-cli', username: 'admin', password }),
  })
  if (!res.ok) throw new Error(`admin token: ${res.status}`)
  return ((await res.json()) as { access_token: string }).access_token
}

export interface TestUser {
  username: string
  password: string
}

/** Creates a verified user with a password and no pending required actions (such as OTP setup). */
export async function createUser(prefix: string): Promise<TestUser> {
  const token = await adminToken()
  const headers = { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
  const username = `${prefix}-${Date.now()}-${Math.floor(Math.random() * 1e6)}@example.com`
  const password = `E2e-${crypto.randomUUID()}`

  const created = await fetch(`${KEYCLOAK}/admin/realms/${REALM}/users`, {
    method: 'POST',
    headers,
    body: JSON.stringify({
      username,
      email: username,
      firstName: 'Ada',
      lastName: 'Lovelace',
      enabled: true,
      emailVerified: true,
      credentials: [{ type: 'password', value: password, temporary: false }],
    }),
  })
  if (created.status !== 201) throw new Error(`create user: ${created.status} ${await created.text()}`)
  const id = created.headers.get('Location')?.split('/').pop()

  // The realm makes OTP enrolment a default required action; tests sign in with a password only.
  const cleared = await fetch(`${KEYCLOAK}/admin/realms/${REALM}/users/${id}`, {
    method: 'PUT',
    headers,
    body: JSON.stringify({ requiredActions: [] }),
  })
  if (!cleared.ok) throw new Error(`clear required actions: ${cleared.status}`)
  return { username, password }
}
