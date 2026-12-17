// Package auth implements the gateway's backend-for-frontend login: the OIDC code flow with
// PKCE, server-side sessions behind an httpOnly cookie, CSRF protection, and silent token
// refresh. Tokens never reach the browser.
package auth

import (
	"context"
	"crypto/subtle"
	"errors"
	"hash/fnv"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/httpx"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/oidc"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/ratelimit"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/session"
)

// CSRFHeader must echo the session's CSRF token on every state-changing request.
const CSRFHeader = "X-CSRF-Token"

const (
	loginTTL      = 10 * time.Minute
	refreshMargin = 30 * time.Second
	// How long a request whose refresh was refused waits for another gateway replica that won
	// the same refresh to save the new tokens: refreshRaceChecks looks, refreshRaceWait apart.
	refreshRaceChecks  = 5
	refreshRaceWait    = 100 * time.Millisecond
	refreshLockStripes = 64
)

// Provider is the part of the OIDC client the handlers use.
type Provider interface {
	AuthCodeURL(state, nonce, codeVerifier string) string
	EndSessionURL(idToken, postLogoutRedirect string) string
	Exchange(ctx context.Context, code, codeVerifier string) (*oidc.Tokens, error)
	Refresh(ctx context.Context, refreshToken string) (*oidc.Tokens, error)
	VerifyLogin(ctx context.Context, t *oidc.Tokens, nonce string) (*oidc.Identity, error)
	VerifyAccess(ctx context.Context, raw string) ([]string, string, error)
}

// Options configure the handlers.
type Options struct {
	AppBaseURL         string
	IdleTTL            time.Duration
	TrustProxyHeaders  bool
	AuthLimitPerMin    int // login and callback, per client IP
	SessionLimitPerMin int // session probe and logout, per client IP
}

// Handlers serve /auth/* and provide the session middleware for /v1/*.
type Handlers struct {
	store    *session.Store
	provider Provider
	limiter  ratelimit.Limiter
	opts     Options
	log      *slog.Logger
	now      func() time.Time
	// refreshLocks serialise token refreshes per session within this replica (striped by
	// session id, so the set stays fixed in size).
	refreshLocks [refreshLockStripes]sync.Mutex
}

// New wires the handlers.
func New(store *session.Store, provider Provider, limiter ratelimit.Limiter, opts Options, log *slog.Logger) *Handlers {
	return &Handlers{store: store, provider: provider, limiter: limiter, opts: opts, log: log, now: time.Now}
}

// Register mounts the /auth routes.
func (h *Handlers) Register(mux *http.ServeMux) {
	mux.Handle("GET /auth/login", h.limitByIP("auth", h.opts.AuthLimitPerMin, http.HandlerFunc(h.login)))
	mux.Handle("GET /auth/callback", h.limitByIP("auth", h.opts.AuthLimitPerMin, http.HandlerFunc(h.callback)))
	mux.Handle("GET /auth/session", h.limitByIP("session", h.opts.SessionLimitPerMin, http.HandlerFunc(h.sessionInfo)))
	mux.Handle("POST /auth/logout", h.limitByIP("session", h.opts.SessionLimitPerMin, h.RequireSession(http.HandlerFunc(h.logout))))
}

// Cookie names carry the __Host- prefix: the browser then insists on Secure, Path=/ and no
// Domain, so no subdomain can set or read them. Browsers treat http://localhost as secure, so
// this works in local development too.
const (
	SessionCookie = "__Host-pb_session"
	LoginCookie   = "__Host-pb_login"
)

// setSessionCookie sets (maxAge 0 = browser session) or clears (maxAge < 0) the session cookie.
// Strict: it is never sent on cross-site requests.
func (h *Handlers) setSessionCookie(w http.ResponseWriter, value string, maxAge int) {
	http.SetCookie(w, &http.Cookie{
		Name: SessionCookie, Value: value, Path: "/", MaxAge: maxAge,
		HttpOnly: true, Secure: true, SameSite: http.SameSiteStrictMode,
	})
}

// setLoginCookie binds an in-flight login to this browser. Lax, so it survives the top-level
// redirect back from the identity provider.
func (h *Handlers) setLoginCookie(w http.ResponseWriter, value string, maxAge int) {
	http.SetCookie(w, &http.Cookie{
		Name: LoginCookie, Value: value, Path: "/", MaxAge: maxAge,
		HttpOnly: true, Secure: true, SameSite: http.SameSiteLaxMode,
	})
}

