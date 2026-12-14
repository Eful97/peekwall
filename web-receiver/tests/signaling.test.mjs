import { test } from 'node:test';
import assert from 'node:assert/strict';

import { SignalingClient } from '../dist/signaling.js';
import { createLogCapture, createSocketFactory, waitFor } from './helpers/fake-socket.mjs';

const NOW = 1_700_000_000_000;
const QR_URI =
  'smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV';

function welcome(payloadOverrides = {}) {
  return {
    v: '0.1',
    type: 'welcome',
    id: 's-101',
    replyTo: 'm-1',
    payload: {
      peerId: 'p_1234abcd',
      roomId: 'A7K2',
      pin: '4821',
      code: '9F3KQ2',
      qr: QR_URI,
      expiresIn: 300,
      server: { name: 'SmartMirror', version: '0.1.0' },
      ...payloadOverrides,
    },
  };
}

const SENDER_PEER = {
  peerId: 'p_00000002',
  role: 'sender',
  device: { name: 'Pixel 8', platform: 'android', appVersion: '0.1.0' },
};

function pairResult(ok, extra = {}) {
  const payload = ok
    ? {
        ok: true,
        sessionId: 's_1234abcd',
        roomId: 'A7K2',
        peer: SENDER_PEER,
        offerDeadlineMs: 30000,
      }
    : { ok: false, reason: 'BAD_PIN', attemptsRemaining: 4, retryAfterMs: 0 };
  return {
    v: '0.1',
    type: 'pair-result',
    id: 's-102',
    payload: { ...payload, ...extra },
  };
}

function offer() {
  return {
    v: '0.1',
    type: 'create-offer',
    id: 's-103',
    from: SENDER_PEER,
    payload: {
      sdp: { type: 'offer', sdp: 'v=0\r\ns=-\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n' },
      media: { video: true, audio: true, width: 1280, height: 720, fps: 30 },
    },
  };
}

function ice(candidate) {
  return { v: '0.1', type: 'ice', id: 's-104', payload: { candidate } };
}

function setup(overrides = {}) {
  const { sockets, factory } = createSocketFactory();
  const capture = createLogCapture();
  const client = new SignalingClient({
    url: 'ws://test-host:8787/ws',
    device: { name: 'Web Receiver' },
    socketFactory: factory,
    logger: capture.logger,
    now: () => NOW,
    welcomeRetryDelayMs: 0,
    ...overrides,
  });
  client.connect();
  const socket = sockets[0];
  socket.open();
  return { client, socket, sockets, capture };
}

test('connect requests the subprotocol and sends a receiver join envelope', () => {
  const { socket } = setup();

  assert.deepEqual(socket.protocols, ['smartmirror.v0.1']);
  const joins = socket.messagesOfType('join');
  assert.equal(joins.length, 1);
  const join = joins[0];
  assert.equal(join.v, '0.1');
  assert.equal(join.type, 'join');
  assert.match(join.id, /^[A-Za-z0-9_-]{1,64}$/);
  assert.equal(join.payload.role, 'receiver');
  assert.equal(join.payload.device.name, 'Web Receiver');
  assert.equal(join.payload.device.platform, 'web');
  assert.equal(join.payload.device.appVersion, '0.1.0');
  assert.ok(Array.isArray(join.payload.capabilities));
  assert.equal(join.from, undefined);
  assert.equal(join.replyTo, undefined);
});

test('welcome is parsed into room, PIN, code, QR and expiry', () => {
  const { client, socket } = setup();
  const states = [];
  client.on('state', (event) => states.push(event.state));

  socket.receive(welcome());

  assert.equal(client.state, 'joined');
  assert.equal(client.peerId, 'p_1234abcd');
  assert.equal(client.roomId, 'A7K2');
  assert.equal(client.pin, '4821');
  assert.equal(client.code, '9F3KQ2');
  assert.equal(client.qr, QR_URI);
  assert.equal(client.welcome?.expiresIn, 300);
  assert.equal(client.welcome?.expiresAt, NOW + 300_000);
  assert.deepEqual(states, ['joined']);
});

test('a receiver welcome with roomId:null is retried exactly once, then surfaced as an error', async () => {
  const { client, sockets } = setup();
  const errors = [];
  client.on('error', (error) => errors.push(error));

  sockets[0].receive(welcome({ roomId: null }));
  await waitFor(() => sockets.length === 2, 1000, 'welcome retry socket');
  assert.equal(sockets.length, 2);

  sockets[1].open();
  assert.equal(sockets[1].messagesOfType('join').length, 1);
  sockets[1].receive(welcome({ roomId: null }));

  await waitFor(() => errors.length === 1, 1000, 'invalid welcome error');
  assert.equal(errors[0].code, 'INTERNAL');
  assert.equal(client.state, 'closed');
  assert.equal(sockets.length, 2);
});

test('disconnect cancels a pending invalid-welcome retry', async () => {
  const { client, sockets } = setup({ welcomeRetryDelayMs: 20 });
  sockets[0].receive(welcome({ roomId: null }));
  client.disconnect();
  await new Promise((resolve) => setTimeout(resolve, 60));
  assert.equal(sockets.length, 1);
  assert.equal(client.state, 'closed');
});

