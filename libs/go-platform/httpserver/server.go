// Package httpserver is the HTTP server every Polyglot Bank Go service runs: health and
// readiness probes, build info, security headers, request ids, OpenTelemetry server spans and
// metrics, structured access logs with trace ids, RFC 9457 problems, and graceful shutdown.
package httpserver

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"log/slog"
	"net/http"
	"regexp"
	"strings"
	"sync/atomic"
	"time"

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/telemetry"
)

// RequestIDHeader carries the correlation id end to end.
const RequestIDHeader = "X-Request-Id"

var validRequestID = regexp.MustCompile(`^[A-Za-z0-9\-]{8,64}$`)

// Info describes the running build, returned by the info endpoint.
type Info struct {
	Service string `json:"service"`
	Version string `json:"version"`
}

// Options plug feature routes and readiness checks into the server.
type Options struct {
	// Routes registers feature handlers (auth, proxy) on the shared mux.
	Routes func(mux *http.ServeMux)
	// Ready reports whether dependencies (Valkey) can serve traffic.
	Ready func(ctx context.Context) error
	// PublicEndpoint marks a server that the internet reaches directly (the edge gateway). Its
	// server spans start a new trace and only link to a caller's trace context, and the caller's
	// baggage is dropped, so a client cannot choose trace ids, force sampling or plant baggage
	// inside the bank.
	PublicEndpoint bool
}

// Server owns the handler tree and the readiness flag.
type Server struct {
	info   Info
	logger *slog.Logger
	opts   Options
	ready  atomic.Bool
}

// New returns a server that starts in the not-ready state.
func New(info Info, logger *slog.Logger, opts Options) *Server {
	return &Server{info: info, logger: logger, opts: opts}
}

// SetReady flips readiness; the orchestrator stops routing traffic while it is false.
func (s *Server) SetReady(ready bool) { s.ready.Store(ready) }

// Handler returns the full middleware chain around the route table.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health/live", s.live)
	mux.HandleFunc("GET /health/ready", s.readyz)
	mux.HandleFunc("GET /info", s.infoHandler)
	if s.opts.Routes != nil {
		s.opts.Routes(mux)
	}
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		WriteProblem(w, r, http.StatusNotFound, "Not Found", "No route matches this request.")
	})

	// The OpenTelemetry handler is outermost so the access log can carry the trace id; the route
	// middleware sits right around the mux, where the matched pattern becomes the span name and
	// the http.route attribute of the request-duration metric.
	inner := s.requestID(s.accessLog(securityHeaders(otelhttp.RouteMiddleware(mux))))
	opts := []otelhttp.Option{
		otelhttp.WithRouteTracking(),
		otelhttp.WithSpanNameFormatter(spanName),
		otelhttp.WithFilter(traced),
	}
	if !s.opts.PublicEndpoint {
		return otelhttp.NewHandler(inner, "http.server", opts...)
	}
	opts = append(opts, otelhttp.WithPublicEndpointFn(func(*http.Request) bool { return true }))
	return withoutClientBaggage(otelhttp.NewHandler(inner, "http.server", opts...))
}

// withoutClientBaggage drops the W3C baggage header before the OpenTelemetry handler reads it.
// A public endpoint starts a new trace, but the handler still extracts the client's baggage into
// the request context, and an instrumented client transport would then send it on to internal
// services: deleting the header on the outgoing request is not enough on its own.
func withoutClientBaggage(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if _, ok := r.Header["Baggage"]; ok {
			r = r.Clone(r.Context())
			r.Header.Del("Baggage")
		}
		next.ServeHTTP(w, r)
	})
}

// spanName names server spans after the matched route ("GET /auth/login"), never the raw path,
// so span names and metric labels stay low-cardinality.
func spanName(_ string, r *http.Request) string {
	if r.Pattern != "" {
		if strings.Contains(r.Pattern, " ") {
			return r.Pattern
		}
		return r.Method + " " + r.Pattern
	}
	return r.Method
}

// traced leaves probes and build info out of traces and metrics: they are polled constantly and
// say nothing about user traffic.
func traced(r *http.Request) bool {
	return !strings.HasPrefix(r.URL.Path, "/health/") && r.URL.Path != "/info"
}

func (s *Server) live(w http.ResponseWriter, _ *http.Request) {
	WriteJSON(w, http.StatusOK, map[string]string{"status": "UP"})
}

func (s *Server) readyz(w http.ResponseWriter, r *http.Request) {
	if !s.ready.Load() {
		WriteJSON(w, http.StatusServiceUnavailable, map[string]string{"status": "DOWN"})
		return
	}
	if s.opts.Ready != nil {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		if err := s.opts.Ready(ctx); err != nil {
			s.logger.WarnContext(r.Context(), "not ready", slog.String("error", err.Error()))
			WriteJSON(w, http.StatusServiceUnavailable, map[string]string{"status": "DOWN"})
			return
		}
	}
	WriteJSON(w, http.StatusOK, map[string]string{"status": "UP"})
}

func (s *Server) infoHandler(w http.ResponseWriter, _ *http.Request) {
	WriteJSON(w, http.StatusOK, s.info)
}

// securityHeaders applies defensive headers to every response, API and error alike.
func securityHeaders(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("Strict-Transport-Security", "max-age=63072000; includeSubDomains; preload")
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("X-Frame-Options", "DENY")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
		h.Set("Cache-Control", "no-store")
		h.Set("Cross-Origin-Opener-Policy", "same-origin")
		h.Set("Cross-Origin-Resource-Policy", "same-origin")
		h.Set("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
		next.ServeHTTP(w, r)
	})
}

// requestID keeps a well-formed incoming id or mints a new one, and echoes it back.
func (s *Server) requestID(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		id := r.Header.Get(RequestIDHeader)
		if !validRequestID.MatchString(id) {
			id = newRequestID()
			r.Header.Set(RequestIDHeader, id)
		}
		w.Header().Set(RequestIDHeader, id)
		next.ServeHTTP(w, r)
	})
}

type statusRecorder struct {
	http.ResponseWriter
	status int
}

func (r *statusRecorder) WriteHeader(code int) {
	r.status = code
	r.ResponseWriter.WriteHeader(code)
}

// Unwrap lets http.ResponseController reach the underlying writer (flushing, deadlines).
func (r *statusRecorder) Unwrap() http.ResponseWriter { return r.ResponseWriter }

// accessLog writes one structured line per request; it never logs bodies, queries or tokens.
func (s *Server) accessLog(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(rec, r)
		attrs := []slog.Attr{
			slog.String("method", r.Method),
			slog.String("path", logSafe(r.URL.Path)),
			slog.Int("status", rec.status),
			slog.Duration("duration", time.Since(start)),
			slog.String("request_id", logSafe(r.Header.Get(RequestIDHeader))),
		}
		if traceID, spanID := telemetry.TraceIDs(r.Context()); traceID != "" {
			attrs = append(attrs, slog.String("trace_id", traceID), slog.String("span_id", spanID))
		}
		s.logger.LogAttrs(r.Context(), slog.LevelInfo, "http_request", attrs...)
	})
}

// logSafe drops line breaks from a client-supplied value before it is logged, so no request can
// forge a log line whatever handler formats the record.
func logSafe(value string) string {
	return strings.NewReplacer("\n", "", "\r", "").Replace(value)
}

func newRequestID() string {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		return "0000000000000000"
	}
	return hex.EncodeToString(b)
}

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
