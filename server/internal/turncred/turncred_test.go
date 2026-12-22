package turncred

import (
	"encoding/base64"
	"strings"
	"testing"
	"time"
)

func TestIssue(t *testing.T) {
	c := Issue("dev-turn-secret", "stun:stun.l.google.com:19302,turn:127.0.0.1:3478", "u1", time.Hour)
	if !strings.Contains(c.Username, ":u1") {
		t.Fatalf("username %s", c.Username)
	}
	if _, err := base64.StdEncoding.DecodeString(c.Credential); err != nil {
		t.Fatal(err)
	}
	if len(c.URLs) != 2 {
		t.Fatalf("urls %#v", c.URLs)
	}
	exp, ok := UsernameExpiry(c.Username)
	if !ok || exp < time.Now().Unix() {
		t.Fatalf("expiry %d", exp)
	}
}
