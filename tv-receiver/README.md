# SmartMirror — TV receiver

One Kotlin codebase, one shared player core, two product flavors for the two TV
platforms. The wire contract is [`../docs/SIGNALING_PROTOCOL.md`](../docs/SIGNALING_PROTOCOL.md)
v0.1 (frozen) and the component shape is
[`../docs/ARCHITECTURE.md`](../docs/ARCHITECTURE.md) §1.1.

The receiver **always answers**. It never captures, never encodes, never creates
an offer.

| Flavor | Targets | `device.platform` | Launcher |
|---|---|---|---|
| `fireOs` | Fire OS 7 (API 28) / 8 (API 30), Fire TV Stick | `fireos` | `MAIN`/`LAUNCHER` + banner |
| `androidTv` | Android TV 9+ (API 28+), Google TV / Chromecast-class | `android` | `LEANBACK_LAUNCHER` + banner |

`device.platform` must be one of the frozen values in protocol §6.1
(`android`/`ios`/`fireos`/`web`). There is no `androidtv` value, so the Android TV
flavor reports `android`; the flavor identity itself comes from
`app/src/<flavor>/kotlin/dev/smartmirror/tv/FlavorConfig.kt`, not from
`BuildConfig.FLAVOR` (ARCHITECTURE §1.1).

## Layout

```
tv-receiver/
├── settings.gradle / build.gradle / gradlew[.bat]
├── app/
│   ├── build.gradle                  # flavors fireOs + androidTv, org.webrtc AAR
│   └── src/
│       ├── main/                     # flavor-agnostic player core
│       │   ├── AndroidManifest.xml   # permissions, activity, shared theme
│       │   ├── kotlin/dev/smartmirror/tv/
│       │   │   ├── MainActivity.kt   # view tree, lifecycle, DPAD routing
│       │   │   ├── RtcReceiver.kt    # WebSocket client + PeerConnection answer
│       │   │   ├── TvAdvertiser.kt   # mDNS announcement
│       │   │   ├── PairingScreen.kt  # PIN + QR + TV address
│       │   │   ├── QrRenderer.kt     # smartmirror://pair URI → bitmap
│       │   │   ├── StatsOverlay.kt   # getStats overlay (resolution/bitrate/RTT)
│       │   │   ├── PlayerScreen.kt   # SurfaceViewRenderer + audio via ADM
│       │   │   ├── TvSignalingServer.kt  # embedded signaling server
│       │   │   ├── UiKit.kt / BuildInfo.kt
│       │   └── res/                  # strings, colors, theme
│       ├── fireOs/                   # manifest + banner + label override
│       └── androidTv/                # LEANBACK_LAUNCHER manifest + banner
└── protocol/                         # pure-JVM, device-free helpers + tests
    └── src/main/kotlin/dev/smartmirror/protocol/
        ├── Json.kt, Envelope.kt      # §3 envelope parse/build/validate
        ├── QrUri.kt                  # §7.1 URI builder/parser
        ├── Payloads.kt               # §6 message shapes + outbound builders
        ├── Protocol.kt               # constants, enums, error codes
        ├── ReceiverState.kt          # idle→joined→paired→negotiating→streaming→closed
        └── SignalingHub.kt           # signaling server logic (one TV, one room)
```

## Build

Prerequisites: JDK 17+ (validated with the Android Studio JBR, OpenJDK 25), Android
SDK platform 36 and build-tools (validated with 36.0.0). Point Gradle at the SDK with
`ANDROID_HOME`/`ANDROID_SDK_ROOT` or a local, git-ignored `local.properties`
(`sdk.dir=…`).

```bash
# Both APKs
./gradlew :app:assembleFireOsDebug :app:assembleAndroidTvDebug

# Outputs
app/build/outputs/apk/fireOs/debug/app-fireOs-debug.apk
app/build/outputs/apk/androidTv/debug/app-androidTv-debug.apk
```

`org.webrtc` comes from the Stream WebRTC prebuilt AAR
(`io.github.webrtc-sdk:android:125.6422.07`). It is pinned in `app/build.gradle`;
upgrading it is an integration task, not a drive-by change.

## Install and run on a Fire TV Stick

```bash
adb connect 192.168.1.50:5555          # enable ADB debugging in Fire TV settings
adb install -r app/build/outputs/apk/fireOs/debug/app-fireOs-debug.apk

# No setup: the app hosts the signaling server on port 8787 (no computer needed).
```

Android TV:

```bash
adb install -r app/build/outputs/apk/androidTv/debug/app-androidTv-debug.apk
adb shell am start -n io.github.eful97.peekwall.tv.debug/dev.smartmirror.tv.MainActivity
```

Application ids (`debug` suffix is added by the debug build type):

| Flavor | applicationId |
|---|---|
| `fireOs` | `io.github.eful97.peekwall.tv.debug` |
| `androidTv` | `io.github.eful97.peekwall.tv.debug` |

