package httpserver

import (
	"context"
	"io"
	"log/slog"
	"net"
	"net/http"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/envconfig"
)

func TestRunServesThenShutsDownGracefully(t *testing.T) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := l.Addr().String()
	_ = l.Close()

	srv := New(Info{Service: "svc"}, slog.New(slog.NewJSONHandler(io.Discard, nil)), Options{})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		done <- Run(ctx, slog.New(slog.NewJSONHandler(io.Discard, nil)), srv,
			envconfig.HTTP{ListenAddr: addr, ShutdownTimeout: time.Second, ReadTimeout: time.Second, WriteTimeout: time.Second, IdleTimeout: time.Second})
	}()

	var resp *http.Response
	for i := 0; i < 50; i++ {
		if resp, err = http.Get("http://" + addr + "/health/ready"); err == nil {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if err != nil {
		t.Fatalf("server never answered: %v", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("ready = %d", resp.StatusCode)
	}

	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Run returned %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Run did not stop")
	}
}

func TestRunReportsListenErrors(t *testing.T) {
	srv := New(Info{}, slog.New(slog.NewJSONHandler(io.Discard, nil)), Options{})
	err := Run(context.Background(), slog.New(slog.NewJSONHandler(io.Discard, nil)), srv, envconfig.HTTP{ListenAddr: "256.0.0.1:1"})
	if err == nil {
		t.Fatal("expected a listen error")
	}
}
