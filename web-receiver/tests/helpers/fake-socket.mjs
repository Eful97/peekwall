/**
 * In-memory WebSocket double for unit tests. Implements the subset of the
 * browser WebSocket API consumed by src/signaling.ts.
 */
export class FakeSocket {
  constructor(url, protocols) {
    this.url = url;
    this.protocols = protocols;
    this.readyState = 0;
    this.sent = [];
    this.closed = null;
    this.listeners = new Map();
  }

  addEventListener(type, handler) {
    const set = this.listeners.get(type) ?? new Set();
    set.add(handler);
    this.listeners.set(type, set);
  }

  send(text) {
    if (this.readyState !== 1) throw new Error('socket is not open');
    this.sent.push(JSON.parse(text));
  }

  close(code = 1000, reason = '') {
    if (this.readyState === 3) return;
    this.readyState = 3;
    this.closed = { code, reason };
    this.emit('close', { code, reason });
  }

  open() {
    this.readyState = 1;
    this.emit('open', {});
  }

  receive(message) {
    this.emit('message', {
      data: typeof message === 'string' ? message : JSON.stringify(message),
    });
  }

  messagesOfType(type) {
    return this.sent.filter((message) => message.type === type);
  }

  emit(type, event) {
    for (const handler of this.listeners.get(type) ?? []) handler(event);
  }
}

export function createSocketFactory() {
  const sockets = [];
  const factory = (url, protocols) => {
    const socket = new FakeSocket(url, protocols);
    sockets.push(socket);
    return socket;
  };
  return { sockets, factory };
}

export function createLogCapture() {
  const records = [];
  const record = (level) => (message, meta) => {
    records.push({ level, message, meta });
  };
  return {
    records,
    logger: {
      debug: record('debug'),
      info: record('info'),
      warn: record('warn'),
      error: record('error'),
    },
  };
}

export function waitFor(predicate, timeoutMs = 1000, label = 'condition') {
  return new Promise((resolve, reject) => {
    const started = Date.now();
    const timer = setInterval(() => {
      if (predicate()) {
        clearInterval(timer);
        resolve();
        return;
      }
      if (Date.now() - started > timeoutMs) {
        clearInterval(timer);
        reject(new Error(`timed out waiting for ${label}`));
      }
    }, 5);
  });
}
