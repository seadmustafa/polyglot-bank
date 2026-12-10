import { useGatewayStatus, type GatewayStatus } from './gatewayStatus'

function statusLabel(status: GatewayStatus): string {
  switch (status) {
    case 'up':
      return 'Platform is up'
    case 'down':
      return 'Platform is unreachable'
    case 'checking':
      return 'Checking the platform…'
  }
}

const SERVICES = [
  { name: 'Edge gateway', language: 'Go' },
  { name: 'Customer service', language: 'Kotlin' },
  { name: 'Payment service', language: 'Java' },
  { name: 'Ledger service', language: 'Java' },
  { name: 'Fraud service', language: 'Rust' },
  { name: 'Insights service', language: 'Python' },
  { name: 'Notification service', language: 'Go' },
] as const

export function App({ fetchImpl }: { fetchImpl?: typeof fetch }) {
  const status = useGatewayStatus(fetchImpl)

  return (
    <main className="page">
      <header>
        <h1>Polyglot Bank</h1>
        <p>One bank, five languages, every choice justified.</p>
      </header>

      <section aria-labelledby="status-heading" className="card">
        <h2 id="status-heading">Platform status</h2>
        <p role="status" data-state={status}>
          {statusLabel(status)}
        </p>
      </section>

      <section aria-labelledby="services-heading" className="card">
        <h2 id="services-heading">Services</h2>
        <ul>
          {SERVICES.map((service) => (
            <li key={service.name}>
              {service.name} <span className="tag">{service.language}</span>
            </li>
          ))}
        </ul>
      </section>
    </main>
  )
}
