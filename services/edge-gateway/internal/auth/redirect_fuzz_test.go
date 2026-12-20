package auth

import (
	"net/url"
	"testing"
)

// FuzzReturnToNeverLeavesTheApp checks the open-redirect defence as a property: whatever a
// browser passes as the return path, the redirect after sign-in stays on the app's own origin.
// go test runs the seeds; `go test -fuzz=FuzzReturnTo ./internal/auth` explores further.
func FuzzReturnToNeverLeavesTheApp(f *testing.F) {
	for _, seed := range []string{
		"", "/", "/accounts", "/transfers?x=1#y", "//evil.example", "///evil.example", "/\\evil.example",
		"\\\\evil.example", "https://evil.example", "http:/evil.example", "/%2F%2Fevil.example",
		"/..//evil.example", "/\t/evil.example", "/\r\n/evil.example", "/@evil.example",
		"/a?b=//c#//d", "javascript:alert(1)", "/%09/evil.example", "/ /evil.example",
	} {
		f.Add(seed)
	}
	h := &Handlers{opts: Options{AppBaseURL: "https://bank.example.com"}}
	f.Fuzz(func(t *testing.T, raw string) {
		target := h.appURL(safeReturnTo(raw))
		u, err := url.Parse(target)
		if err != nil {
			t.Fatalf("return path %q gave an unparseable redirect %q: %v", raw, target, err)
		}
		if u.Scheme != "https" || u.Host != "bank.example.com" || u.User != nil || u.Opaque != "" {
			t.Fatalf("return path %q redirects off the app: %q", raw, target)
		}
	})
}
