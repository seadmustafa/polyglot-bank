import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { App } from './App'
import { formatIban, formatMoney, kycLabel } from './format'

/** A tiny in-memory gateway: just enough of the contract for the screens. */
function fakeGateway({ authenticated, kycStatus = 'AWAITING_DOCUMENTS' }: { authenticated: boolean; kycStatus?: string }) {
  const state = {
    kycStatus,
    accounts: [] as Record<string, unknown>[],
    requests: [] as Request[],
  }
  const json = (status: number, body: unknown, type = 'application/json') =>
    new Response(JSON.stringify(body), { status, headers: { 'Content-Type': type } })
  const customer = () => ({
    customerId: '11111111-1111-4111-8111-111111111111',
    displayName: 'Ada Lovelace',
    email: 'ada@example.com',
    kycStatus: state.kycStatus,
    createdAt: '2026-12-12T10:00:00Z',
  })

  const fetchImpl = vi.fn(async (input: RequestInfo | URL) => {
    const req = input as Request
    state.requests.push(req)
    const path = new URL(req.url).pathname
    const write = req.method !== 'GET'
    if (write && req.headers.get('X-CSRF-Token') !== 'csrf-123') {
      return json(403, { title: 'Forbidden', status: 403, detail: 'Missing or invalid CSRF token.' }, 'application/problem+json')
    }
    if (path === '/auth/session') {
      return json(
        200,
        authenticated
          ? { authenticated: true, csrfToken: 'csrf-123', user: { subject: 's', name: 'Ada Lovelace', roles: ['customer'] } }
          : { authenticated: false },
      )
    }
    if (path === '/v1/me') return json(200, customer())
    if (path === '/v1/me/kyc') {
      state.kycStatus = 'APPROVED'
      return json(202, customer())
    }
    if (path === '/v1/accounts' && req.method === 'GET') return json(200, { items: state.accounts })
    if (path === '/v1/accounts' && req.method === 'POST') {
      const body = (await req.json()) as { currency: string }
      const account = {
        accountId: '22222222-2222-4222-8222-222222222222',
        iban: 'TR970099900000001000000001',
        currency: body.currency,
        status: 'ACTIVE',
        availableBalance: { amount: '0.0000', currency: body.currency },
        bookedBalance: { amount: '0.0000', currency: body.currency },
        openedAt: '2026-12-12T10:00:00Z',
      }
      state.accounts.push(account)
      return json(201, account)
    }
    if (path === '/auth/logout') return json(200, { logoutUrl: 'http://idp.test/logout' })
    return json(404, { title: 'Not Found', status: 404 }, 'application/problem+json')
  })
  return { state, fetchImpl: fetchImpl as unknown as typeof fetch }
}

describe('signed out', () => {
  it('offers sign-in through the gateway', async () => {
    const { fetchImpl } = fakeGateway({ authenticated: false })
    render(<App fetchImpl={fetchImpl} />)

    const link = await screen.findByRole('link', { name: 'Sign in' })
    expect(link).toHaveAttribute('href', '/auth/login?returnTo=/')
  })
})

describe('signed in', () => {
  beforeEach(() => {
    vi.stubGlobal('location', { ...window.location, assign: vi.fn(), search: '', origin: window.location.origin })
  })

  it('verifies identity, then opens an account with an idempotency key and the CSRF token', async () => {
    const user = userEvent.setup()
    const { state, fetchImpl } = fakeGateway({ authenticated: true })
    render(<App fetchImpl={fetchImpl} />)

    expect(await screen.findByTestId('kyc-status')).toHaveTextContent('Awaiting documents')
    expect(screen.getByText('Verify your identity to open an account.')).toBeInTheDocument()

    await user.selectOptions(screen.getByLabelText('Identity document'), 'PASSPORT')
    await user.click(screen.getByRole('button', { name: 'Verify my identity' }))
    expect(await screen.findByTestId('kyc-status')).toHaveTextContent('Verified')

    await user.selectOptions(screen.getByLabelText('Currency'), 'EUR')
    await user.click(screen.getByRole('button', { name: 'Open account' }))

    const row = await screen.findByRole('row', { name: /TR97 0099/ })
    expect(within(row).getByText('EUR')).toBeInTheDocument()
    expect(within(row).getByText('€0.00')).toBeInTheDocument()

    const open = state.requests.find((r) => r.method === 'POST' && r.url.endsWith('/v1/accounts'))
    expect(open?.headers.get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/)
    expect(open?.headers.get('X-CSRF-Token')).toBe('csrf-123')
  })

  it('signs out by navigating to the identity provider logout', async () => {
    const user = userEvent.setup()
    const { fetchImpl } = fakeGateway({ authenticated: true })
    render(<App fetchImpl={fetchImpl} />)

    await user.click(await screen.findByRole('button', { name: 'Sign out' }))
    await waitFor(() => expect(window.location.assign).toHaveBeenCalledWith('http://idp.test/logout'))
  })

  it('shows the problem detail when the API refuses', async () => {
    const { fetchImpl } = fakeGateway({ authenticated: true })
    const failing = vi.fn(async (input: RequestInfo | URL) => {
      const req = input as Request
      if (new URL(req.url).pathname === '/v1/accounts') {
        return new Response(JSON.stringify({ title: 'Service Unavailable', status: 503, detail: 'Try again shortly.' }), {
          status: 503,
          headers: { 'Content-Type': 'application/problem+json' },
        })
      }
      return fetchImpl(input)
    }) as unknown as typeof fetch
    render(<App fetchImpl={failing} />)

    expect(await screen.findByText('Try again shortly.', {}, { timeout: 3000 })).toBeInTheDocument()
  })
})

