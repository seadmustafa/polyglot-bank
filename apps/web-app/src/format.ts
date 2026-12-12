/** Formats a decimal-string amount exactly (no float conversion) in the given currency. */
export function formatMoney(amount: string, currency: string, locale = 'en-GB'): string {
  return new Intl.NumberFormat(locale, { style: 'currency', currency }).format(amount as Intl.StringNumericLiteral)
}

/** Groups an IBAN in blocks of four, as printed on statements. */
export function formatIban(iban: string): string {
  return iban.replace(/(.{4})/g, '$1 ').trim()
}

const KYC_LABELS = new Map<string, string>([
  ['AWAITING_DOCUMENTS', 'Awaiting documents'],
  ['IN_REVIEW', 'In review'],
  ['APPROVED', 'Verified'],
  ['REJECTED', 'Rejected'],
])

export function kycLabel(status: string): string {
  return KYC_LABELS.get(status) ?? status
}
