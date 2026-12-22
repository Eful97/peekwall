# SmartMirror Signaling Protocol — v0.1

**Status:** frozen contract for MVP implementation. Later tasks implement this
document; they do not extend it unilaterally. Any change requires a version bump and
an entry in §11.

This protocol carries **control only**. Media never traverses the signaling channel.

---

## 1. Scope

A signaling server (LAN) brokers:

1. **Presence** — who is in which room, in which role.
2. **Pairing** — PIN or QR, producing an authorized sender↔receiver pair.
3. **SDP/ICE relay** — opaque forwarding of the WebRTC handshake between the pair.

Out of scope for v0.1: authentication accounts, TLS, TURN credentials, persistence,
multi-viewer fan-out, media relaying, gallery transfer over signaling (gallery uses a
WebRTC DataChannel, see `ARCHITECTURE.md` §5).

---

## 2. Transport

| Property | Value |
|---|---|
| Endpoint | `ws://<host>:8787/ws` |
| Alternative port | configurable via server env (`SM_PORT`), QR/mDNS advertise the actual value |
| WebSocket subprotocol | `smartmirror.v0.1` (sent in `Sec-WebSocket-Protocol`) |
| Frame type | **text only**, UTF-8 JSON. Binary frames are a protocol violation. |
| Max message size | 256 KiB (SDP is typically 4–20 KiB) |
| Max sessions per socket | 1 |
| Framing | one JSON message per WebSocket text frame (no batching, no newline framing) |
| Ordering | TCP guarantees per-socket ordering; clients must still tolerate `ice` before `answer` (see §6.4) |

The server closes a socket with WebSocket close code `1002` (protocol error) after
sending an `error` message for malformed input, and `1008` for policy violations
(version mismatch, oversized messages).

Plaintext `ws://` is a deliberate v0.1 decision: the server is meant to run on the
same LAN, and media confidentiality comes from DTLS-SRTP, not from signaling. WSS with
a pinned self-signed certificate is planned for v0.2.

---

## 3. Envelope

Every message, in both directions, is a single JSON object:

```json
{
  "v": "0.1",
  "type": "join",
  "id": "m-8f21c0",
  "ts": 1762754400000,
  "payload": { }
}
```

| Field | Type | Required | Meaning |
|---|---|---|---|
| `v` | string | yes | Protocol version, `"<major>.<minor>"`. v0.1 implementations send `"0.1"`. |
| `type` | string | yes | Message type, lower-kebab-case (see §5). |
| `id` | string | yes | Client-generated message id, unique per socket, ≤ 64 chars, `[A-Za-z0-9_-]`. Used for correlation and log tracing. |
| `ts` | integer | no | Sender's Unix epoch milliseconds. Informational only; **never** used for expiry. |
| `replyTo` | string | server→client only | `id` of the request this message answers. |
| `from` | object | server→client only, relayed messages | `{ "peerId": "...", "role": "sender"\|"receiver", "device": { ... } }` added by the server on relay. |
| `payload` | object | yes | Type-specific body. May be `{}` but must be present. |

Rules:

- Unknown **fields** must be ignored (forward compatibility).
- Unknown **types**: the server answers `error {code:"UNKNOWN_TYPE"}`; clients log and
  ignore (so a newer server can add messages without breaking older clients).
- Clients must not send `from` or `replyTo`; the server strips them.
- `payload` keys are `camelCase`.

### Identifiers

| Id | Format | Issued by | Lifetime |
|---|---|---|---|
| `peerId` | `p_` + 8 hex chars | server | socket lifetime |
| `roomId` | 4 chars, Crockford base32 (no `I`, `L`, `O`, `U`) | server | room lifetime |
| `pin` | 4 digits, `1000`–`9999`, minus `1111`/`1234`/`4321` style trivial values | server | until rotated/room ends |
| `code` | 6 chars, Crockford base32 | server | until rotated/room ends |
| `sessionId` | `s_` + 8 hex chars | server | one pairing (survives re-negotiation) |

