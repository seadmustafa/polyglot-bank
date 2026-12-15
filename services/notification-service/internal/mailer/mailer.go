// Package mailer delivers the e-mail side of notifications. Rows are leased one batch at a time,
// sent over SMTP and marked; failures back off and give up after a few attempts.
package mailer

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/smtp"
	"strings"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/contacts"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/store"
)

// MaxAttempts is how often an e-mail is tried before it is marked FAILED.
const MaxAttempts = 5

// Queue is the part of the store the dispatcher uses.
type Queue interface {
	ClaimDueEmails(ctx context.Context, now time.Time, lease time.Duration, limit int) ([]store.PendingEmail, error)
	MarkSent(ctx context.Context, id string) error
	MarkAttemptFailed(ctx context.Context, id, reason string, nextAttempt time.Time, giveUp bool) error
}

// Directory finds a customer's contact details.
type Directory interface {
	Lookup(ctx context.Context, customerID string) (contacts.Contact, error)
}

// Sender delivers one message.
type Sender interface {
	Send(ctx context.Context, to, subject, body string) error
}

// Dispatcher sends due e-mails.
type Dispatcher struct {
	Queue     Queue
	Contacts  Directory
	Sender    Sender
	Now       func() time.Time
	Logger    *slog.Logger
	BatchSize int
}

// Backoff is the wait after the n-th failed attempt (1-based): 30 s, 1 min, 2 min, 4 min.
func Backoff(attempt int) time.Duration {
	if attempt < 1 {
		attempt = 1
	}
	return 30 * time.Second << (attempt - 1)
}

// RunOnce sends one batch of due e-mails and returns how many were delivered.
func (d *Dispatcher) RunOnce(ctx context.Context) (int, error) {
	now := d.Now()
	due, err := d.Queue.ClaimDueEmails(ctx, now, 2*time.Minute, d.BatchSize)
	if err != nil {
		return 0, err
	}
	sent := 0
	for _, e := range due {
		if err := d.deliver(ctx, e); err != nil {
			attempt := e.Attempts + 1
			giveUp := attempt >= MaxAttempts || errors.Is(err, contacts.ErrNotFound) || errors.Is(err, errNoAddress)
			d.Logger.Warn("e-mail not sent", "notification", e.ID, "attempt", attempt, "giveUp", giveUp, "error", err.Error())
			if markErr := d.Queue.MarkAttemptFailed(ctx, e.ID, err.Error(), now.Add(Backoff(attempt)), giveUp); markErr != nil {
				return sent, markErr
			}
			continue
		}
		if err := d.Queue.MarkSent(ctx, e.ID); err != nil {
			return sent, err
		}
		sent++
	}
	return sent, nil
}

var errNoAddress = errors.New("customer has no e-mail address")

func (d *Dispatcher) deliver(ctx context.Context, e store.PendingEmail) error {
	contact, err := d.Contacts.Lookup(ctx, e.CustomerID)
	if err != nil {
		return err
	}
	if contact.Email == "" {
		return errNoAddress
	}
	greeting := "Hello"
	if contact.DisplayName != "" {
		greeting = "Hello " + contact.DisplayName
	}
	body := fmt.Sprintf("%s,\n\n%s\n\nPolyglot Bank\n(This is a demo; no real money moves.)\n", greeting, e.Body)
	return d.Sender.Send(ctx, contact.Email, e.Title, body)
}

// Run calls RunOnce every interval until ctx ends.
func (d *Dispatcher) Run(ctx context.Context, interval time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		if _, err := d.RunOnce(ctx); err != nil && ctx.Err() == nil {
			d.Logger.Error("e-mail dispatch failed", "error", err.Error())
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// SMTPSender sends plain-text mail through an SMTP relay (Mailpit locally).
type SMTPSender struct {
	Addr string
	From string
}

// Send writes one RFC 5322 message. Header values are stripped of line breaks, so a crafted
// value cannot add headers.
func (s SMTPSender) Send(_ context.Context, to, subject, body string) error {
	clean := strings.NewReplacer("\r", "", "\n", "")
	msg := "From: Polyglot Bank <" + clean.Replace(s.From) + ">\r\n" +
		"To: " + clean.Replace(to) + "\r\n" +
		"Subject: " + clean.Replace(subject) + "\r\n" +
		"MIME-Version: 1.0\r\n" +
		"Content-Type: text/plain; charset=UTF-8\r\n" +
		"\r\n" + strings.ReplaceAll(body, "\n", "\r\n")
	return smtp.SendMail(s.Addr, nil, clean.Replace(s.From), []string{clean.Replace(to)}, []byte(msg))
}
