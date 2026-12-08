import assert from 'node:assert/strict';
import { test } from 'node:test';
import { cachedIdentity, createNoteCache, snapshotKey } from '../src/note-cache.js';

test('cache identity is isolated by origin, instance and author and contains no CSRF token', () => {
  const identity = { instance_id: 'core-a', user: { name: 'users/1', display_name: '笔记作者' },
    username: 'owner', timezone: 'Asia/Hong_Kong', expires_at: '2027-01-01T00:00:00Z', csrf_token: 'secret' };
  const origin = 'https://notes.example';
  const key = snapshotKey(origin, identity);
  assert.notEqual(key, snapshotKey('https://other.example', identity));
  assert.notEqual(key, snapshotKey(origin, { ...identity, instance_id: 'core-b' }));
  assert.notEqual(key, snapshotKey(origin, { ...identity, user: { name: 'users/2' } }));
  assert.equal(snapshotKey(origin, { ...identity, instance_id: '' }), null);
  const cached = cachedIdentity({ ...identity, user: identity.user.name, display_name: identity.user.display_name,
    session_expires_at: identity.expires_at });
  assert.equal(snapshotKey(origin, cached), key);
  assert.equal(cached.expires_at, identity.expires_at);
  assert.equal(cached.user.display_name, '笔记作者');
  assert.equal(cached.csrf_token, undefined);
});

test('persistent invalidation cancels scheduled saves in another tab even without IndexedDB', async t => {
  const storage = new Map();
  t.mock.method(globalThis, 'BroadcastChannel', function () { throw new Error('unavailable'); });
  const globals = { window: new EventTarget(), location: { origin: 'https://notes.example' }, localStorage: {
    getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value),
  } };
  for (const [name, value] of Object.entries(globals)) {
    const previous = Object.getOwnPropertyDescriptor(globalThis, name);
    Object.defineProperty(globalThis, name, { value, configurable: true });
    t.after(() => { if (previous) Object.defineProperty(globalThis, name, previous); else delete globalThis[name]; });
  }
  const affected = [];
  const first = createNoteCache(() => assert.fail('initiating tab already knows about its own logout'));
  const second = createNoteCache(signedOut => affected.push(signedOut));
  second.schedule({ instance_id: 'core-a', user: { name: 'users/1' }, expires_at: new Date(Date.now() + 60_000).toISOString() },
    () => assert.fail('invalidated snapshot was materialized'));
  await first.invalidate({ signedOut: true });
  const event = new Event('storage');
  Object.defineProperty(event, 'key', { value: 'moerise.note-cache.v1.active' });
  window.dispatchEvent(event);
  assert.deepEqual(affected, [true]);
  assert.equal(second.flush(), undefined);
  assert.equal(second.signedOut(), true);
  assert.equal(await second.read(), null);
});
