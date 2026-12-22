/**
 * Web receiver entry point: signaling client wiring, RTCPeerConnection answer
 * flow, PIN/QR pairing screen, video playback, and the 1 Hz stats overlay.
 *
 * All protocol logic lives in signaling.ts so it can be tested without a DOM.
 */

import QRCode from 'qrcode';

import { APP_VERSION, defaultServerUrl } from './constants.js';
import { buildPairUri, parsePairUri } from './qr.js';
import { ReceiverSession } from './receiver.js';
import {
  SignalingClient,
  type IceCandidatePayload,
  type OfferPayload,
  type PairResultPayload,
  type PeerLeftPayload,
  type PeerRef,
  type QrPayload,
  type SignalingErrorPayload,
  type SignalingState,
  type WelcomePayload,
} from './signaling.js';
import { sampleStats, type BitrateState, type StatsSnapshot } from './stats.js';
import { createConsoleLogger, redact, type Logger, type LogLevel } from './logging.js';
import { attachZoom } from './zoom.js';
import { createPhotoViewer } from './photos.js';

// ---------------------------------------------------------------------------
// DOM helpers
// ---------------------------------------------------------------------------

function element<T extends HTMLElement>(id: string): T {
  const value = document.getElementById(id);
  if (!value) throw new Error(`Missing element #${id}`);
  return value as T;
}

const serverInput = element<HTMLInputElement>('server-url');
const deviceInput = element<HTMLInputElement>('device-name');
const connectButton = element<HTMLButtonElement>('connect-button');
const disconnectButton = element<HTMLButtonElement>('disconnect-button');

const stateBadge = element<HTMLSpanElement>('connection-state');
const stateDetail = element<HTMLParagraphElement>('connection-detail');

const pairingPanel = element<HTMLElement>('pairing-panel');
const pinValue = element<HTMLElement>('pin-value');
const codeValue = element<HTMLElement>('code-value');
const roomValue = element<HTMLElement>('room-value');
const qrCanvas = element<HTMLCanvasElement>('qr-canvas');
const qrFallback = element<HTMLElement>('qr-fallback');
const qrEndpoint = element<HTMLElement>('qr-endpoint');
const rotateButton = element<HTMLButtonElement>('rotate-button');
const countdownValue = element<HTMLElement>('countdown-value');
const pairingHint = element<HTMLParagraphElement>('pairing-hint');

const playerPanel = element<HTMLElement>('player-panel');
const video = element<HTMLVideoElement>('remote-video');
const stageMessage = element<HTMLElement>('stage-message');
const photos = createPhotoViewer(element<HTMLImageElement>('remote-photo'), () => {
  if (currentStream) return;
  stageMessage.hidden = false;
  stageMessage.textContent = 'Scegli una foto dal telefono';
});
const unmuteButton = element<HTMLButtonElement>('unmute-button');
const fullscreenButton = element<HTMLButtonElement>('fullscreen-button');
const stopButton = element<HTMLButtonElement>('stop-button');
const peerName = element<HTMLElement>('peer-name');
const mediaHint = element<HTMLElement>('media-hint');

const statResolution = element<HTMLElement>('stat-resolution');
const statFps = element<HTMLElement>('stat-fps');
const statBitrate = element<HTMLElement>('stat-bitrate');
const statRtt = element<HTMLElement>('stat-rtt');
const statCodec = element<HTMLElement>('stat-codec');
const statLoss = element<HTMLElement>('stat-loss');

const logList = element<HTMLOListElement>('log-list');
const clearLogButton = element<HTMLButtonElement>('clear-log-button');

// ---------------------------------------------------------------------------
// Logging
// ---------------------------------------------------------------------------

const consoleLogger = createConsoleLogger();

function appendLog(level: LogLevel, message: string, meta?: unknown): void {
  const item = document.createElement('li');
  item.className = `log-entry log-${level}`;

  const time = document.createElement('time');
  time.textContent = new Date().toLocaleTimeString();

  const text = document.createElement('span');
  text.textContent = message;

  item.append(time, text);

  if (meta !== undefined) {
    const detail = document.createElement('code');
    try {
      detail.textContent = JSON.stringify(redact(meta));
    } catch {
      detail.textContent = '[unserializable]';
    }
    item.append(detail);
  }

  logList.append(item);
  while (logList.childElementCount > 150) logList.firstElementChild?.remove();
  logList.scrollTop = logList.scrollHeight;
}

