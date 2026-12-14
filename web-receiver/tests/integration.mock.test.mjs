import { test } from 'node:test';
import assert from 'node:assert/strict';
import { once } from 'node:events';

import WebSocket from 'ws';

import { SignalingClient } from '../dist/signaling.js';
import { createNodeSocket } from '../scripts/lib/node-socket.mjs';
import { MOCK_PROTOCOL, startMockServer } from './helpers/mock-server.mjs';

const OFFER_SDP =
  'v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendonly\r\n';
const ANSWER_SDP =
  'v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=recvonly\r\n';

function waitSignal(client, event, predicate = () => true, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      unsubscribe();
      reject(new Error(`timed out waiting for "${event}"`));
    }, timeoutMs);
    const unsubscribe = client.on(event, (payload) => {
      if (!predicate(payload)) return;
      clearTimeout(timer);
      unsubscribe();
      resolve(payload);
    });
  });
}

function waitSender(sender, type, predicate = () => true, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      sender.off('message', onMessage);
      reject(new Error(`timed out waiting for sender message "${type}"`));
    }, timeoutMs);
    function onMessage(raw) {
      let message;
      try {
        message = JSON.parse(raw.toString());
      } catch {
        return;
      }
      if (message.type !== type || !predicate(message)) return;
      clearTimeout(timer);
      sender.off('message', onMessage);
      resolve(message);
    }
    sender.on('message', onMessage);
  });
}

let sequence = 0;
function sendSender(sender, type, payload) {
  sequence += 1;
  sender.send(
    JSON.stringify({ v: '0.1', type, id: `m-test-${sequence}`, ts: Date.now(), payload }),
  );
}

async function connectSender(server) {
  const sender = new WebSocket(server.url, MOCK_PROTOCOL);
  await once(sender, 'open');
  const welcome = waitSender(sender, 'welcome');
  sendSender(sender, 'join', {
    role: 'sender',
    device: { name: 'Test Pixel', platform: 'android', appVersion: '0.1.0' },
    capabilities: ['h264', 'opus'],
  });
  return { sender, welcome: await welcome };
}

function createReceiver(server) {
  const client = new SignalingClient({
    url: server.url,
    device: { name: 'Test Web Receiver' },
    appVersion: '0.1.0',
    socketFactory: createNodeSocket,
    welcomeRetryDelayMs: 50,
  });
  const welcome = waitSignal(client, 'welcome');
  client.connect();
  return { client, welcome };
}

