/**
 * In-memory room store plus identifier/secret generation.
 *
 * Nothing is persisted: killing the server destroys all rooms (media keeps
 * flowing because media never traverses the signaling server).
 */
import { randomBytes, randomInt } from 'node:crypto';
import type { Device, Role } from './protocol.js';

/** Crockford base32: 0-9 plus A-Z without I, L, O and U. */
const CROCKFORD_ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';

const TRIVIAL_PINS: ReadonlySet<string> = new Set([
  '0000',
  '1111',
  '2222',
  '3333',
  '4444',
  '5555',
  '6666',
  '7777',
  '8888',
  '9999',
  '1234',
  '2345',
  '3456',
  '4567',
  '5678',
  '6789',
  '4321',
  '5432',
  '6543',
  '7654',
  '8765',
  '9876',
  '1212',
  '2121',
  '1122',
  '1221',
  '1010',
  '2020',
  '1001',
  '2002',
  '0101',
]);

/**
 * Reject PINs a user could guess from the screen or that are common presets:
 * repeated digits, consecutive runs in either direction, and well-known values.
 */
export function isTrivialPin(pin: string): boolean {
  if (!/^\d{4}$/.test(pin)) return true;
  if (TRIVIAL_PINS.has(pin)) return true;

  const digits = pin.split('').map((char) => Number(char));
  const first = digits[0];
  if (digits.every((digit) => digit === first)) return true;

  let ascending = true;
  let descending = true;
  for (let index = 1; index < digits.length; index += 1) {
    const previous = digits[index - 1] as number;
    const current = digits[index] as number;
    if (current !== previous + 1) ascending = false;
    if (current !== previous - 1) descending = false;
  }
  return ascending || descending;
}

function randomChars(length: number): string {
  let result = '';
  for (let index = 0; index < length; index += 1) {
    result += CROCKFORD_ALPHABET[randomInt(0, CROCKFORD_ALPHABET.length)];
  }
  return result;
}

function randomHex(length: number): string {
  return randomBytes(Math.ceil(length / 2))
    .toString('hex')
    .slice(0, length);
}

/** 4 digits, 1000-9999, never a trivial value (and never `exclude`). */
export function generatePin(exclude?: string): string {
  for (;;) {
    const pin = String(randomInt(1000, 10000));
    if (!isTrivialPin(pin) && pin !== exclude) return pin;
  }
}

/** 6 Crockford base32 chars (I, L, O, U never appear). */
export function generateCode(exclude?: string): string {
  for (;;) {
    const code = randomChars(6);
    if (code !== exclude) return code;
  }
}

export function generatePeerId(): string {
  return `p_${randomHex(8)}`;
}

export function generateSessionId(): string {
  return `s_${randomHex(8)}`;
}

export type RoomState = 'open' | 'paired' | 'streaming';

export interface RoomPeer {
  peerId: string;
  role: Role;
  device: Device;
}

export interface PinAttemptPolicy {
  windowMs: number;
  maxAttempts: number;
  lockoutMs: number;
}

export interface PinFailureResult {
  locked: boolean;
  attemptsRemaining: number;
  retryAfterMs: number;
}

export function normalizeRoomId(roomId: string): string {
  return roomId.trim().toUpperCase();
}

export class Room {
  readonly id: string;
  readonly createdAt: number;
  readonly receiver: RoomPeer;
  sender: RoomPeer | null = null;
  pin: string;
  code: string;
  state: RoomState = 'open';
  sessionId: string | null = null;
  lastActivityAt: number;
  expiresAt: number;
  private pinFailures: number[] = [];
  private lockedUntil = 0;

  constructor(id: string, receiver: RoomPeer, now: number) {
    this.id = id;
    this.receiver = receiver;
    this.createdAt = now;
    this.lastActivityAt = now;
    this.expiresAt = now;
    this.pin = generatePin();
    this.code = generateCode();
  }

  get paired(): boolean {
    return this.state !== 'open' && this.sessionId !== null;
  }

  touch(now: number): void {
    this.lastActivityAt = now;
  }

  isLocked(now: number): boolean {
    return this.lockedUntil > now;
  }

  lockoutRemainingMs(now: number): number {
    return Math.max(0, this.lockedUntil - now);
  }

  /** Rotate both secrets, clearing attempt counters and any lockout. */
  rotateSecrets(): void {
    this.pin = generatePin(this.pin);
    this.code = generateCode(this.code);
    this.pinFailures = [];
    this.lockedUntil = 0;
  }

  clearPinFailures(): void {
    this.pinFailures = [];
    this.lockedUntil = 0;
  }

  /**
   * Record one failed pairing attempt inside the rolling window. On the
   * 5th failure the room locks for `lockoutMs` and both secrets are rotated,
   * invalidating every outstanding QR/PIN.
   */
  recordPinFailure(now: number, policy: PinAttemptPolicy): PinFailureResult {
    const cutoff = now - policy.windowMs;
    this.pinFailures = this.pinFailures.filter((timestamp) => timestamp > cutoff);
    this.pinFailures.push(now);

    if (this.pinFailures.length >= policy.maxAttempts) {
      this.pinFailures = [];
      this.rotateSecrets();
      this.lockedUntil = now + policy.lockoutMs;
      return { locked: true, attemptsRemaining: 0, retryAfterMs: policy.lockoutMs };
    }

    return {
      locked: false,
      attemptsRemaining: policy.maxAttempts - this.pinFailures.length,
      retryAfterMs: 0,
    };
  }
}

export class RoomStore {
  private readonly rooms = new Map<string, Room>();

  get size(): number {
    return this.rooms.size;
  }

  createRoom(receiver: RoomPeer, now: number): Room {
    let id = randomChars(4);
    while (this.rooms.has(id)) id = randomChars(4);
    const room = new Room(id, receiver, now);
    this.rooms.set(id, room);
    return room;
  }

  get(roomId: string): Room | undefined {
    return this.rooms.get(normalizeRoomId(roomId));
  }

  has(roomId: string): boolean {
    return this.rooms.has(normalizeRoomId(roomId));
  }

  delete(roomId: string): void {
    this.rooms.delete(normalizeRoomId(roomId));
  }

  list(): Room[] {
    return [...this.rooms.values()];
  }

  clear(): void {
    this.rooms.clear();
  }
}
