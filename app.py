import json
import os
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor
from datetime import date, timedelta
from functools import lru_cache
from pathlib import Path
from threading import Lock
from time import monotonic, time
from urllib.parse import parse_qs

import psycopg

from source import DEFAULT, Schedule, SourceError
from shared_posts import shared_response
from telegram_auth import MAX_INIT_DATA_BYTES, is_telegram_admin

ROOT = Path(__file__).resolve().parent


WEEK_TTL = 120
WEEK_CACHE_SIZE = 48
week_cache = OrderedDict()
week_refreshes = {}
week_snapshot_reads = {}
week_lock = Lock()
week_workers = ThreadPoolExecutor(max_workers=4)


def select_week_snapshot(conn, monday):
    return conn.execute(
        "SELECT body, checked_at, previous_body FROM schedule_week_snapshots WHERE monday = %s",
        (monday,),
    ).fetchone()


def read_week_snapshot(monday):
    dsn = os.getenv("DATABASE_URL", "").strip()
    if not dsn:
        return None

    try:
        try:
            with psycopg.connect(dsn, connect_timeout=3) as conn:
                conn.execute("SET LOCAL statement_timeout = '2s'")
                row = select_week_snapshot(conn, monday)
        except (psycopg.errors.UndefinedTable, psycopg.errors.UndefinedColumn):
            ensure_week_snapshot_table(dsn)
            with psycopg.connect(dsn, connect_timeout=3) as conn:
                conn.execute("SET LOCAL statement_timeout = '2s'")
                row = select_week_snapshot(conn, monday)
        if row:
            body, checked_at, previous_body = row
            age = max(0, time() - checked_at / 1000)
            return body, checked_at, monotonic() - age, previous_body
    except psycopg.Error:
        return None
    return None


@lru_cache(maxsize=1)
def ensure_week_snapshot_table(dsn):
    with psycopg.connect(dsn, connect_timeout=3) as conn:
        conn.execute("SET LOCAL statement_timeout = '2s'")
        conn.execute("SELECT pg_advisory_xact_lock(%s)", (61741303,))
        conn.execute("""CREATE TABLE IF NOT EXISTS schedule_week_snapshots (
            monday date PRIMARY KEY, body bytea NOT NULL, checked_at bigint NOT NULL
        )""")
        conn.execute("ALTER TABLE schedule_week_snapshots ADD COLUMN IF NOT EXISTS previous_body bytea")


def save_week_snapshot(monday, body, checked_at):
    dsn = os.getenv("DATABASE_URL", "").strip()
    if not dsn:
        return

    try:
        ensure_week_snapshot_table(dsn)
        with psycopg.connect(dsn, connect_timeout=3) as conn:
            conn.execute("SET LOCAL statement_timeout = '2s'")
            conn.execute(
                """INSERT INTO schedule_week_snapshots (monday, body, checked_at)
                VALUES (%s, %s, %s)
                ON CONFLICT (monday) DO UPDATE
                SET body = EXCLUDED.body, checked_at = EXCLUDED.checked_at,
                    previous_body = CASE
                        WHEN schedule_week_snapshots.body <> EXCLUDED.body THEN schedule_week_snapshots.body
                        ELSE schedule_week_snapshots.previous_body
                    END
                WHERE schedule_week_snapshots.checked_at < EXCLUDED.checked_at""",
                (monday, body, checked_at),
            )
    except psycopg.Error:
        # The in-memory copy stays available even if it cannot be saved.
        return


def cache_week(monday, record):
    week_cache[monday] = record
    week_cache.move_to_end(monday)
    if len(week_cache) > WEEK_CACHE_SIZE:
        week_cache.popitem(last=False)


def refresh_week(monday):
    try:
        days = Schedule().week(DEFAULT, monday)
        if any(not monday <= d < monday + timedelta(days=7) for d in days):
            raise SourceError("Сайт вернул расписание другой недели.")
        body = json.dumps({d.isoformat(): lessons for d, lessons in days.items()}, ensure_ascii=False).encode()
        with week_lock:
            saved = week_cache.get(monday)
            previous_body = None
            if saved:
                previous_body = saved[0] if saved[0] != body else saved[3]
            record = body, int(time() * 1000), monotonic(), previous_body
            cache_week(monday, record)
        week_workers.submit(save_week_snapshot, monday, record[0], record[1])
        return record
    finally:
        with week_lock:
            week_refreshes.pop(monday)


