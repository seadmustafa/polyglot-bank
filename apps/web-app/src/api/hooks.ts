import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useRef, useState } from 'react'
import { useApi } from './ApiContext'
import type { Account, Currency, TransferRequest } from './client'

/** Session state from the gateway; also hands the CSRF token to the client. */
export function useSession() {
  const { api, setCsrfToken } = useApi()
  return useQuery({
    queryKey: ['session'],
    queryFn: async () => {
      const { data, error } = await api.GET('/auth/session')
      if (error || !data) throw error ?? new Error('No session response')
      setCsrfToken(data.csrfToken)
      return data
    },
    staleTime: 60_000,
  })
}

export function useProfile(enabled: boolean) {
  const { api } = useApi()
  return useQuery({
    queryKey: ['me'],
    enabled,
    queryFn: async () => {
      const { data, error } = await api.GET('/v1/me')
      if (error || !data) throw error ?? new Error('No profile')
      return data
    },
  })
}

export function useAccounts(enabled: boolean) {
  const { api } = useApi()
  return useQuery({
    queryKey: ['accounts'],
    enabled,
    queryFn: async () => {
      const { data, error } = await api.GET('/v1/accounts')
      if (error || !data) throw error ?? new Error('No accounts')
      return data.items
    },
  })
}

export function useDeposit(account: Account) {
  const { api } = useApi()
  const queryClient = useQueryClient()
  const attempt = useRef<{ key: string; amount: string } | null>(null)
  return useMutation({
    mutationFn: async (amount: string) => {
      if (!attempt.current || attempt.current.amount !== amount) {
        attempt.current = { key: crypto.randomUUID(), amount }
      }
      const { data, error } = await api.POST('/v1/accounts/{accountId}/deposits', {
        params: {
          path: { accountId: account.accountId },
          header: { 'X-CSRF-Token': '', 'Idempotency-Key': attempt.current.key },
        },
        body: { amount, currency: account.currency },
      })
      if (error || !data) throw error ?? new Error('No response')
      return data
    },
    onSuccess: () => {
      attempt.current = null
      void queryClient.invalidateQueries({ queryKey: ['accounts'] })
    },
  })
}

export function useTransfers(enabled: boolean) {
  const { api } = useApi()
  return useQuery({
    queryKey: ['transfers'],
    enabled,
    queryFn: async () => {
      const { data, error } = await api.GET('/v1/transfers', { params: { query: { limit: 50 } } })
      if (error || !data) throw error ?? new Error('No transfers response')
      return data.items
    },
    refetchInterval: (query) =>
      query.state.data?.some((transfer) => !['COMPLETED', 'REJECTED', 'FAILED', 'HELD_FOR_REVIEW'].includes(transfer.state))
        ? 2000
        : false,
  })
}

/**
 * The customer's notifications. While the push stream is live they reload only when it says so;
 * otherwise (no stream support, or the stream is reconnecting) they poll.
 */
export function useNotifications(enabled: boolean, live = false) {
  const { api } = useApi()
  return useQuery({
    queryKey: ['notifications'],
    enabled,
    queryFn: async () => {
      const { data, error } = await api.GET('/v1/notifications', { params: { query: { limit: 10 } } })
      if (error || !data) throw error ?? new Error('No notifications response')
      return data.items
    },
    refetchInterval: live ? false : 5000,
  })
}

/** The path of the server-sent events stream of new notifications, through the gateway. */
export const NOTIFICATION_STREAM = '/v1/notifications/stream'

/**
 * Listens to the push stream of new notifications while enabled and returns whether it is
 * connected. Every event makes the affected lists reload; the stream carries no state of its own:
 *
 * - `ready` and `resync`: reload the notifications (anything before the stream, or missed).
 * - `notification`: reload the notifications and, for a transfer, the money views it changed.
 *
 * The browser's EventSource reconnects by itself, with the session cookie, after the server
 * ends the stream (every few minutes) or the network drops.
 */
export function useNotificationStream(enabled: boolean): boolean {
  const queryClient = useQueryClient()
  const [live, setLive] = useState(false)
  useEffect(() => {
    if (!enabled || typeof EventSource === 'undefined') return
    const source = new EventSource(NOTIFICATION_STREAM)
    const reloadNotifications = () => void queryClient.invalidateQueries({ queryKey: ['notifications'] })
    source.addEventListener('ready', () => {
      setLive(true)
      reloadNotifications()
    })
    source.addEventListener('resync', reloadNotifications)
    source.addEventListener('notification', (event) => {
      reloadNotifications()
      let transferId: unknown
      try {
        transferId = (JSON.parse((event as MessageEvent<string>).data) as { transferId?: unknown }).transferId
      } catch {
        transferId = undefined
      }
      if (typeof transferId === 'string') {
        for (const key of ['transfers', 'accounts', 'history', 'statement']) {
          void queryClient.invalidateQueries({ queryKey: [key] })
        }
      }
    })
    source.onerror = () => setLive(false)
    return () => {
      source.close()
      setLive(false)
    }
  }, [enabled, queryClient])
  return live
}

