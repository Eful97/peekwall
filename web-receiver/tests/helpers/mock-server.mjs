/**
 * Scripted WebSocket server implementing the subset of SIGNALING_PROTOCOL v0.1
 * needed by the web receiver integration tests.
 *
 * It mirrors the real server's observable behavior for join/welcome, QR
 * pairing, SDP/ICE relay, heartbeat and teardown. It is intentionally small:
 * the real server is exercised separately by `npm run smoke:relay`.
 */
import { once } from 'node:events';
import { WebSocketServer } from 'ws';

export const MOCK_PROTOCOL = 'smartmirror.v0.1';
export const MOCK_ROOM = {
  roomId: 'A7K2',
  pin: '4821',
  code: '9F3KQ2',
  name: 'Mock Web Receiver',
};

function envelope(type, payload, replyTo) {
  const message = {
    v: '0.1',
    type,
    id: `s-mock-${++messageCounter}`,
    payload,
  };
  if (replyTo) message.replyTo = replyTo;
  return message;
}

let messageCounter = 0;

export async function startMockServer() {
  MOCK_ROOM.pin = '4821';
  MOCK_ROOM.code = '9F3KQ2';
  const wss = new WebSocketServer({
    port: 0,
    handleProtocols: (protocols) => (protocols.has(MOCK_PROTOCOL) ? MOCK_PROTOCOL : false),
  });
  await once(wss, 'listening');

  const state = {
    receiver: null,
    sender: null,
    paired: false,
    sessionId: null,
    messages: [],
    sockets: [],
  };

  function send(socket, type, payload, replyTo) {
    if (!socket || socket.readyState !== 1) return;
    socket.send(JSON.stringify(envelope(type, payload, replyTo)));
  }

  function sendFrom(socket, type, payload, from) {
    if (!socket || socket.readyState !== 1) return;
    const message = envelope(type, payload);
    message.from = from;
    socket.send(JSON.stringify(message));
  }

  function peerOf(socket) {
    return {
      peerId: socket.peerId,
      role: socket.role,
      device: socket.device,
    };
  }

  function other(socket) {
    return socket.role === 'receiver' ? state.sender : state.receiver;
  }

  function resetRoom() {
    state.paired = false;
    state.sessionId = null;
  }

  wss.on('connection', (ws) => {
    if (ws.protocol !== MOCK_PROTOCOL) {
      ws.close(1008, 'subprotocol required');
      return;
    }
    ws.peerId = ws.role === 'sender' ? 'p_00000002' : `p_0000000${state.sockets.length + 1}`;
    ws.role = null;
    ws.device = null;
    state.sockets.push(ws);

    ws.on('message', (raw) => {
      let message;
      try {
        message = JSON.parse(raw.toString());
      } catch {
        send(ws, 'error', { code: 'BAD_MESSAGE', message: 'invalid JSON' });
        return;
      }
      state.messages.push({ from: ws.role, message });

      if (!ws.role && message.type !== 'join') {
        send(ws, 'error', { code: 'BAD_MESSAGE', message: 'join must be first' }, message.id);
        return;
      }

      switch (message.type) {
        case 'join': {
          const payload = message.payload ?? {};
          ws.role = payload.role;
          ws.device = payload.device ?? { name: 'unknown' };
          if (ws.role === 'receiver') {
            state.receiver = ws;
            ws.peerId = 'p_00000001';            send(
              ws,
              'welcome',
              {
                peerId: ws.peerId,
                roomId: MOCK_ROOM.roomId,
                pin: MOCK_ROOM.pin,
                code: MOCK_ROOM.code,
                qr: `smartmirror://pair?v=0.1&ip=127.0.0.1&port=8787&room=${MOCK_ROOM.roomId}&code=${MOCK_ROOM.code}&name=Mock%20Web%20Receiver`,
                expiresIn: 300,
                server: { name: 'SmartMirror', version: '0.1.0' },
              },
              message.id,
            );
          } else {
            state.sender = ws;
            ws.peerId = 'p_00000002';
            send(
              ws,
              'welcome',
              {
                peerId: ws.peerId,
                roomId: null,
                rooms: [
                  {
                    roomId: MOCK_ROOM.roomId,
                    name: MOCK_ROOM.name,
                    platform: 'web',
                    busy: state.paired,
                    pairing: ['qr', 'pin'],
                  },
                ],
                expiresIn: 300,
                server: { name: 'SmartMirror', version: '0.1.0' },
              },
              message.id,
            );
          }
          break;
        }
        case 'pair-pin': {
          if (ws.role !== 'sender') {
            send(ws, 'error', { code: 'ROLE_CONFLICT', message: 'only a sender may pair' }, message.id);
            break;
          }
          if (state.paired) {
            send(
              ws,
              'pair-result',
              { ok: false, reason: 'ALREADY_PAIRED', attemptsRemaining: 0, retryAfterMs: 0 },
              message.id,
            );
            break;
          }
          const payload = message.payload ?? {};
          const matches =
            payload.roomId === MOCK_ROOM.roomId &&
            (payload.method === 'pin' ? payload.pin === MOCK_ROOM.pin : payload.code === MOCK_ROOM.code);
          if (!matches) {
            send(
              ws,
              'pair-result',
              { ok: false, reason: payload.method === 'pin' ? 'BAD_PIN' : 'BAD_CODE', attemptsRemaining: 4, retryAfterMs: 0 },
              message.id,
            );
            break;
          }
          state.paired = true;
          state.sessionId = 's_0badf00d';
          send(
            ws,
            'pair-result',
            {
              ok: true,
              sessionId: state.sessionId,
              roomId: MOCK_ROOM.roomId,
              peer: state.receiver ? peerOf(state.receiver) : undefined,
              offerDeadlineMs: 30000,
            },
            message.id,
          );
          if (state.receiver) {
            send(state.receiver, 'pair-result', {
              ok: true,
              sessionId: state.sessionId,
              roomId: MOCK_ROOM.roomId,
              peer: peerOf(ws),
              offerDeadlineMs: 30000,
            });
            send(state.receiver, 'peer-joined', {
              sessionId: state.sessionId,
              peer: peerOf(ws),
            });
          }
          break;
        }
        case 'qr': {
          if (ws.role !== 'receiver') {
            send(ws, 'error', { code: 'ROLE_CONFLICT', message: 'only a receiver requests QR' }, message.id);
            break;
          }
          const rotate = message.payload?.action === 'rotate';
          if (rotate) {
            MOCK_ROOM.pin = MOCK_ROOM.pin === '4821' ? '7355' : '4821';
            MOCK_ROOM.code = MOCK_ROOM.code === '9F3KQ2' ? '7Y4NP8' : '9F3KQ2';
          }
          send(
            ws,
            'qr-payload',
            {
              uri: `smartmirror://pair?v=0.1&ip=127.0.0.1&port=8787&room=${MOCK_ROOM.roomId}&code=${MOCK_ROOM.code}&name=Mock%20Web%20Receiver`,
              roomId: MOCK_ROOM.roomId,
              code: MOCK_ROOM.code,
              pin: MOCK_ROOM.pin,
              expiresAt: Date.now() + 300000,
            },
            message.id,
          );
          break;
        }
        case 'create-offer': {
          if (ws.role !== 'sender' || !state.paired) {
            send(ws, 'error', { code: 'NOT_PAIRED', message: 'not paired' }, message.id);
            break;
          }
          sendFrom(state.receiver, 'create-offer', message.payload, peerOf(ws));
          break;
        }
        case 'answer': {
          if (ws.role !== 'receiver' || !state.paired) {
            send(ws, 'error', { code: 'NOT_PAIRED', message: 'not paired' }, message.id);
            break;
          }
          sendFrom(state.sender, 'answer', message.payload, peerOf(ws));
          break;
        }
        case 'ice': {
          if (!state.paired) {
            send(ws, 'error', { code: 'NOT_PAIRED', message: 'not paired' }, message.id);
            break;
          }
          const target = other(ws);
          if (target) sendFrom(target, 'ice', message.payload, peerOf(ws));
          break;
        }
        case 'ping':
          send(ws, 'pong', message.payload ?? {}, message.id);
          break;
        case 'pong':
          break;
        case 'bye': {
          const target = other(ws);
          const sessionId = state.sessionId;
          resetRoom();
          if (target) {
            send(target, 'peer-left', { sessionId, reason: 'bye' });
          }
          break;
        }
        case 'leave':
          ws.close(1000, 'leave');
          break;
        default:
          send(ws, 'error', { code: 'UNKNOWN_TYPE', message: `unknown ${message.type}` }, message.id);
          break;
      }
    });

    ws.on('close', () => {
      if (state.receiver === ws) state.receiver = null;
      if (state.sender === ws) state.sender = null;
      resetRoom();
    });
  });

  return {
    url: `ws://127.0.0.1:${wss.address().port}/ws`,
    port: wss.address().port,
    state,
    room: MOCK_ROOM,
    async close() {
      for (const client of wss.clients) client.terminate();
      await new Promise((resolve) => wss.close(resolve));
    },
  };
}
