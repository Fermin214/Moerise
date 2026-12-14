import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const swSource = fs.readFileSync(fileURLToPath(new URL('../src/sw.js', import.meta.url)), 'utf8');

function loadServiceWorker({ version = '0123456789abcdef0123', core, fetchImpl }) {
  const listeners = new Map();
  const store = new Map();
  let skippedWaiting = false;
  const cache = {
    async put(key, value) {
      store.set(typeof key === 'string' ? key : key.url, value);
    },
    async delete(key) {
      store.delete(typeof key === 'string' ? key : key.url);
    },
  };
  const self = {
    location: { origin: 'https://notes.example' },
    addEventListener(type, fn) { listeners.set(type, fn); },
    async skipWaiting() { skippedWaiting = true; },
    clients: { async claim() {} },
    registration: { async unregister() {} },
  };
  const caches = {
    async open() { return cache; },
    async keys() { return []; },
    async delete() {},
    async match(key) { return store.get(typeof key === 'string' ? key : key.url); },
  };
  const script = swSource
    .replace('__SHELL_VERSION__', JSON.stringify(version))
    .replace('__SHELL_CORE__', JSON.stringify(core));
  vm.runInNewContext(script, {
    self,
    caches,
    fetch: fetchImpl,
    Request: class FakeRequest {
      constructor(url, init = {}) {
        this.url = url;
        this.cache = init.cache || 'default';
        this.redirect = init.redirect || 'follow';
      }
    },
    URL,
  });
  return {
    store,
    skippedWaiting: () => skippedWaiting,
    async install() {
      let pending;
      listeners.get('install')({ waitUntil(promise) { pending = promise; } });
      await pending;
    },
  };
}

test('service worker precaches core with bounded concurrency and retries transient failures once', async () => {
  const core = Array.from({ length: 18 }, (_, i) => `/mod-${i}.0123456789abcdef0123.js`);
  const flaky = new Set([core[2], core[7], core[14]]);
  const attempts = new Map();
  let inFlight = 0, maxInFlight = 0;

  const sw = loadServiceWorker({
    core,
    async fetchImpl(request) {
      inFlight++;
      maxInFlight = Math.max(maxInFlight, inFlight);
      await new Promise(resolve => setTimeout(resolve, 4));
      inFlight--;
      const count = (attempts.get(request.url) || 0) + 1;
      attempts.set(request.url, count);
      if (request.url === '/index.html') assert.equal(request.cache, 'no-cache');
      assert.equal(request.redirect, 'error');
      if (flaky.has(request.url) && count === 1) throw new Error('proxy timeout');
      return { ok: true, status: 200, redirected: false, url: request.url };
    },
  });

  await sw.install();
  assert.ok(maxInFlight > 1 && maxInFlight <= 6, `maxInFlight=${maxInFlight}`);
  assert.equal(sw.skippedWaiting(), true);
  assert.equal(sw.store.size, core.length + 1);
  for (const url of flaky) assert.equal(attempts.get(url), 2);
});

test('service worker install rejects when a core asset fails after retry', async () => {
  const core = ['/app.0123456789abcdef0123.js', '/broken.0123456789abcdef0123.js'];
  const sw = loadServiceWorker({
    core,
    async fetchImpl(request) {
      if (request.url.includes('broken')) return { ok: false, status: 502, redirected: false };
      return { ok: true, status: 200, redirected: false };
    },
  });

  await assert.rejects(() => sw.install(), /Failed to cache/);
  assert.equal(sw.skippedWaiting(), false);
});
