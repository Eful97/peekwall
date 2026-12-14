/**
 * Adapt the Node `ws` client to the browser-like WebSocketLike interface used
 * by src/signaling.ts. Shared by unit/integration tests and the relay smoke
 * script so both exercise the same signaling code as the browser.
 */
import WebSocket from 'ws';

export function createNodeSocket(url, protocols) {
  const ws = new WebSocket(url, protocols);

  return {
    get readyState() {
      return ws.readyState;
    },
    send(data) {
      ws.send(data);
    },
    close(code, reason) {
      try {
        ws.close(code, reason);
      } catch {
        // Already closing/closed.
      }
    },
    addEventListener(type, listener) {
      switch (type) {
        case 'open':
          ws.on('open', () => listener({}));
          break;
        case 'message':
          ws.on('message', (data) => listener({ data: data.toString() }));
          break;
        case 'close':
          ws.on('close', (code, reason) => listener({ code, reason: reason.toString() }));
          break;
        case 'error':
          ws.on('error', (error) => listener({ error }));
          break;
        default:
          break;
      }
    },
  };
}
