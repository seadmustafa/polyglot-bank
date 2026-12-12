package ratelimit

import (
	"context"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/redis/go-redis/v9"
)

func TestLimitersAllowUpToLimitThenBlock(t *testing.T) {
	mr := miniredis.RunT(t)
	fixed := time.Unix(1_700_000_010, 0)
	valkey := NewValkey(redis.NewClient(&redis.Options{Addr: mr.Addr()}))
	valkey.now = func() time.Time { return fixed }
	memory := NewMemory()
	memory.now = func() time.Time { return fixed }

	for name, l := range map[string]Limiter{"valkey": valkey, "memory": memory} {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			for i := 1; i <= 3; i++ {
				r, err := l.Allow(ctx, "ip:1.2.3.4", 3, time.Minute)
				if err != nil || !r.Allowed || r.Remaining != 3-i {
					t.Fatalf("request %d: %+v %v", i, r, err)
				}
			}
			r, _ := l.Allow(ctx, "ip:1.2.3.4", 3, time.Minute)
			if r.Allowed || r.Remaining != 0 {
				t.Fatalf("fourth request allowed: %+v", r)
			}
			if r.Reset <= 0 || r.Reset > time.Minute {
				t.Fatalf("reset = %v", r.Reset)
			}
			if other, _ := l.Allow(ctx, "ip:5.6.7.8", 3, time.Minute); !other.Allowed {
				t.Fatal("keys must be counted separately")
			}
		})
	}
}

func TestNewWindowResetsTheCount(t *testing.T) {
	m := NewMemory()
	now := time.Unix(1_700_000_000, 0)
	m.now = func() time.Time { return now }
	ctx := context.Background()

	_, _ = m.Allow(ctx, "k", 1, time.Minute)
	if r, _ := m.Allow(ctx, "k", 1, time.Minute); r.Allowed {
		t.Fatal("over the limit in the same window")
	}
	now = now.Add(time.Minute)
	if r, _ := m.Allow(ctx, "k", 1, time.Minute); !r.Allowed {
		t.Fatal("new window should allow again")
	}
}
