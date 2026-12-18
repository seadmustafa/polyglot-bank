// Package store keeps the notification service's state in PostgreSQL (notification_db).
package store

import (
	"context"
	"database/sql"
	"embed"
	"errors"
	"fmt"
	"io/fs"
	"sort"
	"time"

	// Registers the "postgres" database/sql driver.
	_ "github.com/lib/pq"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/push"
)

//go:embed migrations/*.sql
var migrations embed.FS

// migrationLock is an arbitrary advisory-lock key: one instance migrates at a time.
const migrationLock = 7_401_312

// Postgres implements notify.Store and the queries of the dispatcher and API.
type Postgres struct {
	db *sql.DB
}

// Open connects to dsn and checks the connection.
func Open(ctx context.Context, dsn string) (*Postgres, error) {
	db, err := sql.Open("postgres", dsn)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(10)
	db.SetConnMaxIdleTime(5 * time.Minute)
	if err := db.PingContext(ctx); err != nil {
		_ = db.Close()
		return nil, err
	}
	return &Postgres{db: db}, nil
}

// Close releases the pool.
func (p *Postgres) Close() error { return p.db.Close() }

// Ping reports whether the database answers (readiness).
func (p *Postgres) Ping(ctx context.Context) error { return p.db.PingContext(ctx) }

// Migrate applies the embedded migrations that have not run yet, in name order.
func (p *Postgres) Migrate(ctx context.Context) error {
	conn, err := p.db.Conn(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = conn.Close() }()
	if _, err := conn.ExecContext(ctx, `SELECT pg_advisory_lock($1)`, migrationLock); err != nil {
		return err
	}
	defer func() {
		_, _ = conn.ExecContext(context.WithoutCancel(ctx), `SELECT pg_advisory_unlock($1)`, migrationLock)
	}()
	if _, err := conn.ExecContext(ctx, `CREATE TABLE IF NOT EXISTS schema_migrations (
		name VARCHAR(200) PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT now())`); err != nil {
		return err
	}
	names, err := fs.Glob(migrations, "migrations/*.sql")
	if err != nil {
		return err
	}
	sort.Strings(names)
	for _, name := range names {
		var applied bool
		if err := conn.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM schema_migrations WHERE name = $1)`, name).Scan(&applied); err != nil {
			return err
		}
		if applied {
			continue
		}
		script, err := migrations.ReadFile(name)
		if err != nil {
			return err
		}
		tx, err := conn.BeginTx(ctx, nil)
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, string(script)); err != nil {
			_ = tx.Rollback()
			return fmt.Errorf("migration %s: %w", name, err)
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO schema_migrations (name) VALUES ($1)`, name); err != nil {
			_ = tx.Rollback()
			return err
		}
		if err := tx.Commit(); err != nil {
			return err
		}
	}
	return nil
}

// Process implements notify.Store: the inbox row and fn's writes commit together.
func (p *Postgres) Process(ctx context.Context, eventID, topic, eventType string, fn func(notify.Tx) error) (bool, error) {
	tx, err := p.db.BeginTx(ctx, nil)
	if err != nil {
		return false, err
	}
	defer func() { _ = tx.Rollback() }() // no-op after commit
	res, err := tx.ExecContext(ctx,
		`INSERT INTO inbox (event_id, topic, event_type, processed_at) VALUES ($1, $2, $3, now())
		 ON CONFLICT (event_id) DO NOTHING`, eventID, topic, eventType)
	if err != nil {
		return false, err
	}
	if n, err := res.RowsAffected(); err != nil || n == 0 {
		return false, err // already applied
	}
	if err := fn(pgTx{tx}); err != nil {
		return false, err
	}
	return true, tx.Commit()
}

type pgTx struct{ tx *sql.Tx }

func (t pgTx) SaveTransfer(ctx context.Context, tr notify.Transfer) error {
	_, err := t.tx.ExecContext(ctx,
		`INSERT INTO transfers (transfer_id, customer_id, amount, currency, destination_last)
		 VALUES ($1, $2, $3, $4, $5) ON CONFLICT (transfer_id) DO NOTHING`,
		tr.TransferID, tr.CustomerID, tr.Amount, tr.Currency, tr.DestinationLast)
	return err
}

func (t pgTx) FindTransfer(ctx context.Context, transferID string) (notify.Transfer, bool, error) {
	tr := notify.Transfer{TransferID: transferID}
	err := t.tx.QueryRowContext(ctx,
		`SELECT customer_id, amount, currency, destination_last FROM transfers WHERE transfer_id = $1`, transferID).
		Scan(&tr.CustomerID, &tr.Amount, &tr.Currency, &tr.DestinationLast)
	if errors.Is(err, sql.ErrNoRows) {
		return tr, false, nil
	}
	return tr, err == nil, err
}