`pin` and `code` are **secrets**. They are shown only on the receiver's screen and are
never logged in plaintext, never advertised over mDNS by default, and never echoed to
a sender that has not successfully paired.

---

## 4. Roles and lifecycle

```
                     ┌───────────────────────────────┐
   receiver ──join──► │  room OPEN (pin, code, qr)     │ ◄──join── sender
                     └───────────────┬───────────────┘
                          pair-pin (pin | qr code)
                                     │
                             ┌───────▼────────┐
                             │  room PAIRED   │  sessionId, 1 sender + 1 receiver
                             └───────┬────────┘
                       create-offer → answer → ice*
                                     │
                             ┌───────▼────────┐
                             │ room STREAMING │
                             └───────┬────────┘
                        bye / disconnect / TTL
                                     │
                             ┌───────▼────────┐
                             │  room CLOSED   │
                             └────────────────┘
```

Role rules:

- A room is created by the **first** `join`, which must be a receiver. A sender that
  `join`s with no room creates no room; it receives `welcome` with `roomId: null` and a
  `rooms[]` list to pick from (or it pairs via a QR target).
- A room holds **at most one sender and one receiver** in v0.1.
- Only a **paired sender** may send `create-offer`. Only a **paired receiver** may send
  `answer`. `ice` may originate from either paired side.
- Either side may send `bye`; the server closes the room and notifies the other side
  with `peer-left {reason:"bye"}`.

### 4.1 Timers (server-enforced, monotonic clock)

| Name | Value | Effect |
|---|---|---|
| `JOIN_TIMEOUT` | 10 s | socket must `join` after connect, else close `1008` |
| `HEARTBEAT_INTERVAL` | 15 s | server sends `ping`; client must `pong` |
| `HEARTBEAT_TIMEOUT` | 45 s | 3 missed pings → socket closed, `peer-left {reason:"timeout"}` |
| `ROOM_TTL_UNPAIRED` | 300 s | unpaired room destroyed, code/pin invalidated |
| `ROOM_TTL_IDLE` | 120 s | paired room with no message and no media signal → closed |
| `PIN_WINDOW` | 60 s | rolling window for PIN attempt counting |
| `PIN_MAX_ATTEMPTS` | 5 | per room per `PIN_WINDOW` |
| `PIN_LOCKOUT` | 60 s | after exceeding attempts: `PIN_LOCKED`, new PIN issued at expiry |
| `OFFER_DEADLINE` | 30 s | paired sender must send `create-offer` within this or the pairing is dropped |
| `RECONNECT_GRACE` | 60 s | receiver keeps its room after the sender drops; sender may re-pair |

All expiry is server-side. Clients treat `expiresAt`/`expiresIn` as hints for UI
countdowns only.

---

## 5. Message reference

Client→server types (C→S): `join`, `pair-pin`, `qr`, `create-offer`, `answer`, `ice`,
`bye`, `ping`, `pong`, `leave`
Server→client types (S→C): `welcome`, `pair-result`, `qr-payload`, `peer-joined`,
`peer-left`, `error`, `ping`, `pong`

Relayed messages (`create-offer`, `answer`, `ice`) keep their `type` and `payload`
unchanged; the server adds `from`.

| Type | Direction | Purpose |
|---|---|---|
| `join` | C→S | Enter the hub as `sender` or `receiver` |
| `welcome` | S→C | Join accepted: `peerId`, room, PIN/code/QR or room list |
| `pair-pin` | C→S | Pair the two peers using a typed PIN **or** a QR code value |
| `pair-result` | S→C | Pairing accepted or rejected (both peers on success) |
| `qr` | C→S | Request or rotate the QR payload for this room |
| `qr-payload` | S→C | Current `smartmirror://pair?...` URI plus metadata (receiver only) |
| `create-offer` | C→S, relayed | Sender's SDP offer (+ advertised media parameters) |
| `answer` | C→S, relayed | Receiver's SDP answer |
| `ice` | C→S, relayed | Trickled ICE candidate, or end-of-candidates (`candidate: null`) |
| `peer-joined` | S→C | The other side entered the paired room |
| `peer-left` | S→C | The other side left / closed / timed out |
| `bye` | C→S | Leave the room and end the session |
| `leave` | C→S | Leave the hub entirely (close socket after ack) |
| `ping` / `pong` | both | Liveness; `payload.t` echoed |

