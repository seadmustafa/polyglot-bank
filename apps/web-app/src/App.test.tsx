import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { App } from './App'
import { currentMonth, describeTransaction, recentMonths } from './activity'
import { formatIban, formatMoney, kycLabel } from './format'

/** A tiny in-memory gateway: just enough of the contract for the screens. */
function fakeGateway({ authenticated, kycStatus = 'AWAITING_DOCUMENTS' }: { authenticated: boolean; kycStatus?: string }) {
  const state = {
    kycStatus,
    accounts: [] as Record<string, unknown>[],
    transfers: [] as Record<string, unknown>[],
    notifications: [] as Record<string, unknown>[],
    history: [] as (Record<string, unknown> & { accountId: string })[],
    requests: [] as Request[],
    statementMonths: [] as (string | null)[],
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
      const accountNumber = state.accounts.length + 1
      const account = {
        accountId: `22222222-2222-4222-8222-${String(accountNumber).padStart(12, '0')}`,
        iban: `TR97009990000000100000000${accountNumber}`,
        currency: body.currency,
        status: 'ACTIVE',
        availableBalance: { amount: '0.0000', currency: body.currency },
        bookedBalance: { amount: '0.0000', currency: body.currency },
        openedAt: '2026-12-12T10:00:00Z',
      }
      state.accounts.push(account)
      return json(201, account)
    }
    const depositMatch = path.match(/^\/v1\/accounts\/([^/]+)\/deposits$/)
    if (depositMatch && req.method === 'POST') {
      const body = (await req.json()) as { amount: string }
      const account = state.accounts.find((item) => item.accountId === depositMatch[1])
      if (!account) return json(404, { title: 'Not Found', status: 404 }, 'application/problem+json')
      const balance = Number.parseFloat(String((account.availableBalance as { amount: string }).amount))
      const amount = Number.parseFloat(body.amount)
      const updatedBalance = (balance + amount).toFixed(4)
      account.availableBalance = { amount: updatedBalance, currency: account.currency }
      account.bookedBalance = { amount: updatedBalance, currency: account.currency }
      return json(201, account)
    }
    if (path === '/v1/transfers' && req.method === 'GET') return json(200, { items: state.transfers })
    if (path === '/v1/notifications') return json(200, { items: state.notifications })
    if (path === '/v1/transfers' && req.method === 'POST') {
      const body = (await req.json()) as {
        sourceAccountId: string
        destinationIban: string
        amount: { amount: string; currency: string }
        reference?: string
      }
      const now = new Date().toISOString()
      const transfer = {
        transferId: crypto.randomUUID(),
        ...body,
        state: 'COMPLETED',
        createdAt: now,
        updatedAt: now,
      }
      state.transfers.unshift(transfer)
      return json(202, transfer)
    }
    const transferMatch = path.match(/^\/v1\/transfers\/([^/]+)$/)
    if (transferMatch && req.method === 'GET') {
      const transfer = state.transfers.find((item) => item.transferId === transferMatch[1])
      return transfer ? json(200, transfer) : json(404, { title: 'Not Found', status: 404 }, 'application/problem+json')
    }
    if (path === '/v1/transactions') {
      const query = new URL(req.url).searchParams
      state.statementMonths.push(query.get('month'))
      const items = state.history.filter((item) => item.accountId === query.get('accountId'))
      const start = Number(query.get('cursor') ?? '0')
      const limit = Number(query.get('limit') ?? '20')
      const page = items.slice(start, start + limit)
      const nextCursor = start + limit < items.length ? String(start + limit) : undefined
      return json(200, { items: page, ...(nextCursor ? { nextCursor } : {}) })
    }
    if (path === '/v1/statements') {
      const query = new URL(req.url).searchParams
      state.statementMonths.push(query.get('month'))
      const items = state.history.filter((item) => item.accountId === query.get('accountId'))
      const total = (direction: string) =>
        items
          .filter((item) => item.direction === direction)
          .reduce((sum, item) => sum + Number.parseFloat((item.amount as { amount: string }).amount), 0)
      const money = (value: number) => ({ amount: value.toFixed(4), currency: 'TRY' })
      return json(200, {
        accountId: query.get('accountId'),
        iban: 'TR970099900000001000000001',
        month: query.get('month'),
        periodStart: `${query.get('month')}-01`,
        periodEnd: `${query.get('month')}-31`,
        openingBalance: money(0),
        totalIn: money(total('IN')),
        totalOut: money(total('OUT')),
        closingBalance: money(total('IN') - total('OUT')),
        transactionCount: items.length,
      })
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

  it('funds accounts, sends a transfer, and shows its status and history', async () => {
    const user = userEvent.setup()
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    render(<App fetchImpl={fetchImpl} />)

    await user.click(await screen.findByRole('button', { name: 'Open account' }))
    await screen.findByRole('row', { name: /TR97 0099/ })
    await user.click(screen.getByRole('button', { name: 'Open account' }))
    await waitFor(() => expect(state.accounts).toHaveLength(2))

    const firstAccount = state.accounts.at(0)
    const secondAccount = state.accounts.at(1)
    const depositAmount = screen.getAllByLabelText(/Add demo funds to/).at(0)
    const depositButton = screen.getAllByRole('button', { name: 'Add demo funds' }).at(0)
    if (!firstAccount || !secondAccount || !depositAmount || !depositButton) {
      throw new Error('The opened accounts and deposit controls should be present.')
    }
    await user.type(depositAmount, '50.00')
    await user.click(depositButton)
    await waitFor(() => expect((firstAccount.availableBalance as { amount: string }).amount).toBe('50.0000'))

    await user.selectOptions(screen.getByLabelText('From account'), String(firstAccount.accountId))
    await user.type(screen.getByLabelText('Destination IBAN'), String(secondAccount.iban))
    await user.type(screen.getByLabelText(/Amount/), '20.00')
    await user.click(screen.getByRole('button', { name: 'Send transfer' }))

    expect(await screen.findByText(/Transfer .* is COMPLETED/)).toBeInTheDocument()
    expect(await screen.findByRole('row', { name: /COMPLETED/ })).toBeInTheDocument()
    expect(state.transfers).toHaveLength(1)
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

describe('transfers', () => {
  beforeEach(() => {
    vi.stubGlobal('location', { ...window.location, assign: vi.fn(), search: '', origin: window.location.origin })
  })

  const problem = (status: number, detail: string) =>
    new Response(JSON.stringify({ title: 'Error', status, detail }), {
      status,
      headers: { 'Content-Type': 'application/problem+json' },
    })

  function withFundedAccount(state: ReturnType<typeof fakeGateway>['state']) {
    state.accounts.push({
      accountId: '22222222-2222-4222-8222-000000000001',
      iban: 'TR970099900000001000000001',
      currency: 'TRY',
      status: 'ACTIVE',
      availableBalance: { amount: '100.0000', currency: 'TRY' },
      bookedBalance: { amount: '100.0000', currency: 'TRY' },
      openedAt: '2026-12-12T10:00:00Z',
    })
  }

  it('normalises the IBAN, trims the reference and sends one idempotency key', async () => {
    const user = userEvent.setup()
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    withFundedAccount(state)
    render(<App fetchImpl={fetchImpl} />)

    await user.type(await screen.findByLabelText('Destination IBAN'), 'tr97 0099 9000 0000 1000 0000 02')
    await user.type(screen.getByLabelText(/Amount/), '12.50')
    await user.type(screen.getByLabelText('Reference (optional)'), '  Rent  ')
    await user.click(screen.getByRole('button', { name: 'Send transfer' }))

    expect(await screen.findByText(/Transfer .* is COMPLETED/)).toBeInTheDocument()
    const sent = state.transfers.at(0)
    expect(sent?.destinationIban).toBe('TR970099900000001000000002')
    expect(sent?.reference).toBe('Rent')
    const post = state.requests.find((r) => r.method === 'POST' && r.url.endsWith('/v1/transfers'))
    expect(post?.headers.get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/)
  })

  it('shows refusals of a transfer and of demo funds', async () => {
    const user = userEvent.setup()
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    withFundedAccount(state)
    const refusing = vi.fn(async (input: RequestInfo | URL) => {
      const req = input as Request
      const path = new URL(req.url).pathname
      if (req.method === 'POST' && path === '/v1/transfers') return problem(409, 'The transfer could not be completed.')
      if (req.method === 'POST' && path.endsWith('/deposits')) return problem(404, 'Demo funding is off.')
      return fetchImpl(input)
    }) as unknown as typeof fetch
    render(<App fetchImpl={refusing} />)

    await user.type(await screen.findByLabelText('Destination IBAN'), 'TR970099900000001000000002')
    await user.type(screen.getByLabelText(/Amount/), '5')
    await user.click(screen.getByRole('button', { name: 'Send transfer' }))
    expect(await screen.findByText('The transfer could not be completed.')).toBeInTheDocument()

    await user.type(screen.getByLabelText(/Add demo funds to/), '10')
    await user.click(screen.getByRole('button', { name: 'Add demo funds' }))
    expect(await screen.findByText('Demo funding is off.')).toBeInTheDocument()
  })

  it('explains when there is no account to send from, and when history cannot load', async () => {
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    withFundedAccount(state)
    const account = state.accounts.at(0)
    if (account) account.status = 'FROZEN'
    const failing = vi.fn(async (input: RequestInfo | URL) => {
      const req = input as Request
      if (new URL(req.url).pathname === '/v1/transfers') return problem(503, 'Transfers are unavailable.')
      return fetchImpl(input)
    }) as unknown as typeof fetch
    render(<App fetchImpl={failing} />)

    expect(await screen.findByText('Open an active account before sending a transfer.')).toBeInTheDocument()
    expect(await screen.findByText('Transfers are unavailable.', {}, { timeout: 4000 })).toBeInTheDocument()
  })

  it('keeps polling while a transfer is in flight', async () => {
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    withFundedAccount(state)
    const transfer = {
      transferId: '33333333-3333-4333-8333-333333333333',
      sourceAccountId: '22222222-2222-4222-8222-000000000001',
      destinationIban: 'TR970099900000001000000002',
      amount: { amount: '5.0000', currency: 'TRY' },
      state: 'RESERVING',
      createdAt: '2026-12-13T08:00:00Z',
      updatedAt: '2026-12-13T08:00:00Z',
    }
    state.transfers.push(transfer)
    render(<App fetchImpl={fetchImpl} />)

    expect(await screen.findByRole('row', { name: /RESERVING/ })).toBeInTheDocument()
    transfer.state = 'COMPLETED'
    expect(await screen.findByRole('row', { name: /COMPLETED/ }, { timeout: 5000 })).toBeInTheDocument()
  })
})

describe('notifications', () => {
  beforeEach(() => {
    vi.stubGlobal('location', { ...window.location, assign: vi.fn(), search: '', origin: window.location.origin })
  })

  it('lists notifications and says when there are none', async () => {
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    render(<App fetchImpl={fetchImpl} />)
    expect(await screen.findByText('Nothing new. Messages about your transfers appear here.')).toBeInTheDocument()

    state.notifications.push({
      notificationId: '44444444-4444-4444-8444-444444444444',
      kind: 'TransferCompleted',
      title: 'Transfer sent',
      body: 'You sent 20.00 TRY to •••• 0002.',
      transferId: '33333333-3333-4333-8333-333333333333',
      createdAt: '2026-12-15T10:00:00Z',
    })
    const list = await screen.findByRole('list', { name: 'Latest notifications' }, { timeout: 7000 })
    expect(list).toHaveTextContent('Transfer sent')
    expect(list).toHaveTextContent('You sent 20.00 TRY to •••• 0002.')
  }, 10000)

  it('reloads on pushed events instead of polling while the stream is live', async () => {
    /** Stands in for the browser's EventSource; the test fires the server's events. */
    class FakeEventSource {
      static last: FakeEventSource | undefined
      readonly listeners = new Map<string, ((event: MessageEvent<string>) => void)[]>()
      onerror: (() => void) | null = null
      closed = false
      constructor(readonly url: string) {
        FakeEventSource.last = this
      }
      addEventListener(type: string, listener: (event: MessageEvent<string>) => void) {
        this.listeners.set(type, [...(this.listeners.get(type) ?? []), listener])
      }
      emit(type: string, data = '{}') {
        for (const listener of this.listeners.get(type) ?? []) listener(new MessageEvent(type, { data }))
      }
      close() {
        this.closed = true
      }
    }
    vi.stubGlobal('EventSource', FakeEventSource)
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    const notificationReads = () =>
      state.requests.filter((r) => new URL(r.url).pathname === '/v1/notifications').length
    const { unmount } = render(<App fetchImpl={fetchImpl} />)
    expect(await screen.findByText('Nothing new. Messages about your transfers appear here.')).toBeInTheDocument()
    await waitFor(() => expect(FakeEventSource.last?.url).toBe('/v1/notifications/stream'))
    const stream = FakeEventSource.last
    if (!stream) throw new Error('no stream opened')

    stream.emit('ready')
    await waitFor(() => expect(notificationReads()).toBe(2)) // first load, then the reload on ready
    await new Promise((resolve) => setTimeout(resolve, 6000)) // past the 5 s poll: no polling while live
    expect(notificationReads()).toBe(2)

    state.notifications.push({
      notificationId: '44444444-4444-4444-8444-444444444444',
      kind: 'TransferCompleted',
      title: 'Transfer sent',
      body: 'You sent 20.00 TRY to •••• 0002.',
      transferId: '33333333-3333-4333-8333-333333333333',
      createdAt: '2026-12-15T10:00:00Z',
    })
    const accountReads = () =>
      state.requests.filter((r) => new URL(r.url).pathname === '/v1/accounts' && r.method === 'GET').length
    const accountReadsBefore = accountReads()
    stream.emit('notification', JSON.stringify(state.notifications[0]))
    const list = await screen.findByRole('list', { name: 'Latest notifications' })
    expect(list).toHaveTextContent('Transfer sent')
    // A transfer's notification also reloads the balances it changed.
    await waitFor(() => expect(accountReads()).toBeGreaterThan(accountReadsBefore))

    unmount()
    expect(stream.closed).toBe(true)
    vi.unstubAllGlobals()
  }, 15000)

  it('shows when notifications cannot load', async () => {
    const { fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    const failing = vi.fn(async (input: RequestInfo | URL) => {
      const req = input as Request
      if (new URL(req.url).pathname === '/v1/notifications')
        return new Response(JSON.stringify({ title: 'Error', status: 503, detail: 'Notifications are unavailable.' }), {
          status: 503,
          headers: { 'Content-Type': 'application/problem+json' },
        })
      return fetchImpl(input)
    }) as unknown as typeof fetch
    render(<App fetchImpl={failing} />)
    expect(await screen.findByText('Notifications are unavailable.', {}, { timeout: 5000 })).toBeInTheDocument()
  })
})

describe('activity', () => {
  beforeEach(() => {
    vi.stubGlobal('location', { ...window.location, assign: vi.fn(), search: '', origin: window.location.origin })
  })

  const accountId = '22222222-2222-4222-8222-000000000001'
  const otherAccountId = '22222222-2222-4222-8222-000000000002'

  function withAccounts(state: ReturnType<typeof fakeGateway>['state']) {
    for (const [index, id] of [accountId, otherAccountId].entries()) {
      state.accounts.push({
        accountId: id,
        iban: `TR97009990000000100000000${index + 1}`,
        currency: 'TRY',
        status: 'ACTIVE',
        availableBalance: { amount: '30.0000', currency: 'TRY' },
        bookedBalance: { amount: '30.0000', currency: 'TRY' },
        openedAt: '2026-12-12T10:00:00Z',
      })
    }
  }

  function entry(index: number, overrides: Record<string, unknown> = {}) {
    return {
      accountId,
      transactionId: `55555555-5555-4555-8555-${String(index).padStart(12, '0')}`,
      direction: 'IN',
      category: 'DEPOSIT',
      amount: { amount: '10.0000', currency: 'TRY' },
      balanceAfter: { amount: `${index * 10}.0000`, currency: 'TRY' },
      bookedAt: '2026-12-15T10:00:00Z',
      ...overrides,
    }
  }

  it('shows the month and the booked history, newest first, with older pages on request', async () => {
    const user = userEvent.setup()
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    withAccounts(state)
    state.history.push(
      entry(12, {
        direction: 'OUT',
        category: 'TRANSFER',
        amount: { amount: '20.0000', currency: 'TRY' },
        counterpartyIban: 'TR970099900000001000000002',
      }),
    )
    for (let index = 11; index >= 1; index -= 1) state.history.push(entry(index))
    render(<App fetchImpl={fetchImpl} />)

    const history = await screen.findByRole('list', { name: 'Account history' })
    expect(within(history).getAllByRole('listitem')).toHaveLength(10)
    expect(history).toHaveTextContent('Transfer to TR97 0099 9000 0000 1000 0000 02')
    expect(history).toHaveTextContent('Demo funds added')

    const month = await screen.findByLabelText('Month figures')
    expect(month).toHaveTextContent('Money in')
    expect(month.textContent?.replace(/\s/gu, ' ')).toContain('TRY 110.00')
    expect(month.textContent?.replace(/\s/gu, ' ')).toContain('TRY 20.00')

    const [thisMonth = '', lastMonth = ''] = recentMonths()
    expect(state.statementMonths).toContain(thisMonth)
    await user.selectOptions(screen.getByLabelText('Statement month'), lastMonth)
    await waitFor(() => expect(state.statementMonths).toContain(lastMonth))

    await user.click(screen.getByRole('button', { name: 'Show older' }))
    await waitFor(() => expect(within(history).getAllByRole('listitem')).toHaveLength(12))
    expect(screen.queryByRole('button', { name: 'Show older' })).not.toBeInTheDocument()

    await user.selectOptions(screen.getByLabelText('Show activity for'), otherAccountId)
    expect(await screen.findByText(/No booked transactions yet/)).toBeInTheDocument()
  })

  it('shows when history or the statement cannot load', async () => {
    const { state, fetchImpl } = fakeGateway({ authenticated: true, kycStatus: 'APPROVED' })
    withAccounts(state)
    const failing = vi.fn(async (input: RequestInfo | URL) => {
      const req = input as Request
      const path = new URL(req.url).pathname
      const unavailable = (detail: string) =>
        new Response(JSON.stringify({ title: 'Error', status: 503, detail }), {
          status: 503,
          headers: { 'Content-Type': 'application/problem+json' },
        })
      if (path === '/v1/transactions') return unavailable('History is unavailable.')
      if (path === '/v1/statements') return unavailable('Statements are unavailable.')
      return fetchImpl(input)
    }) as unknown as typeof fetch
    render(<App fetchImpl={failing} />)
    expect(await screen.findByText('History is unavailable.', {}, { timeout: 5000 })).toBeInTheDocument()
    expect(await screen.findByText('Statements are unavailable.', {}, { timeout: 5000 })).toBeInTheDocument()
  })

  it('names months in UTC and describes each kind of transaction', () => {
    expect(currentMonth(new Date('2026-12-31T23:30:00Z'))).toBe('2026-12')
    expect(currentMonth(new Date('2027-01-01T00:30:00+03:00'))).toBe('2026-12')
    expect(recentMonths(new Date('2027-02-28T12:00:00Z'), 3)).toEqual(['2027-02', '2027-01', '2026-12'])
    expect(recentMonths(new Date('2026-12-16T12:00:00Z'))).toHaveLength(12)
    const base = {
      transactionId: 't',
      accountId,
      amount: { amount: '1.0000', currency: 'TRY' as const },
      bookedAt: '2026-12-15T10:00:00Z',
    }
    expect(describeTransaction({ ...base, direction: 'IN', category: 'DEPOSIT' })).toBe('Demo funds added')
    expect(
      describeTransaction({ ...base, direction: 'IN', category: 'TRANSFER', counterpartyIban: 'TR970099900000001000000002' }),
    ).toBe('Transfer from TR97 0099 9000 0000 1000 0000 02')
    expect(describeTransaction({ ...base, direction: 'OUT', category: 'TRANSFER' })).toBe('Transfer to')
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
