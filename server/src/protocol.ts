/**
 * SmartMirror signaling protocol v0.1 — constants, envelope parsing and
 * per-message payload validation.
 *
 * The wire contract is docs/SIGNALING_PROTOCOL.md (frozen). This module is the
 * single place where the server decides whether an incoming frame is legal; it
 * never parses or mutates SDP.
 */
import { randomBytes } from 'node:crypto';

export const PROTOCOL_VERSION = '0.1';
export const PROTOCOL_MAJOR = 0;
export const SUBPROTOCOL = 'smartmirror.v0.1';
export const SIGNALING_PORT = 8787;
export const SIGNALING_PATH = '/ws';
export const MAX_MESSAGE_BYTES = 262144;

export const JOIN_TIMEOUT_MS = 10_000;
export const HEARTBEAT_INTERVAL_MS = 15_000;
export const HEARTBEAT_TIMEOUT_MS = 45_000;
export const ROOM_TTL_UNPAIRED_MS = 300_000;
export const ROOM_TTL_IDLE_MS = 120_000;
export const PIN_WINDOW_MS = 60_000;
export const PIN_MAX_ATTEMPTS = 5;
export const PIN_LOCKOUT_MS = 60_000;
export const OFFER_DEADLINE_MS = 30_000;
export const RECONNECT_GRACE_MS = 60_000;
export const RATE_LIMIT_PER_SECOND = 30;

export const SERVER_NAME = 'SmartMirror';
export const SERVER_VERSION = '0.1.0';

export type Role = 'sender' | 'receiver';
export type Platform = 'android' | 'ios' | 'fireos' | 'web';
export type PairMethod = 'pin' | 'qr';

export interface Device {
  name: string;
  platform: Platform;
  appVersion: string;
  model?: string;
}

export interface PeerRef {
  peerId: string;
  role: Role;
  device: Device;
}

export interface Envelope {
  v: string;
  type: string;
  id: string;
  ts?: number;
  replyTo?: string;
  from?: PeerRef;
  payload: Record<string, unknown>;
}

/** Error codes from protocol §8. */
export interface ErrorDefinition {
  message: string;
  fatal: boolean;
  retryable: boolean;
  /** WebSocket close code used when the server must terminate the socket. */
  closeCode?: 1002 | 1008;
}

export const ERROR_DEFS = {
  BAD_VERSION: {
    message: 'Protocol version not supported',
    fatal: true,
    retryable: false,
    closeCode: 1008,
  },
  BAD_MESSAGE: {
    message: 'Malformed message',
    fatal: false,
    retryable: false,
  },
  UNKNOWN_TYPE: {
    message: 'Unknown message type',
    fatal: false,
    retryable: false,
  },
  TOO_LARGE: {
    message: 'Message exceeds the maximum size',
    fatal: true,
    retryable: false,
    closeCode: 1008,
  },
  ROLE_CONFLICT: {
    message: 'Message is not valid for this role',
    fatal: false,
    retryable: false,
  },
  ROOM_NOT_FOUND: {
    message: 'Room does not exist or has expired',
    fatal: false,
    retryable: true,
  },
  ROOM_BUSY: {
    message: 'Room already has a peer in that role',
    fatal: false,
    retryable: true,
  },
  ALREADY_PAIRED: {
    message: 'Room is already paired',
    fatal: false,
    retryable: false,
  },
  BAD_PIN: {
    message: 'PIN does not match this room',
    fatal: false,
    retryable: true,
  },
  BAD_CODE: {
    message: 'Pairing code does not match this room',
    fatal: false,
    retryable: true,
  },
  PIN_LOCKED: {
    message: 'Too many pairing attempts; try again later',
    fatal: false,
    retryable: true,
  },
  NOT_PAIRED: {
    message: 'No active session for this socket',
    fatal: false,
    retryable: true,
  },
  RATE_LIMITED: {
    message: 'Too many messages',
    fatal: false,
    retryable: true,
  },
  PEER_GONE: {
    message: 'The other peer is no longer connected',
    fatal: false,
    retryable: true,
  },
  INTERNAL: {
    message: 'Internal server error',
    fatal: false,
    retryable: true,
  },
} as const satisfies Record<string, ErrorDefinition>;

export type ErrorCode = keyof typeof ERROR_DEFS;

export const CLIENT_TYPES = [
  'join',
  'pair-pin',
  'qr',
  'create-offer',
  'answer',
  'ice',
  'bye',
  'ping',
  'pong',
  'leave',
] as const;