const logger: Logger = {
  debug: (message, meta) => {
    appendLog('debug', message, meta);
    consoleLogger.debug(message, meta);
  },
  info: (message, meta) => {
    appendLog('info', message, meta);
    consoleLogger.info(message, meta);
  },
  warn: (message, meta) => {
    appendLog('warn', message, meta);
    consoleLogger.warn(message, meta);
  },
  error: (message, meta) => {
    appendLog('error', message, meta);
    consoleLogger.error(message, meta);
  },
};

// ---------------------------------------------------------------------------
// Application state
// ---------------------------------------------------------------------------

const STATE_LABELS: Record<SignalingState, string> = {
  idle: 'In attesa',
  connecting: 'Connessione…',
  joined: 'Pronto',
  paired: 'Abbinato',
  negotiating: 'Avvio…',
  streaming: 'In diretta',
  closed: 'Disconnesso',
};

let signaling: SignalingClient | null = null;
let receiver: ReceiverSession | null = null;
let statsTimer: number | null = null;
let countdownTimer: number | null = null;
let rotateResetTimer: number | null = null;
let autoReconnectTimer: number | null = null;
/** Normalized ws:// URL of the signaling server this receiver is attached to. */
let connectedServerUrl: string | null = null;
let bitrateState: BitrateState | null = null;
let currentExpiresAt: number | null = null;
let pendingCandidates: Array<IceCandidatePayload | null> = [];
let currentStream: MediaStream | null = null;
let manualDisconnect = false;
let negotiationGeneration = 0;
let qrRenderGeneration = 0;

// ---------------------------------------------------------------------------
// Status + panel rendering
// ---------------------------------------------------------------------------

function setStatus(state: SignalingState, detail?: string): void {
  stateBadge.textContent = STATE_LABELS[state];
  stateBadge.dataset.state = state;
  if (detail !== undefined) stateDetail.textContent = detail;
}

function showPairing(): void {
  pairingPanel.hidden = false;
  playerPanel.hidden = true;
  if (currentExpiresAt !== null) startCountdown();
}

function showPlayer(): void {
  pairingPanel.hidden = true;
  playerPanel.hidden = false;
  stopCountdown();
}

function setPairingHint(text: string): void {
  pairingHint.textContent = text;
}

function formatDuration(totalSeconds: number): string {
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;
  return `${minutes}:${seconds.toString().padStart(2, '0')}`;
}

function updateCountdown(): void {
  if (currentExpiresAt === null) {
    countdownValue.textContent = '—';
    return;
  }
  const remaining = Math.max(0, currentExpiresAt - Date.now());
  countdownValue.textContent = formatDuration(Math.ceil(remaining / 1000));
  if (remaining <= 0) {
    setPairingHint('Codice scaduto, ne preparo uno nuovo…');
    stopCountdown();
    scheduleReconnect(500);
  }
}

function startCountdown(): void {
  stopCountdown();
  updateCountdown();
  countdownTimer = window.setInterval(updateCountdown, 1000);
}

function stopCountdown(): void {
  if (countdownTimer !== null) {
    window.clearInterval(countdownTimer);
    countdownTimer = null;
  }
}

/** One tile per digit, as on the TV and on the phone; empty tiles while there is no PIN. */
function showPin(pin?: string): void {
  pinValue.replaceChildren(
    ...Array.from(pin ?? '    ', (digit) => {
      const tile = document.createElement('span');
      tile.textContent = digit.trim();
      return tile;
    }),
  );
}

function resetPairingDisplay(): void {
  showPin();
  codeValue.textContent = '—';
  roomValue.textContent = '—';
  qrEndpoint.textContent = '—';
  qrFallback.textContent = '';
  qrFallback.hidden = true;
  qrCanvas.hidden = false;
  const context = qrCanvas.getContext('2d');
  context?.clearRect(0, 0, qrCanvas.width, qrCanvas.height);
  currentExpiresAt = null;
  stopCountdown();
  countdownValue.textContent = '—';
}

