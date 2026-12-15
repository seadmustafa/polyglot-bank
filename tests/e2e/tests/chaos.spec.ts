import { execFileSync } from 'node:child_process'
import { expect, test } from '@playwright/test'
import { sendTransfer, signIn, verifiedWithTwoAccounts } from '../journey'

/**
 * Chaos journeys: stop a dependency in the middle of a transfer and check that no money is lost
 * or counted twice. They stop containers, so they run only with CHAOS=1 (CI runs them after the
 * normal journeys) and need COMPOSE set to the docker compose command of the stack.
 */
const enabled = process.env.CHAOS === '1' && !!process.env.COMPOSE
test.describe.configure({ mode: 'serial', timeout: 240_000 })
test.skip(!enabled, 'set CHAOS=1 and COMPOSE to run chaos journeys')

function compose(...args: string[]): void {
  const [cmd, ...base] = (process.env.COMPOSE ?? '').split(' ').filter(Boolean)
  execFileSync(cmd, [...base, ...args], { cwd: '../..', stdio: 'inherit' })
}

async function waitReady(url: string): Promise<void> {
  await expect
    .poll(async () => (await fetch(url).catch(() => null))?.status ?? 0, { timeout: 120_000, intervals: [1000] })
    .toBe(200)
}

test('a ledger outage in the middle of a transfer: the saga pauses, recovery finishes it once', async ({ page }) => {
  await signIn(page, 'chaos-ledger')
  const { destinationIban } = await verifiedWithTwoAccounts(page, '50.00')

  compose('stop', 'ledger-service')
  try {
    await sendTransfer(page, destinationIban, '20.00')
    // The ledger cannot place the hold: the transfer is accepted and waits, not lost.
    await expect(page.getByRole('status')).toContainText(/is RESERVING/)
  } finally {
    compose('start', 'ledger-service')
  }
  await waitReady('http://localhost:8083/actuator/health/readiness')

  // The recovery job resumes transfers idle for 30 s; the page polls while one is in flight.
  await expect(page.getByRole('row', { name: /COMPLETED/ })).toBeVisible({ timeout: 120_000 })
  await page.reload()
  const accounts = page.getByRole('row', { name: /^TR\d\d 0099.*ACTIVE/ })
  await expect(accounts).toHaveCount(2)
  await expect(accounts.nth(0)).toContainText('30.00')
  await expect(accounts.nth(1)).toContainText('20.00')
})

test('a Kafka outage does not block transfers, and no event is lost', async ({ page }) => {
  await signIn(page, 'chaos-kafka')
  const { destinationIban } = await verifiedWithTwoAccounts(page, '40.00')

  compose('stop', 'kafka')
  try {
    // Payments do not depend on Kafka: the outbox keeps the events until it is back.
    await sendTransfer(page, destinationIban, '15.00')
    await expect(page.getByRole('status')).toContainText(/is COMPLETED/)
  } finally {
    compose('start', 'kafka')
  }

  const notifications = page.getByRole('list', { name: 'Latest notifications' })
  await expect(notifications).toContainText('Transfer sent', { timeout: 180_000 })
})
