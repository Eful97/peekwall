/**
 * QR pairing URI parsing (protocol §7.1).
 *
 * The receiver displays the URI supplied by the server; senders parse it. The
 * parser lives here so the reference implementation, tests, and future tooling
 * agree on validation rules.
 */

export const QR_PREFIX = 'smartmirror://pair';

const CROCKFORD_CODE_PATTERN = /^[0-9A-HJKMNP-TV-Z]{6}$/;
const ROOM_PATTERN = /^[0-9A-Z]{1,16}$/;
const VERSION_PATTERN = /^(\d+)\.(\d+)$/;
const PORT_PATTERN = /^\d{1,5}$/;
const HOST_PATTERN = /^[A-Za-z0-9._:-]+$/;

export interface PairTarget {
  /** Protocol version advertised by the server, e.g. "0.1". */
  version: string;
  /** Signaling host (IPv4/IPv6 literal or LAN hostname). */
  host: string;
  /** Signaling port. */
  port: number;
  /** Target room id, uppercased. */
  roomId: string;
  /** Normalized 6-char Crockford pairing code. */
  code: string;
  /** Optional human-readable receiver name. */
  name?: string;
}

export type ParsePairUriResult =
  | { ok: true; target: PairTarget }
  | { ok: false; error: string };

/**
 * Normalize a pairing code: uppercase, strip separators, and resolve the
 * Crockford look-alikes O→0 and I/L→1 (matches the server's `normalizeCode`).
 */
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

export interface PairUriOptions {
  version?: string;
  host: string;
  port: number;
  roomId: string;
  code: string;
  name?: string;
}

/**
 * Build the QR URI from the *connected signaling endpoint*. The receiver can rebuild
 * it locally so an old/misconfigured server cannot advertise an unreachable address.
 */
export function buildPairUri(options: PairUriOptions): string {
  const pairs: Array<[string, string]> = [
    ['v', options.version ?? '0.1'],
    ['ip', options.host],
    ['port', String(options.port)],
    ['room', options.roomId.toUpperCase()],
    ['code', normalizeCode(options.code)],
  ];
  if (options.name) pairs.push(['name', options.name]);
  const query = pairs
    .map(([key, value]) => `${key}=${encodeURIComponent(value)}`)
    .join('&');
  return `${QR_PREFIX}?${query}`;
}

function isPlausibleHost(host: string): boolean {
  if (host.length === 0 || host.length > 255) return false;
  if (!HOST_PATTERN.test(host)) return false;
  return host !== '.' && host !== '..';
}

/**
 * Parse `smartmirror://pair?v=0.1&ip=…&port=…&room=…&code=…&name=…`.
 *
 * Accepts the same major version (0) only; a newer major must be refused rather
 * than downgraded (protocol §11).
 */
export function parsePairUri(input: string): ParsePairUriResult {
  const raw = input.trim();
  const match = /^smartmirror:\/\/pair(?:\?(.*))?$/i.exec(raw);
  if (!match) {
    return { ok: false, error: 'Not a smartmirror://pair URI' };
  }

  const query = match[1] ?? '';
  const params = new URLSearchParams(query);

  const version = params.get('v');
  if (!version) return { ok: false, error: 'Missing "v" parameter' };
  const versionMatch = VERSION_PATTERN.exec(version);
  if (!versionMatch) return { ok: false, error: `Malformed protocol version "${version}"` };
  if (versionMatch[1] !== '0') {
    return { ok: false, error: `Unsupported protocol major version ${versionMatch[1]}` };
  }

  const host = params.get('ip');
  if (!host) return { ok: false, error: 'Missing "ip" parameter' };
  if (!isPlausibleHost(host)) return { ok: false, error: `Invalid "ip" parameter "${host}"` };

  const portRaw = params.get('port');
  if (!portRaw) return { ok: false, error: 'Missing "port" parameter' };
  if (!PORT_PATTERN.test(portRaw)) return { ok: false, error: `Invalid "port" parameter "${portRaw}"` };
  const port = Number.parseInt(portRaw, 10);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    return { ok: false, error: `Port out of range: ${portRaw}` };
  }

  const roomRaw = params.get('room');
  if (!roomRaw) return { ok: false, error: 'Missing "room" parameter' };
  const roomId = roomRaw.trim().toUpperCase();
  if (!ROOM_PATTERN.test(roomId)) return { ok: false, error: `Invalid "room" parameter "${roomRaw}"` };

  const codeRaw = params.get('code');
  if (!codeRaw) return { ok: false, error: 'Missing "code" parameter' };
  if (!isValidCode(codeRaw)) return { ok: false, error: 'Invalid pairing "code" parameter' };

  const target: PairTarget = {
    version,
    host,
    port,
    roomId,
    code: normalizeCode(codeRaw),
  };

  const name = params.get('name');
  if (name !== null && name.length > 0) target.name = name.slice(0, 64);

  return { ok: true, target };
}
