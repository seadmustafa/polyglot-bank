import * as fc from 'fast-check'
import { describe, expect, it } from 'vitest'
import { recentMonths } from './activity'
import { formatIban, formatMoney, kycLabel } from './format'

/** Property-based tests (fast-check): invariants over generated inputs. */
describe('formatting properties', () => {
  const ibanChars = fc.constantFrom(...'ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'.split(''))
  const iban = fc.array(ibanChars, { minLength: 15, maxLength: 34 }).map((chars) => chars.join(''))

  it('grouping an IBAN only adds spaces, four characters apart', () => {
    fc.assert(
      fc.property(iban, (raw) => {
        const grouped = formatIban(raw)
        expect(grouped.replaceAll(' ', '')).toBe(raw)
        const groups = grouped.split(' ')
        expect(groups.slice(0, -1).every((g) => g.length === 4)).toBe(true)
        expect(groups.at(-1)?.length).toBeGreaterThanOrEqual(1)
        expect(groups.at(-1)?.length).toBeLessThanOrEqual(4)
      }),
    )
  })

  it('money keeps every digit of a decimal string, however large', () => {
    // Amounts arrive as NUMERIC(19,4) strings; a float would lose cents above 2^53.
    const amount = fc
      .tuple(fc.bigInt({ min: 0n, max: 10n ** 15n - 1n }), fc.integer({ min: 0, max: 99 }))
      .map(([units, cents]) => `${units}.${String(cents).padStart(2, '0')}`)
    fc.assert(
      fc.property(amount, fc.constantFrom('TRY', 'EUR'), (value, currency) => {
        const digits = formatMoney(value, currency).replace(/[^0-9]/g, '')
        expect(digits).toBe(value.replace('.', '').replace(/^0+(?=\d{3})/, ''))
      }),
    )
  })

  it('recent months are consecutive, newest first, in YYYY-MM', () => {
    const now = fc.date({
      min: new Date('2000-01-01T00:00:00Z'),
      max: new Date('2099-12-31T23:59:59Z'),
      noInvalidDate: true,
    })
    fc.assert(
      fc.property(now, fc.integer({ min: 1, max: 36 }), (date, count) => {
        const months = recentMonths(date, count)
        expect(months).toHaveLength(count)
        expect(months[0]).toBe(date.toISOString().slice(0, 7))
        const pairs = months.slice(1).map((month, i) => [months.at(i) ?? '', month] as const)
        for (const [newer, older] of pairs) {
          const [y = 0, m = 0] = newer.split('-').map(Number)
          const expected = m === 1 ? `${y - 1}-12` : `${y}-${String(m - 1).padStart(2, '0')}`
          expect(older).toBe(expected)
        }
      }),
    )
  })
})

describe('KYC labels', () => {
  it('names every status the customer service can return, and passes unknown ones through', () => {
    expect(kycLabel('AWAITING_DOCUMENTS')).toBe('Awaiting documents')
    expect(kycLabel('IN_REVIEW')).toBe('In review')
    expect(kycLabel('APPROVED')).toBe('Verified')
    expect(kycLabel('REJECTED')).toBe('Rejected')
    expect(kycLabel('SOMETHING_NEW')).toBe('SOMETHING_NEW')
  })
})