func (t pgTx) AddNotification(ctx context.Context, n notify.Notification) error {
	var transferID any
	if n.TransferID != "" {
		transferID = n.TransferID
	}
	if _, err := t.tx.ExecContext(ctx,
		`INSERT INTO notifications (id, customer_id, kind, title, body, transfer_id, created_at, next_attempt_at)
		 VALUES ($1, $2, $3, $4, $5, $6, $7, $7)`,
		n.ID, n.CustomerID, n.Kind, n.Title, n.Body, transferID, n.CreatedAt); err != nil {
		return err
	}
	// Delivered to every listening replica only if and when this transaction commits.
	_, err := t.tx.ExecContext(ctx, `SELECT pg_notify($1, $2)`, push.Channel, push.Payload(n.CustomerID, n.ID))
	return err
}

// Get returns one notification by id.
func (p *Postgres) Get(ctx context.Context, id string) (notify.Notification, bool, error) {
	n := notify.Notification{ID: id}
	err := p.db.QueryRowContext(ctx,
		`SELECT customer_id, kind, title, body, COALESCE(transfer_id::text, ''), created_at
		 FROM notifications WHERE id = $1`, id).
		Scan(&n.CustomerID, &n.Kind, &n.Title, &n.Body, &n.TransferID, &n.CreatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return n, false, nil
	}
	return n, err == nil, err
}

// List returns a customer's latest notifications, newest first.
func (p *Postgres) List(ctx context.Context, customerID string, limit int) ([]notify.Notification, error) {
	rows, err := p.db.QueryContext(ctx,
		`SELECT id, kind, title, body, COALESCE(transfer_id::text, ''), created_at
		 FROM notifications WHERE customer_id = $1 ORDER BY created_at DESC, id LIMIT $2`, customerID, limit)
	if err != nil {
		return nil, err
	}
	defer func() { _ = rows.Close() }()
	list := []notify.Notification{}
	for rows.Next() {
		n := notify.Notification{CustomerID: customerID}
		if err := rows.Scan(&n.ID, &n.Kind, &n.Title, &n.Body, &n.TransferID, &n.CreatedAt); err != nil {
			return nil, err
		}
		list = append(list, n)
	}
	return list, rows.Err()
}

// PendingEmail is a notification whose e-mail is due.
type PendingEmail struct {
	notify.Notification
	Attempts int
}

// ClaimDueEmails leases up to limit due e-mails for lease: another dispatcher will not take
// them until the lease ends, so each e-mail has one sender at a time.
func (p *Postgres) ClaimDueEmails(ctx context.Context, now time.Time, lease time.Duration, limit int) ([]PendingEmail, error) {
	rows, err := p.db.QueryContext(ctx,
		`UPDATE notifications SET next_attempt_at = $2
		 WHERE id IN (
		   SELECT id FROM notifications
		   WHERE email_status = 'PENDING' AND next_attempt_at <= $1
		   ORDER BY next_attempt_at LIMIT $3 FOR UPDATE SKIP LOCKED)
		 RETURNING id, customer_id, kind, title, body, COALESCE(transfer_id::text, ''), created_at, email_attempts`,
		now, now.Add(lease), limit)
	if err != nil {
		return nil, err
	}
	defer func() { _ = rows.Close() }()
	var due []PendingEmail
	for rows.Next() {
		var e PendingEmail
		if err := rows.Scan(&e.ID, &e.CustomerID, &e.Kind, &e.Title, &e.Body, &e.TransferID, &e.CreatedAt, &e.Attempts); err != nil {
			return nil, err
		}
		due = append(due, e)
	}
	return due, rows.Err()
}

// MarkSent records a delivered e-mail.
func (p *Postgres) MarkSent(ctx context.Context, id string) error {
	_, err := p.db.ExecContext(ctx,
		`UPDATE notifications SET email_status = 'SENT', email_attempts = email_attempts + 1, email_error = NULL
		 WHERE id = $1`, id)
	return err
}

// MarkAttemptFailed records a failed attempt; with giveUp the e-mail is not tried again.
func (p *Postgres) MarkAttemptFailed(ctx context.Context, id, reason string, nextAttempt time.Time, giveUp bool) error {
	status := "PENDING"
	if giveUp {
		status = "FAILED"
	}
	if len(reason) > 300 {
		reason = reason[:300]
	}
	_, err := p.db.ExecContext(ctx,
		`UPDATE notifications SET email_status = $2, email_attempts = email_attempts + 1,
		        email_error = $3, next_attempt_at = $4
		 WHERE id = $1`, id, status, reason, nextAttempt)
	return err
}

// EmailStatus returns the delivery state of one notification (tests and diagnostics).
func (p *Postgres) EmailStatus(ctx context.Context, id string) (status string, attempts int, err error) {
	err = p.db.QueryRowContext(ctx, `SELECT email_status, email_attempts FROM notifications WHERE id = $1`, id).
		Scan(&status, &attempts)
	return status, attempts, err
}
