// Package httpx holds the gateway-specific response helpers: rate-limit headers and client IPs.
// Generic responses (JSON, RFC 9457 problems) come from the shared httpserver package.
package httpx

import (
	"net"
	"net/http"
	"strconv"
	"strings"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/httpserver"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/ratelimit"
)

// WriteJSON and WriteProblem are the shared implementations, re-exported for the gateway's
// packages.
var (
	WriteJSON    = httpserver.WriteJSON
	WriteProblem = httpserver.WriteProblem
)

// SetRateLimitHeaders reports the caller's budget, as the API contract requires.
func SetRateLimitHeaders(w http.ResponseWriter, r ratelimit.Result) {
	h := w.Header()
	h.Set("RateLimit-Limit", strconv.Itoa(r.Limit))
	h.Set("RateLimit-Remaining", strconv.Itoa(r.Remaining))
	h.Set("RateLimit-Reset", strconv.Itoa(int(r.Reset.Seconds())+1))
}

// TooManyRequests writes a 429 with Retry-After.
func TooManyRequests(w http.ResponseWriter, r *http.Request, res ratelimit.Result) {
	w.Header().Set("Retry-After", strconv.Itoa(int(res.Reset.Seconds())+1))
	WriteProblem(w, r, http.StatusTooManyRequests, "Too Many Requests", "Rate limit exceeded; retry later.")
}

// ClientIP returns the caller's address. Proxy headers are trusted only when our own reverse
// proxy sets them (it overwrites, never appends, X-Forwarded-For).
func ClientIP(r *http.Request, trustProxy bool) string {
	if trustProxy {
		if xff := strings.TrimSpace(r.Header.Get("X-Forwarded-For")); xff != "" {
			parts := strings.Split(xff, ",")
			if ip := net.ParseIP(strings.TrimSpace(parts[len(parts)-1])); ip != nil {
				return ip.String()
			}
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}
