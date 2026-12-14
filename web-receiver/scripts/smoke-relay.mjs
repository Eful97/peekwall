#!/usr/bin/env node
/**
 * End-to-end signaling smoke test against the real server implementation.
 *
 * Starts `server/dist/index.js` on a local port, connects the web receiver's
 * signaling client, drives a mocked sender (raw `ws`) through QR pairing, and
 * proves offer/answer/ICE relay plus peer-left in both directions.
 *
 * This exercises the signaling contract, not media: a headless browser with a
 * real RTCPeerConnection is not available here. The receiver's browser-only
 * media path is covered by unit tests and must be verified in a real browser.
 */
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';
import { once } from 'node:events';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import WebSocket from 'ws';

import { SignalingClient } from '../dist/signaling.js';
import { createNodeSocket } from './lib/node-socket.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const serverEntry = path.resolve(root, '..', 'server', 'dist', 'index.js');
const port = Number.parseInt(process.env.SMOKE_PORT ?? '8787', 10);
const wsUrl = `ws://127.0.0.1:${port}/ws`;

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function log(message) {
  console.log(`[smoke] ${message}`);
}

function waitForSignal(client, event, predicate = () => true, timeoutMs = 8000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      unsubscribe();
      reject(new Error(`timed out waiting for signaling event "${event}"`));
    }, timeoutMs);
    const unsubscribe = client.on(event, (payload) => {
      if (!predicate(payload)) return;
      clearTimeout(timer);
      unsubscribe();
      resolve(payload);
    });
  });
}

