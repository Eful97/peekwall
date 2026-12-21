# SmartMirror — Android sender (`android-sender/`)

Native Kotlin sender for SmartMirror v0.1. It captures the phone screen with
**MediaProjection**, encodes **H.264 Constrained Baseline** through WebRTC's hardware
encoder, advertises the stream over a single Unified Plan `RTCPeerConnection`, and pairs
with the TV receiver through the LAN signaling server using **PIN or QR**.

The wire contract is frozen at [`docs/SIGNALING_PROTOCOL.md`](../docs/SIGNALING_PROTOCOL.md)
v0.1; the media path follows [`docs/ARCHITECTURE.md`](../docs/ARCHITECTURE.md) §2.
This directory is the only component implemented here — it does not modify the docs,
the server, or either receiver.

---

## 1. What it does

| Area | Implementation |
|---|---|
| Screen capture | `MediaProjection` → `VirtualDisplay` → `Surface` (SurfaceTexture) → custom `VideoCapturer` |
| Video codec | H.264 Constrained Baseline, `profile-level-id=42e01f`, `packetization-mode=1`; WebRTC's `DefaultVideoEncoderFactory` selects the MediaCodec hardware encoder |
| Video profile | 1280×720@30, 2.5 Mbps default; clamped to 1920×1080@30, 1.0–6.0 Mbps; 2 s keyframe target (encoder GOP) |
| Audio | `AudioPlaybackCapture` (Android 10+) at 48 kHz stereo, fed into WebRTC's audio input by a custom `AudioDeviceModule` (the ADM's `AudioBufferCallback` replaces the recorded buffer) → Opus — see §7 |
| Signaling | OkHttp WebSocket, subprotocol `smartmirror.v0.1`, JSON envelope v0.1 |
| Pairing | PIN (`pair-pin {method:"pin"}`) or QR (`pair-pin {method:"qr"}`, URI parsed locally) |
| ICE | Host candidates only (no STUN/TURN), trickle with remote-candidate queueing |
| Lifecycle | Foreground service (`mediaProjection` type) with persistent notification; `bye` on stop and on capture revocation |

### User flow

1. Start the receiver on the TV. It shows a 4-digit PIN and a QR code.
2. On the phone, tap the TV found on the Wi-Fi and type the PIN, scan the QR code, or
   enter the address by hand.
3. The sender joins and pairs. A wrong PIN is asked again; nothing is captured yet.
4. Accept the system screen-capture prompt. The sender sends `create-offer` and the TV
   shows the screen.
5. If the network drops, the sender pairs again with the same secret for up to
   `RECONNECT_GRACE` (60 s), without a new prompt.
6. **Stop** (app, notification or quick settings tile), leaving the TV app, or a failed
   reconnection all go through `SenderController.stop()`: `bye`, capture released,
   notification removed.

Connection state is always visible as `idle → joined → paired → negotiating → streaming
→ closed` (ARCHITECTURE §3).

---

## 2. Requirements

- JDK 17 or newer (the Gradle wrapper and AGP 9.2.1; this repo was verified with
  JetBrains Runtime 21).
- Android SDK **platform 36** and **build-tools 36** installed.
- Android device on **API 29+** (Android 10) on the same LAN as the server and TV.
- `local.properties` with `sdk.dir=...` (machine-specific, git-ignored).

`local.properties` is not committed. Create it if Android Studio has not:

```properties
sdk.dir=C\:\\Users\\you\\AppData\\Local\\Android\\Sdk
```

`JAVA_HOME` must point at a JDK for the wrapper to run.

---

## 3. Build and install

From this directory:

```powershell
# Windows
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:testDebugUnitTest

# macOS / Linux
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

Install and launch:

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n io.github.eful97.peekwall/com.smartmirror.sender.MainActivity
```

Capture the sender's log while testing:

```powershell
adb logcat -s RtcClient CaptureEncoder ScreenCaptureService PlaybackAudioCapture
```

### Permissions the app requests

| Permission | Why |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE` | WebSocket signaling, direct WebRTC media |
| `CAMERA` (optional) | QR scanning; PIN pairing works without it |
| `RECORD_AUDIO` | Required by `AudioPlaybackCapture` |
| `POST_NOTIFICATIONS` | Persistent capture notification (Android 13+) |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Screen-capture foreground service |

`android:usesCleartextTraffic="true"` is required because v0.1 signaling is plaintext
`ws://` on the LAN (protocol §2). Media is always DTLS-SRTP encrypted.