async function renderQr(uri: string | undefined): Promise<void> {
  const generation = ++qrRenderGeneration;
  if (!uri) {
    qrCanvas.hidden = true;
    qrFallback.hidden = false;
    qrFallback.textContent = 'QR non disponibile';
    qrEndpoint.textContent = '—';
    return;
  }

  const parsed = parsePairUri(uri);
  if (parsed.ok) {
    qrEndpoint.textContent = `${parsed.target.host}:${parsed.target.port}`;
  } else {
    qrEndpoint.textContent = 'QR non valido';
    logger.warn(`server supplied an invalid QR URI: ${parsed.error}`);
  }

  try {
    await QRCode.toCanvas(qrCanvas, uri, {
      errorCorrectionLevel: 'M',
      margin: 1,
      width: 300,
      color: { dark: '#0b1020', light: '#ffffff' },
    });
    if (generation !== qrRenderGeneration) return;
    qrCanvas.hidden = false;
    qrFallback.hidden = true;
  } catch (error) {
    if (generation !== qrRenderGeneration) return;
    // Fallback is intentional: a text URI still lets a sender pair manually.
    logger.warn('QR rendering failed; showing the URI as text', error);
    qrCanvas.hidden = true;
    qrFallback.hidden = false;
    qrFallback.textContent = uri;
  }
}

/**
 * Prefer a QR built from the endpoint we are actually connected to: the server's
 * `welcome.qr` is only correct if it advertises the signaling host, and rebuilding
 * locally also keeps old servers from handing out an unreachable address.
 */
function pairingUri(
  roomId: string | undefined | null,
  code: string | undefined,
  fallback: string | undefined,
): string | undefined {
  if (!roomId || !code || !connectedServerUrl) return fallback;
  // Loopback is useless to a phone: keep the server's QR, which carries the LAN IP.
  if (/\/\/(localhost|127\.|\[::1\])/.test(connectedServerUrl)) return fallback;
  try {
    const url = new URL(connectedServerUrl);
    const host = url.hostname.replace(/^\[|\]$/g, '');
    const port = url.port ? Number(url.port) : url.protocol === 'wss:' ? 443 : 80;
    return buildPairUri({
      host,
      port,
      roomId,
      code,
      name: deviceInput.value.trim() || 'Web Receiver',
    });
  } catch {
    return fallback;
  }
}

function renderPairing(welcome: WelcomePayload): void {
  showPin(welcome.pin ?? undefined);
  codeValue.textContent = welcome.code ?? '—';
  roomValue.textContent = welcome.roomId ?? '—';
  currentExpiresAt =
    welcome.expiresAt ??
    (welcome.expiresIn !== undefined ? Date.now() + welcome.expiresIn * 1000 : null);
  setPairingHint('In attesa del telefono…');
  void renderQr(pairingUri(welcome.roomId, welcome.code, welcome.qr));
  showPairing();
  if (currentExpiresAt !== null) startCountdown();
}

function applyQrPayload(payload: QrPayload): void {
  if (payload.pin) showPin(payload.pin);
  codeValue.textContent = payload.code ?? codeValue.textContent ?? '—';
  roomValue.textContent = payload.roomId ?? roomValue.textContent ?? '—';
  if (payload.expiresAt !== undefined) {
    currentExpiresAt = payload.expiresAt;
    startCountdown();
  }
  void renderQr(pairingUri(payload.roomId, payload.code, payload.uri));
  setPairingHint('Codice nuovo: inquadra il QR o usa il nuovo PIN.');
}

// ---------------------------------------------------------------------------
// Media + stats
// ---------------------------------------------------------------------------

function resetStatsOverlay(): void {
  statResolution.textContent = '—';
  statFps.textContent = '—';
  statBitrate.textContent = '—';
  statRtt.textContent = '—';
  statCodec.textContent = '—';
  statLoss.textContent = '—';
}