export type ClientMessageType = (typeof CLIENT_TYPES)[number];

export const SERVER_TYPES = [
  'welcome',
  'pair-result',
  'qr-payload',
  'peer-joined',
  'peer-left',
  'error',
  'ping',
  'pong',
] as const;

const CLIENT_TYPE_SET: ReadonlySet<string> = new Set(CLIENT_TYPES);

export function isClientMessageType(type: string): type is ClientMessageType {
  return CLIENT_TYPE_SET.has(type);
}

// ---------------------------------------------------------------------------
// Generic helpers
// ---------------------------------------------------------------------------

export type Validation<T> = { ok: true; value: T } | { ok: false; message: string };

export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

export function isNonEmptyString(value: unknown, maxLength = 64): value is string {
  return typeof value === 'string' && value.length > 0 && value.length <= maxLength;
}

// ---------------------------------------------------------------------------
// Envelope
// ---------------------------------------------------------------------------

export type EnvelopeParseResult =
  | { ok: true; envelope: Envelope }
  | {
      ok: false;
      code: ErrorCode;
      message: string;
      fatal: boolean;
      closeCode?: 1002 | 1008;
    };

const VERSION_PATTERN = /^\d+\.[0-9]+$/;
const ID_PATTERN = /^[A-Za-z0-9_-]{1,64}$/;
const TYPE_PATTERN = /^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$/;

/**
 * Parse and structurally validate one WebSocket text frame.
 *
 * Unknown envelope fields are ignored (forward compatibility). `from` and
 * `replyTo` are stripped from client messages: only the server may set them.
 */
export function parseEnvelope(raw: string): EnvelopeParseResult {
  let value: unknown;
  try {
    value = JSON.parse(raw);
  } catch {
    return {
      ok: false,
      code: 'BAD_MESSAGE',
      message: 'Frame is not valid JSON',
      fatal: true,
      closeCode: 1002,
    };
  }

  if (!isRecord(value)) {
    return {
      ok: false,
      code: 'BAD_MESSAGE',
      message: 'Frame must be a JSON object',
      fatal: true,
      closeCode: 1002,
    };
  }

  if (typeof value.v !== 'string' || !VERSION_PATTERN.test(value.v)) {
    return {
      ok: false,
      code: 'BAD_VERSION',
      message: 'Missing or malformed protocol version',
      fatal: true,
      closeCode: 1008,
    };
  }
  const major = Number.parseInt(value.v.split('.')[0] ?? '', 10);
  if (major !== PROTOCOL_MAJOR) {
    return {
      ok: false,
      code: 'BAD_VERSION',
      message: `Unsupported protocol major version ${major}`,
      fatal: true,
      closeCode: 1008,
    };
  }

  if (typeof value.type !== 'string' || !TYPE_PATTERN.test(value.type) || value.type.length > 64) {
    return {
      ok: false,
      code: 'BAD_MESSAGE',
      message: 'Missing or malformed "type"',
      fatal: false,
    };
  }

  if (typeof value.id !== 'string' || !ID_PATTERN.test(value.id)) {
    return {
      ok: false,
      code: 'BAD_MESSAGE',
      message: 'Missing or malformed "id"',
      fatal: false,
    };
  }

  if (value.ts !== undefined && (!Number.isInteger(value.ts) || (value.ts as number) < 0)) {
    return {
      ok: false,
      code: 'BAD_MESSAGE',
      message: '"ts" must be a non-negative integer',
      fatal: false,
    };
  }

  if (!isRecord(value.payload)) {
    return {
      ok: false,
      code: 'BAD_MESSAGE',
      message: 'Missing or malformed "payload"',
      fatal: false,
    };
  }

  const envelope: Envelope = {
    v: value.v,
    type: value.type,
    id: value.id,
    payload: value.payload,
  };
  if (value.ts !== undefined) envelope.ts = value.ts as number;

  return { ok: true, envelope };
}

let messageSequence = 0;

/** Server-generated message id. Unique per process. */
export function nextMessageId(): string {
  messageSequence = (messageSequence + 1) % 0xffffff;
  return `s-${Date.now().toString(36)}${messageSequence.toString(36)}${randomBytes(2).toString('hex')}`;
}

export interface MessageOptions {
  replyTo?: string | null;
  from?: PeerRef;
  id?: string;
  ts?: number;
}

