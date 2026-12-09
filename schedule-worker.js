const cacheName = 'a61mf1-shell-v3';
const legacyCaches = ['a61mf1-shell-v2', 'a61mf1-shell-v1'];

async function isSchedule(response) {
  if (!response?.ok || !response.headers.get('Content-Type')?.includes('text/html')) return false;
  const html = await response.clone().text();
  return html.includes('<title>Расписание А61МФ1</title>') &&
    html.includes('id="telegram-sdk"') && html.includes('id="list"');
}

async function refreshSchedule(store, request) {
  try {
    const response = await fetch(request, {redirect: 'error'});
    if (!await isSchedule(response)) return null;
    if (store) {
      try { await store.put('/', response.clone()); } catch {}
    }
    return response;
  } catch {
    return null;
  }
}

async function replaceLegacyCaches() {
  const store = await caches.open(cacheName);
  for (const name of legacyCaches) {
    const saved = await caches.match('/', {cacheName: name});
    if (await isSchedule(saved) && !await store.match('/')) await store.put('/', saved);
    await caches.delete(name);
  }
}

self.addEventListener('install', event => {
  event.waitUntil(self.skipWaiting());
});
self.addEventListener('activate', event => {
  event.waitUntil(replaceLegacyCaches().catch(() => {}).then(() => self.clients.claim()));
});
self.addEventListener('fetch', event => {
  const url = new URL(event.request.url);
  if (event.request.mode !== 'navigate' || url.origin !== self.location.origin || url.pathname !== '/') return;

  const cache = caches.open(cacheName).catch(() => null);
  const refresh = cache.then(store => refreshSchedule(store, event.request));
  event.waitUntil(refresh);
  event.respondWith(cache.then(store => store?.match('/')).catch(() => null)
    .then(async saved => saved || await refresh || new Response(
      '<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Расписание</title><body style="font:16px system-ui;margin:32px;color:#18392c"><h1>Расписание</h1><p>Страница пока недоступна. Попробуй открыть её ещё раз.</p><a href="/">Повторить</a></body></html>',
      {status: 503, headers: {'Content-Type': 'text/html; charset=utf-8'}}
    )));
});
