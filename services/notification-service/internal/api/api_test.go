package api

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
)

type fakeStore struct {
	err       error
	gotLimit  int
	gotCustom string
}

func (f *fakeStore) List(_ context.Context, customerID string, limit int) ([]notify.Notification, error) {
	f.gotLimit, f.gotCustom = limit, customerID
	return []notify.Notification{{ID: "n1", Kind: "TransferCompleted", Title: "Transfer sent", Body: "You sent 20.00 TRY.", TransferID: "t1", CreatedAt: time.Unix(1, 0)}}, f.err
}

func customerService(t *testing.T) *CustomerService {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.Header.Get("Authorization") {
		case "Bearer good":
			_, _ = w.Write([]byte(`{"customerId":"c-1","kycStatus":"APPROVED"}`))
		case "Bearer bad":
			w.WriteHeader(http.StatusUnauthorized)
		case "Bearer empty":
			_, _ = w.Write([]byte(`{}`))
		default:
			w.WriteHeader(http.StatusBadGateway)
		}
	}))
	t.Cleanup(srv.Close)
	return &CustomerService{BaseURL: srv.URL, HTTP: srv.Client()}
}

func call(h *Handler, auth, query string) *httptest.ResponseRecorder {
	mux := http.NewServeMux()
	h.Routes(mux)
	req := httptest.NewRequest(http.MethodGet, "/v1/notifications"+query, nil)
	if auth != "" {
		req.Header.Set("Authorization", auth)
	}
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, req)
	return rec
}

func TestListsOnlyTheCallersNotifications(t *testing.T) {
	store := &fakeStore{}
	h := &Handler{Customers: customerService(t), Store: store}

	rec := call(h, "Bearer good", "?limit=5")
	if rec.Code != http.StatusOK || store.gotCustom != "c-1" || store.gotLimit != 5 {
		t.Fatalf("code=%d customer=%s limit=%d", rec.Code, store.gotCustom, store.gotLimit)
	}
	var body struct {
		Items []map[string]any `json:"items"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil || len(body.Items) != 1 || body.Items[0]["transferId"] != "t1" {
		t.Fatalf("body %s", rec.Body.String())
	}
	if rec.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("notifications must not be cached")
	}
}

func TestErrors(t *testing.T) {
	h := &Handler{Customers: customerService(t), Store: &fakeStore{}}
	cases := map[string]struct {
		auth, query string
		want        int
	}{
		"no token":         {"", "", http.StatusUnauthorized},
		"rejected token":   {"Bearer bad", "", http.StatusUnauthorized},
		"bad limit":        {"Bearer good", "?limit=500", http.StatusBadRequest},
		"customer down":    {"Bearer other", "", http.StatusServiceUnavailable},
		"no customer id":   {"Bearer empty", "", http.StatusServiceUnavailable},
		"not a bearer":     {"Basic x", "", http.StatusUnauthorized},
		"limit not number": {"Bearer good", "?limit=ten", http.StatusBadRequest},
	}
	for name, c := range cases {
		if rec := call(h, c.auth, c.query); rec.Code != c.want {
			t.Errorf("%s: got %d want %d", name, rec.Code, c.want)
		}
	}
	failing := &Handler{Customers: customerService(t), Store: &fakeStore{err: errors.New("db down")}}
	if rec := call(failing, "Bearer good", ""); rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("store failure: %d", rec.Code)
	}
	unreachable := &Handler{Customers: &CustomerService{BaseURL: "http://127.0.0.1:1", HTTP: http.DefaultClient}, Store: &fakeStore{}}
	if rec := call(unreachable, "Bearer good", ""); rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("unreachable: %d", rec.Code)
	}
}
