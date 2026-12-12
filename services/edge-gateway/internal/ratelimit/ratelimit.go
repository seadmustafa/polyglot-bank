// Package ratelimit implements fixed-window request limits shared by every gateway instance.
package ratelimit

import (
	"context"
	"strconv"
	"sync"
	"time"

	"github.com/redis/go-redis/v9"
)

// Result describes one counted request.
type Result struct {
	Allowed   bool
	Limit     int
	Remaining int
	Reset     time.Duration // until the window ends
}

// Limiter counts requests per key.
type Limiter interface {
	Allow(ctx context.Context, key string, limit int, window time.Duration) (Result, error)
}

// Valkey counts in Valkey, so the limit holds across gateway replicas.
type Valkey struct {
	client redis.UniversalClient
	now    func() time.Time
}

// NewValkey returns a limiter backed by Valkey.
func NewValkey(client redis.UniversalClient) *Valkey {
	return &Valkey{client: client, now: time.Now}
}

// Allow increments the counter of the current window and reports whether the request fits.
func (v *Valkey) Allow(ctx context.Context, key string, limit int, window time.Duration) (Result, error) {
	now := v.now()
	slot := now.UnixNano() / int64(window)
	k := "pb:gw:rl:" + key + ":" + strconv.FormatInt(slot, 10)

	pipe := v.client.TxPipeline()
	incr := pipe.Incr(ctx, k)
	pipe.Expire(ctx, k, window+time.Second)
	if _, err := pipe.Exec(ctx); err != nil {
		return Result{}, err
	}
	return result(int(incr.Val()), limit, window, now, slot), nil
}

// Memory counts in process; for tests and single-instance development.
type Memory struct {
	mu     sync.Mutex
	counts map[string]int
	now    func() time.Time
}

// NewMemory returns an in-process limiter.
func NewMemory() *Memory { return &Memory{counts: map[string]int{}, now: time.Now} }

// Allow increments the counter of the current window.
func (m *Memory) Allow(_ context.Context, key string, limit int, window time.Duration) (Result, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := m.now()
	slot := now.UnixNano() / int64(window)
	k := key + ":" + strconv.FormatInt(slot, 10)
	m.counts[k]++
	return result(m.counts[k], limit, window, now, slot), nil
}

func result(count, limit int, window time.Duration, now time.Time, slot int64) Result {
	end := time.Unix(0, (slot+1)*int64(window))
	remaining := limit - count
	if remaining < 0 {
		remaining = 0
	}
	return Result{Allowed: count <= limit, Limit: limit, Remaining: remaining, Reset: end.Sub(now)}
}
