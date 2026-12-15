/** Reads the local Mailpit inbox (http://localhost:8025) to check e-mails the bank sent. */
const MAILPIT = process.env.MAILPIT_URL ?? 'http://localhost:8025'

export interface Mail {
  Subject: string
  To: { Address: string }[]
}

/** Subjects of the messages sent to address, newest first. */
export async function subjectsFor(address: string): Promise<string[]> {
  const res = await fetch(`${MAILPIT}/api/v1/search?query=${encodeURIComponent(`to:"${address}"`)}&limit=50`)
  if (!res.ok) throw new Error(`mailpit search: ${res.status}`)
  const body = (await res.json()) as { messages: Mail[] }
  return body.messages.map((m) => m.Subject)
}
