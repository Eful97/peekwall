import { test } from 'node:test';
import assert from 'node:assert/strict';

import { computeBitrateKbps, readStats, sampleStats } from '../dist/stats.js';

function report(overrides = {}) {
  const video = {
    type: 'inbound-rtp',
    kind: 'video',
    frameWidth: 1280,
    frameHeight: 720,
    framesPerSecond: 29.97,
    bytesReceived: 1_000_000,
    packetsLost: 2,
    jitter: 0.004,
    codecId: 'C1',
    ...overrides.video,
  };
  return new Map([
    ['V1', video],
    ['C1', { type: 'codec', mimeType: 'video/H264', ...overrides.codec }],
    ['T1', { type: 'transport', selectedCandidatePairId: 'P1' }],
    ['P1', { type: 'candidate-pair', state: 'succeeded', nominated: true, currentRoundTripTime: 0.012 }],
  ]);
}

test('readStats extracts video resolution, fps, codec, loss and RTT', () => {
  const snapshot = readStats(report());
  assert.deepEqual(snapshot, {
    width: 1280,
    height: 720,
    fps: 30,
    packetsLost: 2,
    jitterMs: 4,
    codec: 'H264',
    rttMs: 12,
  });
});

test('readStats prefers the transport-selected candidate pair', () => {
  const entries = report();
  entries.set('P2', {
    type: 'candidate-pair',
    state: 'succeeded',
    nominated: false,
    currentRoundTripTime: 0.099,
  });
  const snapshot = readStats(entries);
  assert.equal(snapshot.rttMs, 12);
});

test('readStats falls back to a nominated succeeded candidate pair', () => {
  const entries = report();
  entries.delete('T1');
  const snapshot = readStats(entries);
  assert.equal(snapshot.rttMs, 12);
});

test('readStats ignores audio inbound streams', () => {
  const entries = new Map([
    ['A', { type: 'inbound-rtp', kind: 'audio', bytesReceived: 50 }],
    ['V', { type: 'inbound-rtp', kind: 'video', frameWidth: 640, frameHeight: 360 }],
  ]);
  const snapshot = readStats(entries);
  assert.equal(snapshot.width, 640);
  assert.equal(snapshot.height, 360);
});

test('computeBitrateKbps converts byte deltas to kbit/s', () => {
  assert.equal(computeBitrateKbps(1000, 126000, 1000), 1000);
  assert.equal(computeBitrateKbps(0, 250000, 1000), 2000);
  assert.equal(computeBitrateKbps(0, 125000, 500), 2000);
});

test('computeBitrateKbps rejects unusable deltas', () => {
  assert.equal(computeBitrateKbps(undefined, 100, 1000), undefined);
  assert.equal(computeBitrateKbps(100, undefined, 1000), undefined);
  assert.equal(computeBitrateKbps(100, 50, 1000), undefined);
  assert.equal(computeBitrateKbps(100, 200, 0), undefined);
  assert.equal(computeBitrateKbps(100, 200, Number.NaN), undefined);
});

test('sampleStats computes bitrate across consecutive samples', async () => {
  let bytes = 1_000_000;
  const provider = {
    getStats: async () => report({ video: { bytesReceived: bytes } }),
  };

  const first = await sampleStats(provider, null, 1000);
  assert.equal(first.snapshot.bitrateKbps, undefined);
  assert.deepEqual(first.previous, { bytes: 1_000_000, at: 1000 });

  bytes += 125_000;
  const second = await sampleStats(provider, first.previous, 2000);
  assert.equal(second.snapshot.bitrateKbps, 1000);
  assert.deepEqual(second.previous, { bytes: 1_125_000, at: 2000 });
});

test('sampleStats does not report a negative bitrate after a counter reset', async () => {
  const provider = {
    getStats: async () => report({ video: { bytesReceived: 10 } }),
  };
  const previous = { bytes: 500_000, at: 1000 };
  const sample = await sampleStats(provider, previous, 2000);
  assert.equal(sample.snapshot.bitrateKbps, undefined);
  assert.deepEqual(sample.previous, { bytes: 10, at: 2000 });
});
