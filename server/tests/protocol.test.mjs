/**
 * Integration + unit tests for the SmartMirror signaling server v0.1.
 *
 * These tests exercise the real WebSocket transport against a server bound to
 * an ephemeral port (the same code path as `npm start`), and cover the
 * happy-path QR pairing / SDP / ICE relay transcript plus PIN lockout,
 * validation, rate limiting and heartbeat enforcement.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import WebSocket from 'ws';

import { createSignalingServer, SILENT_LOGGER } from '../dist/server.js';
import { generateCode, generatePin, isTrivialPin } from '../dist/rooms.js';
import {
  PROTOCOL_VERSION,
  SUBPROTOCOL,
  buildQrUri,
  parseEnvelope,
} from '../dist/protocol.js';

let messageSequence = 0;
function nextId(prefix = 'm') {
  messageSequence += 1;
  return `${prefix}-${messageSequence}`;
}

class Client {
  constructor(ws) {
    this.ws = ws;
    this.queue = [];
    this.waiters = [];
    this.closed = new Promise((resolve) => {
      ws.once('close', (code, reason) => resolve({ code, reason: reason.toString() }));
    });
    ws.on('message', (data, isBinary) => {
      assert.equal(isBinary, false, 'server must send text frames');
      const message = JSON.parse(data.toString('utf8'));
      const waiterIndex = this.waiters.findIndex(
        (waiter) => waiter.type === message.type && waiter.predicate(message),
      );
      if (waiterIndex >= 0) {
        const [waiter] = this.waiters.splice(waiterIndex, 1);
        clearTimeout(waiter.timer);
        waiter.resolve(message);
        return;
      }
      this.queue.push(message);
    });
  }

  static connect(port, { subprotocol = SUBPROTOCOL, path = '/ws' } = {}) {
    return new Promise((resolve, reject) => {
      const url = `ws://127.0.0.1:${port}${path}`;
      const ws = subprotocol === null ? new WebSocket(url) : new WebSocket(url, subprotocol);
      const client = new Client(ws);
      const timer = setTimeout(() => {
        ws.terminate();
        reject(new Error(`timed out connecting to ${url}`));
      }, 3000);
      ws.once('open', () => {
        clearTimeout(timer);
        resolve(client);
      });
      ws.once('error', (error) => {
        clearTimeout(timer);
        reject(error);
      });
    });
  }

  sendRaw(object) {
    this.ws.send(JSON.stringify(object));
  }

  send(type, payload = {}) {
    const id = nextId();
    this.sendRaw({ v: PROTOCOL_VERSION, type, id, payload });
    return id;
  }

  next(type, { predicate = () => true, timeout = 2000 } = {}) {
    const index = this.queue.findIndex(
      (message) => message.type === type && predicate(message),
    );
    if (index >= 0) {
      const [message] = this.queue.splice(index, 1);
      return Promise.resolve(message);
    }
    return new Promise((resolve, reject) => {
      const waiter = { type, predicate, resolve, timer: null };
      waiter.timer = setTimeout(() => {
        this.waiters = this.waiters.filter((candidate) => candidate !== waiter);
        const seen = this.queue.map((message) => message.type).join(', ') || 'none';
        reject(new Error(`timed out waiting for "${type}"; queued messages: ${seen}`));
      }, timeout);
      this.waiters.push(waiter);
    });
  }

  close() {
    this.ws.close();
  }
}

function waitFor(promise, timeoutMs, label) {
  return Promise.race([
    promise,
    new Promise((_, reject) => {
      const timer = setTimeout(() => reject(new Error(`timed out: ${label}`)), timeoutMs);
      timer.unref?.();
    }),
  ]);
}

async function startServer(t, overrides = {}) {
  const server = await createSignalingServer({
    port: 0,
    host: '127.0.0.1',
    logger: SILENT_LOGGER,
    ...overrides,
  });
  t.after(async () => {
    await server.close();
  });
  return server;
}

async function joinReceiver(port, name = 'Living Room TV') {
  const client = await Client.connect(port);
  client.send('join', {
    role: 'receiver',
    device: { name, platform: 'fireos', appVersion: '0.1.0', model: 'AFTKA' },
    capabilities: ['h264', 'vp8', 'opus', 'audio'],
  });
  const welcome = await client.next('welcome');
  return { client, welcome };
}

async function joinSender(port, name = 'Pixel 8') {
  const client = await Client.connect(port);
  client.send('join', {
    role: 'sender',
    device: { name, platform: 'android', appVersion: '0.1.0', model: 'Pixel 8' },
    capabilities: ['h264', 'opus'],
  });
  const welcome = await client.next('welcome');
  return { client, welcome };
}

// ---------------------------------------------------------------------------
// Unit-level contract checks
// ---------------------------------------------------------------------------

test('PIN/code generation honours the contract', () => {
  for (let index = 0; index < 2000; index += 1) {
    const pin = generatePin();
    assert.match(pin, /^\d{4}$/);
    assert.ok(Number(pin) >= 1000 && Number(pin) <= 9999);
    assert.equal(isTrivialPin(pin), false, `trivial PIN generated: ${pin}`);
  }
  for (const trivial of ['0000', '1111', '1234', '4321', '2222', '6789', '9876']) {
    assert.equal(isTrivialPin(trivial), true);
  }

  for (let index = 0; index < 2000; index += 1) {
    const code = generateCode();
    assert.match(code, /^[0-9A-HJKMNP-TV-Z]{6}$/);
    assert.doesNotMatch(code, /[ILOU]/);
  }
});

test('envelope parsing rejects malformed frames and strips client-only fields', () => {
  const valid = parseEnvelope(
    JSON.stringify({
      v: '0.1',
      type: 'join',
      id: 'm-1',
      payload: {},
      from: { peerId: 'p_00000000', role: 'sender' },
      replyTo: 'spoofed',
    }),
  );
  assert.equal(valid.ok, true);
  assert.equal(valid.envelope.from, undefined);
  assert.equal(valid.envelope.replyTo, undefined);

  const badId = parseEnvelope(JSON.stringify({ v: '0.1', type: 'join', id: 'bad id!', payload: {} }));
  assert.equal(badId.ok, false);
  assert.equal(badId.code, 'BAD_MESSAGE');

  const missingPayload = parseEnvelope(JSON.stringify({ v: '0.1', type: 'join', id: 'm-1' }));
  assert.equal(missingPayload.ok, false);
  assert.equal(missingPayload.code, 'BAD_MESSAGE');

  const badVersion = parseEnvelope(JSON.stringify({ v: '1.0', type: 'join', id: 'm-1', payload: {} }));
  assert.equal(badVersion.ok, false);
  assert.equal(badVersion.code, 'BAD_VERSION');
  assert.equal(badVersion.closeCode, 1008);

  const notJson = parseEnvelope('{nope');
  assert.equal(notJson.ok, false);
  assert.equal(notJson.code, 'BAD_MESSAGE');
  assert.equal(notJson.closeCode, 1002);
});

test('QR URI carries every required pairing parameter', () => {
  const uri = buildQrUri({
    ip: '192.168.1.42',
    port: 8787,
    roomId: 'A7K2',
    code: '9F3KQ2',
    name: 'Living Room TV',
  });
  assert.equal(
    uri,
    'smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV',
  );
});

// ---------------------------------------------------------------------------
// Happy path (§9.1)
// ---------------------------------------------------------------------------

test('QR pairing relays offer, answer, ICE both ways, then bye (happy path)', async (t) => {
  const server = await startServer(t);

  const { client: receiver, welcome: receiverWelcome } = await joinReceiver(server.port);
  const roomId = receiverWelcome.payload.roomId;
  const pin = receiverWelcome.payload.pin;
  const code = receiverWelcome.payload.code;

  assert.match(roomId, /^[0-9A-Z]{4}$/);
  assert.match(pin, /^\d{4}$/);
  assert.equal(isTrivialPin(pin), false);
  assert.match(code, /^[0-9A-HJKMNP-TV-Z]{6}$/);
  assert.equal(receiverWelcome.payload.expiresIn, 300);
  assert.equal(receiverWelcome.payload.server.version, '0.1.0');
  assert.ok(receiverWelcome.payload.qr.startsWith('smartmirror://pair?'));
  assert.ok(receiverWelcome.payload.qr.includes(`room=${roomId}`));
  assert.ok(receiverWelcome.payload.qr.includes(`code=${code}`));
  assert.ok(receiverWelcome.payload.qr.includes(`port=${server.port}`));
  // The QR must advertise the server, not the receiver (they are different hosts
  // in the documented deployment). This test connects over loopback, so both are
  // 127.0.0.1; the important part is that localAddress is used at all.
  assert.ok(receiverWelcome.payload.qr.includes('ip=127.0.0.1'));

  const { client: sender, welcome: senderWelcome } = await joinSender(server.port);
  assert.equal(senderWelcome.payload.roomId, null);
  const listedRoom = senderWelcome.payload.rooms.find((room) => room.roomId === roomId);
  assert.ok(listedRoom, 'sender welcome must list the open room');
  assert.equal(listedRoom.name, 'Living Room TV');
  assert.equal(listedRoom.platform, 'fireos');
  assert.equal(listedRoom.busy, false);
  assert.deepEqual(listedRoom.pairing, ['qr', 'pin']);

  // Liveness works on any joined socket.
  const pingId = receiver.send('ping', { t: 1762754460000 });
  const pong = await receiver.next('pong');
  assert.equal(pong.replyTo, pingId);
  assert.equal(pong.payload.t, 1762754460000);

  // Pair by QR; the sender sends the code lower-case to prove case-insensitivity.
  sender.send('pair-pin', { method: 'qr', roomId, code: code.toLowerCase() });
  const senderPairResult = await sender.next('pair-result');
  assert.equal(senderPairResult.payload.ok, true);
  assert.match(senderPairResult.payload.sessionId, /^s_[0-9a-f]{8}$/);
  assert.equal(senderPairResult.payload.roomId, roomId);
  assert.equal(senderPairResult.payload.peer.role, 'receiver');
  assert.equal(senderPairResult.payload.peer.device.name, 'Living Room TV');
  assert.equal(senderPairResult.payload.offerDeadlineMs, 30000);

  const receiverPairResult = await receiver.next('pair-result');
  assert.equal(receiverPairResult.payload.ok, true);
  assert.equal(receiverPairResult.payload.sessionId, senderPairResult.payload.sessionId);
  assert.equal(receiverPairResult.payload.peer.role, 'sender');

  const peerJoined = await receiver.next('peer-joined');
  assert.equal(peerJoined.payload.sessionId, senderPairResult.payload.sessionId);
  assert.equal(peerJoined.payload.peer.peerId, senderWelcome.payload.peerId);

  const offerSdp = 'v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n';
  sender.send('create-offer', {
    sdp: { type: 'offer', sdp: offerSdp },
    media: { video: true, audio: true, width: 1280, height: 720, fps: 30, maxBitrateKbps: 2500 },
  });
  const offer = await receiver.next('create-offer');
  assert.equal(offer.from.peerId, senderWelcome.payload.peerId);
  assert.equal(offer.from.role, 'sender');
  assert.equal(offer.from.device.name, 'Pixel 8');
  assert.equal(offer.payload.sdp.sdp, offerSdp);
  assert.equal(offer.payload.media.width, 1280);

  const answerSdp = 'v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n';
  receiver.send('answer', { sdp: { type: 'answer', sdp: answerSdp } });
  const answer = await sender.next('answer');
  assert.equal(answer.from.peerId, receiverWelcome.payload.peerId);
  assert.equal(answer.from.role, 'receiver');
  assert.equal(answer.payload.sdp.sdp, answerSdp);

  const senderCandidate = {
    candidate: 'candidate:842163049 1 udp 1677729535 192.168.1.42 54321 typ host generation 0',
    sdpMid: '0',
    sdpMLineIndex: 0,
    usernameFragment: '4a1b',
  };
  sender.send('ice', { candidate: senderCandidate });
  const iceToReceiver = await receiver.next('ice');
  assert.equal(iceToReceiver.from.role, 'sender');
  assert.deepEqual(iceToReceiver.payload.candidate, senderCandidate);

  receiver.send('ice', { candidate: null });
  const iceToSender = await sender.next('ice');
  assert.equal(iceToSender.from.role, 'receiver');
  assert.equal(iceToSender.payload.candidate, null);

  sender.send('bye', { reason: 'user-stopped' });
  const peerLeft = await receiver.next('peer-left');
  assert.equal(peerLeft.payload.reason, 'bye');
  assert.equal(peerLeft.payload.sessionId, senderPairResult.payload.sessionId);
  assert.equal(server.roomCount, 0);

  // bye destroys the room but keeps both sockets usable in the joined state.
  receiver.send('ping', { t: 99 });
  const pongAfterBye = await receiver.next('pong');
  assert.equal(pongAfterBye.payload.t, 99);
});

// ---------------------------------------------------------------------------
// Reconnect grace
// ---------------------------------------------------------------------------

test('sender disconnect keeps the room for grace and a new sender can re-pair', async (t) => {
  const server = await startServer(t, { reconnectGraceMs: 1000 });
  const { client: receiver, welcome } = await joinReceiver(server.port);
  const roomId = welcome.payload.roomId;
  const pin = welcome.payload.pin;

  const { client: firstSender } = await joinSender(server.port, 'First Phone');
  firstSender.send('pair-pin', { method: 'pin', roomId, pin });
  const firstPairing = await firstSender.next('pair-result');
  assert.equal(firstPairing.payload.ok, true);
  await receiver.next('pair-result');
  await receiver.next('peer-joined');

  // While paired, the room is advertised as busy.
  const { client: replacement, welcome: replacementWelcome } = await joinSender(
    server.port,
    'Replacement Phone',
  );
  const busyRoom = replacementWelcome.payload.rooms.find((room) => room.roomId === roomId);
  assert.ok(busyRoom);
  assert.equal(busyRoom.busy, true);

  firstSender.close();
  const peerLeft = await receiver.next('peer-left');
  assert.equal(peerLeft.payload.reason, 'disconnect');
  assert.equal(peerLeft.payload.sessionId, firstPairing.payload.sessionId);
  assert.equal(server.roomCount, 1, 'room must survive the sender disconnect');

  replacement.send('pair-pin', { method: 'pin', roomId, pin });
  const rePaired = await replacement.next('pair-result');
  assert.equal(rePaired.payload.ok, true);
  assert.notEqual(rePaired.payload.sessionId, firstPairing.payload.sessionId);

  const receiverRepaired = await receiver.next('pair-result');
  assert.equal(receiverRepaired.payload.ok, true);
  assert.equal(receiverRepaired.payload.sessionId, rePaired.payload.sessionId);
  await receiver.next('peer-joined');
});

// ---------------------------------------------------------------------------
// QR rotation
// ---------------------------------------------------------------------------

test('qr rotate rotates PIN+code and invalidates the old QR code', async (t) => {
  const server = await startServer(t);
  const { client: receiver, welcome } = await joinReceiver(server.port);
  const roomId = welcome.payload.roomId;
  const { client: sender } = await joinSender(server.port);

  receiver.send('qr', { action: 'rotate' });
  const rotated = await receiver.next('qr-payload');
  assert.notEqual(rotated.payload.pin, welcome.payload.pin);
  assert.notEqual(rotated.payload.code, welcome.payload.code);
  assert.ok(rotated.payload.uri.includes(`code=${rotated.payload.code}`));
  assert.match(rotated.payload.pin, /^\d{4}$/);
  assert.match(rotated.payload.code, /^[0-9A-HJKMNP-TV-Z]{6}$/);

  sender.send('pair-pin', { method: 'qr', roomId, code: welcome.payload.code });
  const stale = await sender.next('pair-result');
  assert.equal(stale.payload.ok, false);
  assert.equal(stale.payload.reason, 'BAD_CODE');

  sender.send('pair-pin', { method: 'qr', roomId, code: rotated.payload.code });
  const paired = await sender.next('pair-result');
  assert.equal(paired.payload.ok, true);
});

// ---------------------------------------------------------------------------
// PIN failures and lockout (§9.2)
// ---------------------------------------------------------------------------

test('wrong PIN counts down, 5th failure locks and rotates PIN+code', async (t) => {
  const server = await startServer(t, {
    pinLockoutMs: 250,
    pinWindowMs: 5000,
  });

  const { client: receiver, welcome: receiverWelcome } = await joinReceiver(server.port);
  const { client: sender } = await joinSender(server.port);
  const roomId = receiverWelcome.payload.roomId;
  const oldPin = receiverWelcome.payload.pin;
  const oldCode = receiverWelcome.payload.code;
  const wrongPin = oldPin === '1000' ? '1001' : '1000';

  for (let attempt = 1; attempt <= 4; attempt += 1) {
    sender.send('pair-pin', { method: 'pin', roomId, pin: wrongPin });
    const result = await sender.next('pair-result');
    assert.equal(result.payload.ok, false);
    assert.equal(result.payload.reason, 'BAD_PIN');
    assert.equal(result.payload.attemptsRemaining, 5 - attempt);
    assert.equal(result.payload.retryAfterMs, 0);
  }

  sender.send('pair-pin', { method: 'pin', roomId, pin: wrongPin });
  const locked = await sender.next('pair-result');
  assert.equal(locked.payload.ok, false);
  assert.equal(locked.payload.reason, 'PIN_LOCKED');
  assert.equal(locked.payload.attemptsRemaining, 0);
  assert.ok(locked.payload.retryAfterMs > 0 && locked.payload.retryAfterMs <= 250);

  // §9.2: the lockout is also surfaced as an error envelope with retryAfterMs.
  const lockError = await sender.next('error', {
    predicate: (message) => message.payload.code === 'PIN_LOCKED',
  });
  assert.equal(lockError.payload.retryable, true);
  assert.ok(lockError.payload.details.retryAfterMs > 0);

  const rotated = await receiver.next('qr-payload');
  assert.notEqual(rotated.payload.pin, oldPin, 'lockout must rotate the PIN');
  assert.notEqual(rotated.payload.code, oldCode, 'lockout must rotate the QR code');
  assert.ok(rotated.payload.uri.includes(`code=${rotated.payload.code}`));
  assert.equal(rotated.payload.roomId, roomId);

  // Correct old PIN is still refused while locked.
  sender.send('pair-pin', { method: 'pin', roomId, pin: oldPin });
  const stillLocked = await sender.next('pair-result');
  assert.equal(stillLocked.payload.reason, 'PIN_LOCKED');

  // Lockout expires; the fresh PIN from the pushed qr-payload pairs.
  await new Promise((resolve) => setTimeout(resolve, 320));
  sender.send('pair-pin', { method: 'pin', roomId, pin: rotated.payload.pin });
  const success = await sender.next('pair-result');
  assert.equal(success.payload.ok, true);
  assert.match(success.payload.sessionId, /^s_[0-9a-f]{8}$/);
});

// ---------------------------------------------------------------------------
// PIN pairing + documented error codes
// ---------------------------------------------------------------------------

test('PIN pairing succeeds and violations use the documented codes', async (t) => {
  const server = await startServer(t);
  const { client: receiver, welcome: receiverWelcome } = await joinReceiver(server.port);
  const { client: sender, welcome: senderWelcome } = await joinSender(server.port);
  const roomId = receiverWelcome.payload.roomId;

  // Role conflict: receiver cannot request a QR payload? It can. Sender cannot.
  sender.send('qr', { action: 'request' });
  const roleConflict = await sender.next('error');
  assert.equal(roleConflict.payload.code, 'ROLE_CONFLICT');

  // Unknown room is a pairing failure, not a transport error.
  sender.send('pair-pin', { method: 'qr', roomId: 'ZZZZ', code: 'ZZZZZZ' });
  const roomMissing = await sender.next('pair-result');
  assert.equal(roomMissing.payload.ok, false);
  assert.equal(roomMissing.payload.reason, 'ROOM_NOT_FOUND');

  // Wrong code before pairing.
  sender.send('pair-pin', { method: 'qr', roomId, code: 'ZZZZZZ' });
  const badCode = await sender.next('pair-result');
  assert.equal(badCode.payload.ok, false);
  assert.equal(badCode.payload.reason, 'BAD_CODE');
  assert.equal(badCode.payload.attemptsRemaining, 4);

  // Correct PIN.
  sender.send('pair-pin', { method: 'pin', roomId, pin: receiverWelcome.payload.pin });
  const paired = await sender.next('pair-result');
  assert.equal(paired.payload.ok, true);
  await receiver.next('pair-result');
  await receiver.next('peer-joined');

  // A second sender cannot hijack the paired room.
  const { client: secondSender } = await joinSender(server.port, 'Second Phone');
  secondSender.send('pair-pin', { method: 'pin', roomId, pin: receiverWelcome.payload.pin });
  const alreadyPaired = await secondSender.next('pair-result');
  assert.equal(alreadyPaired.payload.ok, false);
  assert.equal(alreadyPaired.payload.reason, 'ALREADY_PAIRED');

  // Receiver-role violations.
  sender.send('answer', { sdp: { type: 'answer', sdp: 'v=0\r\n' } });
  const senderAnswer = await sender.next('error');
  assert.equal(senderAnswer.payload.code, 'ROLE_CONFLICT');

  // Unknown type is reported without dropping the socket.
  sender.send('make-coffee', {});
  const unknownType = await sender.next('error');
  assert.equal(unknownType.payload.code, 'UNKNOWN_TYPE');

  // A sender with no session cannot relay.
  secondSender.send('create-offer', { sdp: { type: 'offer', sdp: 'v=0\r\n' } });
  const notPaired = await secondSender.next('error');
  assert.equal(notPaired.payload.code, 'NOT_PAIRED');

  // Fatal version mismatch: error BAD_VERSION then close 1008.
  const badClient = await Client.connect(server.port);
  badClient.sendRaw({ v: '1.0', type: 'ping', id: 'm-bad', payload: {} });
  const versionError = await badClient.next('error');
  assert.equal(versionError.payload.code, 'BAD_VERSION');
  const closed = await waitFor(badClient.closed, 2000, 'bad-version close');
  assert.equal(closed.code, 1008);

  // Pair result payload echoes the peer identity in both directions.
  assert.equal(paired.payload.peer.peerId, receiverWelcome.payload.peerId);
  assert.equal(senderWelcome.payload.roomId, null);
  assert.match(senderWelcome.payload.peerId, /^p_[0-9a-f]{8}$/);
});

test('missing subprotocol is rejected with BAD_VERSION and close 1008', async (t) => {
  const server = await startServer(t);
  const client = await Client.connect(server.port, { subprotocol: null });
  const error = await client.next('error');
  assert.equal(error.payload.code, 'BAD_VERSION');
  const closed = await waitFor(client.closed, 2000, 'subprotocol close');
  assert.equal(closed.code, 1008);
});

test('connection must join within JOIN_TIMEOUT', async (t) => {
  const server = await startServer(t, { joinTimeoutMs: 150 });
  const client = await Client.connect(server.port);
  const error = await client.next('error');
  assert.equal(error.payload.code, 'BAD_MESSAGE');
  const closed = await waitFor(client.closed, 2000, 'join timeout close');
  assert.equal(closed.code, 1008);
});

test('pairing is dropped if create-offer misses the deadline', async (t) => {
  const server = await startServer(t, { offerDeadlineMs: 150 });
  const { client: receiver, welcome } = await joinReceiver(server.port);
  const { client: sender } = await joinSender(server.port);

  sender.send('pair-pin', { method: 'pin', roomId: welcome.payload.roomId, pin: welcome.payload.pin });
  const paired = await sender.next('pair-result');
  assert.equal(paired.payload.ok, true);
  await receiver.next('pair-result');
  await receiver.next('peer-joined');

  const deadlineError = await sender.next('error', {
    timeout: 3000,
    predicate: (message) => message.payload.code === 'NOT_PAIRED',
  });
  assert.equal(deadlineError.payload.code, 'NOT_PAIRED');

  const left = await receiver.next('peer-left', { timeout: 3000 });
  assert.equal(left.payload.reason, 'timeout');
  assert.equal(left.payload.sessionId, paired.payload.sessionId);
  assert.equal(server.roomCount, 1, 'room stays open for a retry');

  // The room is open again with the same PIN; the sender may re-pair.
  sender.send('pair-pin', { method: 'pin', roomId: welcome.payload.roomId, pin: welcome.payload.pin });
  const retry = await sender.next('pair-result');
  assert.equal(retry.payload.ok, true);
  assert.notEqual(retry.payload.sessionId, paired.payload.sessionId);
});

test('unpaired rooms expire after the TTL', async (t) => {
  const server = await startServer(t, { roomTtlUnpairedMs: 150 });
  const { client } = await joinReceiver(server.port);

  const expired = await client.next('error', {
    timeout: 3000,
    predicate: (message) => message.payload.code === 'ROOM_NOT_FOUND',
  });
  assert.equal(expired.payload.code, 'ROOM_NOT_FOUND');
  assert.equal(server.roomCount, 0);
});

// ---------------------------------------------------------------------------
// Rate limiting and heartbeat
// ---------------------------------------------------------------------------

test('flooding more than 30 msg/s yields RATE_LIMITED', async (t) => {
  const server = await startServer(t);
  const { client } = await joinReceiver(server.port);

  for (let index = 0; index < 60; index += 1) {
    client.send('ping', { t: index });
  }

  const limited = await client.next('error', {
    timeout: 3000,
    predicate: (message) => message.payload.code === 'RATE_LIMITED',
  });
  assert.equal(limited.payload.retryable, true);
  assert.equal(limited.payload.details.retryAfterMs, 1000);
});

test('silent clients are closed with 1008 after the heartbeat timeout', async (t) => {
  const server = await startServer(t, {
    heartbeatIntervalMs: 40,
    heartbeatTimeoutMs: 100,
  });
  const { client } = await joinReceiver(server.port);

  const ping = await client.next('ping', { timeout: 1500 });
  assert.equal(typeof ping.payload.t, 'number');

  // Deliberately never answer: the next heartbeat sweep closes the socket.
  const closed = await waitFor(client.closed, 3000, 'heartbeat close');
  assert.equal(closed.code, 1008);
});
