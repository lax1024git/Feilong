# coturn for Feilong

`turnserver.conf` uses `use-auth-secret` with `static-auth-secret=dev-turn-secret`.

The signaling server must use the same value in `TURN_SECRET` and advertise the public TURN URL in `TURN_URIS`, for example:

```
TURN_SECRET=dev-turn-secret
TURN_URIS=stun:stun.l.google.com:19302,turn:YOUR.PUBLIC.IP:3478
```

`GET /api/v1/turn` returns a username `unixExpiry:userHint` and an HMAC-SHA1 credential (base64), valid for one hour.

Replace `dev-turn-secret`, set `external-ip`, and enable TLS (`turns:`) before any non-lab deployment.
