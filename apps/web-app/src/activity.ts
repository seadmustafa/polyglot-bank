import type { Transaction } from './api/client'
import { formatIban } from './format'

/** The current month as YYYY-MM in UTC, as statements count months. */
export function currentMonth(now: Date = new Date()): string {
  return now.toISOString().slice(0, 7)
}

/** The current month and the ones before it, newest first, as YYYY-MM in UTC. */
export function recentMonths(now: Date = new Date(), count = 12): string[] {
  const year = now.getUTCFullYear()
  const month = now.getUTCMonth()
  return Array.from({ length: count }, (_, back) =>
    new Date(Date.UTC(year, month - back, 1)).toISOString().slice(0, 7),
  )
}

/** What a booked transaction was, in words. */
export function describeTransaction(transaction: Transaction): string {
  if (transaction.category === 'DEPOSIT') return 'Demo funds added'
  const counterparty = transaction.counterpartyIban ? ` ${formatIban(transaction.counterpartyIban)}` : ''
  return transaction.direction === 'OUT' ? `Transfer to${counterparty}` : `Transfer from${counterparty}`
}
