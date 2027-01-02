import assert from 'node:assert/strict';
import { test } from 'node:test';
import { clearMedia, exportImageSizes, hydrateImageSizes, onImageSize, prepareImage, withEagerImages } from '../src/media.js';
import { createImageCache } from '../src/image-cache.js';

function fakeImage() {
  const listeners = new Map();
  const styles = new Map();
  return {
    loading: '',
    decoding: '',
    fetchPriority: '',
    width: 0,
    height: 0,
    naturalWidth: 0,
    naturalHeight: 0,
    complete: false,
    isConnected: true,
    dataset: {},
    style: {
      setProperty: (k, v) => styles.set(k, v),
      getPropertyValue: k => styles.get(k) || '',
    },
    addEventListener(type, fn) {
      listeners.set(type, fn);
    },
    emit(type) {
      listeners.get(type)?.();
    },
  };
}

test('image sizes hydrate before cold-start render, reserve dimensions, and prioritize first two images', () => {
  clearMedia();
  let notifications = 0;
  onImageSize(() => { notifications++; });
  hydrateImageSizes({
    'h1:/img/1': [1200, 800],
    'bad:/img/x': [-10, 0],
  });

  const first = fakeImage();
  const second = fakeImage();
  const third = fakeImage();
  withEagerImages(2, () => {
    prepareImage(first, 'h1:/img/1');
    prepareImage(second, 'h1:/img/2');
    prepareImage(third, 'h1:/img/3');
  });

  assert.equal(first.fetchPriority, 'high');
  assert.equal(first.loading, '');
  assert.equal(first.width, 1200);
  assert.equal(first.height, 800);
  assert.equal(first.style.getPropertyValue('--image-width'), '1200px');
  assert.equal(first.style.getPropertyValue('--image-ratio'), 1.5);
  // Loading placeholder is delayed (120ms) so disk-cached images painting immediately do not flash grey.
  assert.equal(first.dataset.imageLoading, undefined);

  assert.equal(second.fetchPriority, 'high');
  assert.equal(second.loading, '');
  assert.equal(second.dataset.imageLoading, undefined);

  assert.equal(third.fetchPriority, '');
  assert.equal(third.loading, 'lazy');

  first.naturalWidth = 1200;
  first.naturalHeight = 800;
  first.emit('load');
  assert.equal(first.dataset.imageLoading, undefined);
  assert.equal(notifications, 0);

  second.naturalWidth = 640;
  second.naturalHeight = 480;
  second.emit('load');
  assert.equal(notifications, 1);
  assert.deepEqual(exportImageSizes(), {
    'h1:/img/1': [1200, 800],
    'h1:/img/2': [640, 480],
  });

  clearMedia();
  onImageSize(null);
  assert.deepEqual(exportImageSizes(), {});
});

test('image cache triggers onUnauthorized on 401 and discards late response after pruneMissing', async t => {
  const origFetch = globalThis.fetch;
  const origCreate = URL.createObjectURL;
  const origRevoke = URL.revokeObjectURL;
  let seq = 0;
  URL.createObjectURL = () => `blob:test/${++seq}`;
  URL.revokeObjectURL = () => {};
  t.after(() => {
    globalThis.fetch = origFetch;
    URL.createObjectURL = origCreate;
    URL.revokeObjectURL = origRevoke;
  });

  // H1: 401 invokes onUnauthorized immediately
  let unauthorized = 0;
  const cache = createImageCache({ onUnauthorized: () => { unauthorized++; } });
  cache.configure('acct-1', 'ep-1', true);
  globalThis.fetch = async () => new Response('', { status: 401 });
  await assert.rejects(() => cache.load('attachments/a1', '/api/app/v1/notes/n1/attachments/a1/content'));
  assert.equal(unauthorized, 1);

  // H2: pruneMissing during an in-flight fetch prevents late response from re-entering memory cache
  const gate = Promise.withResolvers();
  globalThis.fetch = async (_url, opts) => {
    await gate.promise;
    if (opts?.signal?.aborted) throw new DOMException('Aborted', 'AbortError');
    return new Response(new Uint8Array([1, 2, 3]), {
      status: 200,
      headers: { 'content-type': 'image/png' },
    });
  };
  const pending = cache.load('attachments/deleted', '/api/app/v1/notes/n1/attachments/deleted/content');
  await cache.pruneMissing(new Set());
  gate.resolve();
  await pending.catch(() => null);
  assert.equal(cache.peekURL('attachments/deleted'), null);
});
