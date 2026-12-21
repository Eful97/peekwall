# Architecture

Status: v0.1 foundation. This document describes the intended shape of the system.
The wire contract lives in [`SIGNALING_PROTOCOL.md`](./SIGNALING_PROTOCOL.md) and is
authoritative; this file explains *why* it looks that way.

---

## 1. Components

```
                         ┌──────────────────────────────────────────┐
                         │            HOME LAN (Wi-Fi 5/6)          │
                         │                                          │
  ┌──────────────────┐   │   ┌──────────────────────────────────┐   │   ┌────────────────────┐
  │  PHONE (sender)  │   │   │   SIGNALING SERVER  :8787        │   │   │  TV (receiver)     │
  │                  │   │   │                                  │   │   │                    │
  │ ┌──────────────┐ │   │   │  ┌────────────┐  ┌────────────┐  │   │   │ ┌────────────────┐ │
  │ │ Capture      │ │   │   │  │ Room store │  │ Pairing    │  │   │   │ │ TV app         │ │
  │ │ MediaProjection│  │   │  │ (in-memory)│  │ PIN/QR     │  │   │   │ │ (Kotlin)       │ │
  │ │ (Android)    │ │   │   │  └────────────┘  └────────────┘  │   │   │ └────────────────┘ │
  │ └──────┬───────┘ │   │   │  ┌────────────────────────────┐  │   │   │         or         │
  │        │ frames  │   │   │  │ WebSocket hub  /ws         │  │   │   │ ┌────────────────┐ │
  │ ┌──────▼───────┐ │   │   │  │ (JSON relay only)          │  │   │   │ │ Web page       │ │
  │ │ H.264 encoder│ │   │   │  └────────────────────────────┘  │   │   │ │ RTCPeerConnection│ │
  │ │ Opus encoder │ │   │   └───────────▲──────────▲───────────┘   │   │ └────────────────┘ │
  │ └──────┬───────┘ │   │               │          │               │   │         │          │
  │ ┌──────▼───────┐ │   │        WS control│          │WS control    │   │ ┌───────▼────────┐ │
  │ │ WebRTC peer  │ │   │               │          │               │   │ │ WebRTC peer    │ │
  │ │ (DTLS-SRTP)  │ │   │               │          │               │   │ │ + HW decoder   │ │
  │ └──────┬───────┘ │   │               │          │               │   │ └───────┬────────┘ │
  └────────┼─────────┘   │               │          │               │   └─────────┼──────────┘
           │             │               │          │               │             │
           └─────────────┴───────────────┴──────────┴───────────────┴─────────────┘
                    ══════════ SRTP media, direct UDP ══════════
                        (never through the signaling server)
```

`TV app` is the single `tv-receiver/` module with `fireOs` and `androidTv` flavors
(§1.1). `PHONE` is Android only in the MVP; iOS is Phase 2 (§1.2).

### Component responsibilities

| Component | Stack | Owns | Must not own |
|---|---|---|---|
| **Signaling server** | Node 20+ / TypeScript, `ws` | Rooms, pairing codes, SDP/ICE relay, presence, timeouts | Media, accounts, persistence |
| **Android sender** | Kotlin, `MediaProjection`, `AudioPlaybackCapture`, `org.webrtc` | Capture, encode, offer creation, ICE | Answering, decoding |
| **TV receiver** | Kotlin, Leanback/Compose-for-TV, `org.webrtc`; flavors `fireOs` (API 28/30) and `androidTv` (API 28+) | Answer, decode, render video + play audio, show PIN/QR, DPAD UI | Encoding, capture |
| **Web receiver** | TypeScript, native `RTCPeerConnection` | Answer, decode, render, show PIN/QR | Encoding, capture |

**Role asymmetry is deliberate.** The sender always creates the offer and owns the
media tracks; the receiver always answers. This removes glare/rollback handling from
v0.1 and makes the state machine identical on both receivers.

### 1.1 TV receiver: one module, two flavors

`tv-receiver/` produces one app from one shared source set:

| Path | Contents |
|---|---|
| `app/src/main/` | Player core: signaling client, `RTCPeerConnection`, hardware H.264 decode, audio renderer, PIN/QR screen, DPAD focus model |
| `app/src/fireOs/` | Fire OS manifest, mobile-style launcher activity + Fire TV home tile, banner assets, Appstore metadata |
| `app/src/androidTv/` | Android TV manifest with `LEANBACK_LAUNCHER` intent, Leanback banner, TV input handling |