## DPAD flow

Everything is reachable with a five-way remote; there is no touch-only or
long-press-only action.

1. **Launch** — the app starts its own signaling server; no address to type.
2. **Pairing screen** — shows the 4-digit PIN, room id, code, the TV's address and
   the QR. Focus is on `Nuovo codice` (`qr {action:"rotate"}`). The phone scans the
   QR (`smartmirror://pair?…`) or types the TV address and the PIN.
3. **Streaming** — the video surface takes over. `MENU`/`INFO` toggles the stats
   overlay (resolution, fps, bitrate, RTT, ICE state, decoded frames).
4. **BACK while streaming** — sends `bye`, drops the peer connection, returns to a
   fresh room (new PIN/QR).
5. **Focus ring** — 4 dp accent ring on the focused control, sized for ~3 m.

## Protocol compliance (receiver role)

| Requirement | Where |
|---|---|
| `v:"0.1"` + subprotocol `smartmirror.v0.1` on connect | `RtcReceiver.connect()` |
| `join {role:"receiver", device.platform}` | `RtcReceiver.sendJoin()` |
| `welcome` → PIN/code/QR; `roomId:null` retried once, then fatal | `onWelcome()` (conformance #2) |
| `qr {action:"request"/"rotate"}` | `requestQrRefresh()`, `rotateQr()`, `Nuovo codice` button |
| `pair-result` (ok) → paired; failure surfaced without dropping the socket | `onPairResult()` (conformance #3) |
| `peer-joined` → "Connected to <device>" | `dispatch()` / `onPeerJoined` |
| `create-offer` → `setRemoteDescription` → `createAnswer` → `setLocalDescription` → `answer` | `onOffer()`, `createAnswer()` |
| ICE queued until remote description is applied, then flushed (§6.7) | `pendingRemoteCandidates`, `flushPendingCandidates()` |
| `candidate:null` when gathering completes (conformance #5) | `sendEndOfCandidates()` |
| `peer-left` → back to PIN/QR, re-join or re-request QR (§6.9) | `onPeerLeft()` |
| `bye` on user stop, then a fresh room | `endSession()` |
| `ping` → `pong` echoing `t` (conformance #6) | `dispatch()` |
| unknown fields ignored, unknown types logged and ignored (conformance #7) | `Envelope.parse`, `knownType` |
| never logs `pin`/`code` at info level (conformance #9) | log statements carry types/room ids only |

Outbound media is receive-only: `DefaultVideoDecoderFactory` selects hardware H.264
when the device exposes it and falls back to software VP8/H.264 otherwise; audio is
rendered by `JavaAudioDeviceModule` owned by `RtcReceiver`.

## Tests (no device, no Android SDK required)

```bash
./gradlew :protocol:test
```

The `:protocol` module is plain Kotlin/JVM (JUnit 5), covering the QR URI
builder/parser against the §7.1 vectors, envelope validation against §3/Appendix A,
per-message payload shapes from §6, the receiver state machine, server-address
parsing and the dependency-free JSON codec. The suite prints a summary line:

```
TEST-SUMMARY tests=<n> passed=<n> failed=0 skipped=0
```

## Risk #1 — must be validated on real hardware (TASK FOR INTEGRATION)

ARCHITECTURE §6, risk 1: the `org.webrtc` AAR must load on Fire OS 7/8 and Android TV
9+, and hardware H.264 decode must actually be selected on the Amlogic/MediaTek SoCs
used by Fire TV Sticks and Chromecast-class devices.

**TODO (integration task, not done here):**

- [ ] Launch the debug APK on a real Fire TV Stick 4K (Fire OS 7) and a Fire OS 8 device.
- [ ] Launch it on a Chromecast with Google TV / Android TV 9+ device.
- [ ] Confirm `DefaultVideoDecoderFactory` picks a hardware H.264 decoder (log the
      selected codec and check `getStats` `decoderImplementation`), not `libvpx`/software.
- [ ] Measure CPU while decoding 1080p30 (< 40 % target) and compare 720p fallback.
- [ ] Verify glass-to-glass latency and that host-only ICE connects with zero STUN/TURN.
- [ ] Check the Fire TV home tile / Amazon Appstore metadata and the Leanback banner
      on a real launcher (emulators do not reproduce Fire OS behavior).

Until that checklist is green, treat 1080p as unproven and 720p as the safe default.
Compiling and packaging both APKs (done in this task) is **not** hardware evidence.

## Known limitations (v0.1)

- Discovery (`_smartmirror._tcp`, `TvAdvertiser.kt`) needs multicast on the router;
  without it the phone uses the QR, or the address typed by the user.
- `ws://` only (protocol §2); WSS with a pinned certificate is a v0.2 item.
- No device authentication beyond the short-lived PIN/QR; the TV shows the sender's
  device name after pairing so a user can spot an unexpected session.
- No recording, no gallery mode, no stats upload (stats are display-only).
