import createClient, { type Client, type Middleware } from 'openapi-fetch'
import type { components, paths } from './schema'

export type Api = Client<paths>
export type Customer = components['schemas']['Customer']
export type Account = components['schemas']['Account']
export type Transfer = components['schemas']['Transfer']
export type TransferRequest = components['schemas']['TransferRequest']
export type SessionState = components['schemas']['SessionState']
export type Problem = components['schemas']['Problem']
export type Currency = components['schemas']['Currency']
export type Transaction = components['schemas']['Transaction']
export type Statement = components['schemas']['Statement']

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS'])

/** Creates the typed client for the gateway. Every write carries the session's CSRF token. */
export function createApi(fetchImpl: typeof fetch = (...args) => fetch(...args)): {
  api: Api
  setCsrfToken: (token: string | undefined) => void
} {
  let csrfToken: string | undefined
  const csrf: Middleware = {
    onRequest({ request }) {
      // Fills the contract's required X-CSRF-Token header (callers pass a placeholder).
      if (!SAFE_METHODS.has(request.method) && csrfToken) {
        request.headers.set('X-CSRF-Token', csrfToken)
      }
      return request
    },
  }
  const api = createClient<paths>({
    baseUrl: window.location.origin,
    credentials: 'same-origin',
    fetch: (request) => fetchImpl(request),
  })
  api.use(csrf)
  return { api, setCsrfToken: (token) => (csrfToken = token) }
}

/** The message to show for an RFC 9457 problem, falling back to a generic one. */
export function problemMessage(error: unknown): string {
  if (error && typeof error === 'object' && 'detail' in error && typeof error.detail === 'string') {
    return error.detail
  }
  return 'Something went wrong. Please try again.'
}