Product flavors are `fireOs` and `androidTv`. Supported targets: **Fire OS 7 (API 28)
and Fire OS 8 (API 30)** on Fire TV Stick hardware, and **Android TV 9+ (API 28+)** on
Google TV / Chromecast-class devices. The player core must stay flavor-agnostic — no
`BuildConfig.FLAVOR` branching outside launcher and UI-shell code — so a bug fixed for
one target is fixed for both.

Every receiver interaction is DPAD-reachable: deterministic focus order, an on-screen
numeric keypad for PIN entry (no soft keyboard dependency), a clearly visible focus
ring (3 m viewing distance), and no action available only via touch or long-press.

### 1.2 iOS: deferred to Phase 2

There is no iOS component in the MVP and no `ios-sender/` directory. Whole-device
capture would require a ReplayKit Broadcast Upload Extension capped at roughly 50 MB,
unable to present a picker, and forced to host the entire WebRTC stack (or hand frames
across processes through an App Group). Add App Store review for a broadcast extension
and the absence of any `AudioPlaybackCapture` equivalent, and its cost rivals the whole
Android + TV + web path. Phase 2 may revisit it; the signaling protocol is already
platform-neutral, so no contract change is needed.

### Trust boundaries

- The LAN is *trusted for transport, not for identity*. A 4-digit PIN (10 000
  combinations) is only meaningful because it is short-lived, single-use, and
  rate-limited. See §6.
- The signaling server sees SDP and ICE candidates, never media. Because WebRTC
  mandates DTLS-SRTP, a malicious server can deny service or mis-route a handshake,
  but cannot decrypt an established stream.
- Receiver-side confirmation: the TV shows "Connected to <device name>" so a user can
  notice an unexpected pairing.

---

## 2. Media path

**Tracks.** Exactly one video track and (optionally) one audio track per session, in a
single `RTCPeerConnection` using Unified Plan semantics.

| Aspect | Decision (v0.1) | Rationale |
|---|---|---|
| Video codec | H.264 Constrained Baseline, `packetization-mode=1` | Universal hardware decode on Fire TV, Android TV, Android phones, and browsers; low decode latency |
| Fallback codec | VP8 | Older Fire OS builds and some browsers lack H.264 decode in WebRTC |
| Audio codec | Opus, 48 kHz, mono (stereo if content is stereo) | WebRTC default; ~64–96 kbps |
| Default capture | 1280×720 @ 30 fps | Balance of sharpness and Wi-Fi headroom |
| Max capture | 1920×1080 @ 30 fps | 1080p60 is a non-goal for v1 |
| Video bitrate | 2.5 Mbps default, 1.0–6.0 Mbps adaptive | Fits typical 5 GHz home Wi-Fi with headroom |
| Keyframe interval | 2 s target (60 frames) | Fast recovery without wasting bandwidth; the WebRTC encoder ultimately decides the GOP (no public Android API to pin it in v0.1) |
| Latency target | < 150 ms glass-to-glass on 5 GHz | Achievable with direct host candidates and no jitter buffer padding |

**ICE.** Host candidates only by default (`iceServers: []` or LAN STUN only). Phone
and TV are on the same subnet, so a direct UDP path exists; TURN is explicitly out of
scope. Both peers must tolerate a missing STUN server and still connect — this is a
hard acceptance test for every receiver implementation.

**Transport hygiene.**

- Send-side bandwidth allocation (`b=AS` in SDP) is set, not left to browser heuristics.
- `RTCRtpSender.setParameters` is used for runtime bitrate adaptation based on
  receiver-reported stats (post-MVP).
- No simulcast, no SVC in v0.1. One spatial layer, one temporal layer.

**Audio capture reality check.**
`AudioPlaybackCapture` (Android 10+) only captures apps that allow playback capture;
apps with `allowAudioPlaybackCapture=false` (most DRM video apps) produce silence. The
sender must surface this state ("Audio: unavailable for this app") rather than appear
broken. Fire OS and Android TV receivers are decode/render only and impose no audio
capture requirement; the sender is always the Android phone.

---

## 3. Signaling flow (sequence)

Connection setup, happy path. Numbered steps correspond to messages in the protocol
doc; `C→S` is client to server, `S→P` is server to peer.