---

## 6. Message details and JSON examples

Examples elide long SDP bodies as `"v=0\r\n…"`. Ellipses are illustrative only; real
messages contain the complete SDP string.

### 6.1 `join` (C→S)

```json
{
  "v": "0.1",
  "type": "join",
  "id": "m-001",
  "ts": 1762754400000,
  "payload": {
    "role": "receiver",
    "device": {
      "name": "Living Room TV",
      "platform": "fireos",
      "appVersion": "0.1.0",
      "model": "AFTKA"
    },
    "capabilities": ["h264", "vp8", "opus", "audio"]
  }
}
```

| Field | Type | Required | Notes |
|---|---|---|---|
| `role` | `"sender"` \| `"receiver"` | yes | Sender never creates a room |
| `device.name` | string ≤ 64 | yes | Shown to the peer after pairing and in the room list |
| `device.platform` | `"android"` \| `"ios"` \| `"fireos"` \| `"web"` | yes | Drives receiver UI hints |
| `device.appVersion` | string ≤ 32 | yes | Diagnostics |
| `device.model` | string ≤ 64 | no | Diagnostics |
| `capabilities` | string[] | no | Informational codec/feature hints; SDP is authoritative |

### 6.2 `welcome` (S→C)

Receiver (room created):

```json
{
  "v": "0.1",
  "type": "welcome",
  "id": "s-101",
  "replyTo": "m-001",
  "payload": {
    "peerId": "p_9f2c1a77",
    "roomId": "A7K2",
    "pin": "4821",
    "code": "9F3KQ2",
    "qr": "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV",
    "expiresIn": 300,
    "server": { "name": "SmartMirror", "version": "0.1.0" }
  }
}
```

Sender (no room yet):

```json
{
  "v": "0.1",
  "type": "welcome",
  "id": "s-102",
  "replyTo": "m-002",
  "payload": {
    "peerId": "p_31ab0c42",
    "roomId": null,
    "rooms": [
      { "roomId": "A7K2", "name": "Living Room TV", "platform": "fireos", "busy": false, "pairing": ["qr", "pin"] }
    ],
    "expiresIn": 300,
    "server": { "name": "SmartMirror", "version": "0.1.0" }
  }
}
```

`pin`, `code`, and `qr` are present **only** in a receiver's `welcome`. `rooms[]` is
present for senders and may be empty (`[]`).

### 6.3 `pair-pin` (C→S)

The name is historical: **both** pairing methods use this one message so that PIN and
QR can never diverge in validation, rate limiting, or error handling.

PIN method:

```json
{
  "v": "0.1",
  "type": "pair-pin",
  "id": "m-010",
  "payload": { "method": "pin", "roomId": "A7K2", "pin": "4821" }
}
```

