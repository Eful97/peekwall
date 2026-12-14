/**
 * Protocol constants for the SmartMirror web receiver.
 *
 * Values mirror docs/SIGNALING_PROTOCOL.md v0.1 (Appendix B). The protocol is
 * authoritative; this file must not invent values outside the contract.
 */

export const PROTOCOL_VERSION = '0.1';
export const PROTOCOL_MAJOR = 0;
export const SUBPROTOCOL = 'smartmirror.v0.1';
export const SIGNALING_PORT = 8787;
export const SIGNALING_PATH = '/ws';
export const APP_VERSION = '0.1.0';

/** Default capabilities advertised in `join`. Informational only; SDP wins. */
export const DEFAULT_CAPABILITIES = ['h264', 'vp8', 'opus', 'audio'] as const;

/**
 * Best-guess signaling URL for a page served from the same LAN host.
 * The user can always override it in the connection bar.
 *
 * Note: v0.1 servers are plaintext `ws://`. A page served over HTTPS therefore has
 * no working default (browsers block mixed content and WSS is a v0.2 item); serve
 * this receiver over HTTP on the LAN.
 */
export function defaultServerUrl(hostname: string | undefined, protocol: string | undefined): string {
  const host = hostname && hostname.length > 0 ? hostname : '127.0.0.1';
  const scheme = protocol === 'https:' ? 'wss' : 'ws';
  return `${scheme}://${host}:${SIGNALING_PORT}${SIGNALING_PATH}`;
}
