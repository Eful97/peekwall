# SmartMirror v0.1 — Integration report

**Scope:** final integration gate for the v0.1 LAN mirroring MVP. This document
records what was verified, how, and what remains open. It does not define new
behavior; the authoritative wire contract stays
[`SIGNALING_PROTOCOL.md`](SIGNALING_PROTOCOL.md) and the component rationale stays
[`ARCHITECTURE.md`](ARCHITECTURE.md).

**Verification date:** 2026-11-11
**Environment:** Windows, Node.js `v26.4.0`, npm `11.17.0`. Android/TV suites were
not re-run in this task (no JDK on `PATH`, and the component directories are
read-only for the integration gate); their counts come from the JUnit XML produced
by their own task runs.

**Verdict:** signaling, video, and audio are integrated end to end at the protocol
level: the real server, the web receiver's compiled signaling client, and the exact
sender payloads interoperate (14 + 47 + 109 + 70 = 240 unit tests, 15/15 sender
interop checks, `SMOKE PASS` relay). **Audio is unblocked in v0.1** through a custom
`AudioDeviceModule`: the implementation is complete and JVM-tested, and the sender now
advertises an Opus audio track (`create-offer.media.audio = true`). What remains is
**on-device runtime validation** (playback-capture PCM reaching a real receiver), plus
the documented residual limits (DRM-protected apps stay silent; the system microphone
indicator may appear). Hardware H.264 decode and real-device latency also remain
unproven because no Fire TV / Android TV hardware is attached to this environment.

---

## 1. Component matrix

| Component | Path | Stack | Build output | Tests | Result | Integration state |
|---|---|---|---|---|---|---|
| Signaling server | `server/` | Node 20+ / TypeScript, `ws` | `server/dist/index.js` | 14 (`tests/protocol.test.mjs`) | **14 passed, 0 failed, 0 skipped** (re-run) | Ready; protocol v0.1 |
| Web receiver | `web-receiver/` | TypeScript + browser `RTCPeerConnection`, bundled by esbuild | `web-receiver/dist/app.js` | 47 (5 files) | **47 passed, 0 failed, 0 skipped** (re-run) | Ready; signaling + UI tested, media manual |
| Android sender | `android-sender/` | Kotlin, `MediaProjection`, `org.webrtc` 137.7151.05 | `app-debug.apk` (56.9 MB) | 109 (10 JVM classes) | **109 passed, 0 failed, 0 skipped** (cached JUnit XML) | Video + **audio unblocked** (custom ADM); on-device audio validation pending |
| TV receiver | `tv-receiver/` | Kotlin, shared core, flavors `fireOs` + `androidTv`, `org.webrtc` 125.6422.07 | 2 APKs (47.9 MB each) | 70 (`:protocol`, 6 JVM classes) | **70 passed, 0 failed, 0 skipped** (cached JUnit XML) | Packaged; real-hardware validation pending |
| Contract docs | `docs/` | Markdown | — | — | — | Frozen at v0.1 |

**Total automated tests: 240, 0 failures, 0 skipped.**

Per-suite detail:

| Suite | Tests |
|---|---|
| `server/tests/protocol.test.mjs` | 14 |
| `web-receiver`: `qr`, `ice-queue`, `signaling`, `stats`, `integration.mock` | 47 |
| `android-sender`: `ProtocolEnvelopeTest` 9, `ClientMessagesTest` 14, `ServerMessagesTest` 9, `QrPairingUriTest` 18, `PinValidatorTest` 7, `IceCandidateQueueTest` 6, `VideoProfileTest` 10, `SdpMungerTest` 16, `PlaybackPcmQueueTest` 10, `PlaybackAudioBridgeTest` 10 | 109 |
| `tv-receiver`: `EnvelopeTest` 13, `JsonTest` 9, `PayloadsTest` 18, `QrUriTest` 17, `ReceiverStateTest` 8, `ServerAddressTest` 5 | 70 |

Test provenance: server and web counts are from live runs in this task; Android/TV
counts are parsed from the JUnit XML written by their component task runs
(`android-sender/app/build/test-results/testDebugUnitTest/`,
`tv-receiver/protocol/build/test-results/test/`, both dated 2026-11-11).

---

## 2. Interoperability results

All commands below were executed from the repository root unless a `cwd` is given.

