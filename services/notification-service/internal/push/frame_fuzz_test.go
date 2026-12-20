package push

import (
	"encoding/json"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
)

// FuzzFrameCannotBeSplit checks that whatever text a notification carries, it is one
// server-sent event: a title or body with newlines cannot end the frame early or inject an event
// of its own, and the browser reads back exactly the notification that was sent.
func FuzzFrameCannotBeSplit(f *testing.F) {
	for _, seed := range [][2]string{
		{"Transfer sent", "You sent 10.00 TRY."},
		{"a\n\nevent: resync\ndata: {}", "b"},
		{"x\r\ny", "id: evil\n\n"},
		{"\u2028\u2029", "</script>"},
		{"", ""},
	} {
		f.Add(seed[0], seed[1])
	}
	f.Fuzz(func(t *testing.T, title, body string) {
		n := notify.Notification{ID: "n1", CustomerID: "c", Kind: "TransferCompleted", Title: title, Body: body,
			CreatedAt: time.Unix(1, 0)}
		frame, err := encode(Message{Notification: n})
		if err != nil {
			t.Fatal(err)
		}
		if !strings.HasSuffix(frame, "\n\n") || strings.Count(frame, "\n\n") != 1 || strings.ContainsRune(frame, '\r') {
			t.Fatalf("not exactly one frame: %q", frame)
		}
		lines := strings.Split(strings.TrimSuffix(frame, "\n\n"), "\n")
		if len(lines) != 3 || lines[0] != "id: n1" || lines[1] != "event: notification" || !strings.HasPrefix(lines[2], "data: ") {
			t.Fatalf("unexpected frame layout: %q", frame)
		}
		var got Event
		if err := json.Unmarshal([]byte(strings.TrimPrefix(lines[2], "data: ")), &got); err != nil {
			t.Fatalf("data is not JSON: %v", err)
		}
		// Valid text arrives unchanged. Invalid UTF-8 cannot travel as JSON: encoding/json puts
		// U+FFFD in place of each bad byte, which is still one frame, as checked above.
		if utf8.ValidString(title) && got.Title != title {
			t.Fatalf("round trip changed the title: %q", got.Title)
		}
		if utf8.ValidString(body) && got.Body != body {
			t.Fatalf("round trip changed the body: %q", got.Body)
		}
	})
}