```
SENDER (phone)                 SERVER                      RECEIVER (TV)
     │                           │                              │
     │                           │◄──── 1. join {role:receiver} ─┤
     │                           ├──── 2. welcome {room, pin, qr}┤
     │                           │                              │ (shows PIN + QR)
     │                           │                              │
     ├── 3. join {role:sender} ─►│                              │
     │◄── 4. welcome {rooms[]} ──┤                              │
     │                           │                              │
     │   ── user scans QR / types PIN ──                          │
     ├── 5. pair-pin {pin} ─────►│                              │
     │                           ├── 6. peer-joined ───────────►│
     │◄── 7. pair-result {ok} ───┤                              │
     │                           │                              │
     ├── 8. create-offer {sdp} ─►│                              │
     │                           ├── 9. create-offer {sdp} ────►│
     │                           │◄── 10. answer {sdp} ─────────┤
     │◄── 11. answer {sdp} ──────┤                              │
     │                           │                              │
     ├── 12. ice {candidate} ───►│                              │
     │                           ├── 13. ice {candidate} ──────►│
     │◄───────────────── 14. ice {candidate} ◄──────────────────┤
     │                           │                              │
     │◄══════════════════ SRTP media, direct UDP ══════════════►│
     │                           │                              │
     │                           │◄──── 15. bye (on either side)─┤
     │                           ├──── 16. peer-left ──────────►│
```

Notes:

- Steps 8–14 are pure relay: the server validates the room and pairing state, adds
  `from`, and forwards. It never parses or rewrites SDP.
- Trickle ICE is expected. Candidates may arrive before the answer; the receiver must
  buffer them until `setRemoteDescription` completes (standard `addIceCandidate`
  queueing).
- The server may interleave `ping`/`pong` and `error` at any point.

### State machine (identical on both clients)

```
idle ──join──► joined ──pair-result(ok)──► paired ──offer/answer──► negotiating
                  │                          │                        │
                  │                          │                        ├─iceComplete──► streaming
                  │                          │                        │                  │
                  └────error/timeout─────────┴────────────────────────┴──bye/close──────► closed
```

| State | Meaning | Allowed outbound types |
|---|---|---|
| `idle` | socket not open | — |
| `joined` | in a room, not paired | `pair-pin`, `qr`, `leave` |
| `paired` | peer bound to this session | `create-offer` (sender) / nothing (receiver) |
| `negotiating` | SDP exchanged, ICE gathering | `ice`, `bye` |
| `streaming` | `connectionState === "connected"` | `ice`, `bye`, (future: `stats`) |
| `closed` | session over | — |

---

## 4. Pairing

Two mechanisms, one broker. Both end with the same server-side `pair-pin` validation
and the same `pair-result`.

### 4.1 PIN pairing (manual)

1. Receiver `join`s; server allocates room `R` with a **4-digit PIN** (`0000`–`9999`,
   cryptographically random, excluding trivial sequences such as `0000`/`1234`) and a
   **6-character code** (Crockford base32, ambiguous characters removed) used by QR.
2. TV renders: large PIN, room name, and a QR code.
3. Sender joins, lists visible rooms (`welcome.rooms[]`), and the user picks one and
   types the PIN.
4. Sender sends `pair-pin {method:"pin", roomId, pin}`.
5. Server compares; on success both sides get `pair-result {ok:true, peer:{...}}`.

### 4.2 QR pairing (primary)

