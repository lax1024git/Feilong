# Feilong signaling protocol

All signaling frames are JSON objects:

```json
{ "type": "string", "id": "optional-correlation-id", "payload": {} }
```

Transport:

- HTTP `/api/v1` for register, login, ICE/TURN credentials
- WebSocket `/api/v1/ws` after login (`Authorization: Bearer <token>` query `token=`)

## HTTP

| Method | Path | Auth | Purpose |
|--------|------|------|---------|
| POST | `/api/v1/auth/register` | no | `{email,password}` |
| POST | `/api/v1/auth/login` | no | `{email,password}` → `{token,user}` |
| POST | `/api/v1/devices` | yes | `{name,platform}` → device |
| GET | `/api/v1/devices` | yes | own devices + online flag |
| GET | `/api/v1/turn` | yes | time-limited TURN username/credential |
| GET | `/healthz` | no | liveness |

`platform` is `windows` or `android`.

## WebSocket client → server

| type | payload |
|------|---------|
| `hello` | `{deviceId}` bind this socket to a device; starts presence |
| `heartbeat` | `{}` refresh online TTL |
| `session.code` | `{}` host asks for a 6-digit code (10 min TTL) |
| `session.invite` | `{code}` or `{deviceId}` viewer starts a call |
| `session.accept` | `{sessionId}` |
| `session.reject` | `{sessionId,reason}` |
| `session.hangup` | `{sessionId}` |
| `webrtc.sdp` | `{sessionId,sdp,sdpType}` `sdpType` is `offer` or `answer` |
| `webrtc.ice` | `{sessionId,candidate,sdpMid,sdpMLineIndex}` |

## WebSocket server → client

| type | payload |
|------|---------|
| `hello.ok` | `{deviceId,userId}` |
| `session.code` | `{code,expiresAt}` |
| `session.incoming` | `{sessionId,fromDeviceId,fromName,fromPlatform}` |
| `session.accepted` | `{sessionId}` |
| `session.rejected` | `{sessionId,reason}` |
| `session.hangup` | `{sessionId,reason}` |
| `webrtc.sdp` | forwarded |
| `webrtc.ice` | forwarded |
| `error` | `{code,message}` |

Session states: `pending` → `active` → `ended`.

Viewer sends the WebRTC **offer** after `session.accepted`. Host answers.