test('pair-result ok:true moves to paired with session and peer', () => {
  const { client, socket } = setup();
  const results = [];
  client.on('pair-result', (result) => results.push(result));
  socket.receive(welcome());
  socket.receive(pairResult(true));

  assert.equal(client.state, 'paired');
  assert.equal(client.sessionId, 's_1234abcd');
  assert.equal(client.peer?.device.name, 'Pixel 8');
  assert.equal(results.length, 1);
  assert.equal(results[0].ok, true);
  assert.equal(results[0].sessionId, 's_1234abcd');
});

test('pair-result ok:false keeps the socket and state joined', () => {
  const { client, socket } = setup();
  const results = [];
  client.on('pair-result', (result) => results.push(result));
  socket.receive(welcome());
  socket.receive(pairResult(false));

  assert.equal(client.state, 'joined');
  assert.equal(socket.readyState, 1);
  assert.equal(results[0].ok, false);
  assert.equal(results[0].reason, 'BAD_PIN');
  assert.equal(results[0].attemptsRemaining, 4);
  assert.equal(client.sessionId, null);
});

test('ping is answered with pong echoing t, without replyTo', () => {
  const { socket } = setup();
  socket.receive({ v: '0.1', type: 'ping', id: 's-ping', payload: { t: 123456789 } });

  const pongs = socket.messagesOfType('pong');
  assert.equal(pongs.length, 1);
  assert.deepEqual(pongs[0].payload, { t: 123456789 });
  assert.equal(pongs[0].replyTo, undefined);
  assert.match(pongs[0].id, /^[A-Za-z0-9_-]{1,64}$/);
});

test('unknown message types are ignored without closing the socket', () => {
  const { client, socket, capture } = setup();
  socket.receive(welcome());
  const before = socket.sent.length;
  socket.receive({ v: '0.1', type: 'gallery-manifest', id: 's-unknown', payload: { items: [] } });

  assert.equal(socket.sent.length, before);
  assert.equal(socket.readyState, 1);
  assert.equal(client.state, 'joined');
  assert.ok(
    capture.records.some((record) => record.message.includes('unknown message type')),
    'unknown type is recorded at debug level',
  );
});

test('qr rotation sends action:rotate and applies the fresh secrets', () => {
  const { client, socket } = setup();
  socket.receive(welcome());
  const events = [];
  client.on('qr-payload', (payload) => events.push(payload));

  assert.equal(client.rotateQr(), true);
  const requests = socket.messagesOfType('qr');
  assert.equal(requests.length, 1);
  assert.deepEqual(requests[0].payload, { action: 'rotate' });

  const newUri =
    'smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=7Y4NP8&name=Living%20Room%20TV';
  socket.receive({
    v: '0.1',
    type: 'qr-payload',
    id: 's-105',
    payload: { uri: newUri, roomId: 'A7K2', code: '7Y4NP8', pin: '7355', expiresAt: NOW + 200_000 },
  });

  assert.equal(client.pin, '7355');
  assert.equal(client.code, '7Y4NP8');
  assert.equal(client.qr, newUri);
  assert.equal(events[0].pin, '7355');
  assert.equal(events[0].expiresAt, NOW + 200_000);

  assert.equal(client.requestQr(), true);
  assert.deepEqual(socket.messagesOfType('qr').at(-1).payload, { action: 'request' });
});

test('create-offer is surfaced and sendAnswer sends the opaque answer', () => {
  const { client, socket } = setup();
  socket.receive(welcome());
  socket.receive(pairResult(true));

  const offers = [];
  client.on('offer', (payload) => offers.push(payload));
  socket.receive(offer());

  assert.equal(client.state, 'negotiating');
  assert.equal(offers.length, 1);
  assert.equal(offers[0].from?.role, 'sender');
  assert.equal(offers[0].media?.width, 1280);
  assert.equal(offers[0].media?.fps, 30);
  assert.match(offers[0].sdp.sdp, /^v=0/);

  assert.equal(client.sendAnswer({ type: 'answer', sdp: 'v=0\r\nanswer\r\n' }), true);
  const answers = socket.messagesOfType('answer');
  assert.equal(answers.length, 1);
  assert.deepEqual(answers[0].payload, { sdp: { type: 'answer', sdp: 'v=0\r\nanswer\r\n' } });
  assert.equal(answers[0].from, undefined);
  assert.equal(answers[0].replyTo, undefined);
});

test('answer is suppressed before pairing', () => {
  const { client, socket } = setup();
  socket.receive(welcome());

  assert.equal(client.sendAnswer({ type: 'answer', sdp: 'v=0\r\nanswer\r\n' }), false);
  assert.equal(socket.messagesOfType('answer').length, 0);
  assert.equal(client.state, 'joined');
});

