const version = __SHELL_VERSION__;
const core = __SHELL_CORE__;
const lazy = __SHELL_LAZY__;
const prefix = 'moerise.shell.';
const cacheName = prefix + version;
const index = '/index.html';
const staticAsset = /^\/[a-z0-9-]+\.([a-f0-9]{20})\.(?:js|css|svg)$/;
const appPage = /^\/(?:index\.html|archived|review|walk|map|settings|notes\/[A-Za-z0-9_-]+)?$/;

self.addEventListener('install', event => {
  event.waitUntil((async () => {
    const cache = await caches.open(cacheName);
    await cache.addAll([index, ...core].map(url => new Request(url, { cache: url === index ? 'no-cache' : 'default', redirect: 'error' })));
    await Promise.allSettled(lazy.map(url => cache.add(new Request(url, { redirect: 'error' }))));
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
