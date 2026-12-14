/**
 * Framework-free SmartMirror signaling client (protocol v0.1).
 *
 * This module owns the receiver side of the state machine described in
 * docs/ARCHITECTURE.md §3:
 *
 *   idle → connecting → joined → paired → negotiating → streaming → closed
 *
 * It contains no DOM access and no WebRTC objects, so the same code runs in a
 * browser and in Node tests (with an injected WebSocket implementation).
 */

import {
  DEFAULT_CAPABILITIES,
  PROTOCOL_MAJOR,
  PROTOCOL_VERSION,
  SUBPROTOCOL,
} from './constants.js';
import type { Logger } from './logging.js';

export type Role = 'sender' | 'receiver';
export type SignalingState =
  | 'idle'
  | 'connecting'
  | 'joined'
  | 'paired'
  | 'negotiating'
  | 'streaming'
  | 'closed';

export interface PeerRef {
  peerId: string;
  role: Role;
  device: {
    name?: string;
    platform?: string;
    appVersion?: string;
    model?: string;
  };
}

export interface SdpInit {
  type: 'offer' | 'answer';
  sdp: string;
}

export interface IceCandidatePayload {
  candidate: string;
  sdpMid?: string | null;
  sdpMLineIndex?: number | null;
  usernameFragment?: string | null;
}

export interface MediaHint {
  video?: boolean;
  audio?: boolean;
  width?: number;
  height?: number;
  fps?: number;
  maxBitrateKbps?: number;
}

export interface RoomSummary {
  roomId: string;
  name?: string;
  platform?: string;
  busy?: boolean;
  pairing?: string[];
}

export interface WelcomePayload {
  peerId: string;
  roomId: string | null;
  pin?: string;
  code?: string;
  qr?: string;
  expiresIn?: number;
  /** Local clock estimate derived from `expiresIn`, for UI countdowns only. */
  expiresAt?: number;
  rooms?: RoomSummary[];
  server?: { name?: string; version?: string };
}

export interface PairResultPayload {
  ok: boolean;
  sessionId?: string;
  roomId?: string;
  peer?: PeerRef;
  offerDeadlineMs?: number;
  reason?: string;
  attemptsRemaining?: number;
  retryAfterMs?: number;
}

export interface QrPayload {
  uri: string;
  roomId?: string;
  code?: string;
  pin?: string;
  expiresAt?: number;
}

export interface PeerLeftPayload {
  reason: string;
  sessionId?: string;
  /** True when the server destroyed the room, so a fresh room is required. */
  roomDestroyed: boolean;
}

export interface SignalingErrorPayload {
  code: string;
  message?: string;
  retryable: boolean;
  fatal: boolean;
  replyTo?: string;
  details?: Record<string, unknown>;
}

export interface OfferPayload {
  sdp: SdpInit;
  media?: MediaHint;
  from?: PeerRef;
}

export interface AnswerPayload {
  sdp: SdpInit;
  from?: PeerRef;
}

export interface IcePayload {
  candidate: IceCandidatePayload | null;
  from?: PeerRef;
}

export interface SignalingEventMap {
  state: { previous: SignalingState; state: SignalingState };
  welcome: WelcomePayload;
  'pair-result': PairResultPayload;
  'qr-payload': QrPayload;
  'peer-joined': { peer: PeerRef; sessionId?: string };
  'peer-left': PeerLeftPayload;
  offer: OfferPayload;
  answer: AnswerPayload;
  ice: IcePayload;
  error: SignalingErrorPayload;
  closed: { code: number; reason: string; expected: boolean };
}

export interface WebSocketLike {
  readonly readyState: number;
  send(data: string): void;
  close(code?: number, reason?: string): void;
  addEventListener(type: string, listener: (event: any) => void): void;
}

export type SocketFactory = (url: string, protocols: string[]) => WebSocketLike;

const SOCKET_OPEN = 1;

const SILENT_LOGGER: Logger = {
  debug: () => undefined,
  info: () => undefined,
  warn: () => undefined,
  error: () => undefined,
};

/** Browser implementation; wrapped so the module stays testable in Node. */
export function createBrowserSocket(url: string, protocols: string[]): WebSocketLike {
  return new WebSocket(url, protocols) as unknown as WebSocketLike;
}

