const version = __SHELL_VERSION__;
const assets = __SHELL_ASSETS__;
const prefix = 'moerise.shell.';
const cacheName = prefix + version;
const index = '/index.html';
const staticAsset = /^\/[a-z0-9-]+\.[a-f0-9]{20}\.(js|css|svg)$/;
const appPage = /^\/(?:index\.html|archived|review|walk|map|settings|notes\/[A-Za-z0-9_-]+)?$/;

self.addEventListener('install', event => {
  event.waitUntil((async () => {
    const cache = await caches.open(cacheName);
    await cache.addAll([index, ...assets].map(url => new Request(url, { cache: url === index ? 'no-cache' : 'default', redirect: 'error' })));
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
    event.respondWith(caches.open(cacheName).then(async cache => await cache.match(index) || fetch(request)));
  } else if (staticAsset.test(url.pathname)) {
    event.respondWith(caches.match(request).then(response => response || fetch(request)));
  }
});