| # | Check | cwd | Command | Exit | Result |
|---|---|---|---|---|---|
| 1 | Server unit/integration suite | `server` | `npm test` | 0 | `tests 14 / pass 14 / fail 0 / skipped 0` |
| 2 | Web receiver suite (builds first) | `web-receiver` | `npm test` | 0 | `tests 47 / pass 47 / fail 0 / skipped 0` |
| 3 | Real-server relay smoke | `web-receiver` | `npm run smoke:relay` | 0 | `SMOKE PASS`, 10 assertions (health, join, QR pair, offer, answer, ICE both ways, `candidate:null`, bye) |
| 4 | Server-only smoke | temp harness | `node smartmirror-smoke.cjs` | 0 | `SMOKE OK`: welcome → pair → offer → answer → ICE → `peer-left {bye}` |
| 5 | Sender payload interop (15 checks) | temp harness | `node smartmirror-interop.mjs` | 0 | **15/15 interop checks passed** |
| 6 | Server health endpoint | — | `GET http://127.0.0.1:18788/health` | 0 (HTTP 200) | `{"status":"ok","name":"SmartMirror","version":"0.1.0","protocol":"0.1","subprotocol":"smartmirror.v0.1","rooms":0,...}` |
| 7 | Test-result aggregation | root | PowerShell JUnit XML parse | 0 | Android 109/0/0/0, TV 70/0/0/0 |

Notes on the two out-of-repo harnesses (they live in the executor temp directory,
not in the repository, and were reproduced for this report):

- `smartmirror-smoke.cjs` drives `ws://127.0.0.1:8787/ws` with a receiver and a
  sender, asserts the QR happy path, and prints `SMOKE OK`.
- `smartmirror-interop.mjs` starts `server/dist/index.js` on port 18787 and emits
  exactly the payload shapes the Kotlin sender builds: receiver/sender welcome,
  room visibility, QR pairing, `pair-result` on both sides, 30 s offer deadline,
  `ALREADY_PAIRED` for a second sender, verbatim offer/answer relay with `from`,
  `ice` including `candidate:null`, `pong` echoing `t`, and `bye` →
  `peer-left {reason:"bye"}`. Result: **15/15**.

What these prove: the three implementations agree on the v0.1 envelope, pairing,
SDP/ICE relay, and teardown. What they do **not** prove: DTLS-SRTP media
establishment, codec negotiation on real hardware, or the audio path's on-device
behavior (playback-capture PCM injection is JVM-tested; no real
`AudioPlaybackCapture` stream was sent). No headless browser with `RTCPeerConnection`
and no Android/TV device was available.

### Repository state

```
$ git status --short
?? .gitignore
?? README.md
?? android-sender/
?? docs/
?? server/
?? tv-receiver/
?? web-receiver/
```

The repository has no commits (everything is untracked by design). All five
component directories plus the two root files are present; nothing is missing.

---

## 3. APK inventory

| Artifact | Path | Bytes | Size | Built |
|---|---|---|---|---|
| Android sender (debug) | `android-sender/app/build/outputs/apk/debug/app-debug.apk` | 56,906,281 | 56.9 MB (54.3 MiB) | 2026-11-11 09:48:25 |
| TV receiver, Fire OS flavor | `tv-receiver/app/build/outputs/apk/fireOs/debug/app-fireOs-debug.apk` | 47,900,685 | 47.9 MB (45.7 MiB) | 2026-11-11 09:06:48 |
| TV receiver, Android TV flavor | `tv-receiver/app/build/outputs/apk/androidTv/debug/app-androidTv-debug.apk` | 47,900,849 | 47.9 MB (45.7 MiB) | 2026-11-11 09:06:48 |

Application IDs: sender `io.github.eful97.peekwall`; TV `io.github.eful97.peekwall.tv`
(both flavors, plus `.debug` in debug builds). The artifacts listed here are debug
builds: not signed for store distribution and not yet exercised on hardware. The
sender APK that includes the Task 7 audio bridge is 56,906,281 bytes, SHA-256
`dadf429eb46d9666ae07417329cf926c4553bb2e579abc1cbe59733b14743268`.

---

## 4. Manual end-to-end test procedure (LAN)

Use this to validate the media path that automation cannot cover. Two receivers are
supported; run either step 3a (web) or 3b (TV).

### Preconditions

- Phone, receiver machine, and server host on the **same Wi-Fi/LAN subnet** with
  client isolation disabled. One sender ↔ one receiver per room.
- TCP **8787** reachable for signaling; client-to-client **UDP** allowed for
  WebRTC media (host candidates only, no TURN).
- Node.js 20+ on the server host.
- Phone: Android 10+ (API 29+), USB debugging optional.
- TV: Fire OS 7/8 or Android TV 9+, ADB debugging enabled (optional).

### 1. Start the signaling server

```bash
cd server
npm install
npm run build
npm start                 # ws://0.0.0.0:8787/ws
```

Health check: `http://<server-ip>:8787/health` must return
`{"status":"ok",...,"protocol":"0.1",...}`. Note the server's LAN IP (for example
`192.168.1.42`).

### 2. Start a receiver

**3a — Web receiver (fastest):**

