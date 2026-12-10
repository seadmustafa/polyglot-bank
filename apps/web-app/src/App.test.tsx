import { render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { App } from './App'
import { fetchGatewayStatus } from './gatewayStatus'

const respond = (status: number) => vi.fn().mockResolvedValue(new Response('{}', { status }))

describe('fetchGatewayStatus', () => {
  it('is up when the readiness probe answers 200', async () => {
    const fetchImpl = respond(200)
    await expect(fetchGatewayStatus(fetchImpl)).resolves.toBe('up')
    expect(fetchImpl).toHaveBeenCalledWith('/api/health/ready', expect.objectContaining({ credentials: 'same-origin' }))
  })

  it('is down when the probe answers 503', async () => {
    await expect(fetchGatewayStatus(respond(503))).resolves.toBe('down')
  })

  it('is down when the network fails', async () => {
    await expect(fetchGatewayStatus(vi.fn().mockRejectedValue(new TypeError('offline')))).resolves.toBe('down')
  })
})

describe('App', () => {
  it('shows the platform as up', async () => {
    render(<App fetchImpl={respond(200)} />)
    expect(await screen.findByText('Platform is up')).toBeInTheDocument()
  })

  it('shows the platform as unreachable', async () => {
    render(<App fetchImpl={respond(503)} />)
    expect(await screen.findByText('Platform is unreachable')).toBeInTheDocument()
  })

  it('lists every service with its language', () => {
    render(<App fetchImpl={respond(200)} />)
    expect(screen.getAllByRole('listitem')).toHaveLength(7)
    expect(screen.getByText('Fraud service')).toHaveTextContent('Rust')
  })
})