1. Receiver's QR encodes a single URI:

   ```
   smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV
   ```

   `ip` is the signaling server's LAN address on the interface the receiver reached
   (the accepted socket's local address). The sender must connect to the server, so the
   receiver's own address is only correct when the server runs on the receiver device.
2. Sender scans, parses, connects directly to `ws://ip:port/ws` (no discovery needed,
   works even when mDNS is blocked by the router), sends
   `join {role:"sender"}` then `pair-pin {method:"qr", roomId, code}`.
3. Server validates the code and completes pairing exactly as in 4.1.

QR advantages: no typing, no room list, no dependence on multicast DNS. QR is
therefore the **recommended** path and the one automated tests use.

### 4.3 Optional mDNS discovery

The TV app advertises `_smartmirror._tcp.local` with TXT records `v` and `role` (plus
the real port) while it is on screen; the instance name is the TV's own name. The phone
lists what it finds. Neither `pin` nor `code` is
published by default: doing so would let any device on the LAN pair without seeing the
TV, destroying the proximity property. mDNS is a convenience only — if it fails
(common on guest/isolated APs), PIN + QR still work. See the protocol doc §7.2 for the
record shape.

### 4.4 Pairing hardening

| Threat | Mitigation (v0.1) |
|---|---|
| PIN brute force | 5 failed attempts per room per 60 s → room locked 60 s, then new PIN issued; attempts counted server-side per socket **and** per room |
| Pairing code leakage via screenshot | Codes rotate on every new session and expire with the room |
| Rogue receiver on the LAN | Nothing stops a malicious app from *offering* a room; the user sees the room name they chose. Mitigation is UX (device name, confirm prompt), documented as accepted risk |
| Eavesdropping on signaling | v0.1 is `ws://` (plaintext) on a trusted LAN. WSS with a self-signed pinned cert is a planned v0.2 hardening item |

**One sender, one receiver, one room, in v0.1.** A room is destroyed when either peer
leaves or after 60 s with no media and no heartbeat.

---

## 5. Gallery extension (post-MVP design sketch)

Problem: mirroring a 720p30 stream to look at photos destroys detail and wastes
bandwidth. Gallery mode reuses the same session but changes the payload.

```
Sender                          Server                    Receiver
  │  pick items (Photo Picker)     │                          │
  ├── gallery-offer {items:[...]} ─┼─────────────────────────►│  (thumbnails: 512px JPEG])
  │◄───────────────────────────────┼── gallery-request {id} ──┤  (user taps a photo)
  ├── gallery-item {id, mime, ...} ─┼─────────────────────────►│
  │   binary over DataChannel      │                          │  renders full-res
  │   (16 KiB chunks, backpressure)│                          │
  │◄─────────────── gallery-ack ───┼──────────────────────────┤
```

Key decisions:

- **Two channels, one PC.** `mirror` (media) and `gallery` (DataChannel named
  `sm-gallery`, ordered, unreliable=false) coexist; gallery transfer does not disturb
  an active mirror.
- **Manifest first, bytes on demand.** The receiver never receives a 200 MB library;
  it gets metadata (id, mime, width/height, bytes, thumb) and pulls what the user taps.
- **Video clips** are played by adding a temporary video track from the picked file
  (`MediaCodec`/`AVAssetReader` passthrough where possible) rather than re-encoding.
- **HEIC/HEIF:** convert to JPEG on demand for receivers and browsers without HEIF
  support (the Android Photo Picker can hand back either format).
- **Google Photos:** out of scope for v1 of the feature. The API is cloud/OAuth based,
  contradicts the LAN-only promise, and requires a Google verification review. An
  optional import-from-Photos path may be added later as an explicitly online,
  opt-in module. The protocol reserves the `gallery-*` namespace so this can be added
  without breaking v0.1.

---

## 6. Failure modes and operational notes

| Failure | Behavior |
|---|---|
| Signaling server dies mid-stream | Media continues (no dependency). Reconnect attempts fail gracefully; receiver shows "stream continues, control lost". |
| Wi-Fi drop | `connectionState → disconnected`; receiver holds the last frame until the sender's socket times out; the sender reconnects signaling and re-pairs with the same secret for up to `RECONNECT_GRACE` (60 s), then ends the session. |
| TV stick overheating/throttling (Fire TV Stick, Chromecast-class) | Sender adapts bitrate down; if `framesDropped` stays high for 5 s, drop to 540p. |
| User leaves the TV app | The TV ends the session with `bye`, so the phone stops capturing. |
| Phone locked / user backgrounds app | Android sender runs a foreground service so capture survives app switching (mandatory). |
| Receiver CPU too slow | TV hardware decoder handles H.264; VP8 fallback may be software-decoded and should be avoided where possible. |
| Two phones try to pair | Second `pair-pin` while room is paired → `error {code:"ROOM_BUSY"}`. |
| Clock skew | `ts` is informational only; all expiry is server-side monotonic time. |

### Non-functional targets

| Metric | Target |
|---|---|
| Pairing time (QR) | < 3 s from scan to first frame |
| Glass-to-glass latency | < 150 ms (5 GHz, same AP) |
| CPU on Fire TV Stick 4K / Chromecast with Google TV | < 40 % while decoding 1080p30 H.264 |
| Signaling server footprint | < 50 MB RSS, no disk writes, handles 20 concurrent rooms |
| Cold start, receiver app | < 2 s to "show PIN/QR" |

### Risks called out early (so later tasks plan for them)

1. **TV platform WebRTC availability.** Must verify the `org.webrtc` prebuilt AAR loads
   on Fire OS 7/8 and Android TV 9+, and that hardware H.264 decode is selected on the
   Amlogic/MediaTek SoCs used by Fire TV Sticks and Chromecast-class devices. If only
   software decode works, 1080p is not viable — plan for 720p.
2. **Two launchers, one app.** Fire OS and Android TV integrate with the home screen
   differently (Fire TV home tile vs. `LEANBACK_LAUNCHER` + banner). Share the player
   core, but treat manifests, banners, and store metadata as per-flavor assets, and
   verify both on real hardware early — emulators do not reproduce Fire OS behavior.
3. **Android 14+ MediaProjection consent.** A new consent dialog per capture session;
   `MediaProjection` tokens cannot be reused. Sender UX must handle re-consent.
4. **Audio capture is conditional** by app policy (see §2). Never promise audio
   unconditionally in the UI.
