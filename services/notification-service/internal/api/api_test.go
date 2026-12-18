package api

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/push"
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

func TestStreamAuthenticatesThenPushesTheCallersNotifications(t *testing.T) {
	hub := push.NewHub(1, 4)
	h := &Handler{Customers: customerService(t), Store: &fakeStore{}, Hub: hub, Stream: push.DefaultStreamOptions}
	mux := http.NewServeMux()
	h.Routes(mux)
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)

	get := func(auth string) *http.Response {
		req, _ := http.NewRequestWithContext(t.Context(), http.MethodGet, srv.URL+"/v1/notifications/stream", nil)
		req.Header.Set("Authorization", auth)
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = res.Body.Close() })
		return res
	}

	if res := get("Bearer bad"); res.StatusCode != http.StatusUnauthorized {
		t.Fatalf("rejected token: %d", res.StatusCode)
	}
	res := get("Bearer good")
	if res.StatusCode != http.StatusOK || res.Header.Get("Content-Type") != "text/event-stream" {
		t.Fatalf("stream: %d %s", res.StatusCode, res.Header.Get("Content-Type"))
	}
	reader := bufio.NewReader(res.Body)
	readUntil := func(prefix string) string {
		t.Helper()
		for {
			line, err := reader.ReadString('\n')
			if err != nil {
				t.Fatalf("reading the stream: %v", err)
			}
			if strings.HasPrefix(line, prefix) {
				return strings.TrimSpace(line)
			}
		}
	}
	if got := readUntil("event: "); got != "event: ready" {
		t.Fatalf("first event %q", got)
	}
	// The hub allows one stream per customer here; a second tab is refused, not queued.
	if second := get("Bearer good"); second.StatusCode != http.StatusTooManyRequests || second.Header.Get("Retry-After") == "" {
		t.Fatalf("second stream: %d", second.StatusCode)
	}
	hub.Publish(notify.Notification{ID: "n2", CustomerID: "someone-else"})
	hub.Publish(notify.Notification{ID: "n1", CustomerID: "c-1", Kind: "KycApproved", CreatedAt: time.Unix(1, 0)})
	if got := readUntil("id: "); got != "id: n1" {
		t.Fatalf("pushed %q, want only the caller's n1", got)
	}
}

func TestStreamWithoutAHubIsNotFound(t *testing.T) {
	h := &Handler{Customers: customerService(t), Store: &fakeStore{}}
	mux := http.NewServeMux()
	h.Routes(mux)
	req := httptest.NewRequest(http.MethodGet, "/v1/notifications/stream", nil)
	req.Header.Set("Authorization", "Bearer good")
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, req)
	if rec.Code != http.StatusNotFound {
		t.Fatalf("code %d", rec.Code)
	}
}