---

## 4. Source map

```
android-sender/
├── app/src/main/java/com/smartmirror/sender/
│   ├── MainActivity.kt              # room list, PIN entry, QR scan, start/stop, state UI
│   ├── ScreenCaptureService.kt      # foreground service, MediaProjection token, notification
│   ├── SenderController.kt          # process-wide session state (StateFlow) shared by UI + service
│   ├── pairing/
│   │   ├── QrPairingUri.kt          # smartmirror://pair parser + builder (JVM-tested)
│   │   ├── PinValidator.kt          # PIN format/triviality rules (JVM-tested)
│   │   └── PairingCode.kt           # Crockford base32 room/code normalization
│   ├── protocol/
│   │   ├── ProtocolEnvelope.kt      # constants, envelope codec, message ids (JVM-tested)
│   │   ├── ClientMessages.kt        # join / pair-pin / create-offer / answer / ice / bye (JVM-tested)
│   │   ├── ServerMessages.kt        # welcome / pair-result / error / peer-left parsing (JVM-tested)
│   │   └── IcePayload.kt            # ICE candidate shape + RemoteIce marker
│   ├── rtc/
│   │   ├── RtcClient.kt             # WebSocket signaling + PeerConnection + ICE queueing
│   │   ├── SdpMunger.kt             # H.264 Constrained Baseline + b=AS/TIAS caps (JVM-tested)
│   │   ├── VideoProfile.kt          # 720p30/2.5 Mbps defaults + clamps (JVM-tested)
│   │   └── IceCandidateQueue.kt     # buffer-until-remote-description (JVM-tested)
│   ├── capture/
│   │   ├── CaptureEncoder.kt        # video + audio capture pipeline
│   │   ├── ScreenVideoCapturer.kt   # MediaProjection → Surface → WebRTC capturer
│   │   ├── H264OnlyEncoderFactory.kt# H.264-only encoder advertisement
│   │   ├── PlaybackAudioCapture.kt  # AudioPlaybackCapture PCM + DRM detection
│   │   ├── PlaybackAudioBridge.kt   # playback-capture availability + PCM seam (JVM-tested)
│   │   ├── PlaybackPcmQueue.kt      # ring buffer, channel mapping, resampling (JVM-tested)
│   │   ├── PlaybackAudioDeviceModule.kt # ADM whose AudioBufferCallback injects the PCM
│   │   └── AudioStatus.kt           # available / DRM / permission / unsupported
│   └── state/ConnectionState.kt     # idle/joined/paired/negotiating/streaming/closed
├── app/src/test/java/...            # pure-JVM unit tests (no device, no emulator)
├── gradle/wrapper/                  # Gradle 9.4.1 wrapper
├── settings.gradle.kts
└── app/build.gradle.kts
```

### Signaling sequence implemented by `RtcClient`

```
connect ──ws://host:8787/ws (Sec-WebSocket-Protocol: smartmirror.v0.1)──►
        join {role:"sender", device:{...}, capabilities:["h264","opus","audio"]}
        ◄── welcome {peerId, roomId:null, rooms[]}
        pair-pin {method:"pin"|"qr", roomId, pin|code}
        ◄── pair-result {ok:true, sessionId, peer, offerDeadlineMs}
        create-offer {sdp:{type:"offer",...}, media:{video,audio,width,height,fps,maxBitrateKbps}}
        ◄── answer {sdp:{type:"answer",...}}
        ice {candidate:{...}}*  ◄── ice {candidate:{...}}*
        ice {candidate:null}
        bye {reason:"user-stopped"} · leave
```

---

## 5. Protocol conformance (SIGNALING_PROTOCOL §10)

| # | Requirement | Where |
|---|---|---|
| 1 | `v:"0.1"` + `smartmirror.v0.1` subprotocol | `Protocol`, `RtcClient.connect`, `EnvelopeCodec.encode` |
| 2 | Sender never creates a room | only `join {role:"sender"}`; `welcome.roomId` is expected `null` |
| 3 | `pair-result.ok === false` keeps the socket; show `attemptsRemaining`/`retryAfterMs` | `RtcClient.handlePairResult`, `SenderController`, `MainActivity` |
| 4 | Buffer `ice` before `setRemoteDescription`, then flush | `IceCandidateQueue`, `RtcClient.handleRemoteIce` |
| 5 | `candidate:null` when gathering completes | `RtcClient.onIceGatheringChange` |
| 6 | `pong` echoes `t`; no reliance on `ts` | `RtcClient.handlePing`, `ClientMessages.pong` |
| 7 | Ignore unknown fields/types | `EnvelopeCodec.decode`, `RtcClient.handleEnvelope` (default branch) |
| 8 | `bye` on user stop and capture revocation | `RtcClient.stop`, `ScreenCaptureService.projectionCallback` |
| 9 | Never log `pin`/`code` at info level | only room ids/methods are logged |
| 10 | Survive `peer-left`, offer re-pair | `peer-left` ends the capture (nobody is watching) and returns to the home screen; network loss re-pairs automatically (`SenderController.reconnect`) |

