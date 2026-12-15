// Package api serves GET /v1/notifications: the signed-in customer's latest notifications.
//
// The gateway relays the customer's access token. The service does not validate it itself: it
// asks customer-service for /v1/me with the same token (as the ledger does, ADR 0007), so only a
// token that customer-service accepts sees anything, and only its own customer's rows.
package api

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/httpserver"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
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
}

// Routes registers the API on mux.
func (h *Handler) Routes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/notifications", h.list)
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
	auth := r.Header.Get("Authorization")
	if !strings.HasPrefix(auth, "Bearer ") {
		httpserver.WriteProblem(w, r, http.StatusUnauthorized, "Unauthorized", "Sign in to see notifications.")
		return
	}
	customerID, err := h.Customers.CustomerID(r.Context(), auth)
	if errors.Is(err, ErrUnauthorized) {
		httpserver.WriteProblem(w, r, http.StatusUnauthorized, "Unauthorized", "Sign in to see notifications.")
		return
	}
	if err != nil {
		httpserver.WriteProblem(w, r, http.StatusServiceUnavailable, "Service Unavailable", "Notifications are unavailable; try again shortly.")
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
