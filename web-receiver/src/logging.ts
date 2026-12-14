/**
 * Logging with secret redaction.
 *
 * `pin` and `code` are secrets (protocol §3) and must never be logged in
 * plaintext at info level. Callers should already avoid passing payloads, but
 * this module redacts defensively so a future log line cannot leak them.
 */

export type LogLevel = 'debug' | 'info' | 'warn' | 'error';

export interface Logger {
  debug(message: string, meta?: unknown): void;
  info(message: string, meta?: unknown): void;
  warn(message: string, meta?: unknown): void;
  error(message: string, meta?: unknown): void;
}

const SECRET_KEYS = new Set(['pin', 'qr', 'uri']);
const CROCKFORD_CODE = /^[0-9A-HJKMNP-TV-Z]{6}$/;

/** Recursively redact secret-bearing fields and query parameters. */
export function redact(value: unknown, depth = 0): unknown {
  if (depth > 6) return '[depth]';
  if (typeof value === 'string') return redactUri(value);
  if (Array.isArray(value)) return value.map((item) => redact(item, depth + 1));
  if (value instanceof Error) return { name: value.name, message: value.message };
  if (typeof value === 'object' && value !== null) {
    const result: Record<string, unknown> = {};
    for (const [key, entry] of Object.entries(value as Record<string, unknown>)) {
      const isPairingCode =
        key === 'code' &&
        typeof entry === 'string' &&
        CROCKFORD_CODE.test(entry.trim().toUpperCase());
      if ((SECRET_KEYS.has(key) && typeof entry === 'string') || isPairingCode) {
        result[key] = '[redacted]';
        continue;
      }
      result[key] = redact(entry, depth + 1);
    }
    return result;
  }
  return value;
}

/** Strip the pairing `code` (and any `pin`) from a smartmirror:// URI. */
export function redactUri(uri: string): string {
  if (!uri.includes('smartmirror://')) return uri;
  return uri
    .replace(/([?&]code=)[^&]*/gi, '$1[redacted]')
    .replace(/([?&]pin=)[^&]*/gi, '$1[redacted]');
}

function sanitize(meta: unknown): unknown {
  return meta === undefined ? undefined : redact(meta);
}

/** Browser console logger. Metadata is redacted and serialized once. */
export function createConsoleLogger(prefix = '[web-receiver]'): Logger {
  const emit = (level: LogLevel, message: string, meta?: unknown): void => {
    const method = level === 'debug' ? 'debug' : level;
    const safeMeta = sanitize(meta);
    if (safeMeta === undefined) {
      console[method](`${prefix} ${message}`);
    } else {
      console[method](`${prefix} ${message}`, safeMeta);
    }
  };
  return {
    debug: (message, meta) => emit('debug', message, meta),
    info: (message, meta) => emit('info', message, meta),
    warn: (message, meta) => emit('warn', message, meta),
    error: (message, meta) => emit('error', message, meta),
  };
}