export function makeMessage(
  type: string,
  payload: Record<string, unknown> = {},
  options: MessageOptions = {},
): Envelope {
  const envelope: Envelope = {
    v: PROTOCOL_VERSION,
    type,
    id: options.id ?? nextMessageId(),
    payload,
  };
  if (options.replyTo) envelope.replyTo = options.replyTo;
  if (options.from) envelope.from = options.from;
  if (options.ts !== undefined) envelope.ts = options.ts;
  return envelope;
}

export interface ErrorOptions {
  replyTo?: string | null;
  message?: string;
  details?: Record<string, unknown>;
}

export function makeError(code: ErrorCode, options: ErrorOptions = {}): Envelope {
  const definition = ERROR_DEFS[code];
  const payload: Record<string, unknown> = {
    code,
    message: options.message ?? definition.message,
    retryable: definition.retryable,
  };
  if (options.details && Object.keys(options.details).length > 0) {
    payload.details = options.details;
  }
  return makeMessage('error', payload, { replyTo: options.replyTo });
}

// ---------------------------------------------------------------------------
// join
// ---------------------------------------------------------------------------

export interface JoinRequest {
  role: Role;
  device: Device;
  capabilities: string[];
}

const PLATFORMS: ReadonlySet<string> = new Set(['android', 'ios', 'fireos', 'web']);

export function validateJoin(payload: Record<string, unknown>): Validation<JoinRequest> {
  const role = payload.role;
  if (role !== 'sender' && role !== 'receiver') {
    return { ok: false, message: '"role" must be "sender" or "receiver"' };
  }

  if (!isRecord(payload.device)) {
    return { ok: false, message: '"device" must be an object' };
  }
  const device = payload.device;
  if (!isNonEmptyString(device.name, 64)) {
    return { ok: false, message: '"device.name" must be a string of 1-64 chars' };
  }
  if (typeof device.platform !== 'string' || !PLATFORMS.has(device.platform)) {
    return {
      ok: false,
      message: '"device.platform" must be android, ios, fireos or web',
    };
  }
  if (!isNonEmptyString(device.appVersion, 32)) {
    return { ok: false, message: '"device.appVersion" must be a string of 1-32 chars' };
  }
  if (device.model !== undefined && !isNonEmptyString(device.model, 64)) {
    return { ok: false, message: '"device.model" must be a string of at most 64 chars' };
  }

  let capabilities: string[] = [];
  if (payload.capabilities !== undefined) {
    if (!Array.isArray(payload.capabilities)) {
      return { ok: false, message: '"capabilities" must be an array of strings' };
    }
    for (const capability of payload.capabilities) {
      if (!isNonEmptyString(capability, 32)) {
        return { ok: false, message: '"capabilities" must be an array of strings' };
      }
    }
    capabilities = payload.capabilities as string[];
  }

  const result: Device = {
    name: device.name,
    platform: device.platform as Platform,
    appVersion: device.appVersion,
  };
  if (typeof device.model === 'string') result.model = device.model;

  return { ok: true, value: { role, device: result, capabilities } };
}

// ---------------------------------------------------------------------------
// pair-pin
// ---------------------------------------------------------------------------

export interface PairPinRequest {
  method: PairMethod;
  roomId: string;
  pin?: string;
  code?: string;
}

export function validatePairPin(payload: Record<string, unknown>): Validation<PairPinRequest> {
  const method = payload.method;
  if (method !== 'pin' && method !== 'qr') {
    return { ok: false, message: '"method" must be "pin" or "qr"' };
  }
  if (!isNonEmptyString(payload.roomId, 16)) {
    return { ok: false, message: '"roomId" must be a non-empty string' };
  }

  if (method === 'pin') {
    if (typeof payload.pin !== 'string' || !/^\d{4}$/.test(payload.pin)) {
      return { ok: false, message: '"pin" must be exactly 4 digits' };
    }
    return {
      ok: true,
      value: { method, roomId: payload.roomId, pin: payload.pin },
    };
  }

  if (typeof payload.code !== 'string' || payload.code.trim().length !== 6) {
    return { ok: false, message: '"code" must be exactly 6 characters' };
  }
  return {
    ok: true,
    value: { method, roomId: payload.roomId, code: normalizeCode(payload.code) },
  };
}

const CROCKFORD_CODE_PATTERN = /^[0-9A-HJKMNP-TV-Z]{6}$/;

/** Uppercase, strip separators, and resolve Crockford look-alikes. */
export function normalizeCode(input: string): string {
  return input
    .trim()
    .toUpperCase()
    .replace(/[\s-]/g, '')
    .replace(/O/g, '0')
    .replace(/[IL]/g, '1');
}

