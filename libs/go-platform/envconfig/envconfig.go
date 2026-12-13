// Package envconfig reads typed settings from environment variables with safe defaults.
package envconfig

import (
	"fmt"
	"os"
	"strconv"
	"time"
)

// String returns the variable, or fallback when it is unset or empty.
func String(key, fallback string) string {
	if v, ok := os.LookupEnv(key); ok && v != "" {
		return v
	}
	return fallback
}

// Bool parses a boolean variable.
func Bool(key string, fallback bool) (bool, error) {
	raw, ok := os.LookupEnv(key)
	if !ok || raw == "" {
		return fallback, nil
	}
	v, err := strconv.ParseBool(raw)
	if err != nil {
		return false, fmt.Errorf("config: %s=%q is not a boolean", key, raw)
	}
	return v, nil
}

// Int parses a positive integer variable.
func Int(key string, fallback int) (int, error) {
	raw, ok := os.LookupEnv(key)
	if !ok || raw == "" {
		return fallback, nil
	}
	v, err := strconv.Atoi(raw)
	if err != nil || v <= 0 {
		return 0, fmt.Errorf("config: %s=%q must be a positive integer", key, raw)
	}
	return v, nil
}

// Duration parses a positive duration given in seconds ("15") or Go syntax ("750ms").
func Duration(key string, fallback time.Duration) (time.Duration, error) {
	raw, ok := os.LookupEnv(key)
	if !ok || raw == "" {
		return fallback, nil
	}
	if secs, err := strconv.Atoi(raw); err == nil {
		if secs <= 0 {
			return 0, fmt.Errorf("config: %s must be positive", key)
		}
		return time.Duration(secs) * time.Second, nil
	}
	d, err := time.ParseDuration(raw)
	if err != nil {
		return 0, fmt.Errorf("config: %s=%q is not a duration: %w", key, raw, err)
	}
	if d <= 0 {
		return 0, fmt.Errorf("config: %s must be positive", key)
	}
	return d, nil
}

// Service identifies the running build.
type Service struct {
	Name    string
	Version string
}

// LoadService reads SERVICE_NAME and SERVICE_VERSION.
func LoadService(defaultName string) Service {
	return Service{Name: String("SERVICE_NAME", defaultName), Version: String("SERVICE_VERSION", "dev")}
}

// HTTP holds the listener and timeout settings every service shares.
type HTTP struct {
	ListenAddr      string
	ShutdownTimeout time.Duration
	ReadTimeout     time.Duration
	WriteTimeout    time.Duration
	IdleTimeout     time.Duration
}

// LoadHTTP reads LISTEN_ADDR and the HTTP_* and SHUTDOWN_TIMEOUT variables.
func LoadHTTP(defaultAddr string) (HTTP, error) {
	h := HTTP{ListenAddr: String("LISTEN_ADDR", defaultAddr)}
	for _, d := range []struct {
		key      string
		fallback time.Duration
		dst      *time.Duration
	}{
		{"SHUTDOWN_TIMEOUT", 15 * time.Second, &h.ShutdownTimeout},
		{"HTTP_READ_TIMEOUT", 10 * time.Second, &h.ReadTimeout},
		{"HTTP_WRITE_TIMEOUT", 15 * time.Second, &h.WriteTimeout},
		{"HTTP_IDLE_TIMEOUT", 60 * time.Second, &h.IdleTimeout},
	} {
		v, err := Duration(d.key, d.fallback)
		if err != nil {
			return HTTP{}, err
		}
		*d.dst = v
	}
	return h, nil
}