QR method (code taken from the scanned URI's `code` parameter):

```json
{
  "v": "0.1",
  "type": "pair-pin",
  "id": "m-011",
  "payload": { "method": "qr", "roomId": "A7K2", "code": "9F3KQ2" }
}
```

| Field | Type | Required | Notes |
|---|---|---|---|
| `method` | `"pin"` \| `"qr"` | yes | Selects which secret is validated |
| `roomId` | string | yes | Must match an open, unpaired room |
| `pin` | string (4 digits) | iff `method=="pin"` | Leading zeros allowed but server never issues them |
| `code` | string (6 chars) | iff `method=="qr"` | Case-insensitive; normalized to uppercase |

Only a **sender** may call `pair-pin`. A receiver calling it yields
`error {code:"ROLE_CONFLICT"}`. Repeated success in the same room yields
`pair-result {ok:false, reason:"ALREADY_PAIRED"}` (pairing rejections use the
`pair-result` envelope; `ALREADY_PAIRED` is listed with the pairing codes in §8).

### 6.4 `pair-result` (S→C, both peers)

Success:

```json
{
  "v": "0.1",
  "type": "pair-result",
  "id": "s-110",
  "replyTo": "m-010",
  "payload": {
    "ok": true,
    "sessionId": "s_77c1e0aa",
    "roomId": "A7K2",
    "peer": {
      "peerId": "p_9f2c1a77",
      "role": "receiver",
      "device": { "name": "Living Room TV", "platform": "fireos" }
    },
    "offerDeadlineMs": 30000
  }
}
```

The receiver receives the mirrored `pair-result` with `replyTo: null` (it made no
request) and `peer.role: "sender"`.

Failure (sent only to the failing sender):

```json
{
  "v": "0.1",
  "type": "pair-result",
  "id": "s-111",
  "replyTo": "m-010",
  "payload": {
    "ok": false,
    "reason": "BAD_PIN",
    "attemptsRemaining": 3,
    "retryAfterMs": 0
  }
}
```

`reason` is one of the error codes in §8 that are marked *pairing*. On
`PIN_LOCKED`, `retryAfterMs` is the lockout remaining and a `qr` rotation has already
been performed server-side (the receiver is pushed a fresh `qr-payload`).

### 6.5 `create-offer` (C→S, relayed)

```json
{
  "v": "0.1",
  "type": "create-offer",
  "id": "m-020",
  "payload": {
    "sdp": { "type": "offer", "sdp": "v=0\r\n…" },
    "media": {
      "video": true,
      "audio": true,
      "width": 1280,
      "height": 720,
      "fps": 30,
      "maxBitrateKbps": 2500
    }
  }
}
```

Relayed to the receiver with `from`:

```json
{
  "v": "0.1",
  "type": "create-offer",
  "id": "s-120",
  "from": {
    "peerId": "p_31ab0c42",
    "role": "sender",
    "device": { "name": "Pixel 8", "platform": "android" }
  },
  "payload": { "sdp": { "type": "offer", "sdp": "v=0\r\n…" }, "media": { "video": true, "audio": true } }
}
```

`media` is advisory metadata for the receiver UI (show "720p30 + audio" while
connecting); the SDP is authoritative. The server must not parse or mutate `sdp`.

### 6.6 `answer` (C→S, relayed)

```json
{
  "v": "0.1",
  "type": "answer",
  "id": "m-030",
  "payload": { "sdp": { "type": "answer", "sdp": "v=0\r\n…" } }
}
```

Relayed to the sender with `from` (receiver's peer info).

### 6.7 `ice` (C→S, relayed)

```json
{
  "v": "0.1",
  "type": "ice",
  "id": "m-040",
  "payload": {
    "candidate": {
      "candidate": "candidate:842163049 1 udp 1677729535 192.168.1.42 54321 typ host generation 0",
      "sdpMid": "0",
      "sdpMLineIndex": 0,
      "usernameFragment": "4a1b"
    }
  }
}
```

End of candidates:

```json
{ "v": "0.1", "type": "ice", "id": "m-041", "payload": { "candidate": null } }
```

**Ordering rule (binding for receivers):** ICE candidates may arrive before the
`answer` is applied locally. Clients must queue remote candidates until
`setRemoteDescription` has resolved, then flush. Dropping an early candidate is a
conformance failure. The server preserves arrival order per direction and does not
buffer.

`ice` is only valid between paired peers; otherwise `error {code:"NOT_PAIRED"}`.

### 6.8 `qr` (C→S) and `qr-payload` (S→C)

`qr` is a **receiver-side** request to read or rotate the pairing QR. Scanning is a
purely local sender operation: the QR URI is self-describing (IP, port, room, code), so
no round trip is needed to interpret it — the sender connects and uses `pair-pin`.

Request current payload (idempotent):

```json
{ "v": "0.1", "type": "qr", "id": "m-050", "payload": { "action": "request" } }
```

Rotate (invalidates the previous `code` and `pin`; both peers' pending attempts fail):

```json
{ "v": "0.1", "type": "qr", "id": "m-051", "payload": { "action": "rotate" } }
```

Response:

```json
{
  "v": "0.1",
  "type": "qr-payload",
  "id": "s-130",
  "replyTo": "m-051",
  "payload": {
    "uri": "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV",
    "roomId": "A7K2",
    "code": "9F3KQ2",
    "pin": "4821",
    "expiresAt": 1762754700000
  }
}
```

`ip` is the **signaling server's** address on the interface the receiver reached
(the accepted socket's local address). The QR is scanned by a sender that must connect
to the server, so advertising the receiver's own address only works when the server
runs on the receiver device. If the server is behind a proxy, bound to multiple
interfaces, or on a different subnet, `ip` is the best-effort address and mDNS/PIN
remain the fallbacks. `pin` is included only for the receiver itself (it already
displays it); it is never sent to a sender.

`action` defaults to `"request"` if omitted. A sender calling `qr` receives
`error {code:"ROLE_CONFLICT"}`.

### 6.9 `peer-joined`, `peer-left` (S→C)

```json
{
  "v": "0.1",
  "type": "peer-joined",
  "id": "s-140",
  "payload": {
    "sessionId": "s_77c1e0aa",
    "peer": { "peerId": "p_31ab0c42", "role": "sender", "device": { "name": "Pixel 8", "platform": "android" } }
  }
}
```

```json
{
  "v": "0.1",
  "type": "peer-left",
  "id": "s-141",
  "payload": { "sessionId": "s_77c1e0aa", "reason": "bye" }
}
```

`reason`: `"bye"` | `"disconnect"` | `"timeout"` | `"room-closed"` | `"replaced"`.

On `"disconnect"`/`"timeout"` the receiver stays in the room for
`RECONNECT_GRACE` (60 s) and the room remains open for the sender to re-pair with the
same PIN/QR. On `"bye"`/`"room-closed"` the room is destroyed immediately.

### 6.10 `bye`, `leave`, `ping`, `pong`

```json
{ "v": "0.1", "type": "bye",   "id": "m-060", "payload": { "reason": "user-stopped" } }
{ "v": "0.1", "type": "leave", "id": "m-061", "payload": {} }
{ "v": "0.1", "type": "ping",  "id": "m-070", "payload": { "t": 1762754460000 } }
{ "v": "0.1", "type": "pong",  "id": "m-071", "payload": { "t": 1762754460000 } }
```

`bye` ends the session but keeps the socket usable (`joined` state, room destroyed).
`leave` closes the socket; the server replies `pong`-free with close code `1000`.
`ping` is sent by either side; `pong` echoes `t` verbatim.

### 6.11 `error` (S→C)

```json
{
  "v": "0.1",
  "type": "error",
  "id": "s-150",
  "replyTo": "m-010",
  "payload": {
    "code": "BAD_PIN",
    "message": "PIN does not match this room",
    "retryable": true,
    "details": { "attemptsRemaining": 3 }
  }
}
```

`error` never terminates a healthy session unless the code is marked *fatal* in §8.

---

### 6.12 Photos (WebRTC data channel, not signaling)

The sender adds an ordered, reliable data channel labelled `photos` to every offer. A
session that only shows photos has no media sections and omits `media` in `create-offer`.
Text messages are JSON, binary messages are chunks of the announced photo.

| Message | Direction | Meaning |
|---|---|---|
| `{"type":"ready","maxSide":1920,"preload":true}` | receiver → sender | The receiver can show photos. Without it, the sender must not send any. `maxSide` (optional, 3072 by default) is the longest side it wants, in pixels: small TVs ask for less. Without `preload` the sender must not use `preload` and `show` |
| `{"type":"photo","id":7,"size":812345}` | sender → receiver | A JPEG of `size` bytes follows (24 MiB at most), to show at once. Replaces an unfinished one. `id` is optional |
| `{"type":"preload","id":8,"size":790112}` | sender → receiver | Same, but only to hold: the user will probably ask for it next |
| `{"type":"show","id":8}` | sender → receiver | Show a photo that is already held |
| `{"type":"view","scale":2.5,"x":0.4,"y":0.6}` | sender → receiver | Zoom (1 = whole photo, 8 at most) and the point at the centre, 0 to 1 |
| `{"type":"hide"}` | sender → receiver | Remove the photo and everything held |
| `{"type":"step","by":1}` | receiver → sender | The remote asks for the next (1) or previous (-1) photo |

Both sides count the photos with an `id` the same way: the receiver holds the last 4
received in full and drops the oldest, so the sender knows what is there without asking.

## 7. LAN discovery

Two independent mechanisms. **QR is authoritative**; mDNS is a convenience layer.

### 7.1 QR (primary)

The receiver paints a QR code whose entire content is one URI:

```
smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV
```

| Parameter | Required | Meaning |
|---|---|---|
| `v` | yes | Protocol version of the *server* the receiver is attached to |
| `ip` | yes | IPv4 (or IPv6 literal) of the **signaling server**, LAN-reachable |
| `port` | yes | Signaling port |
| `room` | yes | Target `roomId` |
| `code` | yes | 6-char pairing code (validates via `pair-pin {method:"qr"}`) |
| `name` | no | Human-readable room/device name, URL-encoded |

Sender algorithm:

1. Parse and validate `v` (same major), `ip`, `port`, `room`, `code`.
2. Open `ws://ip:port/ws` with subprotocol `smartmirror.v0.1`.
3. `join {role:"sender"}`.
4. `pair-pin {method:"qr", roomId:room, code:code}`.
5. On `pair-result {ok:true}` → `create-offer`.

The whole flow needs no mDNS, no broadcast, and no room list — this is why QR is the
primary path and the one used by automated end-to-end tests.

### 7.2 mDNS (optional)

```
Service type : _smartmirror._tcp.local
Instance     : "Living Room TV"._smartmirror._tcp.local
Port         : 8787 (actual signaling port)
TXT records  : v=0.1
               room=A7K2
               name=Living Room TV
               role=receiver
               pair=qr,pin
               proto=smartmirror.v0.1
```

- **`pin` and `code` are never published by default.** Publishing either would let any
  device on the LAN pair without seeing the TV screen, defeating the proximity
  property. A future opt-in (`SM_MDNS_SHARE_CODE=1`) may publish `code` for
  zero-tap pairing on trusted networks, and only while the room is unpaired.
- Senders may browse to fill the room list; every discovered room still requires a PIN
  or QR code to pair.
- mDNS failure (AP isolation, multicast filtering, VPN) must not disable any other
  path. Treat discovery results as a hint, never as truth.
- TTL: advertisements stop when the room closes; senders must not cache a room for
  more than 30 s.

---

## 8. Error codes

| Code | Fatal? | Typical cause | Client action |
|---|---|---|---|
| `BAD_VERSION` | yes | `v` major mismatch or missing subprotocol | Show "update required", do not retry |
| `BAD_MESSAGE` | no | Malformed JSON, missing `type`/`payload`, wrong field type | Log, do not retry the same message |
| `UNKNOWN_TYPE` | no | Type not in this version | Log, ignore |
| `TOO_LARGE` | yes | Message over 256 KiB | Do not retry; the server closes with `1008` |
| `ROLE_CONFLICT` | no | Sender called a receiver-only message (or vice versa) | Programming error; log |
| `ROOM_NOT_FOUND` | no | Room expired or `roomId` wrong | Receiver: recreate room. Sender: rescan/reselect |
| `ROOM_BUSY` | no | Room already has a peer in that role | Retry later |
| `ALREADY_PAIRED` | no | Pairing attempted on a paired room | Ignore |
| `BAD_PIN` | no | Wrong PIN (pairing) | Show attempts remaining |
| `BAD_CODE` | no | Wrong/expired QR code (pairing) | Ask user to rescan |
| `PIN_LOCKED` | no | Too many attempts (pairing) | Wait `retryAfterMs`, expect new code |
| `NOT_PAIRED` | no | SDP/ICE before pairing | Ignore |
| `RATE_LIMITED` | no | Message flood (> 30 msg/s sustained) | Back off 1 s |
| `PEER_GONE` | no | Relay target vanished | Wait for `peer-joined` / re-pair |
| `INTERNAL` | no | Server bug | Log with `replyTo` |

Pairing-related codes (`BAD_PIN`, `BAD_CODE`, `PIN_LOCKED`, `ROOM_NOT_FOUND`,
`ROOM_BUSY`, `ALREADY_PAIRED`) are the allowed values of `pair-result.reason`.

---

## 9. Worked transcripts

### 9.1 QR pairing, cold start (the happy path)

```
RECEIVER →  join {role:"receiver", device:{name:"Living Room TV", platform:"fireos", ...}}
SERVER   →  welcome {peerId:"p_9f2c1a77", roomId:"A7K2", pin:"4821", code:"9F3KQ2",
                     qr:"smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV"}
            [TV renders PIN 4821 + QR]

SENDER   →  join {role:"sender", device:{name:"Pixel 8", platform:"android", ...}}
SERVER   →  welcome {peerId:"p_31ab0c42", roomId:null, rooms:[{roomId:"A7K2", ...}]}
            [user scans QR → ip=192.168.1.42, port=8787, room=A7K2, code=9F3KQ2]

SENDER   →  pair-pin {method:"qr", roomId:"A7K2", code:"9F3KQ2"}
SERVER   →  pair-result {ok:true, sessionId:"s_77c1e0aa", peer:{...receiver...}}   [to sender]
SERVER   →  pair-result {ok:true, sessionId:"s_77c1e0aa", peer:{...sender...}}     [to receiver]
SERVER   →  peer-joined {sessionId:"s_77c1e0aa", peer:{...sender...}}              [to receiver]

SENDER   →  create-offer {sdp:{type:"offer", sdp:"…"}, media:{video:true, audio:true, 1280x720@30}}
SERVER   →  create-offer {from:{...sender...}, payload:{...}}                      [to receiver]
RECEIVER →  answer {sdp:{type:"answer", sdp:"…"}}
SERVER   →  answer {from:{...receiver...}, payload:{...}}                          [to sender]

SENDER   →  ice {candidate:{...}}            → relayed to receiver
RECEIVER →  ice {candidate:{...}}            → relayed to sender
            (both may trickle many candidates; `candidate:null` ends gathering)

            [DTLS handshake → SRTP flows directly; server is now idle]
```

### 9.2 PIN pairing with a mistake

```
SENDER   →  pair-pin {method:"pin", roomId:"A7K2", pin:"1111"}
SERVER   →  pair-result {ok:false, reason:"BAD_PIN", attemptsRemaining:4}

SENDER   →  pair-pin {method:"pin", roomId:"A7K2", pin:"4821"}
SERVER   →  pair-result {ok:true, ...}   [both peers]

…5 failures within 60 s would instead produce:
SERVER   →  error {code:"PIN_LOCKED", retryable:true, details:{retryAfterMs:60000}}
SERVER   →  qr-payload {uri:"…code=NEWONE…", pin:"7355", expiresAt:…}   [receiver]
```

### 9.3 Teardown

```
SENDER   →  bye {reason:"user-stopped"}
SERVER   →  peer-left {sessionId:"s_77c1e0aa", reason:"bye"}   [to receiver]
            [room destroyed, socket stays open in `joined` state]
```

---

## 10. Conformance checklist

Every client implementation (two receivers, two senders) must satisfy:

1. Sends `v: "0.1"` and requests subprotocol `smartmirror.v0.1` on every connection.
2. Rejects a `welcome` whose `roomId` is `null` when it is a receiver (server bug →
   retry once, then surface an error).
3. Handles `pair-result.ok === false` without dropping the socket and displays
   `attemptsRemaining`/`retryAfterMs`.
4. Buffers `ice` received before remote description is set (see §6.7).
5. Sends `candidate: null` when ICE gathering completes.
6. Replies to `ping` with `pong` echoing `t`, and does not rely on `ts` for timing.
7. Ignores unknown payload fields and unknown message types.
8. Closes the room with `bye` on user stop, app background (Android sender may keep
   streaming, but must `bye` on capture revocation), or unrecoverable error.
9. Never logs `pin` or `code` in plaintext at info level.
10. Survives `peer-left` by returning to `joined` and offering re-pair, not by
    assuming the room is gone.

---

## 11. Versioning

- `v` is `major.minor`. **Minor** increments are additive only: new optional fields,
  new message types that old clients may ignore. **Major** increments may break.
- A server receiving a higher major replies `error {code:"BAD_VERSION"}` and closes
  with `1008`.
- The QR URI carries `v`; a sender must refuse a `v` it does not implement rather than
  attempt a downgrade.
- Reserved namespaces for future versions (do **not** use in v0.1):
  `gallery-*` (manifest, item, ack, request), `stats`, `input-*`, `clipboard`,
  `audio-route`.

### Change log

| Version | Date | Change |
|---|---|---|
| 0.1 | 2026-11-10 | Initial contract: join/welcome, PIN+QR pairing, SDP/ICE relay, heartbeat, error codes |
| 0.1 | 2026-11-13 | Clarifications, no wire change: QR `ip` is the signaling server's local address; `TOO_LARGE` is fatal (close `1008`); `ALREADY_PAIRED` is delivered as a `pair-result` failure |

---

## Appendix A — Envelope JSON Schema (draft-07 subset)

```json
{
  "$schema": "http://json-schema.org/draft-07/schema#",
  "$id": "https://smartmirror.local/schema/envelope-0.1.json",
  "title": "SmartMirror signaling envelope v0.1",
  "type": "object",
  "required": ["v", "type", "id", "payload"],
  "properties": {
    "v": { "type": "string", "pattern": "^0\\.[0-9]+$" },
    "type": {
      "type": "string",
      "enum": [
        "join", "welcome", "pair-pin", "pair-result", "qr", "qr-payload",
        "create-offer", "answer", "ice", "peer-joined", "peer-left",
        "bye", "leave", "ping", "pong", "error"
      ]
    },
    "id": { "type": "string", "minLength": 1, "maxLength": 64, "pattern": "^[A-Za-z0-9_-]+$" },
    "ts": { "type": "integer", "minimum": 0 },
    "replyTo": { "type": "string", "maxLength": 64 },
    "from": {
      "type": "object",
      "required": ["peerId", "role"],
      "properties": {
        "peerId": { "type": "string", "pattern": "^p_[0-9a-f]{8}$" },
        "role": { "enum": ["sender", "receiver"] },
        "device": {
          "type": "object",
          "properties": {
            "name": { "type": "string", "maxLength": 64 },
            "platform": { "enum": ["android", "ios", "fireos", "web"] },
            "appVersion": { "type": "string", "maxLength": 32 },
            "model": { "type": "string", "maxLength": 64 }
          }
        }
      }
    },
    "payload": { "type": "object" }
  },
  "additionalProperties": true
}
```

Per-type payload schemas are intentionally deferred to the implementing task; this
document plus the examples in §6 are the contract.

---

## Appendix B — Reference constants

```
SIGNALING_PORT          = 8787
SIGNALING_PATH          = /ws
SUBPROTOCOL             = smartmirror.v0.1
PROTOCOL_VERSION        = 0.1
MDNS_SERVICE            = _smartmirror._tcp.local
QR_SCHEME               = smartmirror://pair
MAX_MESSAGE_BYTES       = 262144
HEARTBEAT_INTERVAL_MS   = 15000
HEARTBEAT_TIMEOUT_MS    = 45000
ROOM_TTL_UNPAIRED_S     = 300
ROOM_TTL_IDLE_S         = 120
PIN_MAX_ATTEMPTS        = 5
PIN_WINDOW_MS           = 60000
PIN_LOCKOUT_MS          = 60000
OFFER_DEADLINE_MS       = 30000
RECONNECT_GRACE_S       = 60
```
