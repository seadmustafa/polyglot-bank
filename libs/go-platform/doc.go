// Package platform is the shared runtime of Polyglot Bank's Go services: one HTTP server with
// health probes, security headers, request ids, structured access logs and graceful shutdown,
// and one way to read configuration from the environment. Services import its sub-packages
// instead of copying them.
package platform
