const version = __SHELL_VERSION__;
const core = __SHELL_CORE__;
const prefix = 'moerise.shell.';
const cacheName = prefix + version;
const index = '/index.html';
const precacheConcurrency = 6;
const staticAsset = /^\/[a-z0-9-]+\.([a-f0-9]{20})\.(?:js|css|svg)$/;
const appPage = /^\/(?:index\.html|archived|review|walk|map|settings|notes\/[A-Za-z0-9_-]+)?$/;

async function fetchCoreAsset(url) {
  const init = { cache: url === index ? 'no-cache' : 'default', redirect: 'error' };
  let lastError;
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const response = await fetch(new Request(url, init));
      if (response.ok && !response.redirected) return response;
      lastError = new Error(`Failed to cache ${url}: ${response.status}`);
    } catch (error) {
      lastError = error;
    }
  }
  throw lastError;
}

async function precacheCore(cache, urls) {
  let next = 0;
  const workers = Array.from({ length: Math.min(precacheConcurrency, urls.length) }, async () => {
    while (next < urls.length) {
      const url = urls[next++];
      const response = await fetchCoreAsset(url);
      await cache.put(url, response);
    }
  });
  await Promise.all(workers);
}

self.addEventListener('install', event => {
  event.waitUntil((async () => {
    const cache = await caches.open(cacheName);
    await precacheCore(cache, [index, ...core]);
    await self.skipWaiting();
  })());
});

self.addEventListener('activate', event => {
  event.waitUntil((async () => {
    const old = (await caches.keys()).filter(name => name.startsWith(prefix) && name !== cacheName);
    await Promise.all(old.slice(0, -1).map(name => caches.delete(name)));
    await self.clients.claim();
  })());
});

self.addEventListener('fetch', event => {
  const request = event.request, url = new URL(request.url);
  if (request.method !== 'GET' || url.origin !== self.location.origin) return;
  if (request.mode === 'navigate' && appPage.test(url.pathname)) {
    const cached = caches.match(index, { cacheName, ignoreVary: true });
    event.respondWith(cached.then(response => response || fetch(request)));
    event.waitUntil(cached.then(async response => {
      if (!response) return;
      const script = await fetch('/sw.js', { method: 'HEAD', cache: 'no-cache', redirect: 'error' });
      if (script.status === 404) {
        await (await caches.open(cacheName)).delete(index);
        await self.registration.unregister();
      }
    }).catch(() => {}));
    return;
  }
  const assetVersion = staticAsset.exec(url.pathname)?.[1];
  if (assetVersion) {
    event.respondWith((async () => {
      const cached = await caches.match(request, { cacheName: prefix + assetVersion, ignoreVary: true });
      if (cached) return cached;
      const response = await fetch(request);
      if (assetVersion === version && response.ok && !response.redirected) {
        const cache = await caches.open(cacheName);
        await cache.put(request, response.clone()).catch(() => {});
      }
      return response;
    })());
  }
});
