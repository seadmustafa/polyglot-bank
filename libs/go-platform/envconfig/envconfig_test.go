package envconfig

import (
	"testing"
	"time"
)

func TestLoadHTTPDefaults(t *testing.T) {
	h, err := LoadHTTP(":9000")
	if err != nil {
		t.Fatal(err)
	}
	if h.ListenAddr != ":9000" || h.ShutdownTimeout != 15*time.Second || h.IdleTimeout != time.Minute {
		t.Fatalf("defaults = %+v", h)
	}
}

func TestDurationsAcceptSecondsAndGoSyntax(t *testing.T) {
	t.Setenv("SHUTDOWN_TIMEOUT", "5")
	t.Setenv("HTTP_READ_TIMEOUT", "750ms")
	h, err := LoadHTTP(":1")
	if err != nil {
		t.Fatal(err)
	}
	if h.ShutdownTimeout != 5*time.Second || h.ReadTimeout != 750*time.Millisecond {
		t.Fatalf("parsed = %+v", h)
	}
}

func TestBadValuesAreRejected(t *testing.T) {
	for key, value := range map[string]string{"HTTP_IDLE_TIMEOUT": "soon", "SHUTDOWN_TIMEOUT": "0", "HTTP_WRITE_TIMEOUT": "-1s"} {
		t.Run(key, func(t *testing.T) {
			t.Setenv(key, value)
			if _, err := LoadHTTP(":1"); err == nil {
				t.Fatalf("%s=%q accepted", key, value)
			}
		})
	}
	t.Setenv("FLAG", "maybe")
	if _, err := Bool("FLAG", false); err == nil {
		t.Fatal("bad bool accepted")
	}
	t.Setenv("COUNT", "zero")
	if _, err := Int("COUNT", 1); err == nil {
		t.Fatal("bad int accepted")
	}
}

func TestTypedDefaultsAndValues(t *testing.T) {
	if v, _ := Bool("UNSET_FLAG", true); !v {
		t.Fatal("bool default")
	}
	if v, _ := Int("UNSET_COUNT", 7); v != 7 {
		t.Fatal("int default")
	}
	t.Setenv("COUNT", "3")
	if v, _ := Int("COUNT", 7); v != 3 {
		t.Fatal("int value")
	}
	t.Setenv("SERVICE_NAME", "svc")
	if s := LoadService("default"); s.Name != "svc" || s.Version != "dev" {
		t.Fatalf("service = %+v", s)
	}
}