/**
 * One account's booked history from the read side, newest first, a page at a time. The read
 * side follows the ledger through Kafka, so the first page refreshes on its own.
 */
export function useHistory(accountId: string) {
  const { api } = useApi()
  return useInfiniteQuery({
    queryKey: ['history', accountId],
    initialPageParam: undefined as string | undefined,
    queryFn: async ({ pageParam }) => {
      const { data, error } = await api.GET('/v1/transactions', {
        params: { query: { accountId, limit: 10, ...(pageParam ? { cursor: pageParam } : {}) } },
      })
      if (error || !data) throw error ?? new Error('No history response')
      return data
    },
    getNextPageParam: (page) => page.nextCursor,
    refetchInterval: 5000,
  })
}

/** The monthly statement (UTC month, YYYY-MM) of one account, from the read side. */
export function useStatement(accountId: string, month: string) {
  const { api } = useApi()
  return useQuery({
    queryKey: ['statement', accountId, month],
    queryFn: async () => {
      const { data, error } = await api.GET('/v1/statements', { params: { query: { accountId, month } } })
      if (error || !data) throw error ?? new Error('No statement response')
      return data
    },
    refetchInterval: 5000,
  })
}

export function useCreateTransfer() {
  const { api } = useApi()
  const queryClient = useQueryClient()
  const attempt = useRef<{ key: string; body: TransferRequest } | null>(null)
  return useMutation({
    mutationFn: async (body: TransferRequest) => {
      if (!attempt.current || JSON.stringify(attempt.current.body) !== JSON.stringify(body)) {
        attempt.current = { key: crypto.randomUUID(), body }
      }
      const { data, error } = await api.POST('/v1/transfers', {
        params: { header: { 'X-CSRF-Token': '', 'Idempotency-Key': attempt.current.key } },
        body,
      })
      if (error || !data) throw error ?? new Error('No transfer response')
      return data
    },
    onSuccess: () => {
      attempt.current = null
      void queryClient.invalidateQueries({ queryKey: ['accounts'] })
      void queryClient.invalidateQueries({ queryKey: ['transfers'] })
      void queryClient.invalidateQueries({ queryKey: ['history'] })
      void queryClient.invalidateQueries({ queryKey: ['statement'] })
    },
  })
}

export function useSubmitKyc() {
  const { api } = useApi()
  const queryClient = useQueryClient()
  return useMutation({
    mutationFn: async (documentType: 'NATIONAL_ID' | 'PASSPORT') => {
      // Uploads are simulated in this phase: the ids stand for stored document images.
      const { data, error } = await api.POST('/v1/me/kyc', {
        params: { header: { 'X-CSRF-Token': '' } },
        body: { documentType, documentUploadId: crypto.randomUUID(), selfieUploadId: crypto.randomUUID() },
      })
      if (error || !data) throw error ?? new Error('No response')
      return data
    },
    onSuccess: (customer) => {
      queryClient.setQueryData(['me'], customer)
    },
  })
}

/**
 * Opens an account. One Idempotency-Key per attempt: retries of the same attempt reuse it, so a
 * double click or a network retry never opens two accounts.
 */
export function useOpenAccount() {
  const { api } = useApi()
  const queryClient = useQueryClient()
  const attemptKey = useRef<string>(crypto.randomUUID())
  return useMutation({
    mutationFn: async (currency: Currency) => {
      const { data, error } = await api.POST('/v1/accounts', {
        params: { header: { 'X-CSRF-Token': '', 'Idempotency-Key': attemptKey.current } },
        body: { currency },
      })
      if (error || !data) throw error ?? new Error('No response')
      return data
    },
    onSuccess: () => {
      attemptKey.current = crypto.randomUUID()
      void queryClient.invalidateQueries({ queryKey: ['accounts'] })
    },
  })
}

export function useLogout() {
  const { api } = useApi()
  return useMutation({
    mutationFn: async () => {
      const { data, error } = await api.POST('/auth/logout', { params: { header: { 'X-CSRF-Token': '' } } })
      if (error || !data) throw error ?? new Error('No response')
      return data.logoutUrl
    },
    onSuccess: (logoutUrl) => window.location.assign(logoutUrl),
  })
}