```bash
cd web-receiver
npm install
npm run build
npm run serve             # http://localhost:8080
```

Open `http://<receiver-ip>:8080` in Chrome/Firefox, keep the default signaling URL
(`ws://<page-host>:8787/ws`) or point it at the server, then press **Connect**. The
page shows a 4-digit PIN, room id, code, and QR.

**3b — TV receiver:**

```bash
adb connect <tv-ip>:5555
adb install -r tv-receiver/app/build/outputs/apk/fireOs/debug/app-fireOs-debug.apk
# or: tv-receiver/app/build/outputs/apk/androidTv/debug/app-androidTv-debug.apk
```

Launch the app, enter the server IP on the DPAD keypad (default port 8787), and
connect. The pairing screen shows the PIN, room id, code, and QR.

### 3. Install and pair the sender

```bash
adb install -r android-sender/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.github.eful97.peekwall/com.smartmirror.sender.MainActivity
```

On the phone: enter the server IP, tap **Find rooms**, select the room, then either
type the PIN and tap **Pair with PIN**, or tap **Scan QR code** and scan the
receiver's QR. Expected: both sides reach `paired`; the receiver shows
"Connected to <phone>".

### 4. Start mirroring

Tap **Start mirroring** and accept the Android screen-capture consent dialog (the
foreground-service notification appears first on Android 14+). The sender sends
`create-offer`; the receiver answers; the video appears within a few seconds.

Pass criteria:

- Video is live and follows phone orientation/scrolling; default 1280×720@30,
  2.5 Mbps, H.264 Constrained Baseline.
- Receiver stats overlay (web: per-second meters; TV: `MENU`/`INFO`) shows a
  positive resolution, fps, bitrate, RTT, and a growing decoded-frame count.
- Media connects with `iceServers: []` — no STUN/TURN. If ICE stays `checking`,
  suspect AP isolation, different subnets, or blocked UDP.
- **Audio is expected when playing a non-DRM app that allows playback capture**
  (local music/video in VLC or the stock player is the simplest check). The sender
  shows "Audio: on", the receiver must be unmuted, and sound must match the phone.
  Most DRM video apps (Netflix, Disney+) still report "Audio unavailable — protected
  content" by design; see §5 #1 for the residual limits.

### 5. Teardown and recovery

- Press **Stop mirroring** (sender) or **BACK** (TV) / **Stop mirroring** (web).
  Expected: `bye` → `peer-left`, capture released, notification removed, receiver
  returns to a fresh PIN/QR.
- Repeat pairing on the same room after a sender drop within 60 s; the receiver
  should stay in the room.

### 6. Record results

Note device models, OS/API, decoder chosen (TV logs / `getStats`
`decoderImplementation`), negotiated codec, resolution/fps/bitrate, glass-to-glass
latency, and CPU while decoding. These are the open items in §5.

---

## 5. Known limits and blockers

| # | Limitation | Impact | Evidence | Path forward |
|---|---|---|---|---|
| 1 | **Audio — FIXED by Task 7; on-device runtime validation pending** | Phone playback audio is now encoded as Opus for non-DRM apps that allow capture. Residual: DRM-protected apps stay silent by design, and Android's system microphone indicator can still appear while mirroring. | `capture/PlaybackAudioDeviceModule.kt` (`AudioDeviceModule` delegation; `JavaAudioDeviceModule.Builder.setAudioBufferCallback` + `PlaybackPcmInjector` overwrite the recorded buffer); `capture/PlaybackAudioBridge.kt` + `capture/PlaybackPcmQueue.kt`; `CaptureEncoder.startAudio` creates the `AudioSource`/`AudioTrack`; `RtcClient` builds the factory with the custom ADM and sets `toMediaDescription(audio = audioTrack != null)`. Sender suite **109/109**; APK 56,906,281 bytes, SHA-256 `dadf429e…`. | Re-run §4 on a real phone playing non-DRM audio ("Audio: on" + audible receiver; logcat `PlaybackAudioDeviceModule` shows `injecting playback PCM into WebRTC audio input`). DRM silence is expected source-app policy; the microphone indicator is not a leak — the platform `AudioRecord` only clocks the 10 ms session and its samples are overwritten before `nativeDataIsRecorded`. |
| 2 | Hardware H.264 decode unproven | 1080p on a real Stick may fall back to software or stutter | `tv-receiver/README.md` "Risk #1" checklist (all items unchecked); no device attached | Run the §4 procedure on a Fire TV Stick 4K (Fire OS 7), a Fire OS 8 device, and a Chromecast/Android TV device; log the selected decoder and CPU. Treat 720p as the safe default until then. |
| 3 | No TURN/STUN | Mirrors only when both peers can reach each other directly on the LAN | Server relays SDP/ICE only; sender and both receivers use `iceServers: []` | Out of scope for v0.1; a network that blocks client-to-client UDP will not work. |
| 4 | Browser media path is not automated | `RTCPeerConnection`, autoplay/unmute, and rendering are only covered manually | `web-receiver/README.md` "Browser/WebRTC limitation"; no headless browser in this environment | Execute §4 with the web receiver; future: Playwright/WebRTC e2e. |
| 5 | Sender and TV use different WebRTC prebuilts | Sender `137.7151.05`, TV `125.6422.07`; only standard SDP is shared, so mismatch risk is low but untested on hardware | `android-sender/app/build.gradle.kts`; `tv-receiver/app/build.gradle` | Validate on device; align versions in a later integration task if issues appear. |
| 6 | Android/TV suites are pure JVM | No instrumented tests, no MediaProjection/MediaCodec/`org.webrtc` runtime coverage | Test result directories contain only `testDebugUnitTest` / `:protocol` results | Add device/emulator instrumentation once hardware is available. |
| 7 | mDNS only on the TV app | The computer receiver is not listed on the phone | `TvAdvertiser.kt`, `TvDiscovery.kt` | Use its QR code; QR/PIN remain authoritative. |
| 8 | Gallery mode not started | Photos/clips still go through the 720p mirror | Root README roadmap item 6 | Post-MVP. |

