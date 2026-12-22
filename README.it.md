<p align="center"><img src="assets/peekwall-logo.svg" alt="Peekwall" width="180"></p>

<p align="center">Trasmetti lo schermo del telefono Android sulla TV, sulla rete di casa. Senza cloud e senza account.</p>

<p align="center"><a href="README.md">English</a> · <a href="README.it.md">Italiano</a></p>

## Schermate

<p align="center">
  <img src="docs/screenshots/tv.png" alt="App TV: PIN e QR" width="70%">
  <img src="docs/screenshots/phone.png" alt="App del telefono" width="22%">
</p>
<p align="center"><img src="docs/screenshots/web.png" alt="Ricevitore nel browser" width="80%"></p>

Le app sono in italiano e inglese, secondo la lingua del dispositivo. Su telefono e browser il tema chiaro o scuro segue quello del sistema.

## Scarica

| Dispositivo | APK |
|---|---|
| Telefono (Android 10+) | [Peekwall-phone.apk](https://github.com/Eful97/peekwall/releases/latest/download/Peekwall-phone.apk) |
| Android TV / Google TV (9+) | [Peekwall-androidtv.apk](https://github.com/Eful97/peekwall/releases/latest/download/Peekwall-androidtv.apk) |
| Amazon Fire TV (Fire OS 7+) | [Peekwall-firetv.apk](https://github.com/Eful97/peekwall/releases/latest/download/Peekwall-firetv.apk) |

**Aggiorni dalla 0.1.x?** Disinstalla prima le vecchie app, sia sul telefono sia sulla TV: dalla 0.2.0 hanno una nuova identità e si installerebbero accanto a quelle vecchie.

I Fire TV con **Vega OS** non permettono di installare APK e non sono supportati.

## Avvio rapido

1. Installa l’app sulla TV e sul telefono.
2. Collega entrambi allo stesso Wi-Fi (VPN spenta).
3. Apri Peekwall sulla TV: compaiono QR, PIN e indirizzo. Il computer non serve.
4. Apri Peekwall sul telefono, tocca la tua TV nell’elenco e inserisci il PIN, oppure inquadra il QR. Poi consenti la condivisione dello schermo.

Se la TV non compare nell’elenco, il router blocca la ricerca: il QR funziona comunque.

Se il Wi-Fi cade, il telefono prova a ricollegarsi per un minuto. Uscendo da Peekwall sulla TV la sessione si chiude anche sul telefono.

### Mostrare le foto a tutto schermo

In Google Foto o in un’altra galleria seleziona una o più foto e tocca **Condividi → Peekwall**. Oppure tocca **Mostra foto** in Peekwall. La TV mostra la foto vera, non lo schermo del telefono: scorri per cambiarla e usa due dita per lo zoom, la TV ti segue. Con il telecomando, sinistra e destra cambiano foto e **OK** ingrandisce. Del telefono non si vede altro.

Scorri tra le foto che hai selezionato, non in tutta la galleria. Serve la versione 0.3.0 o successiva su entrambi i dispositivi.

### Duplicare lo schermo

Ruota il telefono per riempire la TV. Sulla TV **OK** ingrandisce, le frecce spostano e **Indietro** torna normale.

## Usare il computer al posto della TV

Scarica il codice sorgente, installa [Node.js](https://nodejs.org) 20+ e fai doppio clic su `Avvia Peekwall.bat` (Windows). Il ricevitore si apre nel browser con QR e PIN.

**iPhone / iPad** funziona solo con il computer: installa [uxplay-windows](https://github.com/leapbtw/uxplay-windows), poi Centro di Controllo → Duplica schermo.

## Come funziona

Video e audio vanno direttamente dal telefono alla TV con WebRTC, cifrati. L’app TV (o il computer) fa girare un piccolo server che serve solo ad abbinare i due dispositivi. Per abbinarli serve il PIN o il QR mostrato sullo schermo.

**Sicurezza.** Video e audio sono cifrati, ma i messaggi di abbinamento viaggiano in chiaro sulla rete locale: chi già controlla quella rete potrebbe intercettarli. Usa Peekwall su reti di cui ti fidi, non su Wi-Fi pubblici o condivisi. Vedi l’[informativa sulla privacy](PRIVACY.md#italiano).

## Compilare dal codice

Android SDK e JDK 17 o successivo:

```bash
cd android-sender && ./gradlew assembleDebug
cd tv-receiver && ./gradlew assembleDebug
cd server && npm install && npm test
cd web-receiver && npm install && npm test
```

Altro: [architettura](docs/ARCHITECTURE.md) · [protocollo](docs/SIGNALING_PROTOCOL.md). Un tag di versione (`v0.2.0`) pubblica un nuovo [rilascio](https://github.com/Eful97/peekwall/releases).

## Licenza

[GPL-3.0](LICENSE). Puoi usare e modificare il codice; se distribuisci una versione modificata devi pubblicarne il sorgente con la stessa licenza.