function updateStatsOverlay(snapshot: StatsSnapshot): void {
  statResolution.textContent =
    snapshot.width !== undefined && snapshot.height !== undefined
      ? `${snapshot.width}×${snapshot.height}`
      : '—';
  statFps.textContent = snapshot.fps !== undefined ? `${snapshot.fps.toFixed(1)} fps` : '—';
  if (snapshot.bitrateKbps === undefined) {
    statBitrate.textContent = '—';
  } else if (snapshot.bitrateKbps >= 1000) {
    statBitrate.textContent = `${(snapshot.bitrateKbps / 1000).toFixed(2)} Mbps`;
  } else {
    statBitrate.textContent = `${snapshot.bitrateKbps.toFixed(0)} kbps`;
  }
  statRtt.textContent = snapshot.rttMs !== undefined ? `${snapshot.rttMs.toFixed(1)} ms` : '—';
  statCodec.textContent = snapshot.codec ?? '—';
  statLoss.textContent = snapshot.packetsLost !== undefined ? String(snapshot.packetsLost) : '—';
}

function stopStats(): void {
  if (statsTimer !== null) {
    window.clearInterval(statsTimer);
    statsTimer = null;
  }
  bitrateState = null;
}

function startStats(): void {
  stopStats();
  statsTimer = window.setInterval(() => {
    void refreshStats();
  }, 1000);
  void refreshStats();
}

async function refreshStats(): Promise<void> {
  const session = receiver;
  if (!session) return;
  const pending = session.getStats();
  if (!pending) return;
  try {
    const sample = await sampleStats({ getStats: () => pending }, bitrateState, performance.now());
    if (receiver !== session) return;
    bitrateState = sample.previous;
    updateStatsOverlay(sample.snapshot);
  } catch (error) {
    logger.debug('stats sample failed', error);
  }
}

function updateAudioControls(): void {
  const hasAudio = currentStream !== null && currentStream.getAudioTracks().length > 0;
  unmuteButton.hidden = !hasAudio;
  unmuteButton.textContent = video.muted ? 'Attiva audio' : 'Disattiva audio';
  unmuteButton.setAttribute('aria-pressed', String(!video.muted));
}

function attachStream(stream: MediaStream | null, track: MediaStreamTrack): void {
  if (stream) {
    currentStream = stream;
  } else {
    if (!currentStream) currentStream = new MediaStream();
    if (!currentStream.getTracks().includes(track)) currentStream.addTrack(track);
  }

  if (video.srcObject !== currentStream) video.srcObject = currentStream;
  stageMessage.hidden = false;
  stageMessage.textContent = 'Ricezione video…';
  video.onloadedmetadata = (): void => {
    stageMessage.hidden = true;
  };
  updateAudioControls();

  // Autoplay is only reliable while muted; the unmute button covers the rest.
  void video.play().catch((error: unknown) => {
    stageMessage.hidden = false;
    stageMessage.textContent = 'Premi “Attiva audio” per avviare';
    logger.warn('autoplay was blocked', error);
  });
}

function teardownMedia(): void {
  negotiationGeneration += 1;
  stopStats();
  receiver?.close();
  receiver = null;
  photos.close();
  pendingCandidates = [];
  currentStream = null;
  video.pause();
  video.srcObject = null;
  video.onloadedmetadata = null;
  video.muted = true;
  unmuteButton.hidden = true;
  stageMessage.hidden = false;
  stageMessage.textContent = 'In attesa del telefono…';
  resetStatsOverlay();
  playerPanel.hidden = true;
}

// ---------------------------------------------------------------------------
// Signaling event handlers
// ---------------------------------------------------------------------------

function handleWelcome(welcome: WelcomePayload): void {
  connectButton.disabled = true;
  disconnectButton.disabled = false;
  setStatus('joined', 'Inquadra il QR con il telefono.');
  renderPairing(welcome);
}

function peerDisplayName(peer: PeerRef | null | undefined): string {
  const name = peer?.device.name;
  return name && name.length > 0 ? name : 'Telefono';
}

