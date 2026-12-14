import { test } from 'node:test';
import assert from 'node:assert/strict';

import { RemoteIceQueue } from '../dist/ice-queue.js';

test('queues candidates until the remote description is set, then flushes in order', async () => {
  const applied = [];
  const queue = new RemoteIceQueue((candidate) => {
    applied.push(candidate === null ? null : candidate.candidate);
  });

  assert.equal(queue.add({ candidate: 'candidate:1' }), true);
  assert.equal(queue.add({ candidate: 'candidate:2' }), true);
  assert.equal(queue.add(null), true);
  assert.equal(queue.size, 3);
  assert.deepEqual(applied, []);
  assert.equal(queue.isReady, false);

  await queue.markRemoteDescriptionSet();

  assert.deepEqual(applied, ['candidate:1', 'candidate:2', null]);
  assert.equal(queue.size, 0);
  assert.equal(queue.applied, 3);
  assert.equal(queue.isReady, true);
});

test('serializes asynchronous apply calls (no overlap, arrival order preserved)', async () => {
  let concurrent = 0;
  let maxConcurrent = 0;
  const applied = [];

  const queue = new RemoteIceQueue(async (candidate) => {
    concurrent += 1;
    maxConcurrent = Math.max(maxConcurrent, concurrent);
    await Promise.resolve();
    applied.push(candidate === null ? null : candidate.candidate);
    await Promise.resolve();
    concurrent -= 1;
  });

  queue.add({ candidate: 'a' });
  queue.add({ candidate: 'b' });
  const flush = queue.markRemoteDescriptionSet();
  queue.add({ candidate: 'c' });
  await flush;
  await queue.markRemoteDescriptionSet();

  assert.equal(maxConcurrent, 1);
  assert.deepEqual(applied, ['a', 'b', 'c']);
});

test('applies candidates immediately once the remote description exists', async () => {
  const applied = [];
  const queue = new RemoteIceQueue((candidate) => {
    applied.push(candidate?.candidate);
  });

  await queue.markRemoteDescriptionSet();
  assert.equal(queue.add({ candidate: 'late-1' }), true);
  assert.equal(queue.add({ candidate: 'late-2' }), true);
  assert.equal(queue.size, 0);
  await queue.markRemoteDescriptionSet();
  assert.deepEqual(applied, ['late-1', 'late-2']);
});

test('apply errors are reported without stalling later candidates', async () => {
  const applied = [];
  const failures = [];
  const queue = new RemoteIceQueue(
    (candidate) => {
      const value = candidate === null ? null : candidate.candidate;
      applied.push(value);
      if (value === 'bad') throw new Error('bad candidate');
    },
    { onError: (error, candidate) => failures.push({ error, candidate }) },
  );

  queue.add({ candidate: 'before' });
  queue.add({ candidate: 'bad' });
  queue.add({ candidate: 'after' });
  await queue.markRemoteDescriptionSet();

  assert.deepEqual(applied, ['before', 'bad', 'after']);
  assert.equal(failures.length, 1);
  assert.equal(failures[0].candidate.candidate, 'bad');
  assert.match(failures[0].error.message, /bad candidate/);
});

test('reset drops buffered candidates and rejects new ones', async () => {
  const applied = [];
  const queue = new RemoteIceQueue((candidate) => {
    applied.push(candidate);
  });

  queue.add({ candidate: 'dropped' });
  queue.reset();
  await queue.markRemoteDescriptionSet();
  assert.deepEqual(applied, []);
  assert.equal(queue.add({ candidate: 'never' }), false);
  assert.equal(queue.size, 0);
});

test('end-of-candidates null is preserved between regular candidates', async () => {
  const applied = [];
  const queue = new RemoteIceQueue((candidate) => {
    applied.push(candidate === null ? null : candidate.candidate);
  });

  queue.add({ candidate: 'first' });
  queue.add(null);
  queue.add({ candidate: 'after-null' });
  await queue.markRemoteDescriptionSet();

  assert.deepEqual(applied, ['first', null, 'after-null']);
});
