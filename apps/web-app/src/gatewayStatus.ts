import { useEffect, useState } from 'react'

export type GatewayStatus = 'checking' | 'up' | 'down'

/** Asks the gateway's readiness probe whether the platform can take traffic. */
export async function fetchGatewayStatus(fetchImpl: typeof fetch = fetch): Promise<GatewayStatus> {
  try {
    const response = await fetchImpl('/api/health/ready', {
      headers: { Accept: 'application/json' },
      credentials: 'same-origin',
    })
    return response.ok ? 'up' : 'down'
  } catch {
    return 'down'
  }
}

export function useGatewayStatus(fetchImpl: typeof fetch = fetch): GatewayStatus {
  const [status, setStatus] = useState<GatewayStatus>('checking')

  useEffect(() => {
    let cancelled = false
    void fetchGatewayStatus(fetchImpl).then((next) => {
      if (!cancelled) setStatus(next)
    })
    return () => {
      cancelled = true
    }
  }, [fetchImpl])

  return status
}
