import { test } from 'node:test';
import assert from 'node:assert/strict';

import { buildPairUri, isValidCode, normalizeCode, parsePairUri } from '../dist/qr.js';

const VALID =
  'smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV';

test('parsePairUri accepts a complete QR URI', () => {
  const result = parsePairUri(VALID);
  assert.equal(result.ok, true);
  assert.deepEqual(result.target, {
    version: '0.1',
    host: '192.168.1.42',
    port: 8787,
    roomId: 'A7K2',
    code: '9F3KQ2',
    name: 'Living Room TV',
  });
});

test('parsePairUri normalizes room and code casing', () => {
  const result = parsePairUri(
    'smartmirror://pair?v=0.1&ip=10.0.0.9&port=9000&room=a7k2&code=9f3kq2',
  );
  assert.equal(result.ok, true);
  assert.equal(result.target.roomId, 'A7K2');
  assert.equal(result.target.code, '9F3KQ2');
  assert.equal(result.target.name, undefined);
});

test('parsePairUri resolves Crockford look-alikes in the code', () => {
  assert.equal(normalizeCode('9f3kq2'), '9F3KQ2');
  assert.equal(normalizeCode(' OI-L '), '011');
  const result = parsePairUri(
    'smartmirror://pair?v=0.1&ip=127.0.0.1&port=8787&room=A7K2&code=9f3kq2',
  );
  assert.equal(result.ok, true);
  assert.equal(result.target.code, '9F3KQ2');
});

test('parsePairUri trims surrounding whitespace', () => {
  const result = parsePairUri(`  ${VALID}\n`);
  assert.equal(result.ok, true);
  assert.equal(result.target.roomId, 'A7K2');
});

test('parsePairUri rejects a wrong scheme', () => {
  const result = parsePairUri(
    'https://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2',
  );
  assert.equal(result.ok, false);
  assert.match(result.error, /smartmirror:\/\/pair/);
});

test('parsePairUri refuses a newer major version', () => {
  const result = parsePairUri(VALID.replace('v=0.1', 'v=1.0'));
  assert.equal(result.ok, false);
  assert.match(result.error, /Unsupported protocol major version 1/);
});

test('parsePairUri requires v, ip, port, room and code', () => {
  for (const parameter of ['v', 'ip', 'port', 'room', 'code']) {
    const url = new URL(VALID);
    url.searchParams.delete(parameter);
    const result = parsePairUri(url.toString());
    assert.equal(result.ok, false, `missing ${parameter} must fail`);
  }
});

test('parsePairUri validates port range and shape', () => {
  for (const port of ['0', '65536', 'abc', '80.5', '']) {
    const result = parsePairUri(VALID.replace('port=8787', `port=${port}`));
    assert.equal(result.ok, false, `port "${port}" must fail`);
  }
  const result = parsePairUri(VALID.replace('port=8787', 'port=1'));
  assert.equal(result.ok, true);
  assert.equal(result.target.port, 1);
});

test('parsePairUri rejects malformed rooms and codes', () => {
  assert.equal(parsePairUri(VALID.replace('room=A7K2', 'room=A7K2!')).ok, false);
  assert.equal(parsePairUri(VALID.replace('code=9F3KQ2', 'code=9F3KQ')).ok, false);
  assert.equal(parsePairUri(VALID.replace('code=9F3KQ2', 'code=!!!!!!')).ok, false);
});

test('parsePairUri accepts IPv6 literal hosts and rejects paths in ip', () => {
  const ipv6 = parsePairUri(VALID.replace('ip=192.168.1.42', 'ip=%3A%3A1'));
  assert.equal(ipv6.ok, true);
  assert.equal(ipv6.target.host, '::1');
  assert.equal(parsePairUri(VALID.replace('ip=192.168.1.42', 'ip=host/path')).ok, false);
});

test('buildPairUri round-trips and advertises the given signaling host', () => {
  const uri = buildPairUri({
    host: '192.168.1.42',
    port: 8787,
    roomId: 'a7k2',
    code: ' 9f3kq2 ',
    name: 'Living Room TV',
  });
  assert.equal(
    uri,
    'smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV',
  );
  const parsed = parsePairUri(uri);
  assert.equal(parsed.ok, true);
  assert.equal(parsed.target.host, '192.168.1.42');
  assert.equal(parsed.target.roomId, 'A7K2');
  assert.equal(parsed.target.code, '9F3KQ2');
});

test('isValidCode enforces six Crockford characters', () => {
  assert.equal(isValidCode('9F3KQ2'), true);
  assert.equal(isValidCode('9f3kq2'), true);
  assert.equal(isValidCode('9F3KQ'), false);
  assert.equal(isValidCode('9F3KQ2X'), false);
});
