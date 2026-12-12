import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { useState } from 'react'
import { ApiContext, type ApiContextValue } from './api/ApiContext'
import { createApi, problemMessage } from './api/client'
import { useSession } from './api/hooks'
import { Dashboard } from './components/Dashboard'
import { SignedOut } from './components/SignedOut'

function Page() {
  const session = useSession()
  const loginFailed = new URLSearchParams(window.location.search).get('login') === 'failed'

  if (session.isPending) return <p role="status">Loading…</p>
  if (session.isError) {
    return (
      <p role="alert" className="error">
        {problemMessage(session.error)}
      </p>
    )
  }
  return session.data.authenticated ? <Dashboard session={session.data} /> : <SignedOut loginFailed={loginFailed} />
}

export function App({ fetchImpl }: { fetchImpl?: typeof fetch }) {
  const [api] = useState<ApiContextValue>(() => createApi(fetchImpl))
  const [queryClient] = useState(
    () => new QueryClient({ defaultOptions: { queries: { retry: 1, refetchOnWindowFocus: false } } }),
  )

  return (
    <QueryClientProvider client={queryClient}>
      <ApiContext.Provider value={api}>
        <main className="page">
          <header>
            <h1>Polyglot Bank</h1>
            <p className="muted">One bank, five languages, every choice justified.</p>
          </header>
          <Page />
        </main>
      </ApiContext.Provider>
    </QueryClientProvider>
  )
}
