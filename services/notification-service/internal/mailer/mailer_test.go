package mailer

import (
	"bufio"
	"context"
	"errors"
	"io"
	"log/slog"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/contacts"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/store"
)

type fakeQueue struct {
	due    []store.PendingEmail
	sent   []string
	failed map[string]bool // id -> giveUp
	err    error
}

func (q *fakeQueue) ClaimDueEmails(context.Context, time.Time, time.Duration, int) ([]store.PendingEmail, error) {
	return q.due, q.err
}
func (q *fakeQueue) MarkSent(_ context.Context, id string) error {
	q.sent = append(q.sent, id)
	return nil
}
func (q *fakeQueue) MarkAttemptFailed(_ context.Context, id, _ string, _ time.Time, giveUp bool) error {
	q.failed[id] = giveUp
	return nil
}

type fakeDirectory map[string]contacts.Contact

func (d fakeDirectory) Lookup(_ context.Context, id string) (contacts.Contact, error) {
	switch id {
	case "down":
		return contacts.Contact{}, errors.New("customer-service down")
	case "gone":
		return contacts.Contact{}, contacts.ErrNotFound
	}
	return d[id], nil
}

type fakeSender struct{ to, subject, body []string }

func (s *fakeSender) Send(_ context.Context, to, subject, body string) error {
	s.to, s.subject, s.body = append(s.to, to), append(s.subject, subject), append(s.body, body)
	return nil
}

func pending(id, customer string, attempts int) store.PendingEmail {
	return store.PendingEmail{Notification: notify.Notification{ID: id, CustomerID: customer, Title: "Transfer sent", Body: "You sent 20.00 TRY."}, Attempts: attempts}
}

func TestRunOnceSendsBacksOffAndGivesUp(t *testing.T) {
	q := &fakeQueue{failed: map[string]bool{}, due: []store.PendingEmail{
		pending("ok", "ada", 0), pending("retry", "down", 0), pending("last", "down", MaxAttempts-1),
		pending("gone", "gone", 0), pending("noaddr", "silent", 0),
	}}
	sender := &fakeSender{}
	d := &Dispatcher{Queue: q, Sender: sender, BatchSize: 10, Now: time.Now, Logger: slog.New(slog.NewTextHandler(io.Discard, nil)),
		Contacts: fakeDirectory{"ada": {DisplayName: "Ada", Email: "ada@example.com"}, "silent": {DisplayName: "S"}}}

	sent, err := d.RunOnce(context.Background())
	if err != nil || sent != 1 || len(q.sent) != 1 || q.sent[0] != "ok" {
		t.Fatalf("sent=%d err=%v marked=%v", sent, err, q.sent)
	}
	if sender.to[0] != "ada@example.com" || !strings.Contains(sender.body[0], "Hello Ada") {
		t.Fatalf("unexpected mail %v %v", sender.to, sender.body)
	}
	want := map[string]bool{"retry": false, "last": true, "gone": true, "noaddr": true}
	for id, giveUp := range want {
		if got, ok := q.failed[id]; !ok || got != giveUp {
			t.Fatalf("%s: giveUp=%v recorded=%v", id, giveUp, q.failed)
		}
	}
	q.err = errors.New("db down")
	if _, err := d.RunOnce(context.Background()); err == nil {
		t.Fatal("claim errors must surface")
	}
}

func TestBackoffDoubles(t *testing.T) {
	if Backoff(0) != 30*time.Second || Backoff(1) != 30*time.Second || Backoff(3) != 2*time.Minute {
		t.Fatalf("unexpected backoff %v %v", Backoff(1), Backoff(3))
	}
}

func TestRunStopsWithTheContext(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	q := &fakeQueue{failed: map[string]bool{}, err: errors.New("db down")}
	d := &Dispatcher{Queue: q, Now: time.Now, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}
	done := make(chan struct{})
	go func() { d.Run(ctx, 5*time.Millisecond); close(done) }()
	time.Sleep(20 * time.Millisecond)
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("Run did not stop")
	}
}

// A minimal SMTP server: enough of RFC 5321 for net/smtp.SendMail.
func TestSMTPSenderWritesASafeMessage(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	received := make(chan string, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		r := bufio.NewReader(conn)
		reply := func(s string) { _, _ = conn.Write([]byte(s + "\r\n")) }
		reply("220 test")
		var data strings.Builder
		inData := false
		for {
			line, err := r.ReadString('\n')
			if err != nil {
				return
			}
			if inData {
				if line == ".\r\n" {
					inData = false
					received <- data.String()
					reply("250 ok")
					continue
				}
				data.WriteString(line)
				continue
			}
			switch cmd := strings.ToUpper(strings.TrimSpace(line)); {
			case strings.HasPrefix(cmd, "EHLO"), strings.HasPrefix(cmd, "HELO"):
				reply("250 test")
			case cmd == "DATA":
				inData = true
				reply("354 go")
			case cmd == "QUIT":
				reply("221 bye")
				return
			default:
				reply("250 ok")
			}
		}
	}()

	s := SMTPSender{Addr: ln.Addr().String(), From: "bank@polyglot.test"}
	if err := s.Send(context.Background(), "ada@example.com", "Hi\r\nBcc: evil@example.com", "line one\nline two"); err != nil {
		t.Fatal(err)
	}
	msg := <-received
	if !strings.Contains(msg, "Subject: HiBcc: evil@example.com\r\n") || strings.Contains(msg, "\r\nBcc:") {
		t.Fatalf("header injection not prevented:\n%s", msg)
	}
	if !strings.Contains(msg, "line one\r\nline two") {
		t.Fatalf("body not CRLF-encoded:\n%s", msg)
	}
}
