// Package httpx holds response helpers shared by the gateway's handlers.
package httpx

import (
	"encoding/json"
	"net"
	"net/http"
	"strconv"
	"strings"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/ratelimit"
)

// RequestIDHeader carries the correlation id end to end.
const RequestIDHeader = "X-Request-Id"

// WriteJSON writes body as JSON with the given status.
func WriteJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

// WriteProblem answers with an RFC 9457 problem document. Details never carry internal errors.
func WriteProblem(w http.ResponseWriter, r *http.Request, status int, title, detail string) {
	body := map[string]any{"type": "about:blank", "title": title, "status": status, "detail": detail}
	if id := r.Header.Get(RequestIDHeader); id != "" {
		body["requestId"] = id
	}
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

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