export interface SignalingClientOptions {
  url: string;
  device: { name: string; model?: string };
  appVersion?: string;
  capabilities?: readonly string[];
  socketFactory?: SocketFactory;
  logger?: Logger;
  now?: () => number;
  /** Delay before the one allowed retry when a receiver gets roomId:null. */
  welcomeRetryDelayMs?: number;
}

interface Envelope {
  v: string;
  type: string;
  id: string;
  ts?: number;
  replyTo?: string;
  payload: Record<string, unknown>;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function asString(value: unknown): string | undefined {
  return typeof value === 'string' ? value : undefined;
}

function asNumber(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) ? value : undefined;
}

function parsePeer(value: unknown): PeerRef | undefined {
  if (!isRecord(value)) return undefined;
  const peerId = asString(value.peerId);
  const role = value.role;
  if (!peerId || (role !== 'sender' && role !== 'receiver')) return undefined;
  const device = isRecord(value.device) ? value.device : {};
  const peer: PeerRef = { peerId, role, device: {} };
  const name = asString(device.name);
  const platform = asString(device.platform);
  const appVersion = asString(device.appVersion);
  const model = asString(device.model);
  if (name !== undefined) peer.device.name = name;
  if (platform !== undefined) peer.device.platform = platform;
  if (appVersion !== undefined) peer.device.appVersion = appVersion;
  if (model !== undefined) peer.device.model = model;
  return peer;
}

function parseSdp(value: unknown, expected: 'offer' | 'answer'): SdpInit | undefined {
  if (!isRecord(value)) return undefined;
  if (value.type !== expected) return undefined;
  const sdp = asString(value.sdp);
  if (!sdp || sdp.length === 0) return undefined;
  return { type: expected, sdp };
}

function parseMedia(value: unknown): MediaHint | undefined {
  if (!isRecord(value)) return undefined;
  const media: MediaHint = {};
  if (typeof value.video === 'boolean') media.video = value.video;
  if (typeof value.audio === 'boolean') media.audio = value.audio;
  if (typeof value.width === 'number') media.width = value.width;
  if (typeof value.height === 'number') media.height = value.height;
  if (typeof value.fps === 'number') media.fps = value.fps;
  if (typeof value.maxBitrateKbps === 'number') media.maxBitrateKbps = value.maxBitrateKbps;
  return media;
}

type CandidateParseResult =
  | { ok: true; value: IceCandidatePayload | null }
  | { ok: false };

function parseCandidate(value: unknown): CandidateParseResult {
  if (value === null) return { ok: true, value: null };
  if (!isRecord(value)) return { ok: false };
  const candidate = asString(value.candidate);
  if (candidate === undefined || candidate.length === 0) return { ok: false };
  const result: IceCandidatePayload = { candidate };
  if (value.sdpMid === null || typeof value.sdpMid === 'string') result.sdpMid = value.sdpMid;
  if (value.sdpMLineIndex === null) {
    result.sdpMLineIndex = null;
  } else if (typeof value.sdpMLineIndex === 'number' && Number.isInteger(value.sdpMLineIndex) && value.sdpMLineIndex >= 0) {
    result.sdpMLineIndex = value.sdpMLineIndex;
  } else if (value.sdpMLineIndex !== undefined) {
    return { ok: false };
  }
  if (value.usernameFragment === null || typeof value.usernameFragment === 'string') {
    result.usernameFragment = value.usernameFragment;
  }
  return { ok: true, value: result };
}

function parseRooms(value: unknown): RoomSummary[] | undefined {
  if (!Array.isArray(value)) return undefined;
  const rooms: RoomSummary[] = [];
  for (const entry of value) {
    if (!isRecord(entry)) continue;
    const roomId = asString(entry.roomId);
    if (!roomId) continue;
    const room: RoomSummary = { roomId };
    const name = asString(entry.name);
    const platform = asString(entry.platform);
    if (name !== undefined) room.name = name;
    if (platform !== undefined) room.platform = platform;
    if (typeof entry.busy === 'boolean') room.busy = entry.busy;
    if (Array.isArray(entry.pairing)) {
      room.pairing = entry.pairing.filter((item): item is string => typeof item === 'string');
    }
    rooms.push(room);
  }
  return rooms;
}

export class SignalingClient {
  private readonly url: string;
  private readonly deviceName: string;
  private readonly deviceModel?: string;
  private readonly appVersion: string;
  private readonly capabilities: readonly string[];
  private readonly socketFactory: SocketFactory;
  private readonly logger: Logger;
  private readonly now: () => number;
  private readonly welcomeRetryDelayMs: number;