// login starts the code flow. The state is bound to this browser by a short-lived cookie, which
// stops an attacker from completing their own login in a victim's browser (login CSRF).
func (h *Handlers) login(w http.ResponseWriter, r *http.Request) {
	state, err1 := session.RandomToken(32)
	nonce, err2 := session.RandomToken(32)
	verifier, err3 := session.RandomToken(48)
	if err := errors.Join(err1, err2, err3); err != nil {
		h.fail(w, r, err)
		return
	}
	pending := session.PendingLogin{CodeVerifier: verifier, Nonce: nonce, ReturnTo: safeReturnTo(r.URL.Query().Get("returnTo"))}
	if err := h.store.PutLogin(r.Context(), state, pending, loginTTL); err != nil {
		h.fail(w, r, err)
		return
	}
	h.setLoginCookie(w, state, int(loginTTL.Seconds()))
	http.Redirect(w, r, h.provider.AuthCodeURL(state, nonce, verifier), http.StatusFound)
}

func (h *Handlers) callback(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	h.setLoginCookie(w, "", -1)

	if q.Get("error") != "" {
		h.log.InfoContext(r.Context(), "login cancelled or refused by the identity provider", slog.String("error", q.Get("error")))
		http.Redirect(w, r, h.opts.AppBaseURL+"/?login=failed", http.StatusFound)
		return
	}
	state, code := q.Get("state"), q.Get("code")
	cookie, err := r.Cookie(LoginCookie)
	if state == "" || code == "" || err != nil || subtle.ConstantTimeCompare([]byte(cookie.Value), []byte(state)) != 1 {
		httpx.WriteProblem(w, r, http.StatusBadRequest, "Bad Request", "The login request is invalid or has expired.")
		return
	}
	pending, err := h.store.TakeLogin(r.Context(), state)
	if err != nil {
		httpx.WriteProblem(w, r, http.StatusBadRequest, "Bad Request", "The login request is invalid or has expired.")
		return
	}

	tokens, err := h.provider.Exchange(r.Context(), code, pending.CodeVerifier)
	if err != nil {
		h.rejectLogin(w, r, err)
		return
	}
	identity, err := h.provider.VerifyLogin(r.Context(), tokens, pending.Nonce)
	if err != nil {
		h.rejectLogin(w, r, err)
		return
	}

	id, err1 := session.NewID()
	csrf, err2 := session.RandomToken(32)
	if err := errors.Join(err1, err2); err != nil {
		h.fail(w, r, err)
		return
	}
	now := h.now()
	sess := &session.Session{
		Subject: identity.Subject, Email: identity.Email, Name: identity.Name, Roles: identity.Roles,
		AccessToken: tokens.AccessToken, RefreshToken: tokens.RefreshToken, IDToken: tokens.IDToken,
		AccessExpiresAt: oidc.ExpiresAt(tokens, now), CSRFToken: csrf, CreatedAt: now,
	}
	if err := h.store.Save(r.Context(), id, sess, h.opts.IdleTTL); err != nil {
		h.fail(w, r, err)
		return
	}
	// A new id at every login prevents session fixation.
	h.setSessionCookie(w, id, 0)
	h.log.InfoContext(r.Context(), "login", slog.String("subject", identity.Subject))
	// ReturnTo was reduced to a same-origin path by safeReturnTo, and appURL keeps the configured
	// scheme and host, so the target can never leave the app.
	// nosemgrep: go.lang.security.injection.open-redirect.open-redirect
	http.Redirect(w, r, h.appURL(pending.ReturnTo), http.StatusFound)
}

func (h *Handlers) rejectLogin(w http.ResponseWriter, r *http.Request, err error) {
	if errors.Is(err, oidc.ErrTokenRejected) {
		h.log.WarnContext(r.Context(), "login rejected", slog.String("reason", err.Error()))
		httpx.WriteProblem(w, r, http.StatusUnauthorized, "Unauthorized", "Login could not be completed.")
		return
	}
	h.log.ErrorContext(r.Context(), "identity provider unavailable", slog.String("error", err.Error()))
	httpx.WriteProblem(w, r, http.StatusBadGateway, "Bad Gateway", "The identity provider is unavailable.")
}

