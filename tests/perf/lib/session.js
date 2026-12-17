// Signs in through the gateway the way a browser does: the authorization code flow with PKCE
// against Keycloak, ending in the gateway's session cookie (ADR 0006).
//
// The gateway's cookies are Secure (the __Host- prefix). Browsers send Secure cookies to
// http://localhost, but k6's cookie jar does not, so this module carries cookies by hand.
import http from 'k6/http'
import { GATEWAY } from './config.js'

export const SESSION_COOKIE = '__Host-pb_session'
const LOGIN_COOKIE = '__Host-pb_login'

let address = 0

/**
 * A client address for X-Forwarded-For, from the 198.18.0.0/15 benchmarking range (RFC 2544).
 * The gateway limits sign-ins per address, as it would for real customers on separate networks.
 */
export function clientAddress() {
  address += 1
  const n = (__VU * 100003 + address) % 131072
  return `198.${18 + (n >> 16)}.${(n >> 8) & 255}.${n & 255}`
}

function cookiesFrom(res, into = {}) {
  for (const [name, values] of Object.entries(res.cookies)) {
    if (values.length > 0) into[name] = values[values.length - 1].value
  }
  return into
}

function sendCookies(cookies) {
  const out = {}
  for (const [name, value] of Object.entries(cookies)) out[name] = { value, replace: true }
  return out
}

function fail(step, res) {
  throw new Error(`sign-in failed at ${step}: ${res.status} ${String(res.body).slice(0, 200)}`)
}

/** Signs a user in and returns the session: { id, csrf, address }. */
export function signIn(user) {
  const forwarded = clientAddress()
  const jar = new http.CookieJar()
  const base = { jar, redirects: 0, headers: { 'X-Forwarded-For': forwarded } }

  const start = http.get(`${GATEWAY}/auth/login`, { ...base, tags: { name: 'GET /auth/login' } })
  if (start.status !== 302) fail('login', start)
  const login = cookiesFrom(start)[LOGIN_COOKIE]

  // Keycloak's login page, then its form.
  const idp = {}
  const page = http.get(start.headers.Location, { jar, redirects: 0, tags: { name: 'keycloak login page' } })
  if (page.status !== 200) fail('login page', page)
  cookiesFrom(page, idp)
  const action = page.html().find('#kc-form-login').attr('action')
  if (!action) fail('login form', page)
  const submitted = http.post(
    action,
    { username: user.username, password: user.password, credentialId: '' },
    { jar, redirects: 0, cookies: sendCookies(idp), tags: { name: 'keycloak sign in' } },
  )
  if (submitted.status !== 302) fail('credentials', submitted)

  // Keycloak sends the browser back to the web app's /auth/callback, which the web app's server
  // hands to the gateway. Go to the gateway directly with the same query.
  const back = submitted.headers.Location
  const query = back.slice(back.indexOf('?'))
  const done = http.get(`${GATEWAY}/auth/callback${query}`, {
    ...base,
    cookies: sendCookies({ [LOGIN_COOKIE]: login }),
    tags: { name: 'GET /auth/callback' },
  })
  if (done.status !== 302) fail('callback', done)
  const id = cookiesFrom(done)[SESSION_COOKIE]
  if (!id) fail('session cookie', done)

  const info = http.get(`${GATEWAY}/auth/session`, {
    ...base,
    cookies: sendCookies({ [SESSION_COOKIE]: id }),
    tags: { name: 'GET /auth/session' },
  })
  if (info.status !== 200 || !info.json('authenticated')) fail('session', info)
  return { id, csrf: info.json('csrfToken'), address: forwarded }
}

/** Request parameters that carry a session, for the gateway's API. */
export function withSession(session, name, extra = {}) {
  return {
    jar: new http.CookieJar(),
    redirects: 0,
    cookies: sendCookies({ [SESSION_COOKIE]: session.id }),
    headers: {
      'X-Forwarded-For': session.address,
      'X-CSRF-Token': session.csrf,
      'Content-Type': 'application/json',
      ...(extra.headers || {}),
    },
    tags: { name, ...(extra.tags || {}) },
  }
}
