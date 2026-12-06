const cacheName = 'a61mf1-shell-v2';
self.addEventListener('install', event => {
  event.waitUntil(caches.open(cacheName).then(cache => cache.add('/')).then(() => self.skipWaiting()));
});
self.addEventListener('activate', event => {
  event.waitUntil(caches.delete('a61mf1-shell-v1').then(() => self.clients.claim()));
});
self.addEventListener('fetch', event => {
  const url = new URL(event.request.url);
  if (event.request.mode !== 'navigate' || url.origin !== self.location.origin || url.pathname !== '/') return;
  const cache = caches.open(cacheName);
  const refresh = cache.then(async store => {
    const response = await fetch(event.request);
    if (!response.ok) return response;
    try { await store.put('/', response.clone()); } catch {}
    return response;
  });
  event.waitUntil(refresh.then(() => {}, () => {}));
  event.respondWith(cache.then(store => store.match('/')).catch(() => null)
    .then(saved => saved || refresh.catch(() => Response.error())));
});