---

## 6. Media path details

- **One video track, optional audio track**, single `RTCPeerConnection`, Unified Plan,
  `bundlePolicy=MAXBUNDLE`, `rtcpMuxPolicy=REQUIRE`. The audio track is Opus at 48 kHz;
  `SdpMunger` only rewrites the video m-line, so the audio m-line and its `fmtp` are
  carried verbatim.
- **Host ICE only**: `iceServers = []`. Both peers are on the same subnet; the offer is
  accepted without STUN/TURN (ARCHITECTURE §2 hard requirement).
- The offer's video `m=` line is rewritten by `SdpMunger`:
  - single H.264 payload type; VP8/VP9/RTX removed;
  - `a=fmtp:<pt> profile-level-id=42e01f;packetization-mode=1;level-asymmetry-allowed=1;max-fs=…;max-mbps=…;max-fr=…`;
  - `b=AS:<kbps>` and `b=TIAS:<bps>` set explicitly (send-side bandwidth allocation);
  - `a=rtcp-fb:<pt> nack` + `nack pli` for keyframe recovery.
- Keyframe interval is a 2 s target (`VideoProfile.KEYFRAME_INTERVAL_SECONDS`); the
  WebRTC H.264 encoder chooses the actual GOP because the Android API exposes no
  public keyframe-interval knob. Bitrate and framerate are enforced on the sender's
  RTP encoding via `RtpSender.setParameters`.

---

## 7. Known limitations and caveats (v0.1)

1. **Playback capture → WebRTC audio: implemented; DRM-protected apps are still
   excluded.** v0.1 used to stop at the PCM boundary: `org.webrtc.AudioSource` accepts
   no PCM, and `JavaAudioDeviceModule` builds its recording `AudioRecord` from a
   `MediaRecorder.AudioSource` constant. The stock prebuilt does expose one hook that
   closes the gap — `JavaAudioDeviceModule.Builder.setAudioBufferCallback(...)`, called
   on the recording thread **after** `AudioRecord.read()` and **before**
   `nativeDataIsRecorded()`. Whatever the callback writes into the direct buffer is what
   the Opus encoder encodes.

   This build uses it:

   - `capture/PlaybackAudioDeviceModule.kt` — wraps the stock `JavaAudioDeviceModule`,
     installs the `AudioBufferCallback`, and requests 48 kHz stereo input (the format
     `AudioPlaybackCapture` produces). The callback replaces the recorded buffer with
     playback PCM, so the microphone signal never reaches the encoder.
   - `capture/PlaybackAudioBridge.kt` — availability (API 29+, `RECORD_AUDIO`) and the
     PCM seam; `capture/PlaybackPcmQueue.kt` — ring buffer, stereo↔mono mapping and
     linear sample-rate conversion, with silence padding on underrun. Both are pure JVM
     and unit-tested.
   - `CaptureEncoder` feeds every captured buffer into the bridge and creates the WebRTC
     `AudioSource`/`AudioTrack`; `RtcClient` builds the factory with
     `PlaybackAudioDeviceModule` and advertises one Opus audio m-line
     (`create-offer.media.audio = true`).
   - The UI shows **“Audio: on”** once the track exists. If the playing app sets
     `allowAudioPlaybackCapture=false` (most DRM video), `PlaybackAudioCapture`'s
     silence detector still reports **“Audio unavailable — this app does not allow
     playback capture (protected content)”**.

   Requirements and caveats:

   - Android 10+ and the `RECORD_AUDIO` grant; the source app must allow playback
     capture (non-DRM media playback normally does).
   - Android still opens a microphone `AudioRecord` to clock the 10 ms recording
     session. **Its samples are overwritten before encoding and never sent**, but the
     system microphone indicator can still appear while mirroring.
   - When the bridge is unavailable (older OS, permission denied) the sender falls back
     to the stock ADM, advertises no audio track, and says why in the UI.

   Manual check (no automation available for `MediaProjection` / `AudioRecord`):

   1. Start the receiver, pair, tap **Start mirroring**, and let the offer connect.
   2. Play non-DRM music in a player that allows capture (a local file works in most
      players, e.g. VLC or the stock music app). DRM video apps (Netflix, Disney+) will
      keep showing “protected content” by design.
   3. The sender must show **Audio: on**; the receiver must be unmuted and play the
      phone's audio.
   4. `adb logcat -s PlaybackAudioDeviceModule CaptureEncoder PlaybackAudioCapture`
      should show `audio device module ready` and `injecting playback PCM into WebRTC
      audio input`, and must not show `audio track disabled`.

