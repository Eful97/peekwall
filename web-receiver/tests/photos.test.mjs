import assert from 'node:assert/strict';
import test from 'node:test';
import { MAX_PHOTO_BYTES, PhotoInbox } from '../dist/photos.js';

const bytes = (...values) => new Uint8Array(values).buffer;

test('photo inbox joins chunks and ignores what follows', () => {
  const inbox = new PhotoInbox();
  assert.equal(inbox.begin(3), true);
  assert.equal(inbox.append(bytes(1, 2)), null);
  assert.equal(inbox.append(bytes(3)).chunks.length, 2);
  assert.equal(inbox.append(bytes(4)), null);
});

test('photo inbox drops an unfinished photo on a new header', () => {
  const inbox = new PhotoInbox();
  inbox.begin(4);
  inbox.append(bytes(1, 2));
  inbox.begin(1);
  assert.equal(inbox.append(bytes(9)).chunks.length, 1);
});

test('photo inbox rejects bad sizes and overflow', () => {
  const inbox = new PhotoInbox();
  for (const size of [0, -1, 1.5, '3', undefined, MAX_PHOTO_BYTES + 1]) assert.equal(inbox.begin(size), false);
  inbox.begin(1);
  assert.equal(inbox.append(bytes(1, 2)), null);
  assert.equal(inbox.append(bytes(1)), null);
});

test('photo inbox holds the last four photos', () => {
  const inbox = new PhotoInbox();
  for (let id = 0; id < 5; id += 1) {
    inbox.begin(1, id, false);
    assert.equal(inbox.append(bytes(id)).show, false);
  }
  assert.equal(inbox.held(0), undefined);
  assert.equal(inbox.held(1).length, 1);
  inbox.clear();
  assert.equal(inbox.held(4), undefined);
});