  private readonly handlers = new Map<string, Set<(payload: any) => void>>();
  private socket: WebSocketLike | null = null;
  private generation = 0;
  private expectedClose = false;
  private suppressClose = false;
  private disposed = false;
  private retryTimer: ReturnType<typeof setTimeout> | null = null;
  private welcomeRetryUsed = false;
  private messageSequence = 0;

  private currentState: SignalingState = 'idle';
  private peerIdValue: string | null = null;
  private roomIdValue: string | null = null;
  private pinValue: string | undefined;
  private codeValue: string | undefined;
  private qrValue: string | undefined;
  private sessionIdValue: string | null = null;
  private peerValue: PeerRef | null = null;
  private welcomeValue: WelcomePayload | null = null;

  constructor(options: SignalingClientOptions) {
    const name = options.device.name.trim();
    if (name.length === 0 || name.length > 64) {
      throw new Error('device.name must be 1-64 characters');
    }
    this.url = options.url;
    this.deviceName = name;
    this.deviceModel = options.device.model;
    this.appVersion = options.appVersion ?? '0.1.0';
    this.capabilities = options.capabilities ?? DEFAULT_CAPABILITIES;
    this.socketFactory = options.socketFactory ?? createBrowserSocket;
    this.logger = options.logger ?? SILENT_LOGGER;
    this.now = options.now ?? Date.now;
    this.welcomeRetryDelayMs = options.welcomeRetryDelayMs ?? 250;
  }

  // -------------------------------------------------------------------------
  // Public accessors
  // -------------------------------------------------------------------------

  get state(): SignalingState {
    return this.currentState;
  }

  get peerId(): string | null {
    return this.peerIdValue;
  }

  get roomId(): string | null {
    return this.roomIdValue;
  }

  get pin(): string | undefined {
    return this.pinValue;
  }

  get code(): string | undefined {
    return this.codeValue;
  }

  get qr(): string | undefined {
    return this.qrValue;
  }

  get sessionId(): string | null {
    return this.sessionIdValue;
  }

  get peer(): PeerRef | null {
    return this.peerValue;
  }

  get welcome(): WelcomePayload | null {
    return this.welcomeValue;
  }

  get isOpen(): boolean {
    return this.socket !== null && this.socket.readyState === SOCKET_OPEN;
  }

  // -------------------------------------------------------------------------
  // Events
  // -------------------------------------------------------------------------

  on<K extends keyof SignalingEventMap>(
    event: K,
    handler: (payload: SignalingEventMap[K]) => void,
  ): () => void {
    const set = this.handlers.get(event) ?? new Set<(payload: any) => void>();
    set.add(handler as (payload: any) => void);
    this.handlers.set(event, set);
    return () => {
      set.delete(handler as (payload: any) => void);
    };
  }

  private emit<K extends keyof SignalingEventMap>(event: K, payload: SignalingEventMap[K]): void {
    const set = this.handlers.get(event);
    if (!set) return;
    for (const handler of set) {
      try {
        handler(payload);
      } catch (error) {
        this.logger.error(`event handler for "${event}" threw`, error);
      }
    }
  }

  private setState(next: SignalingState): void {
    if (next === this.currentState) return;
    const previous = this.currentState;
    this.currentState = next;
    this.emit('state', { previous, state: next });
  }

  // -------------------------------------------------------------------------
  // Connection lifecycle
  // -------------------------------------------------------------------------

  /** Open a fresh socket and send `join`. Safe to call after a close. */
  connect(): void {
    if (this.disposed) throw new Error('client has been disposed');
    this.clearRetryTimer();
    this.welcomeRetryUsed = false;
    this.closeSocketForReconnect();
    this.openSocket();
  }

  /** Close the socket without sending `bye`/`leave`. */
  disconnect(): void {
    this.clearRetryTimer();
    this.expectedClose = true;
    const socket = this.socket;
    if (!socket) {
      this.setState('closed');
      return;
    }
    try {
      socket.close(1000, 'client disconnect');
    } catch (error) {
      this.logger.warn('failed to close socket', error);
    }
  }

