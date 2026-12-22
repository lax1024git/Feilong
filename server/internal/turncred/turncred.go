package turncred

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"fmt"
	"strconv"
	"strings"
	"time"
)

type Creds struct {
	Username   string   `json:"username"`
	Credential string   `json:"credential"`
	URLs       []string `json:"urls"`
	TTL        int      `json:"ttl"`
}

func Issue(secret, turnURIs string, userHint string, ttl time.Duration) Creds {
	exp := time.Now().Add(ttl).Unix()
	username := fmt.Sprintf("%d:%s", exp, userHint)
	mac := hmac.New(sha1.New, []byte(secret))
	mac.Write([]byte(username))
	cred := base64.StdEncoding.EncodeToString(mac.Sum(nil))
	urls := splitURIs(turnURIs)
	return Creds{
		Username:   username,
		Credential: cred,
		URLs:       urls,
		TTL:        int(ttl.Seconds()),
	}
}

func splitURIs(s string) []string {
	parts := strings.Split(s, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		p = strings.TrimSpace(p)
		if p != "" {
			out = append(out, p)
		}
	}
	return out
}

func UsernameExpiry(username string) (int64, bool) {
	i := strings.IndexByte(username, ':')
	if i <= 0 {
		return 0, false
	}
	n, err := strconv.ParseInt(username[:i], 10, 64)
	return n, err == nil
}