function waitForSender(sender, type, predicate = () => true, timeoutMs = 8000) {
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

let senderSequence = 0;
function sendSender(sender, type, payload) {
  senderSequence += 1;
  sender.send(
    JSON.stringify({
      v: '0.1',
      type,
      id: `m-smoke-${senderSequence}`,
      ts: Date.now(),
      payload,
    }),
  );
}

async function waitForHealth(url, child, getStderr) {
  for (let attempt = 0; attempt < 80; attempt += 1) {
    if (child.exitCode !== null) {
      throw new Error(`server exited with code ${child.exitCode}: ${getStderr()}`);
    }
    try {
      const response = await fetch(url);
      if (response.ok) return await response.json();
    } catch {
      // Server not listening yet.
    }
    await delay(250);
  }
  throw new Error(`server did not become healthy at ${url}: ${getStderr()}`);
}

async function main() {
  if (!existsSync(serverEntry)) {
    throw new Error(
      `missing ${serverEntry}. Build the server first: cd server && npm install && npm run build`,
    );
  }
  if (!existsSync(path.resolve(root, 'dist', 'signaling.js'))) {
    throw new Error('missing dist/signaling.js. Run `npm run build` first.');
  }
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error(`SMOKE_PORT must be a valid port (got "${process.env.SMOKE_PORT}")`);
  }

  let stderr = '';
  const child = spawn(process.execPath, [serverEntry], {
    cwd: path.resolve(root, '..', 'server'),
    env: { ...process.env, SM_PORT: String(port), SM_HOST: '127.0.0.1' },
    stdio: ['ignore', 'pipe', 'pipe'],
    windowsHide: true,
  });
  child.stdout.on('data', (chunk) => process.stdout.write(`[server] ${chunk}`));
  child.stderr.on('data', (chunk) => {
    stderr += chunk.toString();
    process.stderr.write(`[server] ${chunk}`);
  });
  child.on('error', (error) => {
    stderr += error.message;
  });

  let receiver = null;
  let sender = null;

  try {
    const health = await waitForHealth(`http://127.0.0.1:${port}/health`, child, () => stderr);
    log(`PASS server health: status=${health.status} protocol=${health.protocol} rooms=${health.rooms}`);
    log(`connecting receiver to ${wsUrl}`);

    receiver = new SignalingClient({
      url: wsUrl,
      device: { name: 'Smoke Web Receiver' },
      appVersion: '0.1.0',
      socketFactory: createNodeSocket,
      welcomeRetryDelayMs: 50,
      logger: {
        debug: () => undefined,
        info: (message) => log(`[receiver] ${message}`),
        warn: (message) => log(`[receiver] ${message}`),
        error: (message) => log(`[receiver] ${message}`),
      },
    });

    const welcomePromise = waitForSignal(receiver, 'welcome');
    receiver.connect();
    const welcome = await welcomePromise;
    assert.equal(receiver.state, 'joined');
    assert.ok(welcome.roomId, 'receiver welcome has a roomId');
    assert.match(welcome.pin ?? '', /^\d{4}$/, 'receiver welcome has a 4-digit PIN');
    assert.match(welcome.code ?? '', /^[0-9A-HJKMNP-TV-Z]{6}$/, 'receiver welcome has a code');
    assert.ok(welcome.qr?.startsWith('smartmirror://pair?'), 'receiver welcome has a QR URI');
    log(`PASS receiver joined room ${welcome.roomId} (PIN/code redacted from logs)`);

    sender = new WebSocket(wsUrl, 'smartmirror.v0.1');
    await once(sender, 'open');
    const senderWelcomePromise = waitForSender(sender, 'welcome');
    sendSender(sender, 'join', {
      role: 'sender',
      device: { name: 'Smoke Sender', platform: 'android', appVersion: '0.1.0' },
      capabilities: ['h264', 'opus'],
    });
    const senderWelcome = await senderWelcomePromise;
    assert.equal(senderWelcome.payload.roomId, null);
    log(`PASS sender joined hub and sees ${senderWelcome.payload.rooms.length} room(s)`);

    const senderPairPromise = waitForSender(sender, 'pair-result', (message) => message.payload.ok === true);
    const receiverPairPromise = waitForSignal(receiver, 'pair-result', (payload) => payload.ok === true);
    const peerJoinedPromise = waitForSignal(receiver, 'peer-joined');
    sendSender(sender, 'pair-pin', {
      method: 'qr',
      roomId: welcome.roomId,
      code: welcome.code,
    });
    const senderPair = await senderPairPromise;
    const receiverPair = await receiverPairPromise;
    const peerJoined = await peerJoinedPromise;
    assert.ok(senderPair.payload.sessionId, 'pair-result carries a sessionId');
    assert.equal(receiverPair.sessionId, senderPair.payload.sessionId);
    assert.equal(peerJoined.peer.role, 'sender');
    log('PASS QR pairing succeeded; receiver got pair-result + peer-joined');

    const offerSdp =
      'v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\nc=IN IP4 0.0.0.0\r\na=mid:0\r\na=sendonly\r\n';
    const offerPromise = waitForSignal(receiver, 'offer');
    sendSender(sender, 'create-offer', {
      sdp: { type: 'offer', sdp: offerSdp },
      media: { video: true, audio: true, width: 1280, height: 720, fps: 30 },
    });
    const offer = await offerPromise;
    assert.equal(offer.from?.role, 'sender');
    assert.equal(offer.sdp.type, 'offer');
    log(`PASS offer relayed sender→receiver (${offer.sdp.sdp.length} SDP bytes)`);

    const answerSdp =
      'v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\nc=IN IP4 0.0.0.0\r\na=mid:0\r\na=recvonly\r\n';
    const senderAnswerPromise = waitForSender(sender, 'answer');
    assert.equal(receiver.sendAnswer({ type: 'answer', sdp: answerSdp }), true);
    const senderAnswer = await senderAnswerPromise;
    assert.equal(senderAnswer.payload.sdp.type, 'answer');
    assert.equal(senderAnswer.payload.sdp.sdp, answerSdp);
    assert.equal(senderAnswer.from.role, 'receiver');
    assert.equal(receiver.state, 'negotiating');
    log('PASS answer relayed receiver→sender (opaque SDP unchanged)');

    const receiverIcePromise = waitForSignal(receiver, 'ice');
    sendSender(sender, 'ice', {
      candidate: {
        candidate: 'candidate:1 1 udp 2130706431 127.0.0.1 50001 typ host',
        sdpMid: '0',
        sdpMLineIndex: 0,
      },
    });
    const receiverIce = await receiverIcePromise;
    assert.equal(receiverIce.candidate?.candidate.includes('50001'), true);
    log('PASS ICE relayed sender→receiver');

    const senderIcePromise = waitForSender(
      sender,
      'ice',
      (message) => message.payload.candidate?.candidate?.includes('50002') === true,
    );
    assert.equal(
      receiver.sendIce({
        candidate: 'candidate:2 1 udp 2130706431 127.0.0.1 50002 typ host',
        sdpMid: '0',
        sdpMLineIndex: 0,
      }),
      true,
    );
    await senderIcePromise;
    log('PASS ICE relayed receiver→sender');

    const endOfCandidatesPromise = waitForSignal(receiver, 'ice', (payload) => payload.candidate === null);
    sendSender(sender, 'ice', { candidate: null });
    await endOfCandidatesPromise;
    log('PASS candidate:null (end-of-candidates) relayed intact');

    const peerLeftPromise = waitForSignal(receiver, 'peer-left');
    sendSender(sender, 'bye', { reason: 'user-stopped' });
    const peerLeft = await peerLeftPromise;
    assert.equal(peerLeft.reason, 'bye');
    assert.equal(peerLeft.roomDestroyed, true);
    assert.equal(receiver.state, 'joined');
    log('PASS bye → peer-left(reason=bye); receiver returned to joined');

    console.log('\nSMOKE PASS: signaling relay interoperates with server/ on ' + wsUrl);
  } finally {
    if (sender) {
      try {
        sender.close(1000, 'smoke done');
      } catch {
        // Already closed.
      }
    }
    if (receiver) receiver.dispose();
    if (child.exitCode === null) {
      child.kill('SIGTERM');
      await Promise.race([once(child, 'exit'), delay(3000)]);
    }
  }
}

main().catch((error) => {
  console.error(`\nSMOKE FAIL: ${error instanceof Error ? error.stack ?? error.message : String(error)}`);
  process.exitCode = 1;
});