function handlePairResult(result: PairResultPayload): void {
  if (!result.ok) {
    const attempts =
      result.attemptsRemaining !== undefined
        ? ` (tentativi rimasti: ${result.attemptsRemaining})`
        : '';
    setStatus('joined', `Abbinamento rifiutato: ${result.reason ?? 'errore'}${attempts}`);
    setPairingHint('Riprova dal telefono con il PIN o il QR mostrato ora.');
    return;
  }

  const name = peerDisplayName(result.peer);
  peerName.textContent = name;
  setStatus('paired', `Abbinato a ${name}`);
  setPairingHint('Telefono abbinato, avvio il video…');
}

function handlePeerJoined(peer: PeerRef): void {
  const name = peerDisplayName(peer);
  peerName.textContent = name;
  setStatus('paired', `Abbinato a ${name}`);
  setPairingHint('Telefono collegato, in attesa del video…');
}

async function handleOffer(event: OfferPayload): Promise<void> {
  const generation = ++negotiationGeneration;
  const name = peerDisplayName(event.from);
  peerName.textContent = name;

  const width = event.media?.width;
  const height = event.media?.height;
  const fps = event.media?.fps;
  mediaHint.textContent =
    width && height
      ? `${width}×${height}${fps ? ` @ ${fps} fps` : ''}${event.media?.audio ? ' + audio' : ''}`
      : 'Foto';

  showPlayer();
  stageMessage.hidden = false;
  stageMessage.textContent = 'Avvio…';
  setStatus('negotiating', `Collegamento con ${name}…`);

  const previous = receiver;
  receiver = null;
  previous?.close();
  photos.close();

  let active: ReceiverSession | null = null;
  const session = new ReceiverSession({
    logger,
    callbacks: {
      onLocalCandidate: (candidate) => {
        if (receiver !== active) return;
        if (!signaling?.sendIce(candidate)) {
          logger.debug('ICE candidate not sent (socket closed or not paired)');
        }
      },
      onAnswer: (answer) => {
        if (receiver !== active) return;
        if (!signaling?.sendAnswer({ type: 'answer', sdp: answer.sdp })) {
          setStatus('closed', 'Impossibile rispondere al telefono');
        }
      },
      onTrack: (stream, track) => {
        if (receiver !== active) return;
        attachStream(stream, track);
      },
      onPhotoChannel: (channel) => {
        if (receiver === active) photos.open(channel);
      },
      onConnectionState: (state) => {
        if (receiver !== active) return;
        if (state === 'connected') {
          signaling?.markStreaming();
          setStatus('streaming', `In diretta da ${name}`);
          if (currentStream) stageMessage.hidden = true;
          startStats();
        } else if (state === 'disconnected') {
          setStatus('negotiating', 'Connessione interrotta, attendo…');
        } else if (state === 'failed') {
          setStatus('closed', 'Connessione video fallita. Premi Interrompi e riprova.');
          stageMessage.hidden = false;
          stageMessage.textContent = 'Connessione video fallita';
          stopStats();
        }
      },
      onError: (error) => {
        if (receiver !== active) return;
        setStatus('closed', `Errore video: ${error.message}`);
      },
    },
  });
  active = session;
  receiver = session;

  const buffered = pendingCandidates;
  pendingCandidates = [];
  for (const candidate of buffered) session.addRemoteCandidate(candidate);

  try {
    await session.handleOffer(event.sdp, event.from, event.media);
  } catch (error) {
    if (generation !== negotiationGeneration) return;
    setStatus('closed', `Errore di avvio: ${error instanceof Error ? error.message : String(error)}`);
    stageMessage.hidden = false;
    stageMessage.textContent = 'Impossibile avviare il video';
    session.close();
    if (receiver === session) receiver = null;
  }
}

function handleQrPayload(payload: QrPayload): void {
  applyQrPayload(payload);
  if (rotateResetTimer !== null) {
    window.clearTimeout(rotateResetTimer);
    rotateResetTimer = null;
  }
  rotateButton.disabled = false;
}