type sessionView struct {
	Authenticated bool      `json:"authenticated"`
	User          *userView `json:"user,omitempty"`
	CSRFToken     string    `json:"csrfToken,omitempty"`
}

type userView struct {
	Subject string   `json:"subject"`
	Email   string   `json:"email,omitempty"`
	Name    string   `json:"name,omitempty"`
	Roles   []string `json:"roles"`
}

// sessionInfo tells the web app who is signed in and hands it the CSRF token.
func (h *Handlers) sessionInfo(w http.ResponseWriter, r *http.Request) {
	id, sess, err := h.current(r)
	if err != nil {
		httpx.WriteJSON(w, http.StatusOK, sessionView{Authenticated: false})
		return
	}
	_ = h.store.Touch(r.Context(), id, h.opts.IdleTTL)
	roles := sess.Roles
	if roles == nil {
		roles = []string{}
	}
	httpx.WriteJSON(w, http.StatusOK, sessionView{
		Authenticated: true,
		User:          &userView{Subject: sess.Subject, Email: sess.Email, Name: sess.Name, Roles: roles},
		CSRFToken:     sess.CSRFToken,
	})
}

func (h *Handlers) logout(w http.ResponseWriter, r *http.Request) {
	id, sess := FromContext(r.Context())
	if err := h.store.Delete(r.Context(), id); err != nil {
		h.fail(w, r, err)
		return
	}
	h.setSessionCookie(w, "", -1)
	httpx.WriteJSON(w, http.StatusOK, map[string]string{
		"logoutUrl": h.provider.EndSessionURL(sess.IDToken, h.opts.AppBaseURL+"/"),
	})
}

type ctxKey struct{}

type ctxValue struct {
	id   string
	sess *session.Session
}

// WithSession attaches a session to a context, as RequireSession does.
func WithSession(ctx context.Context, id string, sess *session.Session) context.Context {
	return context.WithValue(ctx, ctxKey{}, ctxValue{id: id, sess: sess})
}

// FromContext returns the session the middleware attached.
func FromContext(ctx context.Context) (string, *session.Session) {
	v, _ := ctx.Value(ctxKey{}).(ctxValue)
	return v.id, v.sess
}

// RequireSession rejects requests without a valid session, enforces CSRF on state-changing
// methods, refreshes the access token shortly before it expires, and slides the idle timeout.
func (h *Handlers) RequireSession(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		id, sess, err := h.current(r)
		if err != nil {
			httpx.WriteProblem(w, r, http.StatusUnauthorized, "Unauthorized", "Sign in to continue.")
			return
		}
		if !safeMethod(r.Method) {
			got := r.Header.Get(CSRFHeader)
			if got == "" || subtle.ConstantTimeCompare([]byte(got), []byte(sess.CSRFToken)) != 1 {
				httpx.WriteProblem(w, r, http.StatusForbidden, "Forbidden", "Missing or invalid CSRF token.")
				return
			}
		}
		if h.needsRefresh(sess) {
			if sess, err = h.refreshShared(r.Context(), id); err != nil {
				if errors.Is(err, oidc.ErrTokenRejected) {
					_ = h.store.Delete(r.Context(), id)
					httpx.WriteProblem(w, r, http.StatusUnauthorized, "Unauthorized", "Your session has ended; sign in again.")
					return
				}
				h.log.ErrorContext(r.Context(), "token refresh failed", slog.String("error", err.Error()))
				httpx.WriteProblem(w, r, http.StatusBadGateway, "Bad Gateway", "The identity provider is unavailable.")
				return
			}
		} else {
			_ = h.store.Touch(r.Context(), id, h.opts.IdleTTL)
		}
		next.ServeHTTP(w, r.WithContext(WithSession(r.Context(), id, sess)))
	})
}

func (h *Handlers) needsRefresh(sess *session.Session) bool {
	return h.now().Add(refreshMargin).After(sess.AccessExpiresAt)
}

