import { expect, test } from '@playwright/test'
import { createUser } from '../keycloak'
import { subjectsFor } from '../mailpit'

test('a new customer verifies identity, funds two accounts and completes a transfer', async ({ page }) => {
  const user = await createUser('journey')
  // The app opens the push stream of notifications once signed in (server-sent events through
  // nginx and the gateway).
  let streamStatus = 0
  page.on('response', (res) => {
    if (new URL(res.url()).pathname === '/v1/notifications/stream') streamStatus = res.status()
  })

  await page.goto('/')
  await page.getByRole('link', { name: 'Sign in' }).click()

  // Keycloak's login page
  await expect(page).toHaveURL(/localhost:8180\/realms\/polyglot-bank\//)
  await page.locator('#username').fill(user.username)
  await page.locator('#password').fill(user.password)
  await page.locator('#kc-login').click()

  // Back in the app with a session; every new user gets the customer role by default.
  await expect(page.getByText('Signed in as')).toBeVisible()
  const session = await (await page.request.get('/auth/session')).json()
  expect(session.user.roles).toContain('customer')
  await expect(page.getByTestId('kyc-status')).toHaveText('Awaiting documents')
  await expect(page.getByText('Verify your identity to open an account.')).toBeVisible()
  await expect.poll(() => streamStatus, { timeout: 15_000 }).toBe(200)

  // A second listener in the page proves that the transfer's notification is pushed, not only
  // fetched: it resolves with the first pushed "Transfer sent".
  const pushed = page.evaluate(
    () =>
      new Promise<{ kind: string; title: string }>((resolve, reject) => {
        const source = new EventSource('/v1/notifications/stream')
        const timer = setTimeout(() => {
          source.close()
          reject(new Error('no notification pushed within 90 s'))
        }, 90_000)
        source.addEventListener('notification', (event) => {
          const data = JSON.parse((event as MessageEvent<string>).data) as { kind: string; title: string }
          if (data.title === 'Transfer sent') {
            clearTimeout(timer)
            source.close()
            resolve(data)
          }
        })
      }),
  )

  await page.getByLabel('Identity document').selectOption('PASSPORT')
  await page.getByRole('button', { name: 'Verify my identity' }).click()
  await expect(page.getByTestId('kyc-status')).toHaveText('Verified')

  await page.getByLabel('Currency').selectOption('TRY')
  await page.getByRole('button', { name: 'Open account' }).click()
  const row = page.getByRole('row', { name: /^TR\d\d 0099/ })
  await expect(row).toBeVisible()
  await expect(row).toContainText('ACTIVE')
  await expect(row).toContainText('0.00')

  await page.getByRole('button', { name: 'Open account' }).click()
  await expect(page.getByRole('row', { name: /^TR\d\d 0099.*ACTIVE/ })).toHaveCount(2)
  const rows = page.getByRole('row')
  const sourceRow = rows.nth(1)
  const destinationRow = rows.nth(2)
  const destinationIban = (await destinationRow.locator('td').first().textContent())?.replaceAll(' ', '')
  expect(destinationIban).toBeTruthy()

  await page.getByLabel(/Add demo funds to/).first().fill('50.00')
  await page.getByRole('button', { name: 'Add demo funds' }).first().click()
  await expect(sourceRow).toContainText('50.00')

  await page.getByLabel('From account').selectOption({ index: 0 })
  await page.getByLabel('Destination IBAN').fill(destinationIban ?? '')
  await page.getByLabel(/Amount/).fill('20.00')
  await page.getByRole('button', { name: 'Send transfer' }).click()
  await expect(page.getByRole('status')).toContainText(/is COMPLETED/)
  await expect(page.getByRole('row', { name: /COMPLETED/ })).toBeVisible()

  // The transfer's events travel outbox → Debezium → Kafka → notification-service, which shows
  // a notification and e-mails it (Mailpit catches the mail locally).
  const notifications = page.getByRole('list', { name: 'Latest notifications' })
  await expect(notifications).toContainText('Transfer sent', { timeout: 45_000 })
  await expect(notifications).toContainText('Identity verified')
  expect((await pushed).kind).toBe('TransferCompleted')
  await expect
    .poll(() => subjectsFor(user.username), { timeout: 45_000 })
    .toEqual(expect.arrayContaining(['Transfer sent', 'Identity verified', 'Welcome to Polyglot Bank']))

  // The read side (insights-service) follows ledger.events into its own database (CQRS), so the
  // deposit and the transfer reach the account history a few seconds after booking.
  const history = page.getByRole('list', { name: 'Account history' })
  await expect(history).toContainText('Transfer to', { timeout: 45_000 })
  await expect(history).toContainText('Demo funds added')
  await expect(page.getByLabel('Month figures')).toContainText('Money out')

  // A reload keeps the session, accounts and transfer history.
  await page.reload()
  await expect(page.getByRole('row', { name: /^TR\d\d 0099.*ACTIVE/ })).toHaveCount(2)
  await expect(page.getByRole('row', { name: /COMPLETED/ })).toBeVisible()

  await page.getByRole('button', { name: 'Sign out' }).click()
  await expect(page.getByRole('link', { name: 'Sign in' })).toBeVisible()
})

test('the API refuses callers without a session or without the CSRF token', async ({ page, request }) => {
  const anonymous = await request.get('/v1/accounts')
  expect(anonymous.status()).toBe(401)
  expect(anonymous.headers()['content-type']).toContain('application/problem+json')

  const user = await createUser('csrf')
  await page.goto('/auth/login?returnTo=/')
  await page.locator('#username').fill(user.username)
  await page.locator('#password').fill(user.password)
  await page.locator('#kc-login').click()
  await expect(page.getByText('Signed in as')).toBeVisible()

  // Same browser session, but a forged request without the CSRF token.
  const forged = await page.request.post('/v1/accounts', {
    headers: { 'Idempotency-Key': crypto.randomUUID() },
    data: { currency: 'TRY' },
  })
  expect(forged.status()).toBe(403)

  // Session cookie is httpOnly: page scripts cannot read it.
  expect(await page.evaluate(() => document.cookie)).not.toContain('pb_session')
})
