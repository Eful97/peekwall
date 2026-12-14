/**
 * WebSocket hub implementing the SmartMirror signaling contract v0.1.
 *
 * Responsibilities: presence (rooms), pairing (PIN/QR), and opaque SDP/ICE
 * relay. The server never parses media, never logs secrets, and keeps all state
 * in memory.
 */
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { isLoopback, lanAddress } from './net.js';
import { createServer, type IncomingMessage, type Server as HttpServer, type ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import { WebSocket, WebSocketServer, type RawData } from 'ws';
import {
  HEARTBEAT_INTERVAL_MS,
  HEARTBEAT_TIMEOUT_MS,
  JOIN_TIMEOUT_MS,
  MAX_MESSAGE_BYTES,
  OFFER_DEADLINE_MS,
  PIN_LOCKOUT_MS,
  PIN_MAX_ATTEMPTS,
  PIN_WINDOW_MS,
  RATE_LIMIT_PER_SECOND,
  RECONNECT_GRACE_MS,
  ROOM_TTL_IDLE_MS,
  ROOM_TTL_UNPAIRED_MS,
  SERVER_NAME,
  SERVER_VERSION,
  SIGNALING_PATH,
  SIGNALING_PORT,
  SUBPROTOCOL,
  buildQrUri,
  isClientMessageType,
  makeError,
  makeMessage,
  parseEnvelope,
  toPeerRef,
  validateBye,
  validateIce,
  validateJoin,
  validatePairPin,
  validateQr,
  validateSdpEnvelope,
  type Device,
  type Envelope,
  type ErrorCode,
  type PairMethod,
  type PeerIdentity,
  type Role,
} from './protocol.js';
import {
  Room,
  RoomStore,
  generatePeerId,
  generateSessionId,
  type PinAttemptPolicy,
} from './rooms.js';

export interface Logger {
  info(message: string, meta?: unknown): void;
  warn(message: string, meta?: unknown): void;
  error(message: string, meta?: unknown): void;
  debug(message: string, meta?: unknown): void;
}

export const SILENT_LOGGER: Logger = {
  info: () => undefined,
  warn: () => undefined,
  error: () => undefined,
  debug: () => undefined,
};

const DEFAULT_LOGGER: Logger = {
  info: (message) => console.log(`[smartmirror] ${message}`),
  warn: (message) => console.warn(`[smartmirror] ${message}`),
  error: (message) => console.error(`[smartmirror] ${message}`),
  debug: () => undefined,
};

type PeerLeftReason = 'bye' | 'disconnect' | 'timeout' | 'room-closed' | 'replaced';

interface Session {
  peerId: string;
  role: Role | null;
  device: Device | null;
  capabilities: string[];
  ws: WebSocket;
  remoteAddress: string;
  localAddress: string;
  joined: boolean;
  roomId: string | null;
  sessionId: string | null;
  lastSeen: number;
  tokens: number;
  tokensUpdatedAt: number;
  joinTimer: NodeJS.Timeout | null;
  lastRateLimitNotice: number;
  closeReason: PeerLeftReason | null;
}

export interface SignalingServerOptions {
  /** web-receiver directory to serve on the same port; unset disables it. */
  webRoot?: string;
  port?: number;
  host?: string;
  path?: string;
  joinTimeoutMs?: number;
  heartbeatIntervalMs?: number;
  heartbeatTimeoutMs?: number;
  roomTtlUnpairedMs?: number;
  roomTtlIdleMs?: number;
  pinWindowMs?: number;
  pinMaxAttempts?: number;
  pinLockoutMs?: number;
  offerDeadlineMs?: number;
  reconnectGraceMs?: number;
  maxMessageBytes?: number;
  rateLimitPerSecond?: number;
  serverName?: string;
  serverVersion?: string;
  logger?: Logger;
  clock?: () => number;
}

interface ResolvedConfig {
  webRoot: string;
  port: number;
  host: string;
  path: string;
  joinTimeoutMs: number;
  heartbeatIntervalMs: number;
  heartbeatTimeoutMs: number;
  roomTtlUnpairedMs: number;
  roomTtlIdleMs: number;
  pinPolicy: PinAttemptPolicy;
  offerDeadlineMs: number;
  reconnectGraceMs: number;
  maxMessageBytes: number;
  rateLimitPerSecond: number;
  serverName: string;
  serverVersion: string;
}

function resolveConfig(options: SignalingServerOptions): ResolvedConfig {
  return {
    port: options.port ?? SIGNALING_PORT,
    host: options.host ?? '0.0.0.0',
    path: options.path ?? SIGNALING_PATH,
    joinTimeoutMs: options.joinTimeoutMs ?? JOIN_TIMEOUT_MS,
    heartbeatIntervalMs: options.heartbeatIntervalMs ?? HEARTBEAT_INTERVAL_MS,
    heartbeatTimeoutMs: options.heartbeatTimeoutMs ?? HEARTBEAT_TIMEOUT_MS,
    roomTtlUnpairedMs: options.roomTtlUnpairedMs ?? ROOM_TTL_UNPAIRED_MS,
    roomTtlIdleMs: options.roomTtlIdleMs ?? ROOM_TTL_IDLE_MS,
    pinPolicy: {
      windowMs: options.pinWindowMs ?? PIN_WINDOW_MS,
      maxAttempts: options.pinMaxAttempts ?? PIN_MAX_ATTEMPTS,
      lockoutMs: options.pinLockoutMs ?? PIN_LOCKOUT_MS,
    },
    offerDeadlineMs: options.offerDeadlineMs ?? OFFER_DEADLINE_MS,
    reconnectGraceMs: options.reconnectGraceMs ?? RECONNECT_GRACE_MS,
    maxMessageBytes: options.maxMessageBytes ?? MAX_MESSAGE_BYTES,
    rateLimitPerSecond: options.rateLimitPerSecond ?? RATE_LIMIT_PER_SECOND,
    serverName: options.serverName ?? SERVER_NAME,
    serverVersion: options.serverVersion ?? SERVER_VERSION,
    webRoot: options.webRoot ?? '',
  };
}

/** Fixed allow-list: no path from the request ever reaches the filesystem. */
const WEB_FILES = new Map<string, [string, string]>([
  ['/', ['index.html', 'text/html; charset=utf-8']],
  ['/index.html', ['index.html', 'text/html; charset=utf-8']],
  ['/styles.css', ['styles.css', 'text/css; charset=utf-8']],
  ['/dist/app.js', ['dist/app.js', 'text/javascript; charset=utf-8']],
]);

function normalizeAddress(address: string | undefined): string {
  if (!address) return '127.0.0.1';
  return address.startsWith('::ffff:') ? address.slice('::ffff:'.length) : address;
}

export class SignalingServer {
  private readonly config: ResolvedConfig;
  private readonly logger: Logger;
  private readonly clock: () => number;
  private readonly rooms = new RoomStore();
  private readonly sessionsByPeer = new Map<string, Session>();
  private readonly expiryTimers = new Map<string, NodeJS.Timeout>();
  private readonly offerTimers = new Map<string, NodeJS.Timeout>();
  private readonly httpServer: HttpServer;
  private readonly wss: WebSocketServer;
  private heartbeatTimer: NodeJS.Timeout | null = null;
  private closed = false;
  private startedAt = 0;

  constructor(options: SignalingServerOptions = {}) {
    this.config = resolveConfig(options);
    this.logger = options.logger ?? DEFAULT_LOGGER;
    this.clock = options.clock ?? Date.now;

    this.httpServer = createServer((request, response) => this.handleHttp(request, response));
    this.wss = new WebSocketServer({
      server: this.httpServer,
      path: this.config.path,
      maxPayload: this.config.maxMessageBytes,
      handleProtocols: (protocols) => {
        if (protocols.has(SUBPROTOCOL)) return SUBPROTOCOL;
        const first = protocols.values().next();
        // Accept with the client's protocol; the connection handler rejects it
        // with error BAD_VERSION + close 1008 so clients see the contract code.
        return first.done ? false : first.value;
      },
    });

    this.wss.on('connection', (ws, request) => this.handleConnection(ws, request));
    this.wss.on('error', (error) => this.logger.error(`websocket server error: ${error.message}`));
  }

  get port(): number {
    const address = this.httpServer.address();
    return typeof address === 'object' && address !== null ? (address as AddressInfo).port : this.config.port;
  }

  get url(): string {
    const host = this.config.host === '0.0.0.0' ? '127.0.0.1' : this.config.host;
    return `ws://${host}:${this.port}${this.config.path}`;
  }

  get roomCount(): number {
    return this.rooms.size;
  }

  async listen(): Promise<void> {
    await new Promise<void>((resolve, reject) => {
      const onError = (error: Error): void => {
        this.httpServer.off('listening', onListening);
        reject(error);
      };
      const onListening = (): void => {
        this.httpServer.off('error', onError);
        resolve();
      };
      this.httpServer.once('error', onError);
      this.httpServer.once('listening', onListening);
      this.httpServer.listen(this.config.port, this.config.host);
    });

    this.startedAt = this.clock();
    this.startHeartbeat();
  }

  async close(): Promise<void> {
    if (this.closed) return;
    this.closed = true;

    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
    for (const timer of this.expiryTimers.values()) clearTimeout(timer);
    for (const timer of this.offerTimers.values()) clearTimeout(timer);
    this.expiryTimers.clear();
    this.offerTimers.clear();

    for (const client of this.wss.clients) client.terminate();
    await new Promise<void>((resolve) => this.wss.close(() => resolve()));
    await new Promise<void>((resolve) => {
      this.httpServer.close(() => resolve());
    });
  }

  // -------------------------------------------------------------------------
  // HTTP
  // -------------------------------------------------------------------------

  private handleHttp(request: IncomingMessage, response: ServerResponse): void {
    const path = (request.url ?? '/').split('?')[0];
    const file = this.config.webRoot && request.method === 'GET' ? WEB_FILES.get(path ?? '/') : undefined;
    if (file) {
      const [name, type] = file;
      readFile(join(this.config.webRoot, name)).then(
        (body) => {
          response.writeHead(200, { 'content-type': type, 'cache-control': 'no-store' });
          response.end(body);
        },
        () => {
          response.writeHead(404);
          response.end('Receiver not built: run "npm run build" in web-receiver');
        },
      );
      return;
    }
    if (request.method === 'GET' && (path === '/health' || path === '/')) {
      const body = JSON.stringify({
        status: 'ok',
        name: this.config.serverName,
        version: this.config.serverVersion,
        protocol: '0.1',
        subprotocol: SUBPROTOCOL,
        rooms: this.rooms.size,
        uptimeMs: this.clock() - this.startedAt,
      });
      response.writeHead(200, { 'content-type': 'application/json', 'cache-control': 'no-store' });
      response.end(body);
      return;
    }
    response.writeHead(404, { 'content-type': 'application/json' });
    response.end(JSON.stringify({ error: 'not found' }));
  }

  // -------------------------------------------------------------------------
  // Connection lifecycle
  // -------------------------------------------------------------------------

  private handleConnection(ws: WebSocket, request: IncomingMessage): void {
    if (ws.protocol !== SUBPROTOCOL) {
      this.sendToSocket(ws, makeError('BAD_VERSION', { message: `Missing subprotocol ${SUBPROTOCOL}` }));
      ws.close(1008, 'subprotocol required');
      return;
    }

    const now = this.clock();
    const peerId = generatePeerId();
    const session: Session = {
      peerId,
      role: null,
      device: null,
      capabilities: [],
      ws,
      remoteAddress: normalizeAddress(request.socket.remoteAddress),
      localAddress: normalizeAddress(request.socket.localAddress),
      joined: false,
      roomId: null,
      sessionId: null,
      lastSeen: now,
      tokens: this.config.rateLimitPerSecond,
      tokensUpdatedAt: now,
      joinTimer: null,
      lastRateLimitNotice: 0,
      closeReason: null,
    };
    this.sessionsByPeer.set(peerId, session);
    this.logger.debug(`connection ${peerId} from ${session.remoteAddress}`);

    session.joinTimer = setTimeout(() => {
      if (session.joined) return;
      this.sendToSocket(session.ws, makeError('BAD_MESSAGE', { message: 'join timeout' }));
      session.closeReason = 'disconnect';
      session.ws.close(1008, 'join timeout');
    }, this.config.joinTimeoutMs);
    session.joinTimer.unref();

    ws.on('message', (data, isBinary) => this.handleRawMessage(session, data, isBinary));
    ws.on('close', () => this.handleClose(session));
    ws.on('error', (error) => {
      this.logger.warn(`socket error for ${peerId}: ${error.message}`);
      if (error.message.includes('Max payload')) {
        this.sendToSocket(ws, makeError('TOO_LARGE'));
        ws.close(1008, 'message too large');
      }
    });
  }

  private handleClose(session: Session): void {
    if (!this.sessionsByPeer.has(session.peerId)) return;
    if (session.joinTimer) {
      clearTimeout(session.joinTimer);
      session.joinTimer = null;
    }
    this.sessionsByPeer.delete(session.peerId);

    const room = session.roomId ? this.rooms.get(session.roomId) : undefined;
    if (!room) {
      this.logger.debug(`connection ${session.peerId} closed`);
      return;
    }

    const reason: PeerLeftReason = session.closeReason ?? 'disconnect';

    if (session.role === 'receiver') {
      const sessionId = room.sessionId;
      const other = room.sender ? this.sessionsByPeer.get(room.sender.peerId) : undefined;
      if (other) this.notifyPeerLeft(other, sessionId, reason);
      this.disposeRoom(room);
      this.logger.debug(`room ${room.id} closed (receiver ${session.peerId} left: ${reason})`);
      return;
    }

    // Sender left. Keep the receiver's room alive for RECONNECT_GRACE.
    const wasPaired = room.paired;
    const sessionId = room.sessionId;
    room.sender = null;
    room.sessionId = null;
    room.state = 'open';
    session.roomId = null;
    session.sessionId = null;
    this.clearOfferTimer(room.id);

    if (!wasPaired) return;

    const receiver = this.sessionsByPeer.get(room.receiver.peerId);
    if (receiver) this.notifyPeerLeft(receiver, sessionId, reason);

    const now = this.clock();
    room.touch(now);
    room.expiresAt = now + this.config.reconnectGraceMs;
    this.scheduleExpiry(room, this.config.reconnectGraceMs);
    this.logger.debug(`sender ${session.peerId} left room ${room.id} (${reason}); grace started`);
  }

  // -------------------------------------------------------------------------
  // Frame handling
  // -------------------------------------------------------------------------

  private handleRawMessage(session: Session, data: RawData, isBinary: boolean): void {
    if (this.closed) return;

    if (isBinary) {
      this.sendToSocket(session.ws, makeError('BAD_MESSAGE', { message: 'Binary frames are not allowed' }));
      session.ws.close(1002, 'binary frame');
      return;
    }

    const now = this.clock();
    if (!this.consumeRateLimit(session, now)) return;

    session.lastSeen = now;

    const raw = Buffer.isBuffer(data)
      ? data.toString('utf8')
      : Array.isArray(data)
        ? Buffer.concat(data).toString('utf8')
        : Buffer.from(data).toString('utf8');

    const parsed = parseEnvelope(raw);
    if (!parsed.ok) {
      this.sendToSocket(session.ws, makeError(parsed.code, { message: parsed.message }));
      if (parsed.closeCode) session.ws.close(parsed.closeCode, parsed.code.toLowerCase());
      return;
    }

    const envelope = parsed.envelope;
    if (!isClientMessageType(envelope.type)) {
      this.sendError(session, 'UNKNOWN_TYPE', envelope.id, `Unsupported message type "${envelope.type}"`);
      return;
    }

    if (!session.joined && envelope.type !== 'join') {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, 'join must be the first message');
      return;
    }
    if (session.joined && envelope.type === 'join') {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, 'This socket already joined');
      return;
    }

    // Any traffic from a paired socket proves the session is alive: reset the
    // idle TTL. (The server cannot observe media, so signaling/heartbeat
    // messages are its only liveness signal.)
    if (session.roomId) {
      const activeRoom = this.rooms.get(session.roomId);
      if (activeRoom?.paired) this.refreshIdle(activeRoom);
    }

    try {
      switch (envelope.type) {
        case 'join':
          this.handleJoin(session, envelope);
          break;
        case 'pair-pin':
          this.handlePairPin(session, envelope);
          break;
        case 'qr':
          this.handleQr(session, envelope);
          break;
        case 'create-offer':
          this.handleCreateOffer(session, envelope);
          break;
        case 'answer':
          this.handleAnswer(session, envelope);
          break;
        case 'ice':
          this.handleIce(session, envelope);
          break;
        case 'bye':
          this.handleBye(session, envelope);
          break;
        case 'leave':
          this.handleLeave(session);
          break;
        case 'ping':
          this.handlePing(session, envelope);
          break;
        case 'pong':
          break;
      }
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      this.logger.error(`internal error handling ${envelope.type}: ${message}`);
      this.sendError(session, 'INTERNAL', envelope.id);
    }
  }

  private consumeRateLimit(session: Session, now: number): boolean {
    const elapsedSeconds = Math.max(0, now - session.tokensUpdatedAt) / 1000;
    const rate = this.config.rateLimitPerSecond;
    session.tokens = Math.min(rate, session.tokens + elapsedSeconds * rate);
    session.tokensUpdatedAt = now;

    if (session.tokens >= 1) {
      session.tokens -= 1;
      return true;
    }

    if (now - session.lastRateLimitNotice > 1000) {
      session.lastRateLimitNotice = now;
      this.sendError(session, 'RATE_LIMITED', null, undefined, { retryAfterMs: 1000 });
    }
    return false;
  }

  // -------------------------------------------------------------------------
  // join / welcome
  // -------------------------------------------------------------------------

  private handleJoin(session: Session, envelope: Envelope): void {
    const validation = validateJoin(envelope.payload);
    if (!validation.ok) {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, validation.message);
      return;
    }

    const { role, device, capabilities } = validation.value;
    session.role = role;
    session.device = device;
    session.capabilities = capabilities;
    session.joined = true;
    if (session.joinTimer) {
      clearTimeout(session.joinTimer);
      session.joinTimer = null;
    }

    if (role === 'receiver') {
      const now = this.clock();
      const room = this.rooms.createRoom({ peerId: session.peerId, role, device }, now);
      room.expiresAt = now + this.config.roomTtlUnpairedMs;
      session.roomId = room.id;
      this.scheduleExpiry(room, this.config.roomTtlUnpairedMs);

      this.send(
        session,
        makeMessage(
          'welcome',
          {
            peerId: session.peerId,
            roomId: room.id,
            pin: room.pin,
            code: room.code,
            qr: this.buildQr(room, session),
            expiresIn: Math.ceil(this.config.roomTtlUnpairedMs / 1000),
            server: { name: this.config.serverName, version: this.config.serverVersion },
          },
          { replyTo: envelope.id },
        ),
      );
      this.logger.info(`receiver ${session.peerId} created room ${room.id}`);
      return;
    }

    const rooms = this.rooms.list().map((room) => ({
      roomId: room.id,
      name: room.receiver.device.name,
      platform: room.receiver.device.platform,
      busy: room.state !== 'open',
      pairing: ['qr', 'pin'],
    }));

    this.send(
      session,
      makeMessage(
        'welcome',
        {
          peerId: session.peerId,
          roomId: null,
          rooms,
          expiresIn: Math.ceil(this.config.roomTtlUnpairedMs / 1000),
          server: { name: this.config.serverName, version: this.config.serverVersion },
        },
        { replyTo: envelope.id },
      ),
    );
    this.logger.info(`sender ${session.peerId} joined hub (${rooms.length} room(s) visible)`);
  }

  // -------------------------------------------------------------------------
  // pair-pin / pair-result
  // -------------------------------------------------------------------------

  private handlePairPin(session: Session, envelope: Envelope): void {
    if (session.role !== 'sender') {
      this.sendError(session, 'ROLE_CONFLICT', envelope.id, 'Only a sender may pair');
      return;
    }

    const validation = validatePairPin(envelope.payload);
    if (!validation.ok) {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, validation.message);
      return;
    }
    const request = validation.value;
    const now = this.clock();
    const room = this.rooms.get(request.roomId);

    if (!room) {
      this.sendPairFailure(session, envelope.id, 'ROOM_NOT_FOUND');
      return;
    }
    if (room.paired) {
      this.sendPairFailure(session, envelope.id, 'ALREADY_PAIRED');
      return;
    }
    if (room.sender && room.sender.peerId !== session.peerId) {
      this.sendPairFailure(session, envelope.id, 'ROOM_BUSY');
      return;
    }
    if (session.roomId && session.roomId !== room.id) {
      this.sendPairFailure(session, envelope.id, 'ROOM_BUSY');
      return;
    }
    if (room.isLocked(now)) {
      this.sendPairFailure(session, envelope.id, 'PIN_LOCKED', {
        attemptsRemaining: 0,
        retryAfterMs: room.lockoutRemainingMs(now),
      });
      return;
    }

    const expected = request.method === 'pin' ? room.pin : room.code;
    const supplied = request.method === 'pin' ? (request.pin ?? '') : (request.code ?? '');
    const matched = supplied === expected;

    if (!matched) {
      this.registerPairFailure(room, session, envelope.id, request.method, now);
      return;
    }

    room.clearPinFailures();
    const identity = this.identity(session);
    room.sender = { peerId: session.peerId, role: 'sender', device: identity.device };
    room.state = 'paired';
    room.sessionId = generateSessionId();
    room.touch(now);
    room.expiresAt = now + this.config.roomTtlIdleMs;
    session.roomId = room.id;
    session.sessionId = room.sessionId;

    const receiverSession = this.sessionsByPeer.get(room.receiver.peerId);
    if (!receiverSession) {
      this.sendPairFailure(session, envelope.id, 'ROOM_NOT_FOUND');
      room.sender = null;
      room.sessionId = null;
      room.state = 'open';
      session.roomId = null;
      return;
    }

    this.scheduleExpiry(room, this.config.roomTtlIdleMs);

    this.send(
      session,
      makeMessage(
        'pair-result',
        {
          ok: true,
          sessionId: room.sessionId,
          roomId: room.id,
          peer: toPeerRef(room.receiver),
          offerDeadlineMs: this.config.offerDeadlineMs,
        },
        { replyTo: envelope.id },
      ),
    );
    this.send(
      receiverSession,
      makeMessage('pair-result', {
        ok: true,
        sessionId: room.sessionId,
        roomId: room.id,
        peer: toPeerRef(room.sender),
        offerDeadlineMs: this.config.offerDeadlineMs,
      }),
    );
    this.send(
      receiverSession,
      makeMessage('peer-joined', {
        sessionId: room.sessionId,
        peer: toPeerRef(room.sender),
      }),
    );

    this.armOfferDeadline(room);
    this.logger.info(`room ${room.id} paired (${request.method})`);
  }

  private registerPairFailure(
    room: Room,
    session: Session,
    replyTo: string,
    method: PairMethod,
    now: number,
  ): void {
    const result = room.recordPinFailure(now, this.config.pinPolicy);
    if (!result.locked) {
      this.sendPairFailure(session, replyTo, method === 'pin' ? 'BAD_PIN' : 'BAD_CODE', {
        attemptsRemaining: result.attemptsRemaining,
        retryAfterMs: 0,
      });
      return;
    }

    const receiver = this.sessionsByPeer.get(room.receiver.peerId);
    if (receiver) {
      // Secrets rotated: push the fresh QR/PIN to the receiver immediately.
      this.sendQrPayload(room, receiver, undefined);
    }
    this.sendPairFailure(session, replyTo, 'PIN_LOCKED', {
      attemptsRemaining: 0,
      retryAfterMs: result.retryAfterMs,
    });
    // §9.2 also shows the lockout as an `error` envelope with retryAfterMs.
    this.sendError(session, 'PIN_LOCKED', replyTo, undefined, {
      retryAfterMs: result.retryAfterMs,
    });
    this.logger.warn(`room ${room.id} locked after ${this.config.pinPolicy.maxAttempts} failed attempts`);
  }

  private sendPairFailure(
    session: Session,
    replyTo: string,
    reason: ErrorCode,
    details: { attemptsRemaining?: number; retryAfterMs?: number } = {},
  ): void {
    const payload: Record<string, unknown> = { ok: false, reason };
    if (details.attemptsRemaining !== undefined) payload.attemptsRemaining = details.attemptsRemaining;
    if (details.retryAfterMs !== undefined) payload.retryAfterMs = details.retryAfterMs;
    this.send(session, makeMessage('pair-result', payload, { replyTo }));
  }

  // -------------------------------------------------------------------------
  // qr / qr-payload
  // -------------------------------------------------------------------------

  private handleQr(session: Session, envelope: Envelope): void {
    if (session.role !== 'receiver') {
      this.sendError(session, 'ROLE_CONFLICT', envelope.id, 'Only a receiver may request a QR payload');
      return;
    }
    const validation = validateQr(envelope.payload);
    if (!validation.ok) {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, validation.message);
      return;
    }

    const room = session.roomId ? this.rooms.get(session.roomId) : undefined;
    if (!room) {
      this.sendError(session, 'ROOM_NOT_FOUND', envelope.id);
      return;
    }
    if (room.paired) {
      this.sendError(session, 'ALREADY_PAIRED', envelope.id);
      return;
    }

    if (validation.value === 'rotate') {
      room.rotateSecrets();
      this.logger.info(`room ${room.id} rotated pairing secrets`);
    }

    this.sendQrPayload(room, session, envelope.id);
  }

  private sendQrPayload(room: Room, session: Session, replyTo: string | undefined): void {
    this.send(
      session,
      makeMessage(
        'qr-payload',
        {
          uri: this.buildQr(room, session),
          roomId: room.id,
          code: room.code,
          pin: room.pin,
          expiresAt: room.expiresAt,
        },
        { replyTo },
      ),
    );
  }

  private buildQr(room: Room, receiverSession: Session): string {
    return buildQrUri({
      // The QR points senders at the signaling server, so advertise the local
      // address of the interface the receiver reached. The receiver's own
      // address is only correct when the server runs on the receiver device.
      // Receiver opened via localhost → the phone needs the LAN address instead.
      ip: isLoopback(receiverSession.localAddress) && !isLoopback(this.config.host)
        ? (lanAddress() ?? receiverSession.localAddress)
        : receiverSession.localAddress,
      port: this.port,
      roomId: room.id,
      code: room.code,
      name: room.receiver.device.name,
    });
  }

  // -------------------------------------------------------------------------
  // SDP / ICE relay
  // -------------------------------------------------------------------------

  private handleCreateOffer(session: Session, envelope: Envelope): void {
    if (session.role !== 'sender') {
      this.sendError(session, 'ROLE_CONFLICT', envelope.id, 'Only the sender creates an offer');
      return;
    }
    const paired = this.resolvePaired(session);
    if (!paired) {
      this.sendError(session, 'NOT_PAIRED', envelope.id);
      return;
    }
    const validation = validateSdpEnvelope(envelope.payload, 'offer');
    if (!validation.ok) {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, validation.message);
      return;
    }

    const { room, other } = paired;
    if (!other) {
      this.sendError(session, 'PEER_GONE', envelope.id);
      return;
    }

    room.state = 'streaming';
    this.clearOfferTimer(room.id);
    this.refreshIdle(room);
    this.send(other, makeMessage('create-offer', validation.value, { from: toPeerRef(this.identity(session)) }));
  }

  private handleAnswer(session: Session, envelope: Envelope): void {
    if (session.role !== 'receiver') {
      this.sendError(session, 'ROLE_CONFLICT', envelope.id, 'Only the receiver answers an offer');
      return;
    }
    const paired = this.resolvePaired(session);
    if (!paired) {
      this.sendError(session, 'NOT_PAIRED', envelope.id);
      return;
    }
    const validation = validateSdpEnvelope(envelope.payload, 'answer');
    if (!validation.ok) {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, validation.message);
      return;
    }

    const { room, other } = paired;
    if (!other) {
      this.sendError(session, 'PEER_GONE', envelope.id);
      return;
    }

    room.state = 'streaming';
    this.refreshIdle(room);
    this.send(other, makeMessage('answer', validation.value, { from: toPeerRef(this.identity(session)) }));
  }

  private handleIce(session: Session, envelope: Envelope): void {
    const paired = this.resolvePaired(session);
    if (!paired) {
      this.sendError(session, 'NOT_PAIRED', envelope.id);
      return;
    }
    const validation = validateIce(envelope.payload);
    if (!validation.ok) {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, validation.message);
      return;
    }

    const { room, other } = paired;
    if (!other) {
      this.sendError(session, 'PEER_GONE', envelope.id);
      return;
    }

    this.refreshIdle(room);
    this.send(other, makeMessage('ice', validation.value, { from: toPeerRef(this.identity(session)) }));
  }

  private identity(session: Session): PeerIdentity {
    if (!session.role || !session.device) {
      throw new Error(`session ${session.peerId} has not joined yet`);
    }
    return { peerId: session.peerId, role: session.role, device: session.device };
  }

  private resolvePaired(session: Session): { room: Room; other: Session | undefined } | null {
    if (!session.roomId) return null;
    const room = this.rooms.get(session.roomId);
    if (!room || !room.paired) return null;
    if (room.receiver.peerId !== session.peerId && room.sender?.peerId !== session.peerId) return null;

    const otherRef = room.receiver.peerId === session.peerId ? room.sender : room.receiver;
    const other = otherRef ? this.sessionsByPeer.get(otherRef.peerId) : undefined;
    return { room, other };
  }

  // -------------------------------------------------------------------------
  // bye / leave / ping
  // -------------------------------------------------------------------------

  private handleBye(session: Session, envelope: Envelope): void {
    const validation = validateBye(envelope.payload);
    if (!validation.ok) {
      this.sendError(session, 'BAD_MESSAGE', envelope.id, validation.message);
      return;
    }
    if (!session.roomId) {
      this.sendError(session, 'NOT_PAIRED', envelope.id);
      return;
    }
    this.endSession(session, 'bye');
  }

  private handleLeave(session: Session): void {
    this.endSession(session, 'bye');
    session.ws.close(1000, 'leave');
  }

  private handlePing(session: Session, envelope: Envelope): void {
    const payload: Record<string, unknown> = {};
    if (envelope.payload.t !== undefined) payload.t = envelope.payload.t;
    this.send(session, makeMessage('pong', payload, { replyTo: envelope.id }));
  }

  /** Notify the peer, destroy the room, and keep both sockets alive (joined). */
  private endSession(session: Session, reason: PeerLeftReason): void {
    if (!session.roomId) return;
    const room = this.rooms.get(session.roomId);
    if (!room) {
      session.roomId = null;
      session.sessionId = null;
      return;
    }

    const sessionId = room.sessionId;
    const otherRef = room.receiver.peerId === session.peerId ? room.sender : room.receiver;
    const other = otherRef ? this.sessionsByPeer.get(otherRef.peerId) : undefined;
    if (other && other.peerId !== session.peerId) {
      this.notifyPeerLeft(other, sessionId, reason);
    }
    this.disposeRoom(room);
  }

  private notifyPeerLeft(session: Session, sessionId: string | null, reason: PeerLeftReason): void {
    const payload: Record<string, unknown> = { reason };
    if (sessionId) payload.sessionId = sessionId;
    this.send(session, makeMessage('peer-left', payload));
  }

  // -------------------------------------------------------------------------
  // Room timers
  // -------------------------------------------------------------------------

  private scheduleExpiry(room: Room, delayMs: number): void {
    this.clearExpiryTimer(room.id);
    const timer = setTimeout(() => {
      this.expiryTimers.delete(room.id);
      if (this.rooms.get(room.id) !== room) return;
      const now = this.clock();
      room.expiresAt = now;
      if (room.paired) {
        this.closeRoom(room, 'room-closed');
      } else {
        this.expireUnpairedRoom(room);
      }
    }, Math.max(0, delayMs));
    timer.unref();
    this.expiryTimers.set(room.id, timer);
  }

  private refreshIdle(room: Room): void {
    if (!room.paired) return;
    const now = this.clock();
    room.touch(now);
    room.expiresAt = now + this.config.roomTtlIdleMs;
    this.scheduleExpiry(room, this.config.roomTtlIdleMs);
  }

  private armOfferDeadline(room: Room): void {
    this.clearOfferTimer(room.id);
    const sessionId = room.sessionId;
    const timer = setTimeout(() => {
      this.offerTimers.delete(room.id);
      if (this.rooms.get(room.id) !== room) return;
      if (!room.paired || room.sessionId !== sessionId) return;

      const senderRef = room.sender;
      const receiverRef = room.receiver;
      const expiredSessionId = room.sessionId;
      room.sender = null;
      room.sessionId = null;
      room.state = 'open';
      room.touch(this.clock());
      room.expiresAt = this.clock() + this.config.reconnectGraceMs;
      this.scheduleExpiry(room, this.config.reconnectGraceMs);

      if (senderRef) {
        const sender = this.sessionsByPeer.get(senderRef.peerId);
        if (sender) {
          sender.roomId = null;
          sender.sessionId = null;
          this.sendError(sender, 'NOT_PAIRED', null, 'Offer deadline elapsed before create-offer');
        }
      }
      const receiver = this.sessionsByPeer.get(receiverRef.peerId);
      if (receiver) this.notifyPeerLeft(receiver, expiredSessionId, 'timeout');
      this.logger.warn(`room ${room.id} pairing dropped: offer deadline elapsed`);
    }, this.config.offerDeadlineMs);
    timer.unref();
    this.offerTimers.set(room.id, timer);
  }

  private closeRoom(room: Room, reason: PeerLeftReason): void {
    const sessionId = room.sessionId;
    const receiver = this.sessionsByPeer.get(room.receiver.peerId);
    const sender = room.sender ? this.sessionsByPeer.get(room.sender.peerId) : undefined;
    this.disposeRoom(room);
    if (receiver) this.notifyPeerLeft(receiver, sessionId, reason);
    if (sender) this.notifyPeerLeft(sender, sessionId, reason);
    this.logger.info(`room ${room.id} destroyed (${reason})`);
  }

  private expireUnpairedRoom(room: Room): void {
    const receiver = this.sessionsByPeer.get(room.receiver.peerId);
    this.disposeRoom(room);
    if (receiver) {
      this.sendError(receiver, 'ROOM_NOT_FOUND', null, 'Room expired; reconnect to create a new room');
    }
    this.logger.info(`room ${room.id} expired (unpaired TTL)`);
  }

  private disposeRoom(room: Room): void {
    this.clearRoomTimers(room.id);
    this.rooms.delete(room.id);
    for (const peer of [room.receiver, room.sender]) {
      if (!peer) continue;
      const session = this.sessionsByPeer.get(peer.peerId);
      if (session && session.roomId === room.id) {
        session.roomId = null;
        session.sessionId = null;
      }
    }
  }

  private clearRoomTimers(roomId: string): void {
    this.clearExpiryTimer(roomId);
    this.clearOfferTimer(roomId);
  }

  private clearExpiryTimer(roomId: string): void {
    const timer = this.expiryTimers.get(roomId);
    if (timer) clearTimeout(timer);
    this.expiryTimers.delete(roomId);
  }

  private clearOfferTimer(roomId: string): void {
    const timer = this.offerTimers.get(roomId);
    if (timer) clearTimeout(timer);
    this.offerTimers.delete(roomId);
  }

  // -------------------------------------------------------------------------
  // Heartbeat
  // -------------------------------------------------------------------------

  private startHeartbeat(): void {
    if (this.heartbeatTimer) clearInterval(this.heartbeatTimer);
    this.heartbeatTimer = setInterval(() => {
      const now = this.clock();
      for (const session of this.sessionsByPeer.values()) {
        if (!session.joined || session.ws.readyState !== WebSocket.OPEN) continue;
        if (now - session.lastSeen > this.config.heartbeatTimeoutMs) {
          this.logger.warn(`heartbeat timeout for ${session.peerId}`);
          session.closeReason = 'timeout';
          session.ws.close(1008, 'heartbeat timeout');
          const socket = session.ws;
          const fallback = setTimeout(() => socket.terminate(), 1000);
          fallback.unref();
          continue;
        }
        this.send(session, makeMessage('ping', { t: now }));
      }
    }, this.config.heartbeatIntervalMs);
    this.heartbeatTimer.unref();
  }

  // -------------------------------------------------------------------------
  // Sending
  // -------------------------------------------------------------------------

  private send(session: Session, envelope: Envelope): void {
    this.sendToSocket(session.ws, envelope);
  }

  private sendToSocket(ws: WebSocket, envelope: Envelope): void {
    if (ws.readyState !== WebSocket.OPEN) return;
    ws.send(JSON.stringify(envelope), (error) => {
      if (error) this.logger.warn(`failed to send ${envelope.type}: ${error.message}`);
    });
  }

  private sendError(
    session: Session,
    code: ErrorCode,
    replyTo: string | null,
    message?: string,
    details?: Record<string, unknown>,
  ): void {
    this.send(session, makeError(code, { replyTo, message, details }));
  }
}

/** Convenience factory used by the entry point and the tests. */
export async function createSignalingServer(
  options: SignalingServerOptions = {},
): Promise<SignalingServer> {
  const server = new SignalingServer(options);
  await server.listen();
  return server;
}
