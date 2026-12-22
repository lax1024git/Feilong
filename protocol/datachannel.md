# Feilong DataChannel protocol

Create two reliable/ordered DataChannels after WebRTC connects:

- `feilong-ctrl` — input, clipboard, hangup
- `feilong-screen` — JPEG frame fallback (MVP). Prefer a WebRTC video track named `feilong-display` when hardware encode is available.

Each `feilong-ctrl` message is one JSON object with `t` type tag.

Coordinates are normalized `0..1` relative to the captured framebuffer. The host maps onto the real display.

## Control messages (viewer → host)

```json
{"t":"mouse","a":"move","x":0.5,"y":0.4}
{"t":"mouse","a":"down","b":"left","x":0.5,"y":0.4}
{"t":"mouse","a":"up","b":"left","x":0.5,"y":0.4}
{"t":"mouse","a":"wheel","dx":0,"dy":-120,"x":0.5,"y":0.4}
{"t":"key","a":"down","code":"KeyA","text":"a"}
{"t":"key","a":"up","code":"KeyA"}
{"t":"touch","a":"down","id":0,"x":0.2,"y":0.3}
{"t":"touch","a":"move","id":0,"x":0.3,"y":0.3}
{"t":"touch","a":"up","id":0,"x":0.3,"y":0.3}
{"t":"nav","a":"back"}
{"t":"nav","a":"home"}
{"t":"hangup"}
{"t":"quality","a":"smooth"}
{"t":"quality","a":"balanced"}
{"t":"quality","a":"sharp"}
```

Mouse buttons: `left` | `right` | `middle`.

Quality presets (viewer → Windows host JPEG capture):

| `a` | long edge | JPEG quality | interval |
|-----|-----------|--------------|----------|
| `smooth` | 1280 | 55 | ~100ms |
| `balanced` | 1600 | 72 | ~80ms |
| `sharp` | 1920 | 85 | ~66ms |

## Host → viewer

```json
{"t":"hello","w":1920,"h":1080,"platform":"windows"}
{"t":"clipboard","text":"..."}
```

## Screen channel

Binary frames: 8-byte header + JPEG.

- bytes 0-3: magic `FLJ1`
- bytes 4-7: big-endian frame id
- rest: JPEG image

Target 1080p long-edge, 10–15 fps for JPEG fallback; 15–30 fps for H.264 video track.
