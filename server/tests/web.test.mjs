import assert from 'node:assert/strict';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createSignalingServer } from '../dist/server.js';
import { isLoopback } from '../dist/net.js';

const quiet = { info() {}, warn() {}, error() {}, debug() {} };

test('serves the web receiver from a fixed allow-list only', async () => {
  const webRoot = fileURLToPath(new URL('../../web-receiver/', import.meta.url));
  const server = await createSignalingServer({ port: 0, host: '127.0.0.1', logger: quiet, webRoot });
  const base = `http://127.0.0.1:${server.port}`;
  try {
    const page = await fetch(`${base}/`);
    assert.equal(page.status, 200);
    assert.match(page.headers.get('content-type'), /text\/html/);
    assert.equal((await fetch(`${base}/package.json`)).status, 404);
    assert.equal((await fetch(`${base}/health`)).status, 200);
  } finally {
    await server.close();
  }
});

test('loopback addresses are recognised', () => {
  assert.ok(isLoopback('127.0.0.1') && isLoopback('::1'));
  assert.ok(!isLoopback('192.168.1.50'));
});