describe('edge cases', () => {
  const problem = (status: number, detail: string) =>
    new Response(JSON.stringify({ title: 'Error', status, detail }), {
      status,
      headers: { 'Content-Type': 'application/problem+json' },
    })

  it.each([
    ['IN_REVIEW', 'An analyst is reviewing your documents.'],
    ['REJECTED', 'We could not verify your identity. Please contact support.'],
  ])('explains the %s status', async (kycStatus, text) => {
    const { fetchImpl } = fakeGateway({ authenticated: true, kycStatus })
    render(<App fetchImpl={fetchImpl} />)
    expect(await screen.findByText(text)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Verify my identity' })).not.toBeInTheDocument()
  })

  it('tells the user when sign-in failed', async () => {
    vi.stubGlobal('location', { ...window.location, search: '?login=failed', origin: window.location.origin })
    const { fetchImpl } = fakeGateway({ authenticated: false })
    render(<App fetchImpl={fetchImpl} />)
    expect(await screen.findByRole('alert')).toHaveTextContent('Sign-in did not complete')
  })

  it('shows an error when the session cannot be loaded', async () => {
    const fetchImpl = vi.fn(async () => problem(503, 'Gateway is down.')) as unknown as typeof fetch
    render(<App fetchImpl={fetchImpl} />)
    expect(await screen.findByText('Gateway is down.', {}, { timeout: 4000 })).toBeInTheDocument()
  })

  it('shows refusals of KYC submission and account opening', async () => {
    const user = userEvent.setup()
    const { fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    const refusing = vi.fn(async (input: RequestInfo | URL) => {
      const req = input as Request
      if (req.method === 'POST') return problem(409, 'You already hold the maximum number of open accounts.')
      return fetchImpl(input)
    }) as unknown as typeof fetch
    render(<App fetchImpl={refusing} />)

    await user.click(await screen.findByRole('button', { name: 'Open account' }))
    expect(await screen.findByText('You already hold the maximum number of open accounts.')).toBeInTheDocument()
  })

  it('shows a KYC refusal', async () => {
    const user = userEvent.setup()
    const { fetchImpl } = fakeGateway({ authenticated: true })
    const refusing = vi.fn(async (input: RequestInfo | URL) => {
      const req = input as Request
      if (req.method === 'POST') return problem(409, 'Identity documents were already submitted.')
      return fetchImpl(input)
    }) as unknown as typeof fetch
    render(<App fetchImpl={refusing} />)

    await user.click(await screen.findByRole('button', { name: 'Verify my identity' }))
    expect(await screen.findByText('Identity documents were already submitted.')).toBeInTheDocument()
  })

  it('falls back to a generic message for errors without detail', async () => {
    const { problemMessage } = await import('./api/client')
    expect(problemMessage(new Error('boom'))).toBe('Something went wrong. Please try again.')
    expect(problemMessage(null)).toBe('Something went wrong. Please try again.')
  })
})

describe('formatting', () => {
  it('formats decimal strings exactly and groups IBANs', () => {
    // Intl separates the currency code with a no-break space.
    expect(formatMoney('1234.5000', 'TRY').replace(/\s/gu, ' ')).toBe('TRY 1,234.50')
    expect(formatMoney('0.0000', 'EUR')).toBe('€0.00')
    expect(formatIban('TR970099900000001000000001')).toBe('TR97 0099 9000 0000 1000 0000 01')
    expect(kycLabel('APPROVED')).toBe('Verified')
    expect(kycLabel('SOMETHING_NEW')).toBe('SOMETHING_NEW')
  })
})
