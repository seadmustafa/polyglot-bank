import { expect, type Page } from '@playwright/test'
import { createUser, type TestUser } from './keycloak'

/** Signs a new user in through Keycloak and waits for the dashboard. */
export async function signIn(page: Page, prefix: string): Promise<TestUser> {
  const user = await createUser(prefix)
  await page.goto('/')
  await page.getByRole('link', { name: 'Sign in' }).click()
  await expect(page).toHaveURL(/localhost:8180\/realms\/polyglot-bank\//)
  await page.locator('#username').fill(user.username)
  await page.locator('#password').fill(user.password)
  await page.locator('#kc-login').click()
  await expect(page.getByText('Signed in as')).toBeVisible()
  return user
}

/** Verifies identity, opens two TRY accounts and puts demo money on the first. */
export async function verifiedWithTwoAccounts(page: Page, funds: string): Promise<{ destinationIban: string }> {
  await page.getByLabel('Identity document').selectOption('PASSPORT')
  await page.getByRole('button', { name: 'Verify my identity' }).click()
  await expect(page.getByTestId('kyc-status')).toHaveText('Verified')

  await page.getByLabel('Currency').selectOption('TRY')
  await page.getByRole('button', { name: 'Open account' }).click()
  await expect(page.getByRole('row', { name: /^TR\d\d 0099.*ACTIVE/ })).toHaveCount(1)
  await page.getByRole('button', { name: 'Open account' }).click()
  await expect(page.getByRole('row', { name: /^TR\d\d 0099.*ACTIVE/ })).toHaveCount(2)

  const rows = page.getByRole('row')
  const destinationIban = (await rows.nth(2).locator('td').first().textContent())?.replaceAll(' ', '') ?? ''
  expect(destinationIban).toMatch(/^TR\d{24}$/)

  await page.getByLabel(/Add demo funds to/).first().fill(funds)
  await page.getByRole('button', { name: 'Add demo funds' }).first().click()
  await expect(rows.nth(1)).toContainText(funds)
  return { destinationIban }
}

/** Fills in and sends a transfer from the first account. */
export async function sendTransfer(page: Page, destinationIban: string, amount: string): Promise<void> {
  await page.getByLabel('From account').selectOption({ index: 0 })
  await page.getByLabel('Destination IBAN').fill(destinationIban)
  await page.getByLabel(/Amount/).fill(amount)
  await page.getByRole('button', { name: 'Send transfer' }).click()
}
