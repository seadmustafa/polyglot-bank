/** Fails fast with a clear message when the stack is not running. */
export default async function globalSetup(): Promise<void> {
  const base = process.env.E2E_BASE_URL ?? 'http://localhost:5173'
  const res = await fetch(`${base}/auth/session`).catch(() => null)
  if (!res?.ok) {
    throw new Error(`The stack is not reachable at ${base}. Start it with "make up-all".`)
  }
}