function handlePeerLeft(event: PeerLeftPayload): void {
  teardownMedia();
  showPairing();
  peerName.textContent = 'Nessun telefono';
  mediaHint.textContent = '—';
  unmuteButton.hidden = true;

  if (event.roomDestroyed) {
    setStatus('joined', 'Telefono scollegato.');
    setPairingHint('Preparo un nuovo codice…');
    resetPairingDisplay();
    scheduleReconnect(350);
    return;
  }

  setStatus('joined', 'Telefono scollegato.');
  setPairingHint('Puoi ricollegarti con lo stesso PIN o QR.');
  if (currentExpiresAt !== null) startCountdown();
}

function handleSignalingError(error: SignalingErrorPayload): void {
  const detail = error.message ? `${error.code}: ${error.message}` : error.code;
  setStatus(signaling?.state ?? 'closed', detail);

  if (error.code === 'ROOM_NOT_FOUND' && !manualDisconnect) {
    setPairingHint('Codice scaduto, ne preparo uno nuovo…');
    scheduleReconnect(500);
  }
  if (error.code === 'ALREADY_PAIRED') {
    setPairingHint('Un altro telefono è già collegato.');
  }
}

// ---------------------------------------------------------------------------
// Connection lifecycle
// ---------------------------------------------------------------------------

function normalizeServerUrl(input: string): string | null {
  const raw = input.trim();
  if (raw.length === 0) return null;
  const withScheme = /^[a-z][a-z0-9+.-]*:\/\//i.test(raw) ? raw : `ws://${raw}`;
  try {
    const url = new URL(withScheme);
    if (url.protocol !== 'ws:' && url.protocol !== 'wss:') return null;
    if (url.pathname === '/' || url.pathname.length === 0) url.pathname = '/ws';
    return url.toString();
  } catch {
    return null;
  }
}

function scheduleReconnect(delayMs: number): void {
  if (manualDisconnect) return;
  if (autoReconnectTimer !== null) window.clearTimeout(autoReconnectTimer);
  autoReconnectTimer = window.setTimeout(() => {
    autoReconnectTimer = null;
    if (!manualDisconnect) connect();
  }, delayMs);
}

function connect(): void {
  if (autoReconnectTimer !== null) {
    window.clearTimeout(autoReconnectTimer);
    autoReconnectTimer = null;
  }
  manualDisconnect = false;

  const url = normalizeServerUrl(serverInput.value);
  if (!url) {
    connectedServerUrl = null;
    setStatus('closed', 'Indirizzo del server non valido');
    serverInput.focus();
    return;
  }
  connectedServerUrl = url;

  teardownMedia();
  resetPairingDisplay();
  resetStatsOverlay();
  showPairing();
  pendingCandidates = [];

  signaling?.dispose();
  signaling = null;

  const name = deviceInput.value.trim() || 'Web Receiver';
  const client = new SignalingClient({
    url,
    device: { name },
    appVersion: APP_VERSION,
    logger,
    welcomeRetryDelayMs: 300,
  });
  signaling = client;
  wireClient(client);

  connectButton.disabled = true;
  disconnectButton.disabled = false;
  setStatus('connecting', 'Connessione al server…');
  logger.info(`connecting to signaling server at ${url}`);
  client.connect();
}

function wireClient(client: SignalingClient): void {
  client.on('state', ({ state }) => {
    stateBadge.textContent = STATE_LABELS[state];
    stateBadge.dataset.state = state;
  });

  client.on('welcome', (welcome) => {
    if (signaling !== client) return;
    handleWelcome(welcome);
  });

  client.on('pair-result', (result) => {
    if (signaling !== client) return;
    handlePairResult(result);
  });

  client.on('peer-joined', ({ peer }) => {
    if (signaling !== client) return;
    handlePeerJoined(peer);
  });

  client.on('offer', (event) => {
    if (signaling !== client) return;
    void handleOffer(event);
  });

  client.on('ice', ({ candidate }) => {
    if (signaling !== client) return;
    if (receiver) {
      receiver.addRemoteCandidate(candidate);
    } else {
      pendingCandidates.push(candidate);
    }
  });

  client.on('qr-payload', (payload) => {
    if (signaling !== client) return;
    handleQrPayload(payload);
  });

  client.on('peer-left', (event) => {
    if (signaling !== client) return;
    handlePeerLeft(event);
  });

  client.on('error', (error) => {
    if (signaling !== client) return;
    handleSignalingError(error);
  });

  client.on('closed', ({ code, reason, expected }) => {
    if (signaling !== client) return;
    connectButton.disabled = false;
    disconnectButton.disabled = true;
    if (manualDisconnect) {
      setStatus('closed', 'Disconnesso.');
      return;
    }
    const suffix = reason.length > 0 ? ` (${reason})` : '';
    if (!expected && !receiver) scheduleReconnect(3000); // never cut a live stream
    setStatus(
      'closed',
      expected
        ? `Disconnesso${suffix}.`
        : 'Server non raggiungibile, riprovo…',
    );
  });
}

