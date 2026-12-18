package store

import (
	"context"
	"crypto/rand"
	"database/sql"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/push"
)

// These tests need a PostgreSQL database: NOTIFICATION_TEST_DSN points at an empty one (CI
// starts a service container). Each test works in its own schema.
func open(t *testing.T) *Postgres {
	t.Helper()
	dsn := os.Getenv("NOTIFICATION_TEST_DSN")
	if dsn == "" {
		t.Skip("NOTIFICATION_TEST_DSN not set")
	}
	ctx := context.Background()
	admin, err := sql.Open("postgres", dsn)
	if err != nil {
		t.Fatal(err)
	}
	schema := fmt.Sprintf("t_%d", time.Now().UnixNano())
	if _, err := admin.ExecContext(ctx, "CREATE SCHEMA "+schema); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_, _ = admin.ExecContext(ctx, "DROP SCHEMA "+schema+" CASCADE")
		_ = admin.Close()
	})
	p, err := Open(ctx, dsn+"&search_path="+schema)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = p.Close() })
	if err := p.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	if err := p.Migrate(ctx); err != nil { // idempotent
		t.Fatal(err)
	}
	return p
}

func uuid() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}

func TestEventsApplyOnceAndRollBackOnError(t *testing.T) {
	p := open(t)
	ctx := context.Background()
	customer, transfer := uuid(), uuid()

	applied, err := p.Process(ctx, "e1", "payment.events", "TransferInitiated", func(tx notify.Tx) error {
		return tx.SaveTransfer(ctx, notify.Transfer{TransferID: transfer, CustomerID: customer, Amount: "20.00", Currency: "TRY", DestinationLast: "0002"})
	})
	if err != nil || !applied {
		t.Fatalf("applied=%v err=%v", applied, err)
	}
	again, err := p.Process(ctx, "e1", "payment.events", "TransferInitiated", func(notify.Tx) error {
		t.Fatal("a seen event must not run again")
		return nil
	})
	if err != nil || again {
		t.Fatalf("again=%v err=%v", again, err)
	}

	boom := errors.New("boom")
	_, err = p.Process(ctx, "e2", "payment.events", "TransferStateChanged", func(tx notify.Tx) error {
		if err := tx.AddNotification(ctx, notify.Notification{ID: uuid(), CustomerID: customer, Kind: "K", Title: "T", Body: "B", CreatedAt: time.Now()}); err != nil {
			return err
		}
		return boom
	})
	if !errors.Is(err, boom) {
		t.Fatalf("want boom, got %v", err)
	}
	if list, _ := p.List(ctx, customer, 10); len(list) != 0 {
		t.Fatal("a failed event must leave nothing behind")
	}

	_, err = p.Process(ctx, "e2", "payment.events", "TransferStateChanged", func(tx notify.Tx) error {
		tr, found, err := tx.FindTransfer(ctx, transfer)
		if err != nil || !found || tr.DestinationLast != "0002" {
			return fmt.Errorf("transfer %+v found=%v: %w", tr, found, err)
		}
		if _, found, _ := tx.FindTransfer(ctx, uuid()); found {
			return errors.New("found a transfer that does not exist")
		}
		return tx.AddNotification(ctx, notify.Notification{ID: uuid(), CustomerID: customer, Kind: "TransferCompleted",
			Title: "Transfer sent", Body: "You sent 20.00 TRY.", TransferID: transfer, CreatedAt: time.Now()})
	})
	if err != nil {
		t.Fatal(err)
	}
	list, err := p.List(ctx, customer, 10)
	if err != nil || len(list) != 1 || list[0].TransferID != transfer || list[0].Title != "Transfer sent" {
		t.Fatalf("list %+v %v", list, err)
	}
	if err := p.Ping(ctx); err != nil {
		t.Fatal(err)
	}
}

