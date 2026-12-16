// Where the stack is. The defaults match the local compose stack (make up-all).
export const GATEWAY = (__ENV.GATEWAY_URL || 'http://localhost:8080').replace(/\/$/, '')
export const KEYCLOAK = (__ENV.KEYCLOAK_URL || 'http://localhost:8180').replace(/\/$/, '')
export const REALM = 'polyglot-bank'
