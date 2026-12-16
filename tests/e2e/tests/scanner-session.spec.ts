import { writeFileSync } from 'node:fs'
import { expect, test } from '@playwright/test'
import { signIn, verifiedWithTwoAccounts } from '../journey'

/**
 * Not a journey: signs a scanner customer in for the DAST scan (scripts/dast.sh), so ZAP attacks
 * the API as a verified customer with real accounts, not just the sign-in wall. Writes the
 * session cookie and CSRF token to SCANNER_SESSION_FILE. Skipped unless that is set.
 */
const file = process.env.SCANNER_SESSION_FILE

test.skip(!file, 'set SCANNER_SESSION_FILE to sign a scanner customer in')

test('sign a scanner customer in', async ({ page }) => {
  await signIn(page, 'dast')
  await verifiedWithTwoAccounts(page, '100.00')
  const session = (await page.context().cookies()).find((c) => c.name === '__Host-pb_session')
  expect(session).toBeDefined()
  const { csrfToken } = await (await page.request.get('/auth/session')).json()
  expect(csrfToken).toBeTruthy()
  // The browser closes when the test ends, but the session lives on in Valkey until it idles out.
  writeFileSync(file!, JSON.stringify({ cookie: `${session!.name}=${session!.value}`, csrfToken }), { mode: 0o600 })
})
