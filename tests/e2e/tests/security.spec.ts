import { expect, test, type APIResponse, type BrowserContext, type Page } from '@playwright/test'
import { signIn, verifiedWithTwoAccounts } from '../journey'

/**
 * Security regressions through the real edge (nginx, gateway, services). Each test pins down a
 * finding class from the Phase 5 self-assessment (docs/security/pentest-self-assessment.md), so
 * a change that reopens one fails here before it ships. Unit and integration tests cover the
 * same rules inside each service; these prove they still hold once everything is wired together.
 */
test.describe.configure({ mode: 'serial' })

// Two customers for the whole file: the gateway allows 20 sign-ins a minute from one address,
// and every test here runs through the same nginx.
let aliceContext: BrowserContext
let alice: Page
let malloryContext: BrowserContext
let mallory: Page

test.beforeAll(async ({ browser }) => {
  aliceContext = await browser.newContext()
  alice = await aliceContext.newPage()
  await signIn(alice, 'sec-alice')
  await verifiedWithTwoAccounts(alice, '100.00')
  malloryContext = await browser.newContext()
  mallory = await malloryContext.newPage()
  await signIn(mallory, 'sec-mallory')
  await verifiedWithTwoAccounts(mallory, '10.00')
})

test.afterAll(async () => {
  await aliceContext?.close()
  await malloryContext?.close()
})

const JWT = /eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\./

async function csrf(page: Page): Promise<string> {
  const session = await (await page.request.get('/auth/session')).json()
  expect(session.csrfToken).toBeTruthy()
  return session.csrfToken as string
}

function key(): string {
  return `sec-${crypto.randomUUID()}`
}

interface Account {
  accountId: string
  iban: string
  availableBalance: { amount: string; currency: string }
}

/** The customer's accounts, the funded one first. */
async function accounts(page: Page): Promise<Account[]> {
  const res = await page.request.get('/v1/accounts')
  expect(res.status()).toBe(200)
  const { items } = (await res.json()) as { items: Account[] }
  expect(items.length).toBeGreaterThanOrEqual(2)
  return [...items].sort((a, b) => Number(b.availableBalance.amount) - Number(a.availableBalance.amount))
}

function expectNoInternals(text: string): void {
  expect(text).not.toMatch(/Exception|Traceback|panic:|goroutine |org\.springframework|\bat [a-z]+\.[a-z]+\./)
}

async function expectProblem(res: APIResponse, status: number): Promise<void> {
  expect(res.status()).toBe(status)
  expect(res.headers()['content-type']).toContain('application/problem+json')
  expectNoInternals(await res.text())
}

test('the API refuses anonymous callers with a problem, not data', async ({ request }) => {
  for (const path of ['/v1/me', '/v1/accounts', '/v1/transfers', '/v1/transactions', '/v1/notifications/stream']) {
    await expectProblem(await request.get(path), 401)
  }
})

test('API responses carry the defensive headers', async () => {
  const res = await alice.request.get('/v1/me')
  expect(res.status()).toBe(200)
  const headers = res.headers()
  expect(headers['x-content-type-options']).toBe('nosniff')
  expect(headers['cache-control']).toContain('no-store')
  expect(headers['content-security-policy']).toContain("frame-ancestors 'none'")
  expect(headers['x-frame-options']).toBe('DENY')
  // No framework or version banners.
  expect(headers['x-powered-by']).toBeUndefined()
  expect(headers['server'] ?? '').not.toMatch(/\d/)
})

test('the session cookie is host-only, HttpOnly, Secure and SameSite=Strict, and tokens stay server side', async () => {
  const cookies = await aliceContext.cookies()
  const session = cookies.find((c) => c.name === '__Host-pb_session')
  expect(session).toBeDefined()
  expect(session?.httpOnly).toBe(true)
  expect(session?.secure).toBe(true)
  expect(session?.sameSite).toBe('Strict')
  expect(session?.path).toBe('/')

  // The browser never holds an OAuth token (ADR 0006): not in the session payload, not in a cookie.
  const body = await (await alice.request.get('/auth/session')).text()
  expect(body).not.toMatch(/access_token|refresh_token|id_token/)
  expect(body).not.toMatch(JWT)
  // Every cookie the browser sends to the bank. The identity provider's own sign-in cookies
  // (Keycloak's, under /realms/) hold its tokens by design and never reach the gateway.
  const app = test.info().project.use.baseURL ?? 'http://localhost:5173'
  const sentToBank = await aliceContext.cookies([app, new URL('/v1/me', app).href, new URL('/auth/session', app).href])
  expect(sentToBank.map((c) => c.name)).toContain('__Host-pb_session')
  for (const cookie of sentToBank) expect(cookie.value, cookie.name).not.toMatch(JWT)
})