  /** Send `leave` and let the server close the socket with code 1000. */
  leave(): void {
    this.clearRetryTimer();
    this.send('leave', {});
    this.expectedClose = true;
    const socket = this.socket;
    if (!socket) {
      this.setState('closed');
      return;
    }
    try {
      socket.close(1000, 'leave');
    } catch (error) {
      this.logger.warn('failed to close socket', error);
    }
  }

  /** Permanently disable the client after the page is unloaded. */
  dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    this.clearRetryTimer();
    this.generation += 1;
    const socket = this.socket;
    this.socket = null;
    if (socket) {
      try {
        socket.close(1000, 'dispose');
      } catch {
        // The peer may already be gone; nothing else to clean up.
      }
    }
    this.currentState = 'closed';
  }

  private clearRetryTimer(): void {
    if (this.retryTimer === null) return;
    clearTimeout(this.retryTimer);
    this.retryTimer = null;
  }

  private closeSocketForReconnect(): void {
    this.generation += 1;
    const socket = this.socket;
    this.socket = null;
    if (!socket) return;
    try {
      socket.close(1000, 'reconnect');
    } catch {
      // A stale socket is harmless; generation checks ignore its events.
    }
  }

  private openSocket(): void {
    this.generation += 1;
    const generation = this.generation;
    this.expectedClose = false;
    this.suppressClose = false;
    this.sessionIdValue = null;
    this.peerValue = null;
    this.peerIdValue = null;
    this.roomIdValue = null;
    this.pinValue = undefined;
    this.codeValue = undefined;
    this.qrValue = undefined;
    this.welcomeValue = null;
    this.setState('connecting');

    let socket: WebSocketLike;
    try {
      socket = this.socketFactory(this.url, [SUBPROTOCOL]);
    } catch (error) {
      this.logger.error('failed to create WebSocket', error);
      this.setState('closed');
      this.emit('closed', { code: 1006, reason: 'socket creation failed', expected: false });
      return;
    }
    this.socket = socket;

    socket.addEventListener('open', () => {
      if (!this.isCurrent(generation)) return;
      this.sendJoin();
    });

    socket.addEventListener('message', (event: { data?: unknown }) => {
      if (!this.isCurrent(generation)) return;
      this.handleRawFrame(event?.data);
    });

    socket.addEventListener('close', (event: { code?: number; reason?: string }) => {
      if (!this.isCurrent(generation)) return;
      this.socket = null;
      if (this.suppressClose) {
        this.suppressClose = false;
        return;
      }
      this.setState('closed');
      this.emit('closed', {
        code: typeof event?.code === 'number' ? event.code : 1006,
        reason: typeof event?.reason === 'string' ? event.reason : '',
        expected: this.expectedClose,
      });
    });

    socket.addEventListener('error', (event: unknown) => {
      if (!this.isCurrent(generation)) return;
      this.logger.warn('WebSocket error', event instanceof Error ? event : undefined);
    });
  }

  private isCurrent(generation: number): boolean {
    return !this.disposed && generation === this.generation;
  }

  private sendJoin(): void {
    const device: Record<string, unknown> = {
      name: this.deviceName,
      platform: 'web',
      appVersion: this.appVersion,
    };
    if (this.deviceModel) device.model = this.deviceModel;
    const sent = this.send('join', {
      role: 'receiver',
      device,
      capabilities: [...this.capabilities],
    });
    if (sent) this.logger.info('connected; join sent as receiver');
  }

  // -------------------------------------------------------------------------
  // Outbound protocol messages
  // -------------------------------------------------------------------------

  requestQr(): boolean {
    return this.send('qr', { action: 'request' });
  }

  rotateQr(): boolean {
    return this.send('qr', { action: 'rotate' });
  }

  sendAnswer(sdp: { type: 'answer'; sdp: string }): boolean {
    if (this.sessionIdValue === null) {
      this.logger.warn('answer suppressed: not paired');
      return false;
    }
    if (typeof sdp.sdp !== 'string' || sdp.sdp.length === 0) {
      this.logger.warn('answer suppressed: empty SDP');
      return false;
    }
    const sent = this.send('answer', { sdp: { type: 'answer', sdp: sdp.sdp } });
    if (sent) this.setState('negotiating');
    return sent;
  }

  sendIce(candidate: IceCandidatePayload | null): boolean {
    if (this.sessionIdValue === null) {
      this.logger.debug('ice suppressed: not paired');
      return false;
    }
    const payload: Record<string, unknown> = { candidate };
    return this.send('ice', payload);
  }

  /** End the session but keep the socket (server keeps it in `joined`). */
  bye(reason = 'user-stopped'): boolean {
    if (this.sessionIdValue === null) return false;
    const sent = this.send('bye', { reason });
    this.sessionIdValue = null;
    this.peerValue = null;
    this.setState('joined');
    return sent;
  }

  /** Called by the media layer when `connectionState === "connected"`. */
  markStreaming(): void {
    if (this.sessionIdValue === null) return;
    this.setState('streaming');
  }

  private send(type: string, payload: Record<string, unknown>): boolean {
    const socket = this.socket;
    if (!socket || socket.readyState !== SOCKET_OPEN) {
      this.logger.warn(`cannot send "${type}": socket is not open`);
      return false;
    }
    const envelope: Envelope = {
      v: PROTOCOL_VERSION,
      type,
      id: this.nextMessageId(),
      ts: this.now(),
      payload,
    };
    try {
      socket.send(JSON.stringify(envelope));
    } catch (error) {
      this.logger.error(`failed to send "${type}"`, error);
      return false;
    }
    this.logger.debug(`→ ${type}`, { type, id: envelope.id });
    return true;
  }

  private nextMessageId(): string {
    this.messageSequence = (this.messageSequence + 1) % 1_000_000;
    const random = Math.floor(Math.random() * 0xffffff).toString(36);
    return `m-${this.now().toString(36)}-${this.messageSequence.toString(36)}-${random}`;
  }

  // -------------------------------------------------------------------------
  // Inbound frames
  // -------------------------------------------------------------------------

  private handleRawFrame(data: unknown): void {
    let text: string;
    if (typeof data === 'string') {
      text = data;
    } else if (data instanceof ArrayBuffer) {
      text = new TextDecoder().decode(data);
    } else if (ArrayBuffer.isView(data)) {
      text = new TextDecoder().decode(data);
    } else {
      this.logger.warn('ignoring non-text WebSocket frame');
      return;
    }

    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch {
      this.logger.warn('ignoring frame that is not valid JSON');
      return;
    }
    if (!isRecord(parsed)) {
      this.logger.warn('ignoring frame that is not a JSON object');
      return;
    }

    const type = asString(parsed.type);
    const version = asString(parsed.v);
    if (!type) {
      this.logger.warn('ignoring frame without "type"');
      return;
    }
    if (!version) {
      this.logger.warn('ignoring frame without protocol version');
      return;
    }
    const major = Number.parseInt(version.split('.')[0] ?? '', 10);
    if (!Number.isInteger(major) || major !== PROTOCOL_MAJOR) {
      this.logger.error(`server spoke unsupported protocol version "${version}"`);
      this.emit('error', {
        code: 'BAD_VERSION',
        message: `Unsupported protocol version ${version}`,
        retryable: false,
        fatal: true,
      });
      this.expectedClose = true;
      this.socket?.close(1008, 'bad version');
      return;
    }

    const payload = isRecord(parsed.payload) ? parsed.payload : {};
    const envelope: Envelope = {
      v: version,
      type,
      id: asString(parsed.id) ?? '',
      payload,
    };
    const replyTo = asString(parsed.replyTo);
    if (replyTo !== undefined) envelope.replyTo = replyTo;

    this.logger.debug(`← ${type}`, { type, id: envelope.id });

    switch (type) {
      case 'welcome':
        this.handleWelcome(payload);
        break;
      case 'pair-result':
        this.handlePairResult(payload);
        break;
      case 'qr-payload':
        this.handleQrPayload(payload);
        break;
      case 'peer-joined':
        this.handlePeerJoined(payload);
        break;
      case 'peer-left':
        this.handlePeerLeft(payload);
        break;
      case 'create-offer':
        this.handleCreateOffer(payload, parsed.from);
        break;
      case 'answer':
        this.handleAnswer(payload, parsed.from);
        break;
      case 'ice':
        this.handleIce(payload, parsed.from);
        break;
      case 'ping':
        this.handlePing(payload);
        break;
      case 'pong':
        break;
      case 'error':
        this.handleError(payload, replyTo);
        break;
      default:
        this.logger.debug(`ignoring unknown message type "${type}"`);
        break;
    }
  }

  private handleWelcome(payload: Record<string, unknown>): void {
    const roomIdRaw = payload.roomId;
    const roomId: string | null =
      roomIdRaw === null || roomIdRaw === undefined ? null : (asString(roomIdRaw) ?? null);
    if (roomId === null) {
      if (!this.welcomeRetryUsed) {
        this.welcomeRetryUsed = true;
        this.logger.warn('receiver welcome had roomId:null; retrying once');
        this.suppressClose = true;
        this.expectedClose = true;
        const socket = this.socket;
        this.socket = null;
        try {
          socket?.close(1008, 'invalid welcome');
        } catch {
          // Ignore; the retry below opens a fresh socket regardless.
        }
        if (this.retryTimer) clearTimeout(this.retryTimer);
        this.retryTimer = setTimeout(() => {
          this.retryTimer = null;
          if (this.disposed) return;
          this.openSocket();
        }, this.welcomeRetryDelayMs);
        return;
      }
      this.logger.error('server returned no room for receiver after retry');
      this.emit('error', {
        code: 'INTERNAL',
        message: 'Server did not allocate a room for this receiver',
        retryable: false,
        fatal: false,
      });
      this.expectedClose = true;
      this.socket?.close(1008, 'invalid welcome');
      return;
    }

    const peerId = asString(payload.peerId) ?? '';
    if (peerId.length === 0) this.logger.warn('welcome is missing peerId');
    this.peerIdValue = peerId.length > 0 ? peerId : null;
    this.roomIdValue = roomId;
    this.pinValue = asString(payload.pin);
    this.codeValue = asString(payload.code);
    this.qrValue = asString(payload.qr);

    const expiresIn = asNumber(payload.expiresIn);
    const server = isRecord(payload.server) ? payload.server : undefined;
    const welcome: WelcomePayload = {
      peerId,
      roomId,
      expiresIn,
      expiresAt: expiresIn !== undefined ? this.now() + expiresIn * 1000 : undefined,
      rooms: parseRooms(payload.rooms),
      server: server
        ? { name: asString(server.name), version: asString(server.version) }
        : undefined,
    };
    if (this.pinValue !== undefined) welcome.pin = this.pinValue;
    if (this.codeValue !== undefined) welcome.code = this.codeValue;
    if (this.qrValue !== undefined) welcome.qr = this.qrValue;
    this.welcomeValue = welcome;

    this.setState('joined');
    this.logger.info(`joined room ${roomId}`);
    this.emit('welcome', welcome);
  }

  private handlePairResult(payload: Record<string, unknown>): void {
    const ok = payload.ok === true;
    const result: PairResultPayload = { ok };
    const sessionId = asString(payload.sessionId);
    const roomId = asString(payload.roomId);
    const peer = parsePeer(payload.peer);
    const offerDeadlineMs = asNumber(payload.offerDeadlineMs);
    if (sessionId !== undefined) result.sessionId = sessionId;
    if (roomId !== undefined) result.roomId = roomId;
    if (peer !== undefined) result.peer = peer;
    if (offerDeadlineMs !== undefined) result.offerDeadlineMs = offerDeadlineMs;
    const reason = asString(payload.reason);
    const attemptsRemaining = asNumber(payload.attemptsRemaining);
    const retryAfterMs = asNumber(payload.retryAfterMs);
    if (reason !== undefined) result.reason = reason;
    if (attemptsRemaining !== undefined) result.attemptsRemaining = attemptsRemaining;
    if (retryAfterMs !== undefined) result.retryAfterMs = retryAfterMs;

    if (ok) {
      this.sessionIdValue = sessionId ?? null;
      this.peerValue = peer ?? null;
      if (this.roomIdValue === null && roomId !== undefined) this.roomIdValue = roomId;
      this.setState('paired');
      this.logger.info(`paired with ${peer?.device.name ?? 'peer'}`);
    } else {
      this.logger.warn(`pairing rejected (${reason ?? 'unknown'})`);
    }
    this.emit('pair-result', result);
  }

  private handleQrPayload(payload: Record<string, unknown>): void {
    const uri = asString(payload.uri);
    if (!uri) {
      this.logger.warn('ignoring qr-payload without "uri"');
      return;
    }
    const result: QrPayload = { uri };
    const roomId = asString(payload.roomId);
    const code = asString(payload.code);
    const pin = asString(payload.pin);
    const expiresAt = asNumber(payload.expiresAt);
    if (roomId !== undefined) {
      result.roomId = roomId;
      this.roomIdValue = roomId;
    }
    if (code !== undefined) {
      result.code = code;
      this.codeValue = code;
    }
    if (pin !== undefined) {
      result.pin = pin;
      this.pinValue = pin;
    }
    if (expiresAt !== undefined) result.expiresAt = expiresAt;
    this.qrValue = uri;
    this.emit('qr-payload', result);
  }

  private handlePeerJoined(payload: Record<string, unknown>): void {
    const peer = parsePeer(payload.peer);
    if (!peer) {
      this.logger.warn('ignoring peer-joined without a valid peer');
      return;
    }
    const sessionId = asString(payload.sessionId);
    this.peerValue = peer;
    if (this.currentState === 'joined') this.setState('paired');
    const event: { peer: PeerRef; sessionId?: string } = { peer };
    if (sessionId !== undefined) event.sessionId = sessionId;
    this.logger.info(`peer joined: ${peer.device.name ?? 'sender'}`);
    this.emit('peer-joined', event);
  }

  private handlePeerLeft(payload: Record<string, unknown>): void {
    const reason = asString(payload.reason) ?? 'disconnect';
    const sessionId = asString(payload.sessionId);
    const roomDestroyed = reason === 'bye' || reason === 'room-closed' || reason === 'replaced';
    this.sessionIdValue = null;
    this.peerValue = null;
    if (this.currentState !== 'closed') this.setState('joined');
    const event: PeerLeftPayload = { reason, roomDestroyed };
    if (sessionId !== undefined) event.sessionId = sessionId;
    this.logger.info(`peer left (${reason})`);
    this.emit('peer-left', event);
  }

  private handleCreateOffer(payload: Record<string, unknown>, rawFrom: unknown): void {
    const sdp = parseSdp(payload.sdp, 'offer');
    if (!sdp) {
      this.logger.warn('ignoring create-offer with invalid SDP');
      return;
    }
    const event: OfferPayload = { sdp };
    const media = parseMedia(payload.media);
    const from = parsePeer(rawFrom);
    if (media) event.media = media;
    if (from) event.from = from;
    if (this.sessionIdValue !== null) this.setState('negotiating');
    this.emit('offer', event);
  }

  private handleAnswer(payload: Record<string, unknown>, rawFrom: unknown): void {
    const sdp = parseSdp(payload.sdp, 'answer');
    if (!sdp) {
      this.logger.warn('ignoring answer with invalid SDP');
      return;
    }
    const event: AnswerPayload = { sdp };
    const from = parsePeer(rawFrom);
    if (from) event.from = from;
    this.emit('answer', event);
  }

  private handleIce(payload: Record<string, unknown>, rawFrom: unknown): void {
    if (!Object.prototype.hasOwnProperty.call(payload, 'candidate')) {
      this.logger.warn('ignoring ice without "candidate"');
      return;
    }
    const candidate = parseCandidate(payload.candidate);
    if (!candidate.ok) {
      this.logger.warn('ignoring malformed ice candidate');
      return;
    }
    const event: IcePayload = { candidate: candidate.value };
    const from = parsePeer(rawFrom);
    if (from) event.from = from;
    this.emit('ice', event);
  }

  private handlePing(payload: Record<string, unknown>): void {
    const pong: Record<string, unknown> = {};
    if (Object.prototype.hasOwnProperty.call(payload, 't')) pong.t = payload.t;
    this.send('pong', pong);
  }

  private handleError(payload: Record<string, unknown>, replyTo: string | undefined): void {
    const code = asString(payload.code) ?? 'INTERNAL';
    const message = asString(payload.message);
    const retryable = payload.retryable === true;
    const fatal = code === 'BAD_VERSION' || code === 'TOO_LARGE';
    const details = isRecord(payload.details) ? payload.details : undefined;
    const event: SignalingErrorPayload = { code, retryable, fatal };
    if (message !== undefined) event.message = message;
    if (replyTo !== undefined) event.replyTo = replyTo;
    if (details !== undefined) event.details = details;
    this.logger.warn(`server error ${code}`, { code, replyTo });
    this.emit('error', event);
    if (fatal) {
      this.expectedClose = true;
      this.setState('closed');
      this.socket?.close(1008, code.toLowerCase());
    }
  }
}
