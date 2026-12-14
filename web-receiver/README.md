# SmartMirror web receiver

Reference **receiver** for SmartMirror v0.1: a single static page that joins the
LAN signaling server as a receiver, shows the pairing PIN/QR screen, answers the
Android sender's WebRTC offer with the browser-native `RTCPeerConnection`, and
renders the decoded video with a live stats overlay.

The wire contract is [`docs/SIGNALING_PROTOCOL.md`](../docs/SIGNALING_PROTOCOL.md);
the component rationale is in [`docs/ARCHITECTURE.md`](../docs/ARCHITECTURE.md).
This implementation does not extend the protocol.

## Quick start

Prerequisites: Node.js 20+ and a running signaling server.

```bash
# Terminal 1 — signaling server (ws://0.0.0.0:8787/ws)
cd server
npm install
npm run build
npm start

# Terminal 2 — web receiver
cd web-receiver
npm install
npm run build
npm run serve
# open http://localhost:8080
```

`npm run serve` is a dependency-free static server. `npm run build` type-checks
the TypeScript and bundles `src/main.ts` (including the QR renderer) into
`dist/app.js`; at runtime the browser only downloads static files. If you prefer
another static server, serve the `web-receiver/` directory itself — `index.html`
expects `./dist/app.js` and `./styles.css`.

On the page:

1. The signaling URL defaults to `ws://<page-host>:8787/ws`. Change it if the
   server runs elsewhere.
2. Press **Connect**. The receiver joins as `{ role: "receiver", device: {
   platform: "web" } }` with subprotocol `smartmirror.v0.1`.
3. The room's **PIN**, **room id**, **code**, and `smartmirror://pair?...` QR code
   appear. **Rotate QR / PIN** sends `qr {action:"rotate"}`.
4. Scan the QR with the sender, or type the PIN. On `pair-result {ok:true}` the
   receiver waits for `create-offer`, applies it, sends `answer`, and trickles ICE.
5. When the media connection is live, the page shows the video, an **Unmute
   audio** control (playback starts muted for autoplay), and resolution / FPS /
   bitrate / RTT / codec / packet-loss counters refreshed every second.
6. **Stop mirroring** sends `bye`, leaves the socket, and requests a fresh room.

## What is implemented

| Area | Behavior |
|---|---|
| Signaling | join/welcome, `pair-result` success and failure, `create-offer` → `answer`, `ice`, `qr`/`qr-payload`, `peer-joined`, `peer-left`, `bye`, `leave`, `ping`→`pong`, `error`; unknown types are ignored |
| Pairing screen | Large PIN, room id, code, canvas QR rebuilt from the connected signaling endpoint (fallback: server URI), text fallback if canvas rendering fails, countdown from `expiresIn`/`expiresAt` (hint only), rotate button |
| ICE | Remote candidates are queued until `setRemoteDescription` resolves, then applied in arrival order; `candidate: null` is preserved and `ice` end-of-candidates is sent when local gathering completes |
| Media | `RTCPeerConnection({ iceServers: [] })`, Unified Plan (browser default), one video track plus optional audio, `autoplay muted playsinline`, unmute button, stats via `getStats()` every 1 s |
| Teardown | `peer-left` returns to `joined`; `disconnect`/`timeout` keeps the room for re-pairing, `bye`/`room-closed` reconnects for a fresh PIN/QR |
| Secrets | `pin` and `code` are only rendered on the receiver screen. The logger redacts them and never logs payloads; a test asserts no plaintext secret reaches any log level |

## Protocol notes

- Receiver `welcome` with `roomId: null` is a server bug: the client retries once
  with a fresh socket and then surfaces an `INTERNAL` error (conformance item 2).
- Pairing failure (`pair-result.ok === false`) never closes the socket; the UI
  shows the reason, attempts remaining, and retry delay.
- The client sends `v: "0.1"` and requests `smartmirror.v0.1` on every connect.
  It ignores unknown message types and unknown payload fields.
- `ts` is never used for expiry; countdowns are UI hints, expiry is server-side.
- `bye`/`leave` are sent on user stop and on `beforeunload` where possible.

## Media details

- Host candidates only by default (`iceServers: []`), matching the LAN-only MVP.
  The receiver must tolerate the absence of STUN/TURN; when the two devices are
  on different subnets/AP isolation, media cannot connect — use the same LAN.
- The receiver never captures media; it only answers. `iceServers` is
  deliberately empty in v0.1 (TURN is out of scope).
- H.264/VP8/Opus selection is whatever the sender offers and the browser
  supports. Hardware decode is the browser's choice; the `<video>` element uses
  it automatically.
