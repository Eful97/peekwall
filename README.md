<p align="center"><img src="assets/peekwall-logo.svg" alt="Peekwall" width="180"></p>

<p align="center">Mirror your Android phone to your TV over the local network. No cloud, no account.</p>

<p align="center"><a href="README.md">English</a> · <a href="README.it.md">Italiano</a></p>

## Screenshots

<p align="center">
  <img src="docs/screenshots/tv.png" alt="TV app: PIN and QR code" width="70%">
  <img src="docs/screenshots/phone.png" alt="Phone app" width="22%">
</p>
<p align="center"><img src="docs/screenshots/web.png" alt="Receiver in the browser" width="80%"></p>

The apps speak English and Italian, following the device language. On the phone and in the browser, the light or dark theme follows the system.

## Download

| Device | APK |
|---|---|
| Phone (Android 10+) | [Peekwall-phone.apk](https://github.com/Eful97/peekwall/releases/latest/download/Peekwall-phone.apk) |
| Android TV / Google TV (9+) | [Peekwall-androidtv.apk](https://github.com/Eful97/peekwall/releases/latest/download/Peekwall-androidtv.apk) |
| Amazon Fire TV (Fire OS 7+) | [Peekwall-firetv.apk](https://github.com/Eful97/peekwall/releases/latest/download/Peekwall-firetv.apk) |

**Updating from 0.1.x?** Uninstall the old apps first, on both phone and TV: from 0.2.0 they have a new identity, so they would be installed next to the old ones.

Fire TV models running **Vega OS** cannot install APKs and are not supported.

## Quick start

1. Install the TV app and the phone app.
2. Connect both to the same Wi-Fi (VPN off).
3. Open Peekwall on the TV: it shows a QR code, a PIN and its address. No computer needed.
4. Open Peekwall on the phone, tap your TV in the list and enter the PIN, or scan the QR code. Then allow screen sharing.

If the TV does not appear in the list, your router is blocking discovery: the QR code still works.

If the Wi-Fi drops, the phone keeps trying to reconnect for a minute. Leaving Peekwall on the TV ends the session on the phone too.

### Show photos full screen

In Google Photos or any gallery, select one or more photos and tap **Share → Peekwall**. Or tap **Show photos** in Peekwall. The TV shows the photo itself, not the phone's screen: swipe to change photo and pinch to zoom, and the TV follows. On the remote, left and right change photo and **OK** zooms. Nothing else on the phone is shown.

Swiping covers the photos you selected, not the whole gallery. Both devices need version 0.3.0 or later.

### Mirror the screen

Rotate the phone to fill the TV. On the TV, **OK** zooms, the arrows move around and **Back** returns to normal.

## Use a computer instead of a TV

Download the source code, install [Node.js](https://nodejs.org) 20+ and double-click `Avvia Peekwall.bat` (Windows). The receiver opens in your browser with QR and PIN.

**iPhone / iPad** only works with a computer: install [uxplay-windows](https://github.com/leapbtw/uxplay-windows), then use Control Center → Screen Mirroring.

## How it works

Video and audio go straight from phone to TV over WebRTC, encrypted. The TV app (or the computer) runs a small signaling server that only pairs the two devices. Pairing needs the PIN or QR shown on the screen.

**Security.** The media is encrypted, but the pairing messages travel unencrypted on your local network: someone who already controls that network could intercept them. Use Peekwall on networks you trust, not on public or shared Wi-Fi. See the [privacy policy](PRIVACY.md).

## Build from source

Android SDK and JDK 17 or newer:

```bash
cd android-sender && ./gradlew assembleDebug
cd tv-receiver && ./gradlew assembleDebug
cd server && npm install && npm test
cd web-receiver && npm install && npm test
```

More: [architecture](docs/ARCHITECTURE.md) · [signaling protocol](docs/SIGNALING_PROTOCOL.md). Pushing a version tag (`v0.2.0`) publishes a new [release](https://github.com/Eful97/peekwall/releases).

## License

[GPL-3.0](LICENSE). You may use and modify the code; if you distribute a modified version, you must publish its source under the same license.
