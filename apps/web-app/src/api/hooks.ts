import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useRef } from 'react'
import { useApi } from './ApiContext'
import type { Currency } from './client'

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
