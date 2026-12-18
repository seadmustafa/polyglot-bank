// Package api serves GET /v1/notifications, the signed-in customer's latest notifications, and
// GET /v1/notifications/stream, which pushes new ones as server-sent events.
//
// The gateway relays the customer's access token. The service does not validate it itself: it
// asks customer-service for /v1/me with the same token (as the ledger does, ADR 0007), so only a
// token that customer-service accepts sees anything, and only its own customer's rows.
package api

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/httpserver"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/push"
)

// ErrUnauthorized means customer-service did not accept the token.
var ErrUnauthorized = errors.New("token not accepted")

// Customers resolves the caller's customer id from their bearer token.
type Customers interface {
	CustomerID(ctx context.Context, authorization string) (string, error)
}

// Lister reads notifications.
type Lister interface {
	List(ctx context.Context, customerID string, limit int) ([]notify.Notification, error)
}

// Handler is the HTTP API.
type Handler struct {
	Customers Customers
	Store     Lister
	// Hub and Stream serve the push stream; without a Hub the stream answers 404.
	Hub    *push.Hub
	Stream push.StreamOptions
	Logger *slog.Logger
}

// Routes registers the API on mux.
func (h *Handler) Routes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/notifications", h.list)
	mux.HandleFunc("GET /v1/notifications/stream", h.stream)
}

// customer resolves the caller or writes the problem and returns false.
func (h *Handler) customer(w http.ResponseWriter, r *http.Request) (string, bool) {
	auth := r.Header.Get("Authorization")
	if !strings.HasPrefix(auth, "Bearer ") {
		httpserver.WriteProblem(w, r, http.StatusUnauthorized, "Unauthorized", "Sign in to see notifications.")
		return "", false
	}
	customerID, err := h.Customers.CustomerID(r.Context(), auth)
	if errors.Is(err, ErrUnauthorized) {
		httpserver.WriteProblem(w, r, http.StatusUnauthorized, "Unauthorized", "Sign in to see notifications.")
		return "", false
	}
	if err != nil {
		httpserver.WriteProblem(w, r, http.StatusServiceUnavailable, "Service Unavailable", "Notifications are unavailable; try again shortly.")
		return "", false
	}
	return customerID, true
}

// stream pushes the caller's new notifications until the client leaves or the stream's
// lifetime ends; see package push for the event types.
func (h *Handler) stream(w http.ResponseWriter, r *http.Request) {
	if h.Hub == nil {
		httpserver.WriteProblem(w, r, http.StatusNotFound, "Not Found", "Push is not enabled.")
		return
	}
	customerID, ok := h.customer(w, r)
	if !ok {
		return
	}
	sub, err := h.Hub.Subscribe(customerID)
	if errors.Is(err, push.ErrTooManyStreams) {
		w.Header().Set("Retry-After", "30")
		httpserver.WriteProblem(w, r, http.StatusTooManyRequests, "Too Many Requests", "Too many open notification streams; close a tab and retry.")
		return
	}
	if err != nil {
		httpserver.WriteProblem(w, r, http.StatusServiceUnavailable, "Service Unavailable", "Notifications are unavailable; try again shortly.")
		return
	}
	defer sub.Close()
	if err := push.Serve(r.Context(), w, sub, h.Stream, time.Now); err != nil && h.Logger != nil {
		h.Logger.InfoContext(r.Context(), "notification stream ended", slog.String("reason", err.Error()))
	}
}

type item struct {
	NotificationID string    `json:"notificationId"`
	Kind           string    `json:"kind"`
	Title          string    `json:"title"`
	Body           string    `json:"body"`
	TransferID     string    `json:"transferId,omitempty"`
	CreatedAt      time.Time `json:"createdAt"`
}

func (h *Handler) list(w http.ResponseWriter, r *http.Request) {
	limit := 20
	if raw := r.URL.Query().Get("limit"); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil || n < 1 || n > 50 {
			httpserver.WriteProblem(w, r, http.StatusBadRequest, "Bad Request", "limit must be between 1 and 50.")
			return
		}
		limit = n
	}
	customerID, ok := h.customer(w, r)
	if !ok {
		return
	}
	list, err := h.Store.List(r.Context(), customerID, limit)
	if err != nil {
		httpserver.WriteProblem(w, r, http.StatusServiceUnavailable, "Service Unavailable", "Notifications are unavailable; try again shortly.")
		return
	}
	items := make([]item, 0, len(list))
	for _, n := range list {
		items = append(items, item{n.ID, n.Kind, n.Title, n.Body, n.TransferID, n.CreatedAt.UTC()})
	}
	w.Header().Set("Cache-Control", "no-store")
	httpserver.WriteJSON(w, http.StatusOK, map[string]any{"items": items})
}

// CustomerService resolves customer ids through customer-service's /v1/me.
type CustomerService struct {
	BaseURL string
	HTTP    *http.Client
}

// CustomerID implements Customers.
func (c *CustomerService) CustomerID(ctx context.Context, authorization string) (string, error) {
	// The URL is fixed configuration; only the caller's own token is forwarded (token relay).
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.BaseURL+"/v1/me", nil) // #nosec G704 -- fixed upstream URL from config, not request input
	if err != nil {
		return "", err
	}
	req.Header.Set("Authorization", authorization)
	req.Header.Set("Accept", "application/json")
	res, err := c.HTTP.Do(req) // #nosec G704 -- see above: fixed upstream URL
	if err != nil {
		return "", err
	}
	defer func() { _ = res.Body.Close() }()
	if res.StatusCode == http.StatusUnauthorized || res.StatusCode == http.StatusForbidden {
		return "", ErrUnauthorized
	}
	if res.StatusCode != http.StatusOK {
		return "", errors.New("customer-service answered " + strconv.Itoa(res.StatusCode))
	}
	var me struct {
		CustomerID string `json:"customerId"`
	}
	if err := json.NewDecoder(res.Body).Decode(&me); err != nil || me.CustomerID == "" {
		return "", errors.New("customer-service returned no customer id")
	}
	return me.CustomerID, nil
}
