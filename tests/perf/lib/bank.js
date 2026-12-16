// Gets a signed-in customer ready to send money: verified identity, two accounts, demo funds.
import http from 'k6/http'
import { check } from 'k6'
import { GATEWAY } from './config.js'
import { withSession } from './session.js'
import { uuid } from './util.js'

function expect(res, status, what) {
  if (res.status !== status) {
    throw new Error(`${what}: expected ${status}, got ${res.status} ${String(res.body).slice(0, 200)}`)
  }
  return res
}

function openAccount(session) {
  const res = http.post(
    `${GATEWAY}/v1/accounts`,
    JSON.stringify({ currency: 'TRY' }),
    withSession(session, 'POST /v1/accounts', { headers: { 'Idempotency-Key': uuid() } }),
  )
  return expect(res, 201, 'open account').json()
}

/** Onboards a signed-in session and returns { source, destinationIban }. */
export function onboard(session) {
  expect(http.get(`${GATEWAY}/v1/me`, withSession(session, 'GET /v1/me')), 200, 'register')
  expect(
    http.post(
      `${GATEWAY}/v1/me/kyc`,
      JSON.stringify({ documentType: 'PASSPORT', documentUploadId: uuid(), selfieUploadId: uuid() }),
      withSession(session, 'POST /v1/me/kyc'),
    ),
    202,
    'verify identity',
  )
  const source = openAccount(session)
  const destination = openAccount(session)
  expect(
    http.post(
      `${GATEWAY}/v1/accounts/${source.accountId}/deposits`,
      JSON.stringify({ amount: '10000.00', currency: 'TRY' }),
      withSession(session, 'POST /v1/accounts/{id}/deposits', { headers: { 'Idempotency-Key': uuid() } }),
    ),
    201,
    'demo funds',
  )
  return { source: source.accountId, destinationIban: destination.iban }
}

/** Sends a transfer and checks that the gateway accepted it. */
export function sendTransfer(session, account, amount) {
  const res = http.post(
    `${GATEWAY}/v1/transfers`,
    JSON.stringify({
      sourceAccountId: account.source,
      destinationIban: account.destinationIban,
      amount: { amount, currency: 'TRY' },
    }),
    withSession(session, 'POST /v1/transfers', { headers: { 'Idempotency-Key': uuid() } }),
  )
  check(res, { 'transfer accepted': (r) => r.status === 202 })
  return res
}
