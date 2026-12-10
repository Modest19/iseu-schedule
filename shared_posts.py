import json
import os
import re
from datetime import date, datetime, timedelta
from functools import lru_cache
from urllib.parse import parse_qs
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo

import psycopg
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb

from telegram_auth import MAX_INIT_DATA_BYTES, is_admin_id, is_primary_admin_id, verified_telegram_user

MINSK = ZoneInfo("Europe/Minsk")
TABLE_LOCK = 61741301
REVISION_LOCK = 61741302


class RevisionConflict(Exception):
    pass


def iso_day(value):
    if not isinstance(value, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", value):
        raise ValueError()
    return date.fromisoformat(value)


def text(value, maximum):
    if not isinstance(value, str) or not 1 <= len(value.strip()) <= maximum:
        raise ValueError()
    value = value.strip()
    value.encode("utf-8")
    if "\x00" in value:
        raise ValueError()
    return value


def post_data(raw, today):
    kind = raw.get("kind")
    audience = raw.get("audience")
    english_homework = audience in ("english-all", "english-nikitina", "english-turdeeva")
    if kind not in ("homework", "note", "announcement"):
        raise ValueError()
    if audience not in ("all", "1", "2") and not (english_homework and kind == "homework"):
        raise ValueError()
    data = {"kind": kind, "audience": audience, "text": text(raw.get("text"), 1600)}
    if kind == "announcement":
        expiry = iso_day(raw.get("expires"))
        if not today <= expiry <= today + timedelta(days=366):
            raise ValueError()
        data["expires"] = expiry.isoformat()
    else:
        day = iso_day(raw.get("day"))
        groups = raw.get("groups")
        if abs((day - today).days) > 370 or groups not in ("", "1", "2", "12"):
            raise ValueError()
        subject = text(raw.get("subject"), 300)
        if english_homework and not re.search(r"(?<![а-яё])(?:иностранный|английский)\s+язык(?![а-яё])", subject, re.I):
            raise ValueError()
        if english_homework and "teacher" in raw:
            teacher = raw["teacher"]
            data["teacher"] = "" if teacher == "" else text(teacher, 160)
        if audience in ("1", "2") and groups and audience not in groups:
            raise ValueError()
        data.update(day=day.isoformat(), groups=groups, subject=subject, slot=text(raw.get("slot"), 30))
    return data


@lru_cache(maxsize=1)
def ensure_tables(dsn):
    with psycopg.connect(dsn, connect_timeout=5) as conn:
        conn.execute("SELECT pg_advisory_xact_lock(%s)", (TABLE_LOCK,))
        conn.execute("""CREATE TABLE IF NOT EXISTS schedule_shared_posts
                        (id uuid PRIMARY KEY, payload jsonb NOT NULL)""")
        conn.execute("""CREATE TABLE IF NOT EXISTS schedule_shared_undo
                        (slot boolean PRIMARY KEY CHECK (slot), post_id uuid NOT NULL, previous jsonb)""")
        conn.execute("ALTER TABLE schedule_shared_undo ADD COLUMN IF NOT EXISTS actor_id bigint")


def list_posts(conn, monday, today, admin_id):
    rows = conn.execute("""SELECT payload FROM schedule_shared_posts
        WHERE (payload->>'day' >= %s AND payload->>'day' < %s)
           OR (payload->>'kind' = 'announcement' AND payload->>'expires' >= %s)
        ORDER BY id""", (monday.isoformat(), (monday + timedelta(days=7)).isoformat(), today.isoformat()))
    posts = [row["payload"] for row in rows]
    can_undo = admin_id is not None and conn.execute(
        """SELECT 1 FROM schedule_shared_undo
           WHERE slot AND (actor_id = %s OR (actor_id IS NULL AND %s))""",
        (admin_id, is_primary_admin_id(admin_id)),
    ).fetchone() is not None
    return {"posts": posts, "canUndo": can_undo}


def write_post(conn, request, today, admin_id):
    action = request.get("action")
    if action not in ("undo", "save", "delete"):
        raise ValueError()
    conn.execute("SELECT pg_advisory_xact_lock(%s)", (REVISION_LOCK,))
    if action == "undo":
        undo = conn.execute(
            """DELETE FROM schedule_shared_undo
               WHERE slot AND (actor_id = %s OR (actor_id IS NULL AND %s))
               RETURNING post_id, previous""",
            (admin_id, is_primary_admin_id(admin_id)),
        ).fetchone()
        if undo is None:
            raise RevisionConflict()
        if undo["previous"] is None:
            conn.execute("DELETE FROM schedule_shared_posts WHERE id = %s", (undo["post_id"],))
        else:
            restored = undo["previous"]
            restored["revision"] = str(uuid4())
            put_post(conn, undo["post_id"], restored)
        return

    post_id = UUID(text(request.get("id"), 36))
    row = conn.execute("SELECT payload FROM schedule_shared_posts WHERE id = %s", (post_id,)).fetchone()
    previous = row["payload"] if row else None
    if request.get("revision") != (previous["revision"] if previous else None):
        raise RevisionConflict()
    if action == "delete":
        if previous is None:
            raise RevisionConflict()
        conn.execute("DELETE FROM schedule_shared_posts WHERE id = %s", (post_id,))
    else:
        payload = post_data(request.get("post"), today)
        payload.update(id=str(post_id), revision=str(uuid4()))
        put_post(conn, post_id, payload)

    conn.execute("""INSERT INTO schedule_shared_undo (slot, post_id, previous, actor_id)
        VALUES (true, %s, %s, %s)
        ON CONFLICT (slot) DO UPDATE
        SET post_id = EXCLUDED.post_id, previous = EXCLUDED.previous, actor_id = EXCLUDED.actor_id""",
        (post_id, Jsonb(previous) if previous is not None else None, admin_id))


def put_post(conn, post_id, payload):
    conn.execute("""INSERT INTO schedule_shared_posts (id, payload) VALUES (%s, %s)
        ON CONFLICT (id) DO UPDATE SET payload = EXCLUDED.payload""", (post_id, Jsonb(payload)))


def read_request(env):
    size = int(env.get("CONTENT_LENGTH") or "0")
    if not 0 < size <= 16000:
        raise ValueError()
    request = json.loads(env["wsgi.input"].read(size))
    if not isinstance(request, dict) or (request.get("action") == "save" and not isinstance(request.get("post"), dict)):
        raise ValueError()
    return request


def shared_response(env):
    method = env["REQUEST_METHOD"]
    if method not in ("GET", "POST"):
        return "405 Method Not Allowed", {"error": "Метод недоступен."}
    auth = env.get("HTTP_AUTHORIZATION", "")
    user = verified_telegram_user(auth[4:]) if auth.startswith("tma ") and len(auth) <= MAX_INIT_DATA_BYTES + 4 else None
    if user is None:
        return "401 Unauthorized", {"error": "Открой расписание заново из Telegram."}
    admin = is_admin_id(user)
    if method == "POST" and not admin:
        return "403 Forbidden", {"error": "Для публикации нужен доступ админа."}
    dsn = os.getenv("DATABASE_URL", "").strip()
    if not dsn:
        return "503 Service Unavailable", {"error": "База для общих записей ещё не подключена."}

    today = datetime.now(MINSK).date()
    try:
        if method == "GET":
            monday = iso_day(parse_qs(env["QUERY_STRING"]).get("date", [""])[0])
            if monday.weekday() or abs((monday - today).days) > 370:
                raise ValueError()
        else:
            request = read_request(env)
        ensure_tables(dsn)
        with psycopg.connect(dsn, connect_timeout=5, row_factory=dict_row) as conn:
            if method == "GET":
                return "200 OK", list_posts(conn, monday, today, user if admin else None)
            write_post(conn, request, today, user)
            return "200 OK", {"ok": True}
    except (ValueError, RecursionError):
        return "400 Bad Request", {"error": "Проверь текст, подгруппу и дату."}
    except RevisionConflict:
        return "409 Conflict", {"error": "Запись уже изменилась. Открой её заново."}
    except psycopg.Error:
        return "503 Service Unavailable", {"error": "Общие записи временно недоступны."}