2. **Resolution changes require re-consent.** A `VirtualDisplay` size is fixed at
   creation; v0.1 pins the negotiated profile per session.
3. **No mDNS browsing.** The sender uses the server's `welcome.rooms[]` list and QR;
   mDNS is optional in the protocol and not needed for the primary paths.
4. **No TURN/STUN.** By design (LAN-only); a network that blocks client-to-client UDP
   will not work in v0.1.

---

## 8. Tests

Pure-JVM tests run without a device or emulator:

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

HTML report: `app/build/reports/tests/testDebugUnitTest/index.html`
JUnit XML: `app/build/test-results/testDebugUnitTest/`.

| Suite | Covers |
|---|---|
| `ProtocolEnvelopeTest` | envelope encode/decode, id rules, `ts`, unknown fields, version policy, ws URL |
| `ClientMessagesTest` | join, PIN/QR pairing, offer media block, answer, `candidate:null`, bye/leave, ping/pong |
| `ServerMessagesTest` | sender/receiver `welcome`, `pair-result` success/failure, `error.details`, `peer-left`, remote ICE |
| `QrPairingUriTest` | documented URI, optional name, IPv6, case/lookalike normalization, every rejection path, build round-trip |
| `PinValidatorTest` | 4-digit format, server trivial rules, issueable range, input clamping |
| `IceCandidateQueueTest` | buffering, FIFO flush, immediate mode after remote description, end-of-candidates |
| `VideoProfileTest` | defaults, 1080p ceiling, clamping, even dimensions, keyframe cadence, media description |
| `SdpMungerTest` | H.264-only m-line, Constrained Baseline fmtp, b=AS/TIAS, VP8/VP9/RTX removal, audio section preserved byte-for-byte, idempotency |
| `PlaybackPcmQueueTest` | stereo↔mono mapping, 48 k↔24 k resampling, underrun silence padding, overflow keeps newest, reset |
| `PlaybackAudioBridgeTest` | availability by API level and permission, PCM forwarded into the ADM layout, unavailable bridge never forwards PCM |

`0 skipped` is required by the task; the suite is deterministic (no clock/network
dependence beyond informational ids). Current total: **109 tests** (86 before the audio
bridge landed).

---

## 9. Troubleshooting

| Symptom | Likely cause |
|---|---|
| `state: closed` immediately after Find rooms | wrong IP/port, server not running, or guest Wi-Fi with client isolation |
| `Pairing failed: BAD_PIN` | wrong PIN; the message shows attempts remaining |
| `Pairing failed: PIN_LOCKED` | 5 failures in 60 s; wait for the new PIN/QR on the TV |
| `Audio unavailable — protected content` | the playing app sets `allowAudioPlaybackCapture=false` (most DRM video) |
| `Audio: on` but the receiver is silent | receiver muted/paused, or the playing app's audio is routed outside the capture usages (`USAGE_MEDIA`/`USAGE_GAME`/`USAGE_UNKNOWN`) |
| `negotiating` never reaches `streaming` | UDP blocked between phone and TV, or different subnets (no TURN in v0.1) |
| Nothing captured after consent | on Android 14+ the foreground service must already be running; the app starts it before the consent dialog |

---

## 10. Security notes

- Signaling is plaintext `ws://` on the LAN (protocol §2 decision). Media is DTLS-SRTP.
- `pin` and `code` are never logged in plaintext and never displayed by the sender.
- QR parsing rejects other schemes, other major versions, malformed hosts/ports/rooms/
  codes, and never follows a redirect — the URI is data, not a URL to fetch.
- The sender never sends `from` or `replyTo`; those are server-only fields.