**Audio implementation note (Task 7):** the earlier v0.1 blocker was that the stock
`io.github.webrtc-sdk:android` `JavaAudioDeviceModule` records from an internal
`AudioRecord` built on a `MediaRecorder.AudioSource` constant, and `org.webrtc.AudioSource`
accepts no PCM. The prebuilt does expose a public seam —
`JavaAudioDeviceModule.Builder.setAudioBufferCallback(...)`, invoked on the
`WebRtcAudioRecord` thread after `AudioRecord.read()` and before
`nativeDataIsRecorded()`. `PlaybackAudioDeviceModule` installs a `PlaybackPcmInjector`
that overwrites the direct buffer with `AudioPlaybackCapture` PCM, so the Opus encoder
sends playback audio rather than microphone audio; every other ADM method is delegated
to a stock `JavaAudioDeviceModule` so the video path and ADM lifecycle are unchanged.
When the bridge is unavailable (API < 29, `RECORD_AUDIO` denied), `RtcClient` falls back
to the stock ADM and advertises no audio track. The implementation is complete and
covered by the 109-test JVM suite; what remains is a real-device run confirming that
captured PCM reaches both receivers (see §4 and §5 #1).

---

## 6. Acceptance checklist

| Criterion | Status | Evidence |
|---|---|---|
| Component matrix with test counts | ✅ | §1 (14 / 46 / 109 / 70 = 239) |
| Interop results recorded (server smoke, web relay, sender 15/15) | ✅ | §2 rows 3–5 |
| APK list with sizes | ✅ | §3 |
| Manual test procedure (same Wi-Fi, server, web/TV, QR/PIN, mirroring) | ✅ | §4 |
| Known limits (audio residual limits, hardware decode, no TURN) | ✅ | §5 |
| Audio path implemented via custom `AudioDeviceModule` | ✅ | §5 #1; 109/109 sender JVM tests; `create-offer.media.audio = true`; on-device runtime still pending |
| `npm test` in `server/` and `web-receiver/` | ✅ | §2 rows 1–2, exit 0 |
| `git status --short` top-level inventory | ✅ | §2 "Repository state" |
| Root README roadmap updated (done vs pending) | ✅ | Root `README.md` |
| No commit/push; component sources untouched | ✅ | Only `docs/INTEGRATION.md` and root `README.md` authored; `npm test` regenerated git-ignored `dist/` build output |

---

## 7. Reproduce this report

```bash
# from the repository root
(cd server && npm test)            # 14/14
(cd web-receiver && npm test)      # 46/46
(cd web-receiver && npm run smoke:relay)   # SMOKE PASS (starts the real server)
# Android sender JVM suite (requires a JDK 17+ and the Android SDK 36)
(cd android-sender && ./gradlew :app:testDebugUnitTest)   # 109/109
git status --short
```

For Android/TV test evidence without rebuilding:

```bash
# Windows PowerShell — aggregate the cached JUnit XML
Get-ChildItem android-sender/app/build/test-results/testDebugUnitTest/TEST-*.xml
Get-ChildItem tv-receiver/protocol/build/test-results/test/TEST-*.xml
```

To re-run them from their own directories (requires a JDK 17+; `android-sender`
additionally needs the Android SDK 36):

```bash
cd android-sender && ./gradlew :app:testDebugUnitTest
cd tv-receiver    && ./gradlew :protocol:test
```