test('mock integration: QR pairing, offer/answer relay, ICE both ways and bye', async (t) => {
  const server = await startMockServer();
  t.after(() => server.close());

  const { client, welcome } = createReceiver(server);
  t.after(() => client.dispose());
  const receiverWelcome = await welcome;

  assert.equal(client.state, 'joined');
  assert.equal(receiverWelcome.roomId, server.room.roomId);
  assert.equal(receiverWelcome.pin, server.room.pin);
  assert.equal(receiverWelcome.code, server.room.code);
  assert.match(receiverWelcome.qr, /^smartmirror:\/\/pair\?/);

  const { sender, welcome: senderWelcomePromise } = await connectSender(server);
  t.after(() => sender.close());
  const senderWelcome = await senderWelcomePromise;
  assert.equal(senderWelcome.payload.roomId, null);
  assert.equal(senderWelcome.payload.rooms.length, 1);

  const senderPairPromise = waitSender(sender, 'pair-result', (message) => message.payload.ok === true);
  const receiverPairPromise = waitSignal(client, 'pair-result', (payload) => payload.ok === true);
  const peerJoinedPromise = waitSignal(client, 'peer-joined');
  sendSender(sender, 'pair-pin', {
    method: 'qr',
    roomId: receiverWelcome.roomId,
    code: receiverWelcome.code,
  });

  const senderPair = await senderPairPromise;
  const receiverPair = await receiverPairPromise;
  const peerJoined = await peerJoinedPromise;
  assert.equal(receiverPair.sessionId, senderPair.payload.sessionId);
  assert.equal(peerJoined.peer.device.name, 'Test Pixel');
  assert.equal(client.state, 'paired');

  const offerPromise = waitSignal(client, 'offer');
  sendSender(sender, 'create-offer', {
    sdp: { type: 'offer', sdp: OFFER_SDP },
    media: { video: true, audio: false, width: 1280, height: 720, fps: 30 },
  });
  const offer = await offerPromise;
  assert.equal(offer.from.role, 'sender');
  assert.equal(offer.media.width, 1280);
  assert.equal(client.state, 'negotiating');

  const answerPromise = waitSender(sender, 'answer');
  assert.equal(client.sendAnswer({ type: 'answer', sdp: ANSWER_SDP }), true);
  const answer = await answerPromise;
  assert.equal(answer.payload.sdp.type, 'answer');
  assert.equal(answer.payload.sdp.sdp, ANSWER_SDP);
  assert.equal(answer.from.role, 'receiver');

  const receiverIcePromise = waitSignal(client, 'ice', (payload) => payload.candidate !== null);
  sendSender(sender, 'ice', {
    candidate: {
      candidate: 'candidate:1 1 udp 2130706431 127.0.0.1 50001 typ host',
      sdpMid: '0',
      sdpMLineIndex: 0,
    },
  });
  const receiverIce = await receiverIcePromise;
  assert.equal(receiverIce.candidate.candidate.includes('50001'), true);

  const senderIcePromise = waitSender(
    sender,
    'ice',
    (message) => message.payload.candidate?.candidate?.includes('50002') === true,
  );
  assert.equal(
    client.sendIce({
      candidate: 'candidate:2 1 udp 2130706431 127.0.0.1 50002 typ host',
      sdpMid: '0',
      sdpMLineIndex: 0,
    }),
    true,
  );
  await senderIcePromise;

  const endOfCandidatesPromise = waitSignal(client, 'ice', (payload) => payload.candidate === null);
  sendSender(sender, 'ice', { candidate: null });
  await endOfCandidatesPromise;

  const peerLeftPromise = waitSignal(client, 'peer-left');
  sendSender(sender, 'bye', { reason: 'user-stopped' });
  const peerLeft = await peerLeftPromise;
  assert.equal(peerLeft.reason, 'bye');
  assert.equal(peerLeft.roomDestroyed, true);
  assert.equal(client.state, 'joined');

  const answers = server.state.messages.filter(
    (entry) => entry.from === 'receiver' && entry.message.type === 'answer',
  );
  assert.equal(answers.length, 1);
  assert.equal(answers[0].message.payload.sdp.sdp, ANSWER_SDP);
});

test('mock integration: wrong PIN does not drop the socket and pairing can recover', async (t) => {
  const server = await startMockServer();
  t.after(() => server.close());

  const { client, welcome } = createReceiver(server);
  t.after(() => client.dispose());
  const receiverWelcome = await welcome;

  const { sender, welcome: senderWelcomePromise } = await connectSender(server);
  t.after(() => sender.close());
  await senderWelcomePromise;

  const badPairPromise = waitSender(sender, 'pair-result');
  sendSender(sender, 'pair-pin', {
    method: 'pin',
    roomId: receiverWelcome.roomId,
    pin: '0000',
  });
  const badPair = await badPairPromise;
  assert.equal(badPair.payload.ok, false);
  assert.equal(badPair.payload.reason, 'BAD_PIN');
  assert.equal(badPair.payload.attemptsRemaining, 4);
  assert.equal(sender.readyState, WebSocket.OPEN);
  assert.equal(client.state, 'joined');

  const goodPairPromise = waitSender(sender, 'pair-result', (message) => message.payload.ok === true);
  const receiverPairPromise = waitSignal(client, 'pair-result', (payload) => payload.ok === true);
  sendSender(sender, 'pair-pin', {
    method: 'pin',
    roomId: receiverWelcome.roomId,
    pin: receiverWelcome.pin,
  });
  await goodPairPromise;
  await receiverPairPromise;
  assert.equal(client.state, 'paired');
});
