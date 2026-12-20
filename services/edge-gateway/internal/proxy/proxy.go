// Package proxy forwards authenticated /v1 requests to the owning service with the user's
// access token, and strips everything the services must not see or the browser must not get.
package proxy

import (
	"log/slog"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strings"
	"time"

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/auth"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/httpx"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/ratelimit"
)

// MaxBodyBytes caps request bodies; no API call needs more.
const MaxBodyBytes = 1 << 20

// StreamMaxDuration bounds a server-sent events response. The server's WriteTimeout would cut
// a stream after seconds; this replaces it for stream paths only. Upstream streams end sooner
// (notification-service closes after four minutes), so this only frees a connection whose
// client stopped reading.
const StreamMaxDuration = 5 * time.Minute

// gatewayOwnedHeaders are the response headers the gateway's server middleware sets on every
// response. Upstream copies are dropped so the browser sees each one once, with the gateway's value.
var gatewayOwnedHeaders = []string{
	"Strict-Transport-Security",
	"X-Content-Type-Options",
	"X-Frame-Options",
	"Referrer-Policy",
	"Content-Security-Policy",
	"Cache-Control",
	"Cross-Origin-Opener-Policy",
	"Cross-Origin-Resource-Policy",
	"Permissions-Policy",
}

// Route maps a path prefix to an upstream service.
type Route struct {
	Prefix   string // for example "/v1/accounts"
	Upstream *url.URL
}

// Options configure the proxy.
type Options struct {
	Routes            []Route
	LimitPerMin       int
	TrustProxyHeaders bool
	// Streams are the exact GET paths that answer with server-sent events.
	Streams []string
}

// Proxy is the /v1 handler.
type Proxy struct {
	opts    Options
	limiter ratelimit.Limiter
	log     *slog.Logger
	proxies map[string]*httputil.ReverseProxy
}

// New builds one reverse proxy per upstream.
func New(opts Options, limiter ratelimit.Limiter, log *slog.Logger) *Proxy {
	p := &Proxy{opts: opts, limiter: limiter, log: log, proxies: map[string]*httputil.ReverseProxy{}}
	// Each upstream call is a client span, and the trace context travels to the service as a
	// traceparent header that the transport sets (it replaces any the browser sent).
	transport := otelhttp.NewTransport(&http.Transport{
		Proxy:                 nil, // service-to-service traffic never leaves through a forward proxy
		MaxIdleConnsPerHost:   64,
		IdleConnTimeout:       90 * time.Second,
		ResponseHeaderTimeout: 10 * time.Second,
	})
	for _, rt := range opts.Routes {
		target := rt.Upstream
		p.proxies[rt.Prefix] = &httputil.ReverseProxy{
			Transport: transport,
			Rewrite: func(pr *httputil.ProxyRequest) {
				pr.SetURL(target)
				pr.Out.Host = target.Host
				_, sess := auth.FromContext(pr.In.Context())
				pr.Out.Header.Del("Cookie")
				pr.Out.Header.Del(auth.CSRFHeader)
				// Trace context from the internet is never forwarded; the transport writes ours.
				pr.Out.Header.Del("traceparent")
				pr.Out.Header.Del("tracestate")
				pr.Out.Header.Del("baggage")
				pr.Out.Header.Set("Authorization", "Bearer "+sess.AccessToken)
				pr.Out.Header.Set("X-Forwarded-For", httpx.ClientIP(pr.In, opts.TrustProxyHeaders))
				pr.Out.Header.Set("X-Forwarded-Proto", "https")
			},
			ModifyResponse: func(resp *http.Response) error {
				// Only the gateway sets cookies on the browser.
				resp.Header.Del("Set-Cookie")
				// The gateway already wrote its own defensive headers; the reverse proxy adds the
				// upstream's on top, which would send each one twice ("nosniff, nosniff").
				for _, name := range gatewayOwnedHeaders {
					resp.Header.Del(name)
				}
				return nil
			},
			ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
				log.ErrorContext(r.Context(), "upstream unavailable", slog.String("upstream", target.Host), slog.String("error", err.Error()))
				httpx.WriteProblem(w, r, http.StatusBadGateway, "Bad Gateway", "The service is unavailable; try again shortly.")
			},
		}
	}
	return p
}

// Handler must run after auth.RequireSession.
func (p *Proxy) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, sess := auth.FromContext(r.Context())
		res, err := p.limiter.Allow(r.Context(), "user:"+sess.Subject, p.opts.LimitPerMin, time.Minute)
		if err != nil {
			p.log.ErrorContext(r.Context(), "rate limiter unavailable", slog.String("error", err.Error()))
			httpx.WriteProblem(w, r, http.StatusServiceUnavailable, "Service Unavailable", "Try again shortly.")
			return
		}
		httpx.SetRateLimitHeaders(w, res)
		if !res.Allowed {
			httpx.TooManyRequests(w, r, res)
			return
		}

		rp := p.match(r.URL.Path)
		if rp == nil {
			httpx.WriteProblem(w, r, http.StatusNotFound, "Not Found", "No route matches this request.")
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, MaxBodyBytes)
		if r.Method == http.MethodGet && p.isStream(r.URL.Path) {
			// The reverse proxy flushes text/event-stream responses as they arrive; the
			// deadline is what would otherwise end them.
			if err := http.NewResponseController(w).SetWriteDeadline(time.Now().Add(StreamMaxDuration)); err != nil {
				p.log.ErrorContext(r.Context(), "stream deadline not settable", slog.String("error", err.Error()))
				httpx.WriteProblem(w, r, http.StatusInternalServerError, "Internal Server Error", "Streaming is unavailable.")
				return
			}
		}
		rp.ServeHTTP(w, r)
	})
}

func (p *Proxy) isStream(path string) bool {
	for _, s := range p.opts.Streams {
		if path == s {
			return true
		}
	}
	return false
}

func (p *Proxy) match(path string) *httputil.ReverseProxy {
	// Clean paths only: no traversal or encoded tricks reach the services.
	if strings.Contains(path, "..") || strings.Contains(path, "//") {
		return nil
	}
	best := ""
	for prefix := range p.proxies {
		if (path == prefix || strings.HasPrefix(path, prefix+"/")) && len(prefix) > len(best) {
			best = prefix
		}
	}
	if best == "" {
		return nil
	}
	return p.proxies[best]
}