function disconnect(): void {
  manualDisconnect = true;
  connectedServerUrl = null;
  if (autoReconnectTimer !== null) {
    window.clearTimeout(autoReconnectTimer);
    autoReconnectTimer = null;
  }
  teardownMedia();
  showPairing();
  resetPairingDisplay();
  signaling?.disconnect();
  signaling = null;
  connectButton.disabled = false;
  disconnectButton.disabled = true;
  setStatus('closed', 'Disconnesso.');
}

function stopMirroring(): void {
  const client = signaling;
  teardownMedia();
  showPairing();
  resetPairingDisplay();
  peerName.textContent = 'Nessun telefono';
  mediaHint.textContent = '—';

  if (client) {
    client.bye('user-stopped');
    client.leave();
    client.dispose();
  }
  signaling = null;
  manualDisconnect = false;
  setStatus('connecting', 'Interrotto. Preparo un nuovo codice…');
  scheduleReconnect(450);
}

// ---------------------------------------------------------------------------
// UI wiring
// ---------------------------------------------------------------------------

connectButton.addEventListener('click', () => connect());
disconnectButton.addEventListener('click', () => disconnect());
stopButton.addEventListener('click', () => stopMirroring());

serverInput.addEventListener('keydown', (event) => {
  if (event.key === 'Enter') connect();
});
deviceInput.addEventListener('keydown', (event) => {
  if (event.key === 'Enter') connect();
});

rotateButton.addEventListener('click', () => {
  if (!signaling) {
    setPairingHint('Prima collegati al server.');
    return;
  }
  if (!signaling.rotateQr()) {
    setPairingHint('Non riesco a chiedere un nuovo codice.');
    return;
  }
  rotateButton.disabled = true;
  setPairingHint('Preparo un nuovo codice…');
  if (rotateResetTimer !== null) window.clearTimeout(rotateResetTimer);
  rotateResetTimer = window.setTimeout(() => {
    rotateResetTimer = null;
    rotateButton.disabled = false;
  }, 2500);
});

unmuteButton.addEventListener('click', () => {
  video.muted = !video.muted;
  if (!video.muted) {
    void video.play().catch((error: unknown) => {
      logger.warn('unmute playback was blocked', error);
    });
  }
  updateAudioControls();
});

clearLogButton.addEventListener('click', () => {
  logList.replaceChildren();
});

window.addEventListener('beforeunload', () => {
  receiver?.close();
  if (signaling) {
    signaling.leave();
    signaling.dispose();
  }
});

// ---------------------------------------------------------------------------
// Boot
// ---------------------------------------------------------------------------

serverInput.value = defaultServerUrl(window.location.hostname, window.location.protocol);
deviceInput.value = 'Web Receiver';
resetPairingDisplay();
resetStatsOverlay();
showPairing();
connectButton.disabled = false;
disconnectButton.disabled = true;
setStatus('idle', 'Connessione al server…');
// Fullscreen the frame, not the <video>: a fullscreened video ignores CSS transforms.
const videoFrame = video.parentElement as HTMLElement;
const toggleFullscreen = (): void =>
  void (document.fullscreenElement ? document.exitFullscreen() : videoFrame.requestFullscreen?.());
fullscreenButton.addEventListener('click', toggleFullscreen);
videoFrame.addEventListener('dblclick', toggleFullscreen);
attachZoom(videoFrame, video, element<HTMLButtonElement>('zoom-reset-button'));
logger.info(`web receiver ${APP_VERSION} ready`);
connect();