export function isValidCode(input: string): boolean {
  return CROCKFORD_CODE_PATTERN.test(normalizeCode(input));
}

// ---------------------------------------------------------------------------
// qr
// ---------------------------------------------------------------------------

export type QrAction = 'request' | 'rotate';

export function validateQr(payload: Record<string, unknown>): Validation<QrAction> {
  const action = payload.action ?? 'request';
  if (action !== 'request' && action !== 'rotate') {
    return { ok: false, message: '"action" must be "request" or "rotate"' };
  }
  return { ok: true, value: action };
}

export interface QrUriOptions {
  ip: string;
  port: number;
  roomId: string;
  code: string;
  name?: string;
}

/** Build `smartmirror://pair?v=0.1&ip=…&port=…&room=…&code=…&name=…`. */
export function buildQrUri(options: QrUriOptions): string {
  const pairs: Array<[string, string]> = [
    ['v', PROTOCOL_VERSION],
    ['ip', options.ip],
    ['port', String(options.port)],
    ['room', options.roomId],
    ['code', options.code],
  ];
  if (options.name) pairs.push(['name', options.name]);
  const query = pairs.map(([key, value]) => `${key}=${encodeURIComponent(value)}`).join('&');
  return `smartmirror://pair?${query}`;
}

// ---------------------------------------------------------------------------
// SDP / ICE relay
// ---------------------------------------------------------------------------

/**
 * Validate the relayed SDP envelope. The SDP body itself is opaque: it is
 * passed through unchanged and never parsed or rewritten.
 */
export function validateSdpEnvelope(
  payload: Record<string, unknown>,
  expectedType: 'offer' | 'answer',
): Validation<Record<string, unknown>> {
  const sdp = payload.sdp;
  if (!isRecord(sdp)) {
    return { ok: false, message: '"sdp" must be an object' };
  }
  if (sdp.type !== expectedType) {
    return { ok: false, message: `"sdp.type" must be "${expectedType}"` };
  }
  if (!isNonEmptyString(sdp.sdp, MAX_MESSAGE_BYTES)) {
    return { ok: false, message: '"sdp.sdp" must be a non-empty string' };
  }
  return { ok: true, value: payload };
}

export function validateIce(payload: Record<string, unknown>): Validation<Record<string, unknown>> {
  if (!Object.prototype.hasOwnProperty.call(payload, 'candidate')) {
    return { ok: false, message: 'Missing "candidate" (use null for end-of-candidates)' };
  }
  const candidate = payload.candidate;
  if (candidate === null) {
    return { ok: true, value: payload };
  }
  if (!isRecord(candidate)) {
    return { ok: false, message: '"candidate" must be an object or null' };
  }
  if (typeof candidate.candidate !== 'string') {
    return { ok: false, message: '"candidate.candidate" must be a string' };
  }
  if (
    candidate.sdpMid !== undefined &&
    candidate.sdpMid !== null &&
    typeof candidate.sdpMid !== 'string'
  ) {
    return { ok: false, message: '"candidate.sdpMid" must be a string or null' };
  }
  if (
    candidate.sdpMLineIndex !== undefined &&
    candidate.sdpMLineIndex !== null &&
    (!Number.isInteger(candidate.sdpMLineIndex) || (candidate.sdpMLineIndex as number) < 0)
  ) {
    return { ok: false, message: '"candidate.sdpMLineIndex" must be a non-negative integer' };
  }
  if (
    candidate.usernameFragment !== undefined &&
    candidate.usernameFragment !== null &&
    typeof candidate.usernameFragment !== 'string'
  ) {
    return { ok: false, message: '"candidate.usernameFragment" must be a string or null' };
  }
  return { ok: true, value: payload };
}

export function validateBye(payload: Record<string, unknown>): Validation<string | undefined> {
  if (payload.reason !== undefined && !isNonEmptyString(payload.reason, 64)) {
    return { ok: false, message: '"reason" must be a string of at most 64 chars' };
  }
  return { ok: true, value: typeof payload.reason === 'string' ? payload.reason : undefined };
}

// ---------------------------------------------------------------------------
// Peer references
// ---------------------------------------------------------------------------

export interface PeerIdentity {
  peerId: string;
  role: Role;
  device: Device;
}

export function toPeerRef(peer: PeerIdentity): PeerRef {
  const device: Device = {
    name: peer.device.name,
    platform: peer.device.platform,
    appVersion: peer.device.appVersion,
  };
  if (peer.device.model !== undefined) device.model = peer.device.model;
  return { peerId: peer.peerId, role: peer.role, device };
}