- The overlay reads `inbound-rtp` video stats, the selected candidate pair's
  `currentRoundTripTime`, and the negotiated codec mime type.

## Tests

```bash
npm test
```

This runs `npm run build` followed by Node's test runner over `tests/*.test.mjs`.
It covers:

- **Signaling client** (`tests/signaling.test.mjs`): join envelope shape and
  subprotocol, welcome parsing (PIN/code/QR/expiry), invalid-welcome retry,
  pair-result success/failure, ping/pong echo, unknown-type tolerance, QR
  rotation, offer/answer, ICE ordering incl. `null`, `peer-left` recovery, bye,
  fatal errors/version mismatch, malformed frames, and secret-free logging.
- **QR URI parsing** (`tests/qr.test.mjs`): required parameters, version-major
  rejection, port/room/code validation, Crockford normalization, IPv6, encoding.
- **ICE queue** (`tests/ice-queue.test.mjs`): pre-remote-description buffering,
  strict arrival order, serialized async application, error recovery, reset, and
  end-of-candidates preservation.
- **Stats math** (`tests/stats.test.mjs`): report parsing, RTT/codec selection,
  bitrate deltas and counter resets.
- **Mock integration** (`tests/integration.mock.test.mjs`): a scripted `ws`
  server drives QR pairing, offer → answer relay, bidirectional ICE, `bye`, and
  wrong-PIN recovery through the real compiled signaling client.

`npm test` currently reports **46 passing, 0 failing, 0 skipped**.

### Browser/WebRTC limitation

There is no headless browser in this task's environment, so no test opens a real
`RTCPeerConnection`. The signaling path is covered by unit + mock integration
tests, and the real server relay is covered by `npm run smoke:relay`. The media
path is intentionally thin (`src/receiver.ts`) and must be verified manually in
a browser with a sender, or later by the Android sender's E2E setup:

1. Start `server/` and `npm run serve`.
2. Open `http://localhost:8080` in Chrome/Firefox.
3. Pair a sender and confirm video, audio (after unmute), and moving stats.
4. Verify rotate, stop (returns to a fresh PIN/QR), and sender `bye`.

## Interop smoke test (real server)

```bash
cd server && npm install && npm run build   # required once
cd ../web-receiver
npm run build
npm run smoke:relay
```

The script starts the real server entry (`server/dist/index.js`) on
`ws://127.0.0.1:8787/ws` (override with `SMOKE_PORT`), connects the receiver's
compiled signaling client, joins a mocked sender over `ws`, pairs via QR, and
asserts offer/answer relay, ICE in both directions including `candidate: null`,
and `peer-left {reason:"bye"}`. It prints `SMOKE PASS` and never prints the PIN
or code. It exercises signaling only — not DTLS/SRTP media.

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `WebSocket connection failed` | Server not running, wrong host/port, or firewall blocking 8787. Health check: `http://<host>:8787/health`. |
| QR scans but sender cannot connect | The `ip` in the QR is the signaling server's address on the interface the receiver used. VPNs, multiple NICs or a server on another subnet can produce an unreachable address; use PIN pairing or fix the server URL. |
| Page is served over HTTPS but connects to `ws://` | Mixed-content blocking. Serve the page over HTTP on the LAN or put both behind WSS. |
| Video is black but stats move | Browser autoplay policy or codec issue. Click **Unmute audio**, then check the console/stats codec. |
| No audio | The sender may not have captured audio (Android playback-capture restrictions) or there is no audio track. The unmute control only appears when an audio track exists. |
| Countdown expires | The room TTL is server-side. Reconnect to create a new room; the UI countdown is only a hint. |

## Security notes

- `pin` and `code` are secrets. They are rendered only on the receiver screen,
  never put in URLs or info logs, and never sent to a sender. The signaling
  client's logger redacts `pin`/`code`/`uri` fields defensively.
- v0.1 uses plaintext `ws://` on a trusted LAN by design. Media confidentiality
  comes from DTLS-SRTP, not the signaling channel. WSS is a v0.2 item.
- The page has no build-time or runtime third-party scripts beyond the bundled
  QR renderer; `serve.mjs` sends `X-Content-Type-Options: nosniff` and a
  restrictive CSP.

## Limitations (v0.1)

- One sender, one receiver, one room; receiver answers only (no glare handling).
- No TURN, no simulcast/SVC, no renegotiation, no gallery DataChannel.
- No auto-reconnect of the signaling socket after an unexpected close; press
  **Connect** (room-destroying `peer-left` reasons do reconnect automatically).
- Stats are sampled at 1 Hz and are informational; adaptation is post-MVP.