test('ICE is emitted in order, including candidate:null, and outbound ICE is paired-only', () => {
  const { client, socket } = setup();
  socket.receive(welcome());
  socket.receive(pairResult(true));

  const received = [];
  client.on('ice', (payload) => received.push(payload.candidate));
  socket.receive(ice({ candidate: 'candidate:1 1 udp 1 192.168.1.42 5000 typ host', sdpMid: '0', sdpMLineIndex: 0 }));
  socket.receive(ice(null));

  assert.equal(received.length, 2);
  assert.equal(received[0].candidate.includes('candidate:1'), true);
  assert.equal(received[1], null);

  assert.equal(
    client.sendIce({
      candidate: 'candidate:2 1 udp 1 192.168.1.42 5001 typ host',
      sdpMid: '0',
      sdpMLineIndex: 0,
    }),
    true,
  );
  assert.equal(socket.messagesOfType('ice').length, 1);

  client.dispose();
  const unpaired = setup();
  unpaired.socket.receive(welcome());
  assert.equal(unpaired.client.sendIce(null), false);
});

test('peer-left with disconnect returns to joined and keeps the room', () => {
  const { client, socket } = setup();
  socket.receive(welcome());
  socket.receive(pairResult(true));
  const events = [];
  client.on('peer-left', (event) => events.push(event));

  socket.receive({
    v: '0.1',
    type: 'peer-left',
    id: 's-106',
    payload: { sessionId: 's_1234abcd', reason: 'disconnect' },
  });

  assert.equal(client.state, 'joined');
  assert.equal(socket.readyState, 1);
  assert.equal(events[0].reason, 'disconnect');
  assert.equal(events[0].roomDestroyed, false);
  assert.equal(client.roomId, 'A7K2');
});

test('peer-left with bye marks the room destroyed', () => {
  const { client, socket } = setup();
  socket.receive(welcome());
  socket.receive(pairResult(true));
  const events = [];
  client.on('peer-left', (event) => events.push(event));

  socket.receive({ v: '0.1', type: 'peer-left', id: 's-107', payload: { reason: 'bye' } });

  assert.equal(client.state, 'joined');
  assert.equal(events[0].roomDestroyed, true);
});

test('bye leaves the socket open and returns to joined', () => {
  const { client, socket } = setup();
  socket.receive(welcome());
  socket.receive(pairResult(true));

  assert.equal(client.bye('user-stopped'), true);
  const byes = socket.messagesOfType('bye');
  assert.equal(byes.length, 1);
  assert.deepEqual(byes[0].payload, { reason: 'user-stopped' });
  assert.equal(client.state, 'joined');
  assert.equal(client.sessionId, null);
  assert.equal(socket.readyState, 1);
});

test('fatal server errors surface and close the socket with 1008', () => {
  const { client, socket } = setup();
  const errors = [];
  client.on('error', (error) => errors.push(error));

  socket.receive({
    v: '0.1',
    type: 'error',
    id: 's-108',
    payload: { code: 'BAD_VERSION', message: 'update required', retryable: false },
  });

  assert.equal(errors.length, 1);
  assert.equal(errors[0].code, 'BAD_VERSION');
  assert.equal(errors[0].fatal, true);
  assert.equal(client.state, 'closed');
  assert.equal(socket.closed.code, 1008);
});

test('a frame with a newer protocol major is refused', () => {
  const { client, socket } = setup();
  const errors = [];
  client.on('error', (error) => errors.push(error));

  socket.receive({ v: '1.0', type: 'welcome', id: 's-109', payload: { roomId: 'A7K2' } });

  assert.equal(errors[0].code, 'BAD_VERSION');
  assert.equal(errors[0].fatal, true);
  assert.equal(socket.closed.code, 1008);
  assert.equal(client.state, 'closed');
});

test('malformed frames are ignored without throwing', () => {
  const { client, socket } = setup();
  socket.receive('{not json');
  socket.receive({ v: '0.1' });
  socket.receive({ v: '0.1', type: 'pong', id: 's-111', payload: {} });

  assert.equal(client.state, 'connecting');
  assert.equal(socket.readyState, 1);
});

test('PIN and code are never written to the info log', () => {
  const { client, socket, capture } = setup();
  socket.receive(welcome());
  socket.receive(pairResult(true));
  client.rotateQr();
  socket.receive({
    v: '0.1',
    type: 'qr-payload',
    id: 's-110',
    payload: {
      uri: 'smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=7Y4NP8',
      roomId: 'A7K2',
      code: '7Y4NP8',
      pin: '7355',
    },
  });

  const serialized = JSON.stringify(capture.records);
  assert.equal(serialized.includes('4821'), false, 'original PIN must not be logged');
  assert.equal(serialized.includes('7355'), false, 'rotated PIN must not be logged');
  assert.equal(serialized.includes('9F3KQ2'), false, 'original code must not be logged');
  assert.equal(serialized.includes('7Y4NP8'), false, 'rotated code must not be logged');
  assert.equal(serialized.includes('code='), false, 'QR code parameter must not be logged');

  const infoOnly = JSON.stringify(capture.records.filter((record) => record.level === 'info'));
  assert.equal(infoOnly.includes('4821'), false);
  assert.equal(infoOnly.includes('9F3KQ2'), false);
});
