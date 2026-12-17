package httpserver

import "testing"

func TestLogSafeDropsLineBreaksFromClientValues(t *testing.T) {
	got := logSafe("/v1/me\r\n{\"level\":\"ERROR\",\"msg\":\"forged\"}")
	if got != "/v1/me{\"level\":\"ERROR\",\"msg\":\"forged\"}" {
		t.Fatalf("logSafe kept a line break: %q", got)
	}
	if logSafe("req-123") != "req-123" {
		t.Fatal("logSafe changed a clean value")
	}
}