func TestEmailLeasesAndDeliveryState(t *testing.T) {
	p := open(t)
	ctx := context.Background()
	customer := uuid()
	ids := []string{uuid(), uuid()}
	now := time.Now().UTC()
	for i, id := range ids {
		n := notify.Notification{ID: id, CustomerID: customer, Kind: "K", Title: "T", Body: "B", CreatedAt: now.Add(time.Duration(i) * time.Second)}
		if _, err := p.Process(ctx, "ev-"+id, "customer.events", "K", func(tx notify.Tx) error { return tx.AddNotification(ctx, n) }); err != nil {
			t.Fatal(err)
		}
	}
	later := now.Add(time.Minute)
	due, err := p.ClaimDueEmails(ctx, later, 2*time.Minute, 10)
	if err != nil || len(due) != 2 {
		t.Fatalf("due %d %v", len(due), err)
	}
	if leased, _ := p.ClaimDueEmails(ctx, later, 2*time.Minute, 10); len(leased) != 0 {
		t.Fatal("leased e-mails were claimed twice")
	}
	if err := p.MarkSent(ctx, ids[0]); err != nil {
		t.Fatal(err)
	}
	if err := p.MarkAttemptFailed(ctx, ids[1], strings.Repeat("x", 400), later, false); err != nil {
		t.Fatal(err)
	}
	if retry, _ := p.ClaimDueEmails(ctx, later.Add(time.Second), time.Minute, 10); len(retry) != 1 || retry[0].Attempts != 1 {
		t.Fatalf("the failed e-mail should be due again once: %+v", retry)
	}
	if err := p.MarkAttemptFailed(ctx, ids[1], "smtp down", later, true); err != nil {
		t.Fatal(err)
	}
	for id, want := range map[string]string{ids[0]: "SENT", ids[1]: "FAILED"} {
		if status, _, err := p.EmailStatus(ctx, id); err != nil || status != want {
			t.Fatalf("%s: %s %v", id, status, err)
		}
	}
}

func TestOpenFails(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if _, err := Open(ctx, "postgres://nobody@127.0.0.1:1/none?sslmode=disable&connect_timeout=1"); err == nil {
		t.Fatal("expected a connection error")
	}
}

func TestCommittedNotificationsAreAnnouncedAndRolledBackOnesAreNot(t *testing.T) {
	p := open(t)
	ctx := context.Background()
	listener, err := push.NewPQListener(os.Getenv("NOTIFICATION_TEST_DSN"), slog.New(slog.NewTextHandler(io.Discard, nil)))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })

	customer := uuid()
	rolledBack := notify.Notification{ID: uuid(), CustomerID: customer, Kind: "KycApproved", Title: "t", Body: "b", CreatedAt: time.Now()}
	_, err = p.Process(ctx, "evt-"+uuid(), "customer.events", "KycApproved", func(tx notify.Tx) error {
		if err := tx.AddNotification(ctx, rolledBack); err != nil {
			return err
		}
		return errors.New("handler failed after writing")
	})
	if err == nil {
		t.Fatal("expected the handler error")
	}
	kept := notify.Notification{ID: uuid(), CustomerID: customer, Kind: "KycApproved", Title: "Identity verified",
		Body: "b", TransferID: "", CreatedAt: time.Now()}
	if _, err := p.Process(ctx, "evt-"+uuid(), "customer.events", "KycApproved", func(tx notify.Tx) error {
		return tx.AddNotification(ctx, kept)
	}); err != nil {
		t.Fatal(err)
	}

	select {
	case n := <-listener.Notify:
		if n == nil || n.Extra != push.Payload(customer, kept.ID) {
			t.Fatalf("payload = %+v, want only the committed notification", n)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("no notification announced")
	}
	select {
	case n := <-listener.Notify:
		t.Fatalf("unexpected second announcement %+v", n)
	case <-time.After(200 * time.Millisecond):
	}

	got, found, err := p.Get(ctx, kept.ID)
	if err != nil || !found || got.CustomerID != customer || got.Title != "Identity verified" {
		t.Fatalf("Get = %+v %v %v", got, found, err)
	}
	if _, found, err := p.Get(ctx, rolledBack.ID); err != nil || found {
		t.Fatalf("rolled-back notification: found=%v err=%v", found, err)
	}
}
