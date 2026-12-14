# SmartMirror signaling server

Node 20+ / TypeScript WebSocket signaling server implementing
[`docs/SIGNALING_PROTOCOL.md`](../docs/SIGNALING_PROTOCOL.md) v0.1. It brokers
presence, PIN/QR pairing, and opaque SDP/ICE relay between one sender and one
receiver per room. Media never traverses this server.

## Quick start

```bash
cd server
npm install
npm run build
npm start                 # ws://0.0.0.0:8787/ws
```

Health check: `http://127.0.0.1:8787/health`.

```json
{
  "v": "0.1",
  "type": "join",
  "id": "m-001",
  "payload": {
    "role": "receiver",
    "device": { "name": "Living Room TV", "platform": "fireos", "appVersion": "0.1.0" }
  }
}
```

Connect with the `smartmirror.v0.1` subprotocol and send text frames only. A
receiver receives a `welcome` containing `roomId`, `pin`, `code`, and the
`smartmirror://pair?...` URI; a sender joins with `roomId: null` plus a room list,
then pairs with `pair-pin {method:"pin"|"qr"}`.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `SM_PORT` | `8787` | WebSocket/HTTP port |
| `SM_HOST` | `0.0.0.0` | Bind interface (use `127.0.0.1` for local-only testing) |
| `SM_SERVER_NAME` | `SmartMirror` | `welcome.server.name` |

Copy `.env.example` to `.env` for reference; the server reads the process
environment directly and does not load `.env` itself. This server intentionally
has no other required configuration: there is no database, TLS, STUN/TURN, or
account system in v0.1.

## Layout

| File | Responsibility |
|---|---|
| `src/index.ts` | Entry point: env parsing, listen, graceful shutdown |
| `src/server.ts` | WebSocket hub: join/welcome, pairing, relay, timers, heartbeat |
| `src/rooms.ts` | In-memory room store, PIN/code/ID generation, attempt accounting |
| `src/protocol.ts` | Envelope parsing, payload validation, constants, error catalog, QR URI |
| `tests/protocol.test.mjs` | Integration and unit tests against a real server on an ephemeral port |

## Implemented behavior

### Messages

Client → server: `join`, `pair-pin`, `qr`, `create-offer`, `answer`, `ice`,
`bye`, `ping`, `pong`, `leave`.

Server → client: `welcome`, `pair-result`, `qr-payload`, `peer-joined`,
`peer-left`, `error`, `ping`, `pong`.

Relayed `create-offer`, `answer`, and `ice` keep their type and payload
unchanged; the server adds `from`. Incoming client `from`/`replyTo` fields are
stripped. Unknown envelope fields are ignored; unknown types get
`error {code:"UNKNOWN_TYPE"}`.

### Rooms and pairing

- A room is created by the first `receiver` join; a `sender` join returns
  `roomId: null` and a room list (`busy` set for paired rooms).
- At most one sender and one receiver per room.
- `pair-pin` is the single validation path for both PIN and QR (`method`
  selects the secret). Only senders may pair; a receiver gets `ROLE_CONFLICT`.
- Successful pairing returns `pair-result` to both sides plus `peer-joined` to
  the receiver, and starts the 30 s `create-offer` deadline.
- `qr {action:"request"}` returns the current payload; `{action:"rotate"}`
  issues a fresh PIN + code and invalidates the old QR.
- `bye` notifies the peer with `peer-left {reason:"bye"}` and destroys the room
  while keeping both sockets joined. `leave` closes the socket with 1000.
- A sender disconnect/timeout keeps the room alive for `RECONNECT_GRACE` (60 s)
  so a sender can re-pair with the same PIN/QR; the receiver sees
  `peer-left {reason:"disconnect"|"timeout"}`.

### Secrets

- PIN: four digits from `1000`–`9999`, cryptographically random
  (`crypto.randomInt`), excluding repeated digits, ascending/descending runs,
  and common values such as `0000`, `1111`, `1234`, `4321`.
- Code: 6 Crockford base32 chars (`I`, `L`, `O`, `U` never issued), normalized
  case-insensitively and compared only within the addressed room.
- `pin`/`code` appear only in a receiver's `welcome`/`qr-payload` and in
  S→C pairing responses. They are never logged in plaintext and never included
  in a sender's room list.
- QR URI: `smartmirror://pair?v=0.1&ip=<server local address>&port=<actual>&room=<id>&code=<code>&name=<encoded>`.
  `ip` is the interface the receiver connected to, because senders must reach the
  signaling server (not the receiver).

### Security and limits

| Behavior | Implementation |
|---|---|
| Rate limit | Token bucket, 30 msg/s per socket; overflow → `RATE_LIMITED` (back off 1 s) |
| PIN/code failures | 5 failures per room in a rolling 60 s window → 60 s lockout |
| Lockout side effect | Rotate PIN **and** code; push fresh `qr-payload` to receiver |
| Binary frames | `error BAD_MESSAGE`, close `1002` |
| Version mismatch / missing subprotocol | `error BAD_VERSION`, close `1008` |
| Oversized frames | 256 KiB `maxPayload`; `TOO_LARGE` / close `1008` |
| Join requirement | `join` within 10 s or close `1008` |
| Heartbeat | Server `ping` every 15 s; no traffic for 45 s → close `1008`, `peer-left {reason:"timeout"}` |
| Room TTL | Unpaired 300 s; paired idle 120 s (reset by relayed traffic) |
| Offer deadline | 30 s after pairing, else pairing is dropped and the receiver is notified |

### Error codes

`BAD_VERSION`, `BAD_MESSAGE`, `UNKNOWN_TYPE`, `TOO_LARGE`, `ROLE_CONFLICT`,
`ROOM_NOT_FOUND`, `ROOM_BUSY`, `ALREADY_PAIRED`, `BAD_PIN`, `BAD_CODE`,
`PIN_LOCKED`, `NOT_PAIRED`, `RATE_LIMITED`, `PEER_GONE`, `INTERNAL`.

Pairing rejections (`BAD_PIN`, `BAD_CODE`, `PIN_LOCKED`, `ROOM_NOT_FOUND`,
`ROOM_BUSY`, `ALREADY_PAIRED`) are delivered as `pair-result {ok:false}` per
protocol §6.4 and include `attemptsRemaining`/`retryAfterMs` where applicable.
`PIN_LOCKED` is additionally emitted as an `error` envelope with
`details.retryAfterMs` (matching §9.2), immediately after the rotated
`qr-payload` is pushed to the receiver. Other codes are delivered as `error`
envelopes.

## Tests

```bash
npm install
npm test        # builds, then runs node:test against a real server
npm run build   # type-check + emit dist/
```

The suite covers the full QR happy path (receiver/sender join → pair → offer →
answer → ICE both ways → bye), PIN countdown/lockout with secret rotation,
QR rotation, reconnect grace, role/state errors, rate limiting, join timeout,
missing subprotocol, and heartbeat enforcement. No tests are skipped.

## Operational notes

- State is in memory only. Restarting the server drops rooms and pairings but
  does not interrupt media that is already flowing (DTLS-SRTP is peer-to-peer).
- `ws://` is plaintext by design for a trusted LAN (protocol §2); media is
  encrypted by WebRTC regardless. WSS is a v0.2 item.
- The process is stateless with respect to secrets: they live only in memory
  and are never written to disk or logs.
- The server does not implement mDNS advertising; QR is the authoritative
  discovery path (protocol §7). A receiver can render the URI returned in
  `welcome.qr`.