test('writes without the CSRF token, or with a wrong one, are refused', async () => {
  const body = { currency: 'TRY' }
  await expectProblem(await alice.request.post('/v1/accounts', { data: body, headers: { 'Idempotency-Key': key() } }), 403)
  await expectProblem(
    await alice.request.post('/v1/accounts', {
      data: body,
      headers: { 'Idempotency-Key': key(), 'X-CSRF-Token': 'not-the-token' },
    }),
    403,
  )
})

test("one customer cannot read or move another customer's money", async () => {
  const [aliceSource] = await accounts(alice)
  const aliceBefore = await (await alice.request.get(`/v1/accounts/${aliceSource.accountId}`)).json()
  const [, malloryDestination] = await accounts(mallory)
  const token = await csrf(mallory)

  // Reading Alice's account looks exactly like an account that does not exist.
  await expectProblem(await mallory.request.get(`/v1/accounts/${aliceSource.accountId}`), 404)

  // Moving money out of Alice's account to Mallory's never completes.
  const attempt = await mallory.request.post('/v1/transfers', {
    headers: { 'Idempotency-Key': key(), 'X-CSRF-Token': token },
    data: {
      sourceAccountId: aliceSource.accountId,
      destinationIban: malloryDestination.iban,
      amount: { amount: '50.00', currency: 'TRY' },
    },
  })
  expectNoInternals(await attempt.text())
  if (attempt.status() === 202) {
    const transfer = await attempt.json()
    expect(transfer.status).not.toBe('COMPLETED')
    // Mallory's view of the transfer is hers alone; Alice never sees it.
    await expectProblem(await alice.request.get(`/v1/transfers/${transfer.transferId}`), 404)
  } else {
    expect([403, 404, 422]).toContain(attempt.status())
  }

  const aliceAfter = await (await alice.request.get(`/v1/accounts/${aliceSource.accountId}`)).json()
  expect(aliceAfter).toEqual(aliceBefore)
})

test('malformed and hostile input is refused as a problem without internals', async () => {
  const [source, destination] = await accounts(alice)
  const token = await csrf(alice)
  const post = (data: unknown, headers: Record<string, string> = {}) =>
    alice.request.post('/v1/transfers', {
      headers: { 'Idempotency-Key': key(), 'X-CSRF-Token': token, 'Content-Type': 'application/json', ...headers },
      data: typeof data === 'string' ? data : JSON.stringify(data),
    })
  const transfer = (amount: string, currency = 'TRY') => ({
    sourceAccountId: source.accountId,
    destinationIban: destination.iban,
    amount: { amount, currency },
  })

  await expectProblem(await post('{"sourceAccountId":'), 400)
  // Amounts carry up to four decimal places (the contract's Money schema), so five are refused.
  for (const amount of ['-5.00', '0.00', '1e3', '1.00001', 'NaN', "1.00' OR '1'='1"]) {
    const res = await post(transfer(amount))
    expect([400, 422], `amount ${amount}`).toContain(res.status())
    expectNoInternals(await res.text())
  }
  const badIban = await post({ ...transfer('1.00'), destinationIban: '<script>alert(1)</script>' })
  expect([400, 422]).toContain(badIban.status())
  expect(await badIban.text()).not.toContain('<script>')
  // An idempotency key outside the allowed shape is refused before anything runs.
  expect([400, 422]).toContain((await post(transfer('1.00'), { 'Idempotency-Key': 'short' })).status())
})

test('reusing an idempotency key for a different request is refused', async () => {
  const [source, destination] = await accounts(alice)
  const token = await csrf(alice)
  const idempotencyKey = key()
  const send = (amount: string) =>
    alice.request.post('/v1/transfers', {
      headers: { 'Idempotency-Key': idempotencyKey, 'X-CSRF-Token': token },
      data: { sourceAccountId: source.accountId, destinationIban: destination.iban, amount: { amount, currency: 'TRY' } },
    })
  const first = await send('5.00')
  expect(first.status()).toBe(202)
  // The same request again is a replay: same transfer, nothing new.
  const replay = await send('5.00')
  expect(replay.status()).toBe(202)
  expect((await replay.json()).transferId).toBe((await first.json()).transferId)
  // A different body under the same key is refused.
  await expectProblem(await send('6.00'), 422)
})

test('signing out ends the session on the server, not just in the browser', async ({ browser }) => {
  const session = (await malloryContext.cookies()).find((c) => c.name === '__Host-pb_session')
  expect(session).toBeDefined()
  const token = await csrf(mallory)
  const out = await mallory.request.post('/auth/logout', { headers: { 'X-CSRF-Token': token } })
  expect(out.status()).toBe(200)

  // Replaying the old cookie from a fresh browser gets nothing.
  const replay = await browser.newContext()
  await replay.addCookies([{ ...session! }])
  const res = await replay.request.get('/v1/accounts')
  expect(res.status()).toBe(401)
  await replay.close()
})