// refreshShared refreshes a session's tokens so that concurrent requests on one session share a
// single refresh. The identity provider rotates refresh tokens and refuses one that was already
// used, so two requests that each refreshed with the same token would end the customer's
// session: a browser loading a page fires several API calls at once, and every one of them
// refreshes once the access token is near expiry.
//
// Within a replica, a lock per session makes the later requests wait, reload the session and
// find it already refreshed. Across replicas the loser's refresh is refused; before it treats that
// as a revoked session, it reloads the session and takes the winner's tokens if they changed.
func (h *Handlers) refreshShared(ctx context.Context, id string) (*session.Session, error) {
	mu := h.refreshLock(id)
	mu.Lock()
	defer mu.Unlock()

	latest, err := h.store.Load(ctx, id)
	if err != nil {
		if errors.Is(err, session.ErrNotFound) {
			return nil, oidc.ErrTokenRejected // signed out meanwhile
		}
		return nil, err
	}
	if !h.needsRefresh(latest) {
		return latest, nil
	}
	used := latest.RefreshToken
	err = h.refresh(ctx, id, latest)
	if err == nil || !errors.Is(err, oidc.ErrTokenRejected) {
		return latest, err
	}
	for range refreshRaceChecks {
		if again, lerr := h.store.Load(ctx, id); lerr == nil && again.RefreshToken != used {
			return again, nil
		}
		select {
		case <-ctx.Done():
			return nil, err
		case <-time.After(refreshRaceWait):
		}
	}
	return nil, err
}

func (h *Handlers) refreshLock(id string) *sync.Mutex {
	f := fnv.New32a()
	_, _ = f.Write([]byte(id))
	return &h.refreshLocks[f.Sum32()%refreshLockStripes]
}

func (h *Handlers) refresh(ctx context.Context, id string, sess *session.Session) error {
	if sess.RefreshToken == "" {
		return oidc.ErrTokenRejected
	}
	tokens, err := h.provider.Refresh(ctx, sess.RefreshToken)
	if err != nil {
		return err
	}
	roles, sub, err := h.provider.VerifyAccess(ctx, tokens.AccessToken)
	if err != nil {
		return err
	}
	if sub != sess.Subject {
		return oidc.ErrTokenRejected
	}
	sess.AccessToken, sess.Roles = tokens.AccessToken, roles
	sess.AccessExpiresAt = oidc.ExpiresAt(tokens, h.now())
	if tokens.RefreshToken != "" {
		sess.RefreshToken = tokens.RefreshToken
	}
	if tokens.IDToken != "" {
		sess.IDToken = tokens.IDToken
	}
	return h.store.Save(ctx, id, sess, h.opts.IdleTTL)
}

func (h *Handlers) current(r *http.Request) (string, *session.Session, error) {
	c, err := r.Cookie(SessionCookie)
	if err != nil || c.Value == "" || len(c.Value) > 128 {
		return "", nil, session.ErrNotFound
	}
	sess, err := h.store.Load(r.Context(), c.Value)
	if err != nil {
		return "", nil, err
	}
	return c.Value, sess, nil
}

func (h *Handlers) limitByIP(prefix string, limit int, next http.Handler) http.Handler {
	if limit <= 0 {
		limit = 60
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		res, err := h.limiter.Allow(r.Context(), prefix+":"+httpx.ClientIP(r, h.opts.TrustProxyHeaders), limit, time.Minute)
		if err != nil {
			h.fail(w, r, err)
			return
		}
		httpx.SetRateLimitHeaders(w, res)
		if !res.Allowed {
			httpx.TooManyRequests(w, r, res)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (h *Handlers) fail(w http.ResponseWriter, r *http.Request, err error) {
	h.log.ErrorContext(r.Context(), "auth handler failed", slog.String("error", err.Error()))
	httpx.WriteProblem(w, r, http.StatusServiceUnavailable, "Service Unavailable", "Try again shortly.")
}

// appURL resolves a same-origin path against the configured app origin.
func (h *Handlers) appURL(path string) string {
	base, err := url.Parse(h.opts.AppBaseURL + "/")
	if err != nil {
		return "/"
	}
	ref, err := url.Parse(path)
	if err != nil || ref.Scheme != "" || ref.Host != "" || ref.User != nil {
		return base.String()
	}
	return base.ResolveReference(ref).String()
}

func safeMethod(m string) bool {
	return m == http.MethodGet || m == http.MethodHead || m == http.MethodOptions
}

// safeReturnTo accepts only same-origin relative paths, which blocks open redirects.
func safeReturnTo(raw string) string {
	if raw == "" || len(raw) > 200 || !strings.HasPrefix(raw, "/") ||
		strings.HasPrefix(raw, "//") || strings.ContainsAny(raw, "\\\r\n\t") {
		return "/"
	}
	return raw
}