def timetable(monday, wait_for_refresh=False):
    snapshot_read = None
    with week_lock:
        if monday not in week_cache and monday not in week_refreshes:
            snapshot_read = week_snapshot_reads.get(monday)
            if snapshot_read is None:
                snapshot_read = week_workers.submit(read_week_snapshot, monday)
                week_snapshot_reads[monday] = snapshot_read

    snapshot = snapshot_read.result() if snapshot_read is not None else None
    with week_lock:
        if snapshot_read is not None and week_snapshot_reads.get(monday) is snapshot_read:
            del week_snapshot_reads[monday]
            if snapshot is not None:
                cache_week(monday, snapshot)

        saved = week_cache.get(monday)
        if saved:
            week_cache.move_to_end(monday)
            if monotonic() - saved[2] < WEEK_TTL:
                return saved[0], saved[1], False, saved[3]
        refresh = week_refreshes.get(monday)
        if refresh is None:
            refresh = week_workers.submit(refresh_week, monday)
            week_refreshes[monday] = refresh
        if saved and not wait_for_refresh:
            return saved[0], saved[1], True, saved[3]

    body, checked_at, _, previous_body = refresh.result()
    return body, checked_at, False, previous_body


# Keep the app shell available when a previously opened Mini App loses connectivity.
WORKER = """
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
""".encode("utf-8")


def archived_week_baseline(monday, body, previous_body):
    # The archived timetable supplied for this week predates server-side history.
    if monday != date(2026, 12, 7):
        return previous_body

    day = "2026-12-12"
    current = json.loads(body)
    previous = json.loads(previous_body) if previous_body is not None else current
    for schedule in (current, previous):
        if any("элементарная физика" in row.casefold() for row in schedule.get(day, ())):
            return previous_body

    previous[day] = [
        *previous.get(day, ()),
        "11:35-12:55 · Зачет (в устной форме) Элементарная физика · ауд. 216, К3 · проф. Чикова Тамара Семеновна",
    ]
    return json.dumps(previous, ensure_ascii=False).encode()


def app(env, start):
    path = env["PATH_INFO"]
    status = "200 OK"
    mime = "application/json"
    headers = []
    if path == "/":
        mime = "text/html"
        body = (ROOT / "index.html").read_bytes()
    elif path == "/schedule-worker.js":
        mime = "application/javascript"
        body = WORKER
    elif path == "/shared.js":
        mime = "application/javascript"
        body = (ROOT / "shared.js").read_bytes()
    elif path == "/api/shared":
        status, response = shared_response(env)
        body = json.dumps(response, ensure_ascii=False).encode("utf-8")
        if status.startswith("405"):
            headers.append(("Allow", "GET, POST"))
    elif path == "/api/admin/status":
        body = b'{"admin":false}'
        if env["REQUEST_METHOD"] != "POST":
            status = "405 Method Not Allowed"
            headers.append(("Allow", "POST"))
        else:
            try:
                size = int(env.get("CONTENT_LENGTH") or "0")
                if size < 0:
                    raise ValueError()
                if size > MAX_INIT_DATA_BYTES:
                    status = "413 Content Too Large"
                elif size and is_telegram_admin(env["wsgi.input"].read(size).decode("utf-8")):
                    body = b'{"admin":true}'
            except ValueError:
                status = "400 Bad Request"
    elif path == "/api/week":
        try:
            params = parse_qs(env["QUERY_STRING"])
            monday = date.fromisoformat(params.get("date", [""])[0])
            if monday.weekday() or abs((monday - date.today()).days) > 365:
                raise ValueError()
        except ValueError:
            status, body = "400 Bad Request", b"{}"
        else:
            try:
                body, checked_at, stale, previous_body = timetable(monday, params.get("fresh") == ["1"])
                if params.get("history") == ["1"]:
                    previous_body = archived_week_baseline(monday, body, previous_body)
                    body = b'{"schedule":' + body + b',"previous":' + (previous_body or b'null') + b'}'
                headers.append(("X-Schedule-Checked-At", str(checked_at)))
                if stale:
                    headers.append(("X-Schedule-Stale", "1"))
            except Exception as exc:
                msg = str(exc) if isinstance(exc, SourceError) else "Не удалось получить расписание с сайта института."
                status, body = "503 Service Unavailable", json.dumps({"error": msg}).encode()
    else:
        status, body = "404 Not Found", b"{}"
    start(status, [("Content-Type", mime + "; charset=utf-8"), ("Cache-Control", "no-store"), *headers])
    return [body]


if __name__ == "__main__":
    from waitress import serve
    serve(app, host="0.0.0.0", port=int(os.getenv("PORT", "8000")))
