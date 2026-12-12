import { createContext, useContext } from 'react'
import type { Api } from './client'

export interface ApiContextValue {
  api: Api
  setCsrfToken: (token: string | undefined) => void
}

export const ApiContext = createContext<ApiContextValue | null>(null)

export function useApi(): ApiContextValue {
  const value = useContext(ApiContext)
  if (!value) throw new Error('useApi must be used inside <ApiContext.Provider>')
  return value
}
