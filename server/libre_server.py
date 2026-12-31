#!/usr/bin/env python3
"""Local bridge: polls the LibreLinkUp cloud (same data LibreView / Health2Sync see),
keeps every reading in a local SQLite database and serves it over HTTP.

  GET /                       live web page
  GET /glucose?hours=12&high=&low=&target=   latest reading, delta, sensor info, history and "correction"
  GET /stats?low=70&high=180  time in range, average and A1c estimate (today / 7 days)
  GET /readings?start=&end=   readings between two Unix times
  GET /export.csv             every stored reading
  GET/POST /events            meals, insulin and exercise
                              (POST {kind, timestamp?, carbs?, units?, insulinType?, activity?, minutes?, intensity?, note?, photo?,
                               slow? or absorption? (minutes), calories?, protein?, fat? for a meal})
  PATCH /events/<id>          change fields (same as POST; "removePhoto": true drops the photo)
  DELETE /events/<id>
  GET /photos/<id>            meal photo
  POST /meals/estimate        {photo?, mediaType?, text?} -> AI estimate of the carbs, calories, protein and fat
  GET/POST /profile           {sex, birthYear, heightCm, weightKg, activity, goal, calories?} and the recommended calories,
                              protein, fat and carbs a day that follow from it (also "foodGoal" in /glucose)
  GET /meals?days=30&high=180 meals with their glucose impact and how the insulin dose worked out
  GET /exercise?days=30&low=70 exercise with how glucose responded, during and in the 12 h after
  GET /exercise/check?activity=walk&minutes=30&intensity=moderate&low=70&start=...
                              where glucose is heading if you do it, and carbs to take first if that's too low
  POST /exercise/import       workouts recorded by other apps {sessions: [{externalId, app?, timestamp, minutes,
                              activity, heartRate?, meters?}]}; ones already in the log aren't added twice
  GET /dose?carbs=50&target=120&low=70&slow=0   rapid-insulin suggestion learned from the history
  GET /correction?high=180&low=70&target=120   whether to remind about a correction dose (also in /glucose)
  GET /basal?low=70           long-acting checks: last dose, fasting drift, share of the daily dose
  GET /settings               the target range and dose target the web page uses (config "targets")
  POST /dose/history          {carbs, note?, description?, target?, low?, high?} -> the same, adjusted by the AI
                              for how similar meals went
  GET /summary, POST /summary/generate   weekly recap written by the AI

Config: ~/.config/freestyle-bar/config.json
  {"email": "...", "lan": false, "hosts": []}
On macOS, if "password" is omitted it is read from the Keychain
(service "freestyle-bar", account = email); on other systems put it in the file. "lan": true listens on all interfaces
so other devices at home can open the web page.
Requests must name this server by localhost, an IP address, a single-label name,
a *.local or *.ts.net name, or one listed in "hosts" (blocks DNS rebinding), and
POSTs must be JSON (so other websites open in a browser cannot send them).
Glucose features use the standard library only; meal estimates, dose adjustment and weekly
summaries use the provider set under "ai" in config.json (see ai.py): Claude through the Agent SDK and your
subscription login by default, or the Gemini API or any OpenAI-compatible API (Groq, Ollama, ...).
"""
import base64
import bisect
import contextlib
import gzip
import hashlib
import json
import math
import os
import sqlite3
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import ai
import basal
import correction
import dosing
import exercise
import insights
import localtime
import nutrition

CONFIG_PATH = os.path.expanduser("~/.config/freestyle-bar/config.json")
DATA_DIR = os.path.expanduser("~/Library/Application Support/freestyle-bar")
DB_PATH = os.path.join(DATA_DIR, "glucose.db")
PHOTO_DIR = os.path.join(DATA_DIR, "photos")
WEB_PAGE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "web.html")
FAVICON = os.path.join(os.path.dirname(os.path.abspath(__file__)), "favicon.svg")
PORT = int(os.environ.get("FREESTYLE_BAR_PORT", "8765"))
POLL_SECONDS = 60
DEFAULT_BASE = "https://api.libreview.io"
TREND_ARROWS = {1: "↓", 2: "↘", 3: "→", 4: "↗", 5: "↑"}

state = {"reading": None, "sensor": None, "error": None, "updated": None}
lock = threading.Lock()


def log(msg):
    print(f"{datetime.now().isoformat(timespec='seconds')} {msg}", flush=True)


def load_config():
    with open(CONFIG_PATH) as f:
        cfg = json.load(f)
    if not cfg.get("password"):
        if sys.platform != "darwin":
            raise ValueError('no "password" (the Keychain is only used on macOS)')
        cfg["password"] = subprocess.run(
            ["security", "find-generic-password", "-s", "freestyle-bar", "-a", cfg["email"], "-w"],
            capture_output=True, text=True, check=True,
        ).stdout.strip()
    return cfg


# --- storage -----------------------------------------------------------------

# One connection is kept open and shared (connecting and checking the schema costs more than most queries).
# db_lock also guards `recent` and events_version.
db_lock = threading.RLock()
shared = {"path": None, "conn": None, "version": None}
RECENT_DAYS = 32          # readings kept in memory: the 30 days the fits and journals look back, and a margin
recent = {"since": None, "rows": []}   # [(ts, mgdl)] from `since` on, sorted; since None: not loaded


def connect():
    """Opens DB_PATH, creating or upgrading its tables."""
    conn = sqlite3.connect(DB_PATH, timeout=10, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("CREATE TABLE IF NOT EXISTS readings (ts INTEGER PRIMARY KEY, mgdl INTEGER NOT NULL, trend INTEGER)")
    conn.execute("""CREATE TABLE IF NOT EXISTS events (
        id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, kind TEXT NOT NULL,
        carbs REAL, units REAL, insulin_type TEXT, note TEXT, photo TEXT, estimate TEXT,
        activity TEXT, minutes REAL, intensity TEXT, absorption REAL, source TEXT,
        calories REAL, protein REAL, fat REAL, nutrition_source TEXT)""")
    columns = {r[1] for r in conn.execute("PRAGMA table_info(events)")}
    for col, kind in (("activity", "TEXT"), ("minutes", "REAL"), ("intensity", "TEXT"), ("absorption", "REAL"), ("source", "TEXT"),
                      ("calories", "REAL"), ("protein", "REAL"), ("fat", "REAL"), ("nutrition_source", "TEXT")):
        if col not in columns:  # databases from before exercise, slow meals, imports or calories were logged
            conn.execute(f"ALTER TABLE events ADD COLUMN {col} {kind}")
    conn.execute("""CREATE TABLE IF NOT EXISTS summaries (
        id INTEGER PRIMARY KEY AUTOINCREMENT, created INTEGER NOT NULL,
        period_start INTEGER NOT NULL, period_end INTEGER NOT NULL, text TEXT NOT NULL)""")
    # Workouts from other apps, by that app's id for them. Kept when their entry is deleted, so it doesn't come back.
    # event_id is NULL for ones another entry already covers; entry is what was last put in the log (JSON).
    conn.execute("""CREATE TABLE IF NOT EXISTS imports (
        external_id TEXT PRIMARY KEY, event_id INTEGER, entry TEXT)""")
    conn.execute("CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)")   # value: JSON
    conn.execute("CREATE INDEX IF NOT EXISTS events_ts ON events (ts)")
    conn.commit()
    return conn


def close_db():
    """Closes the shared connection and forgets what was read through it."""
    with db_lock:
        if shared["conn"]:
            shared["conn"].close()
        shared.update(path=None, conn=None, version=None)
        forget_cached()


def forget_cached():
    global events_version
    recent.update(since=None, rows=[])
    events_version += 1


@contextlib.contextmanager
def db():
    """The shared connection, for one transaction: committed at the end, rolled back on an error."""
    with db_lock:
        if shared["path"] != DB_PATH:
            close_db()
            shared.update(conn=connect(), path=DB_PATH)
        conn = shared["conn"]
        # Changes when another program wrote to the database (not for our own writes).
        version = conn.execute("PRAGMA data_version").fetchone()[0]
        if version != shared["version"]:
            shared["version"] = version
            forget_cached()
        try:
            yield conn
        except BaseException:
            conn.rollback()
            raise
        conn.commit()


SELECT_READINGS = "SELECT ts, mgdl FROM readings WHERE ts >= ? AND ts <= ? ORDER BY ts"


def select_readings(conn, since_ts, until_ts=None):
    return [(r[0], r[1]) for r in conn.execute(SELECT_READINGS, (since_ts, until_ts or 2 ** 40))]


def store(rows):
    with db() as conn:
        before = conn.total_changes
        conn.executemany("INSERT OR IGNORE INTO readings (ts, mgdl, trend) VALUES (?, ?, ?)", rows)
        if conn.total_changes != before and recent["since"] is not None:
            # Read back what's there from the oldest of these on (older points can fill gaps).
            start = max(recent["since"], min(r[0] for r in rows))
            recent["rows"][bisect.bisect_left(recent["rows"], (start,)):] = select_readings(conn, start)


def history(since_ts, until_ts=None):
    """Readings [(ts, mgdl)] between two times, from memory when they're recent enough."""
    floor = int(time.time()) - RECENT_DAYS * 86400
    if since_ts < floor:
        # A long range, on a connection of its own so the others don't wait for it.
        with db():  # the tables exist
            pass
        with contextlib.closing(sqlite3.connect(DB_PATH, timeout=10)) as conn:
            return select_readings(conn, since_ts, until_ts)
    with db() as conn:
        if recent["since"] is None or since_ts < recent["since"]:
            recent.update(since=floor, rows=select_readings(conn, floor))
        elif recent["since"] < floor - 86400:  # once a day, drop the oldest
            recent.update(since=floor, rows=recent["rows"][bisect.bisect_left(recent["rows"], (floor,)):])
        return between(recent["rows"], since_ts, until_ts or 2 ** 40)


def between(readings, start, end):
    """The part of readings (sorted) from start to end, both included."""
    return readings[bisect.bisect_left(readings, (start,)):bisect.bisect_left(readings, (end + 1,))]


def event_json(r):
    return {
        "id": r["id"], "ts": r["ts"], "timestamp": iso(r["ts"]), "kind": r["kind"],
        "carbs": r["carbs"], "units": r["units"], "insulinType": r["insulin_type"], "note": r["note"],
        "activity": r["activity"], "minutes": r["minutes"], "intensity": r["intensity"],
        "calories": r["calories"], "protein": r["protein"], "fat": r["fat"],
        "absorption": r["absorption"], "slow": bool(r["absorption"] and r["absorption"] > dosing.CARB_MINUTES),
        # Photos left behind on another computer aren't offered (the row still names them).
        "photo": f"/photos/{r['id']}" if r["photo"] and os.path.exists(os.path.join(PHOTO_DIR, r["photo"])) else None,
        "estimate": json.loads(r["estimate"]) if r["estimate"] else None,
        # {"kind": "started"} (begun in an app, so its length was a guess) or {"kind": "import", "app", "heartRate", "meters", "basis"}
        "source": json.loads(r["source"]) if r["source"] else None,
    }


def events(since_ts, kind=None):
    with db() as conn:
        rows = conn.execute("SELECT * FROM events WHERE ts >= ? AND (? IS NULL OR kind = ?) ORDER BY ts",
                            (since_ts, kind, kind)).fetchall()
    return [event_json(r) for r in rows]


def parse_time(value):
    return int(datetime.fromisoformat(value.replace("Z", "+00:00")).timestamp())


def save_photo(conn, eid, body):
    os.makedirs(PHOTO_DIR, exist_ok=True)
    ext = {"image/png": "png", "image/webp": "webp", "image/gif": "gif"}.get(body.get("mediaType"), "jpg")
    name = f"{eid}.{ext}"
    with open(os.path.join(PHOTO_DIR, name), "wb") as f:
        f.write(base64.b64decode(body["photo"]))
    conn.execute("UPDATE events SET photo = ? WHERE id = ?", (name, eid))
    return name


def remove_photo(name):
    try:
        os.remove(os.path.join(PHOTO_DIR, name))
    except FileNotFoundError:
        pass


events_version = 0  # bumped on every change to the log, so cached fits know to redo


def bump_events():
    global events_version
    with db_lock:
        events_version += 1


def add_event(body):
    kind = body.get("kind")
    if kind not in ("meal", "insulin", "exercise"):
        raise ValueError("kind must be meal, insulin or exercise")
    ts = parse_time(body["timestamp"]) if body.get("timestamp") else int(time.time())
    if kind == "exercise":
        exercise.validate({**body, "ts": ts}, time.time())
    absorption = absorption_of(body) if kind == "meal" else None
    food = nutrition.amounts(body) if kind == "meal" else {}
    known = any(v is not None for v in food.values())
    with db() as conn:
        cur = conn.execute(
            """INSERT INTO events (ts, kind, carbs, units, insulin_type, note, estimate, activity, minutes, intensity, absorption, source,
                                   calories, protein, fat, nutrition_source)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            (ts, kind, body.get("carbs"), body.get("units"), body.get("insulinType"), (body.get("note") or "").strip() or None,
             json.dumps(body["estimate"]) if body.get("estimate") else None,
             body.get("activity"), body.get("minutes"), body.get("intensity"), absorption,
             json.dumps({"kind": "started"}) if kind == "exercise" and body.get("started") else None,
             food.get("calories"), food.get("protein"), food.get("fat"), "logged" if known else None))
        eid = cur.lastrowid
        if body.get("photo"):
            save_photo(conn, eid, body)
        row = conn.execute("SELECT * FROM events WHERE id = ?", (eid,)).fetchone()
    bump_events()
    if kind == "meal" and not known:
        nutrition_wanted.set()
    return event_json(row)


def absorption_of(body):
    """A meal's absorption time in minutes from a request: "slow": true for dosing.SLOW_MEAL_MINUTES, or
    "absorption" in minutes (60 to 480); None (the usual 3 h) otherwise."""
    if body.get("absorption") is not None:
        value = body["absorption"]
        if isinstance(value, bool) or not isinstance(value, (int, float)) or not 60 <= value <= 480:
            raise ValueError("absorption must be between 60 and 480 minutes")
        return float(value)
    return dosing.SLOW_MEAL_MINUTES if body.get("slow") else None


EDITABLE = {"carbs": "carbs", "units": "units", "insulinType": "insulin_type", "note": "note",
            "activity": "activity", "minutes": "minutes", "intensity": "intensity"}


def update_event(eid, body):
    """Changes the fields present in body; the others stay as they are."""
    with db() as conn:
        row = conn.execute("SELECT * FROM events WHERE id = ?", (eid,)).fetchone()
        if not row:
            raise LookupError("No such entry")
        sets = {col: body[key] for key, col in EDITABLE.items() if key in body}
        if "note" in sets:
            sets["note"] = (sets["note"] or "").strip() or None
        if body.get("timestamp"):
            sets["ts"] = parse_time(body["timestamp"])
        if "estimate" in body:
            sets["estimate"] = json.dumps(body["estimate"]) if body["estimate"] else None
        if row["kind"] == "meal" and ("slow" in body or "absorption" in body):
            sets["absorption"] = absorption_of(body)
        if row["kind"] == "meal":
            food = nutrition.amounts(body)
            if food:
                sets.update(food, nutrition_source="logged")
            elif row["nutrition_source"] != "logged" and any(k in sets and sets[k] != row[k] for k in ("note", "carbs")):
                sets["nutrition_source"] = None   # it's other food now, so what was filled in is worked out again
                nutrition_wanted.set()
        if row["kind"] == "exercise":
            exercise.validate({k: sets.get(col, row[col]) for k, col in
                               (("activity", "activity"), ("minutes", "minutes"), ("intensity", "intensity"), ("ts", "ts"))},
                              time.time())
        if sets:
            conn.execute(f"UPDATE events SET {', '.join(f'{c} = ?' for c in sets)} WHERE id = ?", (*sets.values(), eid))
        if (body.get("photo") or body.get("removePhoto")) and row["photo"]:
            remove_photo(row["photo"])
            conn.execute("UPDATE events SET photo = NULL WHERE id = ?", (eid,))
        if body.get("photo"):
            save_photo(conn, eid, body)
        row = conn.execute("SELECT * FROM events WHERE id = ?", (eid,)).fetchone()
    bump_events()
    return event_json(row)


# --- calories, protein and fat -------------------------------------------------

NUTRITION_BATCH = 20      # meals per question to the AI
nutrition_wanted = threading.Event()   # a meal was logged without them


def fill_nutrition():
    """Asks the AI for the calories, protein and fat of the latest meals from the last 30 days that were logged
    without them (by an older app, or typed in without an estimate). Returns how many it looked at.

    nutrition_source says where a meal's came from: "logged" with it, "ai" for the ones filled in here,
    "none" when the AI couldn't tell, or NULL when it hasn't been asked. Nothing else about the meal changes.
    """
    if not ai.available():
        return 0
    with db() as conn:
        rows = conn.execute("""SELECT * FROM events WHERE kind = 'meal' AND ts >= ? AND nutrition_source IS NULL
                               AND (note IS NOT NULL OR estimate IS NOT NULL) ORDER BY ts DESC LIMIT ?""",
                            (int(time.time()) - 30 * 86400, NUTRITION_BATCH)).fetchall()
    if not rows:
        return 0
    meals = []
    for r in rows:
        est = json.loads(r["estimate"]) if r["estimate"] else {}
        meals.append({"id": r["id"], "note": r["note"], "dish": est.get("description"), "carbs": r["carbs"],
                      "items": [{"name": i.get("name"), "carbs": i.get("carbs")} for i in est.get("items") or []]})
    answers = {a["id"]: a for a in ai.estimate_nutrition(meals)["meals"]}
    filled = 0
    with db() as conn:
        for r in rows:
            try:
                food = nutrition.amounts({k: answers[r["id"]][k] for k in nutrition.AMOUNTS})
                source = "ai"
                filled += 1
            except (KeyError, ValueError):
                food, source = dict.fromkeys(nutrition.AMOUNTS), "none"
            # Not if the meal was changed while the AI was working: then it's asked again.
            conn.execute("""UPDATE events SET calories = ?, protein = ?, fat = ?, nutrition_source = ?
                            WHERE id = ? AND nutrition_source IS NULL AND note IS ? AND carbs IS ?""",
                         (food["calories"], food["protein"], food["fat"], source, r["id"], r["note"], r["carbs"]))
    log(f"calories filled in for {filled} of {len(rows)} meals")
    return len(rows)


def nutrition_filler():
    while True:
        nutrition_wanted.clear()
        try:
            while fill_nutrition():
                pass
        except Exception as e:  # tried again later
            log(f"calorie estimate error: {e}")
        nutrition_wanted.wait(3600)


def get_profile():
    with db() as conn:
        row = conn.execute("SELECT value FROM settings WHERE key = 'profile'").fetchone()
    return json.loads(row["value"]) if row else None


def food_goal():
    return nutrition.goal(get_profile(), localtime.now().year)


def save_profile(body):
    profile = nutrition.validate_profile(body, localtime.now().year)
    with db() as conn:
        conn.execute("INSERT OR REPLACE INTO settings VALUES ('profile', ?)", (json.dumps(profile),))
    return {"profile": profile, "goal": food_goal()}


def import_exercise(body):
    """Adds workouts other apps recorded; {"added", "updated"} counts. Sending the same ones again changes nothing.

    One that overlaps an entry in the log is the same session (see exercise.same_session): it corrects the
    entry's times, or is left out. One that was changed in the other app updates its entry, unless the entry
    was edited since. One whose entry was deleted stays deleted.
    """
    items = body.get("sessions")
    if not isinstance(items, list) or len(items) > 500:
        raise ValueError("sessions must be a list of at most 500")
    now = time.time()
    added = updated = 0
    fields = ("ts", "minutes", "activity", "intensity")
    parsed = []
    for s in items:
        for key in ("minutes", "heartRate", "meters"):
            v = s.get(key)
            if v is not None and (isinstance(v, bool) or not isinstance(v, (int, float)) or not 0 <= v < 1e7):
                raise ValueError(f"{key} must be a number")
        ext, minutes = str(s.get("externalId") or "")[:200], round(s.get("minutes") or 0)
        if not ext or not s.get("timestamp"):
            raise ValueError("each session needs an externalId and a timestamp")
        ts = parse_time(s["timestamp"])
        if not 5 <= minutes <= 600 or ts + minutes * 60 > now + 300:
            continue   # too short to matter, a recording left running, or not over yet
        activity, intensity, basis = exercise.judge(s.get("activity"), minutes, s.get("heartRate"), s.get("meters"))
        source = {"kind": "import", "app": str(s.get("app") or "")[:60] or None, "basis": basis,
                  "heartRate": round(s["heartRate"]) if s.get("heartRate") else None,
                  "meters": round(s["meters"]) if s.get("meters") else None}
        parsed.append((ext, {"ts": ts, "minutes": minutes, "activity": activity, "intensity": intensity}, source))
    with db() as conn:
        for ext, new, source in sorted(parsed, key=lambda p: p[1]["ts"]):
            def write(eid, values):
                conn.execute("UPDATE events SET ts = ?, minutes = ?, activity = ?, intensity = ?, source = ? WHERE id = ?",
                             (*(values[k] for k in fields), json.dumps(source), eid))

            def remember(eid, entry):
                conn.execute("INSERT OR REPLACE INTO imports VALUES (?, ?, ?)", (ext, eid, json.dumps(entry)))
            seen = conn.execute("SELECT * FROM imports WHERE external_id = ?", (ext,)).fetchone()
            if seen:
                before = json.loads(seen["entry"]) if seen["entry"] else None
                row = conn.execute("SELECT * FROM events WHERE id = ?", (seen["event_id"],)).fetchone()
                # Heart rate or distance can also arrive later than the workout itself.
                changed = row and (before != new or row["source"] != json.dumps(source))
                if before and changed and all(row[k] == before[k] for k in fields):
                    write(row["id"], new)
                    remember(row["id"], new)
                    updated += 1
                continue
            near = conn.execute("SELECT * FROM events WHERE kind = 'exercise' AND ts BETWEEN ? AND ?",
                                (new["ts"] - 600 * 60, new["ts"] + new["minutes"] * 60)).fetchall()
            verdicts = [(exercise.same_session(new, e), e) for e in map(event_json, near)]
            if any(v == "covered" for v, _ in verdicts):
                remember(None, None)
                continue
            same = next((e for v, e in verdicts if v == "replace"), None)
            if same:
                # What it was and how hard it felt was chosen by hand, so only the times change.
                entry = {**new, "activity": same["activity"], "intensity": same["intensity"]}
                source["basis"] = None
                write(same["id"], entry)
                remember(same["id"], None)
                updated += 1
            else:
                cur = conn.execute("INSERT INTO events (ts, kind, minutes, activity, intensity, source) VALUES (?, 'exercise', ?, ?, ?, ?)",
                                   (new["ts"], new["minutes"], new["activity"], new["intensity"], json.dumps(source)))
                remember(cur.lastrowid, new)
                added += 1
    if added or updated:
        bump_events()
    return {"added": added, "updated": updated}


def delete_event(eid):
    with db() as conn:
        row = conn.execute("SELECT photo FROM events WHERE id = ?", (eid,)).fetchone()
        conn.execute("DELETE FROM events WHERE id = ?", (eid,))
    bump_events()
    if row and row["photo"]:
        remove_photo(row["photo"])


fit_cache, fit_lock = {}, threading.Lock()   # low -> (key, fit)


def fitted(low=70):
    """(carb ratio and sensitivity or None without insulin logs, exercise effects), learned from the
    last 30 days. Kept until a new reading arrives or the log changes."""
    with fit_lock:
        since = int(time.time()) - 30 * 86400
        readings = history(since)
        key = (readings[-1][0] if readings else None, events_version)
        if fit_cache.get(low, (None,))[0] != key:
            if len(fit_cache) > 8:  # only a few different settings are ever in use
                fit_cache.clear()
            fit_cache[low] = (key, exercise.fit(readings, events(since), low, since))
        return fit_cache[low][1]


def dosing_params(low=70):
    return fitted(low)[0]


outcomes = {}   # (kind, low, high) -> (what they were worked out from, {event id: (readings in its window, result)})


def settled(kind, low, high, params, fx, version):
    """Results kept for finished meals or sessions, which don't change until the log or the learned
    numbers do. Each also has to match on how many readings its window holds (they're only ever added)."""
    basis = (version, params and (params["sensitivity"], [b["carbRatio"] for b in params["byTime"].values()]),
             fx.isf, fx.model["rates"], [e["id"] for e in fx.exercises], fx.rapid[0]["id"] if fx.rapid else None)
    found = outcomes.get((kind, low, high))
    if not found or found[0] != basis:
        if len(outcomes) > 8:
            outcomes.clear()
        found = outcomes[(kind, low, high)] = (basis, {})
    return found[1]


def meals_with_impact(since_ts, high, low=70):
    now = time.time()
    version = events_version   # before reading the log, so a change meanwhile can't be missed
    context = events(since_ts - 4 * 3600)
    meals = [e for e in context if e["kind"] == "meal"]
    insulin = [e for e in context if e["kind"] == "insulin"]
    params, fx = fitted(low)
    done = settled("meal", low, high, params, fx, version)
    every = history(int(since_ts) - 15 * 60)
    out = []
    for m in meals:
        if m["ts"] < since_ts:
            continue
        readings = between(every, m["ts"] - 15 * 60, m["ts"] + insights.MEAL_WINDOW)
        kept = done.get(m["id"])
        if kept and kept[0] == len(readings):
            m.update(kept[1])
            out.append(m)
            continue
        # Only exercise that can be named counts: a faint boost from the day before isn't "with exercise".
        items = fx.describe(m["ts"] - 3600, m["ts"] + insights.MEAL_WINDOW)
        meal_fx = fx if items else dosing.NO_EXERCISE
        m["impact"] = insights.meal_impact(m["ts"], readings, high, now, meal_fx)
        m["dose"] = dosing.meal_dose(m["ts"], meals, insulin, readings, low, high, now, params, meal_fx)
        exercised = meal_fx.lowered(m["ts"], m["ts"] + insights.MEAL_WINDOW)
        m["exercise"] = None
        if abs(exercised) >= 10:
            m["exercise"] = {"items": items, "effect": round(exercised)}
        if now >= m["ts"] + insights.MEAL_WINDOW:
            done[m["id"]] = (len(readings), {k: m[k] for k in ("impact", "dose", "exercise")})
        out.append(m)
    return out


def exercise_with_impact(since_ts, low=70):
    now = time.time()
    version = events_version
    context = events(since_ts - 6 * 3600)
    params, fx = fitted(low)
    done = settled("exercise", low, None, params, fx, version)
    every = history(int(since_ts) - 15 * 60)
    out = []
    for e in exercise.sessions(context):
        if e["ts"] < since_ts:
            continue
        finished = exercise.ends_at(e) + 12 * 3600
        readings = between(every, e["ts"] - 15 * 60, finished)
        kept = done.get(e["id"])
        if kept and kept[0] == len(readings):
            e["impact"] = kept[1]
            out.append(e)
            continue
        e["impact"] = exercise.impact(e, readings, params, fx, context, low, now)
        for k in ("lowest", "lowAfter"):
            if e["impact"] and e["impact"][k]:
                e["impact"][k]["timestamp"] = iso(e["impact"][k]["ts"])
        # Near the start of the range a slow meal from before it may be missing from context, so those aren't kept.
        if now >= finished and e["ts"] >= since_ts + 3 * 3600:
            done[e["id"]] = (len(readings), e["impact"])
        out.append(e)
    return out


def exercise_check(activity, minutes, intensity, low, start=None, eid=None):
    """exercise.outlook for a session starting at `start` (now if None), or {"available": False, "reason"}.
    eid: its entry, when it's in the log already."""
    now = int(time.time())
    session = {"id": eid, "ts": start or now, "minutes": minutes, "activity": activity, "intensity": intensity}
    exercise.validate(session, now)
    dosing.validate_request(0, 120, low)

    def no(reason):
        return {"available": False, "reason": reason}
    if session["ts"] > now + exercise.CHECK_AHEAD:
        return no("Check again within an hour of starting: too much can change before then.")
    if exercise.ends_at(session) <= now:
        return no("This session is over.")
    readings = history(now - 30 * 60)
    if not readings or readings[-1][0] < now - 15 * 60:
        return no("No recent glucose reading: check your glucose before you start.")
    params, fx = fitted(low)
    if not params:
        return no("Log your rapid and long-acting insulin for a day or two to see where glucose is heading.")
    fc = insights.forecast(readings)
    out = exercise.outlook(session, params, fx, readings[-1][1], fc["slope"] if fc else None, events(now - 10 * 3600), now, low)
    out["lowestTimestamp"] = iso(out.pop("lowestTs"))
    return {"available": True, **out}


def dose_suggestion(carbs, target, low, slow=False):
    """slow: the meal is slow to absorb (high fat or protein). The dose for it is the same, but its carbs are
    counted as absorbing over dosing.SLOW_MEAL_MINUTES once it's logged with "slow" ("absorptionMinutes")."""
    dosing.validate_request(carbs, target, low)
    params, fx = fitted(low)
    if not params:
        raise RuntimeError("Log your rapid and long-acting insulin for a day or two first.")
    now = int(time.time())
    recent = history(now - 30 * 60)
    glucose = recent[-1][1] if recent and recent[-1][0] >= now - 15 * 60 else None
    fc = insights.forecast(recent) if glucose is not None else None
    s = dosing.suggest(params, carbs, glucose, fc["slope"] if fc else None, events(now - 8 * 3600), now, target, low,
                       exercise.dose_effect(fx, now))
    s["absorptionMinutes"] = dosing.SLOW_MEAL_MINUTES if slow else dosing.CARB_MINUTES
    return with_long_acting(s, basal.missed(events(now - 30 * 86400, "insulin"), now))


def with_long_acting(s, missed):
    """The suggestion s with the last long-acting dose ("longActing") and a warning if it looks missed."""
    s = {**s, "longActing": missed}
    if missed and missed["warning"]:
        s["alerts"] = s["alerts"] + [{"kind": "missedLong", "text": missed["warning"]}]
        s["warning"] = " ".join(a["text"] for a in s["alerts"])
    return s


def correction_status(high=None, low=None, target=None):
    """Whether to remind about a correction dose now (see correction.py), for the apps' own range.
    Never raises: a problem only means no reminder."""
    high = high or TARGETS["high"]
    low = low or TARGETS["low"]
    target = target or TARGETS["doseTarget"]
    try:
        now = int(time.time())
        readings = history(now - 6 * 3600)
        fc = insights.forecast([r for r in readings if r[0] >= now - 30 * 60])
        slope = fc["slope"] if fc and fc["fromTs"] >= now - 10 * 60 else None

        def suggest():
            try:
                return dose_suggestion(0, target, low)
            except RuntimeError:  # no insulin logged yet, so no ratios to work from
                return None
        return correction.check(readings, slope, events(now - 8 * 3600), now, high, suggest)
    except Exception as e:
        log(f"correction check error: {e}")
        return {"due": False, "reason": "error"}


def _int(q, key):
    """An optional whole-number query parameter (None if missing or not a number)."""
    try:
        return int(float(q[key])) if q.get(key) else None
    except ValueError:
        return None


def basal_check(low=70):
    now = int(time.time())
    context = events(now - 30 * 86400)
    readings = history(now - int(basal.LIMITS["driftDays"] * 86400) - 6 * 3600)
    return basal.check(readings, context, low, now, exercise.sessions(context))


# What the web page uses for the target range and dose target (the apps keep their own settings).
TARGETS = {"low": 70, "high": 180, "doseTarget": 120}


def configure_targets(cfg):
    for key, value in (cfg or {}).items():
        if key not in TARGETS:
            raise ValueError(f'unknown "targets" setting "{key}" (known: {", ".join(TARGETS)})')
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise ValueError(f'"targets.{key}" must be a number in mg/dL')
        TARGETS[key] = int(value)
    if not 50 <= TARGETS["low"] < TARGETS["high"] <= 400:
        raise ValueError('"targets": low must be at least 50 and below high, which is at most 400')
    dosing.validate_request(0, TARGETS["doseTarget"], TARGETS["low"])


def past_meal(m):
    """A logged meal as the AI sees it when comparing foods: what it was, the dose and how that went."""
    est, dose, impact = m["estimate"] or {}, m["dose"] or {}, m["impact"] or {}
    out = {
        "id": m["id"],
        "when": f"{localtime.at(m['ts']):%a %d %b %H:%M}",
        "note": m["note"], "dish": est.get("description"), "items": [i["name"] for i in est.get("items", [])] or None,
        "carbs": m["carbs"], "insulin": dose.get("units"), "minutesFromMeal": dose.get("minutesFromMeal"),
        "laterUnits": dose.get("laterUnits"), "formulaToday": dose.get("suggested"),
        "verdict": dose.get("verdict"), "outcome": dose.get("reason"),
        "peak": impact.get("peak"), "exercise": bool(m["exercise"]),
    }
    return {k: v for k, v in out.items() if v is not None}


def dose_from_history(body):
    """The formula's suggestion, then the AI's adjustment for how the same food went over the last 90 days.

    The AI only moves the carb part of the dose (see ai_units), and isn't asked when there's
    nothing to match on, no past meal to compare with, or the formula says no insulin now.
    """
    carbs, low = float(body["carbs"]), int(body.get("low", 70))
    s = dose_suggestion(carbs, int(body.get("target", 120)), low, bool(body.get("slow")))
    note, description = (body.get("note") or "").strip(), (body.get("description") or "").strip()
    if not ai.available() or not (note or description) or s["units"] <= 0:
        return s
    past = [past_meal(m) for m in meals_with_impact(int(time.time()) - 90 * 86400, int(body.get("high", 180)), low)
            if (m["note"] or m["estimate"]) and m["dose"] and m["dose"]["verdict"]][-200:]
    if not past:
        return s
    answer = ai.adjust_dose(
        {"note": note or None, "dish": description or None, "carbs": carbs},
        {k: s[k] for k in ("units", "carbUnits", "correctionUnits", "trendUnits", "activeDeducted", "periodCarbRatio", "period")},
        past)
    ids = {p["id"] for p in past}
    matches = [i for i in answer["matches"] if i in ids]
    units = ai_units(s, answer["units"]) if matches else s["units"]
    log(f"AI dose: formula {s['units']} u (carb part {s['carbUnits']} u), AI proposed {answer['units']} u, "
        f"used {units} u, matched meals {matches}: {answer['reason']}")
    return {**s, "units": units, "formulaUnits": s["units"],
            "history": {"units": units - s["units"], "reason": answer["reason"], "meals": len(matches)}}


def ai_units(s, proposed):
    """The formula's dose s with the AI's proposed total applied to the carb part only.

    The change is kept within half the carb part either way (so the carb part stays between half and
    one and a half times the formula's), an increase is never more than dosing.LIMITS["aiMaxIncrease"]
    units, and the result never goes above the formula's cap. Correction, trend and active insulin stay
    as the formula worked them out.
    """
    carb = max(0.0, s["carbUnits"])
    change = max(-carb / 2, min(carb / 2, dosing.LIMITS["aiMaxIncrease"], proposed - s["units"]))
    units = math.floor((s["units"] + change) * 2) / 2
    return max(0.0, min(units, s.get("maxUnits", units)))


def post_exercise():
    post = exercise.post_exercise(exercise.sessions(events(int(time.time()) - 24 * 3600)), time.time())
    if post:
        post["until"] = iso(post.pop("untilTs"))
    return post


# --- weekly summary ------------------------------------------------------------

def latest_summary():
    with db() as conn:
        r = conn.execute("SELECT * FROM summaries ORDER BY created DESC LIMIT 1").fetchone()
    if not r:
        return None
    return {"id": r["id"], "created": iso(r["created"]), "periodStart": iso(r["period_start"]),
            "periodEnd": iso(r["period_end"]), "text": r["text"]}


summary_lock = threading.Lock()


def generate_summary(low=70, high=180):
    if not ai.available():
        raise RuntimeError(ai.unavailable_reason())
    with summary_lock:
        start, end, prev_start = insights.week_bounds(localtime.now())
        s, e, p = int(start.timestamp()), int(end.timestamp()), int(prev_start.timestamp())
        sessions = [x for x in exercise_with_impact(s, low) if x["ts"] <= e]
        digest = insights.weekly_digest(history(s, e), history(p, s), events(s), meals_with_impact(s, high, low), low, high, s, e,
                                        sessions)
        if not digest["week"]:
            raise RuntimeError("No glucose data for the past week yet.")
        text = ai.weekly_summary(digest)
        with db() as conn:
            conn.execute("INSERT INTO summaries (created, period_start, period_end, text) VALUES (?, ?, ?, ?)",
                         (int(time.time()), s, e, text))
        log("weekly summary generated")
        return latest_summary()


def summary_scheduler():
    """Writes the weekly recap on Sunday from 19:00 local time, once per week."""
    while True:
        try:
            now = localtime.now()
            last = latest_summary()
            last_created = datetime.fromisoformat(last["created"]).astimezone(localtime.TZ) if last else None
            if now.weekday() == 6 and now.hour >= 19 and ai.available() and (
                    not last_created or last_created.date() != now.date()):
                generate_summary()
        except Exception as e:
            log(f"summary error: {e}")
        time.sleep(1800)


def iso(ts):
    return datetime.fromtimestamp(int(ts), timezone.utc).isoformat()  # whole seconds: the app's decoder rejects fractions


def delta_for(ts, mgdl):
    """Change vs the reading closest to 5 minutes earlier (3-10 min window)."""
    with db() as conn:
        row = conn.execute(
            "SELECT mgdl FROM readings WHERE ts BETWEEN ? AND ? ORDER BY ABS(ts - ?) LIMIT 1",
            (ts - 600, ts - 180, ts - 300),
        ).fetchone()
    return mgdl - row[0] if row else None


def stats(since_ts, low, high):
    vals = [m for _, m in history(since_ts)]
    if not vals:
        return None
    avg = sum(vals) / len(vals)
    return {
        "count": len(vals),
        "average": round(avg),
        "inRange": round(100 * sum(low <= v <= high for v in vals) / len(vals)),
        "below": round(100 * sum(v < low for v in vals) / len(vals)),
        "above": round(100 * sum(v > high for v in vals) / len(vals)),
        "gmi": round(3.31 + 0.02392 * avg, 1),  # glucose management indicator (A1c estimate)
    }


# --- LibreLinkUp client ------------------------------------------------------

class LibreLinkUp:
    def __init__(self, email, password, base=None, version="4.16.0"):
        self.email, self.password = email, password
        self.base = base or DEFAULT_BASE
        self.version = version
        self.token = None
        self.account_id = None

    def _headers(self):
        h = {
            "accept-encoding": "identity",
            "cache-control": "no-cache",
            "content-type": "application/json",
            "product": "llu.android",
            "version": self.version,
        }
        if self.token:
            h["authorization"] = f"Bearer {self.token}"
            h["account-id"] = self.account_id
        return h

    def _request(self, method, path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=self._headers())
        with urllib.request.urlopen(req, timeout=20) as resp:
            return json.load(resp)

    def login(self):
        self.token = None
        res = self._request("POST", "/llu/auth/login", {"email": self.email, "password": self.password})
        data = res.get("data") or {}
        if data.get("redirect"):
            self.base = f"https://api-{data['region']}.libreview.io"
            log(f"region redirect -> {self.base}")
            res = self._request("POST", "/llu/auth/login", {"email": self.email, "password": self.password})
            data = res.get("data") or {}
        if res.get("status") == 920 or "minimumVersion" in json.dumps(res):
            raise RuntimeError(f"API wants a newer client version: {res}")
        step = data.get("step")
        if step:
            raise RuntimeError(f"Open the LibreLinkUp app and accept: {step.get('type')} ({step.get('componentName')})")
        if "authTicket" not in data:
            raise RuntimeError(f"Login failed: {res}")
        self.token = data["authTicket"]["token"]
        self.account_id = hashlib.sha256(data["user"]["id"].encode()).hexdigest()
        log("logged in")

    def graph(self):
        if not self.token:
            self.login()
        try:
            conns = self._request("GET", "/llu/connections")["data"]
        except urllib.error.HTTPError as e:
            if e.code in (401, 403):
                self.login()
                conns = self._request("GET", "/llu/connections")["data"]
            else:
                raise
        if not conns:
            raise RuntimeError("No connections: invite this account from the FreeStyle Libre app (Share → LibreLinkUp)")
        pid = conns[0]["patientId"]
        return self._request("GET", f"/llu/connections/{pid}/graph")["data"]


def parse_ts(m):
    # FactoryTimestamp is UTC, e.g. "10/16/2026 11:15:00 AM"
    dt = datetime.strptime(m["FactoryTimestamp"], "%m/%d/%Y %I:%M:%S %p").replace(tzinfo=timezone.utc)
    return int(dt.timestamp())


def poll_loop(client):
    while True:
        try:
            g = client.graph()
            conn = g["connection"]
            cur = conn["glucoseMeasurement"]
            ts = parse_ts(cur)
            store([(parse_ts(m), m["ValueInMgPerDl"], None) for m in g.get("graphData", [])]
                  + [(ts, cur["ValueInMgPerDl"], cur.get("TrendArrow"))])
            reading = {
                "mgdl": cur["ValueInMgPerDl"],
                "mmol": round(cur["ValueInMgPerDl"] / 18.0182, 1),
                "trend": cur.get("TrendArrow"),
                "arrow": TREND_ARROWS.get(cur.get("TrendArrow"), "?"),
                "delta": delta_for(ts, cur["ValueInMgPerDl"]),
                "isHigh": cur.get("isHigh", False),
                "isLow": cur.get("isLow", False),
                "timestamp": iso(ts),
                "targetLow": conn.get("targetLow"),
                "targetHigh": conn.get("targetHigh"),
            }
            sensors = g.get("activeSensors") or []
            s = (sensors[0]["sensor"] if sensors else conn.get("sensor")) or {}
            sensor = {"serial": s.get("sn"), "activated": iso(s["a"]), "productType": s.get("pt")} if s.get("a") else None
            with lock:
                state.update(reading=reading, sensor=sensor, error=None,
                             updated=datetime.now(timezone.utc).isoformat())
            log(f"{reading['mgdl']} mg/dL {reading['arrow']} @ {reading['timestamp']}")
        except urllib.error.HTTPError as e:
            msg = f"HTTP {e.code}: {e.read()[:300]!r}"
            log(msg)
            with lock:
                state["error"] = msg
            if e.code == 429:
                time.sleep(300)
        except Exception as e:  # keep serving last known value
            log(f"error: {e}")
            with lock:
                state["error"] = str(e)
        time.sleep(POLL_SECONDS)


# --- HTTP --------------------------------------------------------------------

def allowed_host(header):
    """Whether a Host header names this server, rather than a website's own domain
    pointed at it (DNS rebinding)."""
    host = (header or "").strip().lower()
    if host.startswith("["):  # IPv6 literal
        return True
    host = host.rsplit(":", 1)[0] if host.count(":") == 1 else host
    if host == "localhost" or "." not in host or host.replace(".", "").isdigit():
        return True
    return host.endswith((".local", ".ts.net")) or host in allowed_hosts


allowed_hosts = set()


class Server(ThreadingHTTPServer):
    request_queue_size = 32   # clients ask for several things at once


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"     # connections stay open between requests
    timeout = 90                      # seconds an idle one is kept: longer than the clients' polling interval
    disable_nagle_algorithm = True
    wbufsize = 64 * 1024              # headers and body go out together
    unread = 0                        # bytes of this request's body not read yet

    def parse_request(self):
        ok = super().parse_request()
        if ok:
            length = self.headers.get("content-length") or "0"
            self.unread = int(length) if length.isdigit() else 1
            if self.headers.get("transfer-encoding"):
                self.unread = 1
        return ok

    def handle_one_request(self):
        super().handle_one_request()
        # Closing with the body still unread can reset the connection before the client reads the answer.
        length = self.headers.get("content-length", "") if getattr(self, "headers", None) else ""
        if self.unread and length.isdigit() and int(length) <= 1024 * 1024 and not self.headers.get("transfer-encoding"):
            try:
                self.rfile.read(int(length))
            except OSError:
                pass
        self.unread = 0

    def end_headers(self):
        # A body left unread would be taken for the next request, so such a connection isn't kept.
        if self.unread and not self.close_connection:
            self.send_header("connection", "close")
        super().end_headers()

    def _trusted(self, json_body=False):
        """Refuses requests a web page on another site could make from your browser."""
        if not allowed_host(self.headers.get("host")):
            self.send_error(403, "Unknown host")
            return False
        if json_body and not (self.headers.get("content-type") or "").lower().startswith("application/json"):
            self.send_error(415, "Send JSON")
            return False
        return True

    def _json(self, payload, status=200):
        self._send(json.dumps(payload).encode(), "application/json", status=status)

    def _body(self):
        length = int(self.headers.get("content-length") or 0)
        if length > 20 * 1024 * 1024:
            raise ValueError("Request too large")
        data = self.rfile.read(length)
        self.unread = 0
        return json.loads(data or b"{}")

    def _send(self, body, ctype, extra=None, status=200):
        """Sends body, compressed when that helps, or 304 when the client says it already has it."""
        extra = dict(extra or {})
        if self.command == "GET" and status == 200:
            extra["etag"] = f'"{hashlib.blake2b(body, digest_size=12).hexdigest()}"'
            if self.headers.get("if-none-match") == extra["etag"]:
                self.send_response(304)
                self.send_header("etag", extra["etag"])
                self.send_header("cache-control", "no-store")
                self.end_headers()
                return
        if len(body) > 1000 and not ctype.startswith("image/") or ctype == "image/svg+xml":
            extra["vary"] = "accept-encoding"
            if "gzip" in (self.headers.get("accept-encoding") or "").lower():
                body = gzip.compress(body, 1)
                extra["content-encoding"] = "gzip"
        self.send_response(status)
        self.send_header("content-type", ctype)
        self.send_header("content-length", str(len(body)))
        self.send_header("cache-control", "no-store")
        for k, v in extra.items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if not self._trusted():
            return
        url = urlparse(self.path)
        q = {k: v[0] for k, v in parse_qs(url.query).items()}
        path = url.path.rstrip("/")
        if path == "":
            with open(WEB_PAGE, "rb") as f:
                self._send(f.read(), "text/html; charset=utf-8")
        elif path == "/favicon.svg":
            with open(FAVICON, "rb") as f:
                self._send(f.read(), "image/svg+xml")
        elif path == "/glucose":
            hours = min(float(q.get("hours", 12)), 24 * 90)
            since = int(time.time() - hours * 3600)
            with lock:
                payload = dict(state)
            rows = history(since)
            payload["history"] = [{"mgdl": m, "timestamp": iso(ts)} for ts, m in rows]
            fc = insights.forecast(history(int(time.time()) - 30 * 60))
            if fc and fc["fromTs"] < time.time() - 10 * 60:
                fc = None  # data too old to project
            if fc:
                fc["points"] = [{"mgdl": p["mgdl"], "timestamp": iso(p["ts"])} for p in fc["points"]]
                fc["fromTimestamp"] = iso(fc.pop("fromTs"))
            payload["forecast"] = fc
            payload["events"] = events(since)
            payload["postExercise"] = post_exercise()
            payload["correction"] = correction_status(_int(q, "high"), _int(q, "low"), _int(q, "target"))
            payload["foodGoal"] = food_goal()
            payload["aiAvailable"] = ai.available()
            self._json(payload)
        elif path == "/stats":
            low, high = int(q.get("low", 70)), int(q.get("high", 180))
            midnight = localtime.now().replace(hour=0, minute=0, second=0, microsecond=0)
            week = localtime.now() - timedelta(days=7)
            payload = {"today": stats(int(midnight.timestamp()), low, high),
                       "week": stats(int(week.timestamp()), low, high)}
            self._send(json.dumps(payload).encode(), "application/json")
        elif path == "/readings":
            start = int(float(q.get("start", time.time() - 3 * 3600)))
            end = int(float(q.get("end", time.time())))
            self._json([{"mgdl": m, "timestamp": iso(ts)} for ts, m in history(start, end)])
        elif path == "/export.csv":
            lines = ["timestamp_utc,local_time,mg_dl,mmol_l"]
            for ts, m in history(0):
                local = localtime.at(ts).isoformat(" ")[:19]
                lines.append(f"{iso(ts)},{local},{m},{m / 18.0182:.1f}")
            self._send(("\n".join(lines) + "\n").encode(), "text/csv",
                       {"content-disposition": 'attachment; filename="glucose.csv"'})
        elif path == "/events":
            hours = min(float(q.get("hours", 24)), 24 * 365)
            self._json(events(int(time.time() - hours * 3600)))
        elif path.startswith("/photos/"):
            with db() as conn:
                row = conn.execute("SELECT photo FROM events WHERE id = ?", (path.split("/")[-1],)).fetchone()
            if not row or not row["photo"]:
                return self.send_error(404)
            ext = row["photo"].rsplit(".", 1)[-1]
            try:
                with open(os.path.join(PHOTO_DIR, row["photo"]), "rb") as f:
                    data = f.read()
            except FileNotFoundError:
                return self.send_error(404)
            self._send(data, {"jpg": "image/jpeg"}.get(ext, f"image/{ext}"))
        elif path == "/meals":
            since = int(time.time() - float(q.get("days", 30)) * 86400)
            self._json(meals_with_impact(since, int(q.get("high", 180)), int(q.get("low", 70))))
        elif path == "/exercise":
            since = int(time.time() - float(q.get("days", 30)) * 86400)
            self._json(exercise_with_impact(since, int(q.get("low", 70))))
        elif path == "/exercise/check":
            try:
                self._json(exercise_check(q.get("activity"), float(q.get("minutes", 30)), q.get("intensity"), int(q.get("low", TARGETS["low"])),
                                          parse_time(q["start"]) if q.get("start") else None, _int(q, "id")))
            except Exception as e:
                self._json({"error": str(e)}, 400)
        elif path == "/correction":
            self._json(correction_status(_int(q, "high"), _int(q, "low"), _int(q, "target")))
        elif path == "/basal":
            self._json(basal_check(int(q.get("low", TARGETS["low"]))))
        elif path == "/settings":
            self._json({"targets": TARGETS, "timezone": localtime.describe()})
        elif path == "/profile":
            self._json({"profile": get_profile(), "goal": food_goal()})
        elif path == "/dose":
            try:
                self._json(dose_suggestion(float(q.get("carbs", 0)), int(q.get("target", 120)), int(q.get("low", 70)),
                                           q.get("slow", "").lower() in ("1", "true")))
            except Exception as e:
                self._json({"error": str(e)}, 400)
        elif path == "/summary":
            self._json({"summary": latest_summary(), "aiAvailable": ai.available()})
        else:
            self.send_error(404)

    def do_POST(self):
        if not self._trusted(json_body=True):
            return
        path = urlparse(self.path).path.rstrip("/")
        q = {k: v[0] for k, v in parse_qs(urlparse(self.path).query).items()}
        try:
            if path == "/events":
                self._json(add_event(self._body()), 201)
            elif path == "/exercise/import":
                self._json(import_exercise(self._body()))
            elif path == "/meals/estimate":
                b = self._body()
                self._json(ai.estimate_meal(b.get("photo"), b.get("mediaType") or "image/jpeg", b.get("text")))
            elif path == "/profile":
                self._json(save_profile(self._body()))
            elif path == "/dose/history":
                self._json(dose_from_history(self._body()))
            elif path == "/summary/generate":
                self._json(generate_summary(int(q.get("low", 70)), int(q.get("high", 180))))
            else:
                self.send_error(404)
        except Exception as e:
            log(f"{path} error: {e}")
            self._json({"error": str(e)}, 400)

    def do_PATCH(self):
        if not self._trusted(json_body=True):
            return
        path = urlparse(self.path).path.rstrip("/")
        if not (path.startswith("/events/") and path.split("/")[-1].isdigit()):
            return self.send_error(404)
        try:
            self._json(update_event(int(path.split("/")[-1]), self._body()))
        except LookupError as e:
            self._json({"error": str(e)}, 404)
        except Exception as e:
            log(f"{path} error: {e}")
            self._json({"error": str(e)}, 400)

    def do_DELETE(self):
        if not self._trusted():
            return
        path = urlparse(self.path).path.rstrip("/")
        if path.startswith("/events/") and path.split("/")[-1].isdigit():
            delete_event(int(path.split("/")[-1]))
            self._json({"ok": True})
        else:
            self.send_error(404)

    def log_message(self, *args):
        pass


def main():
    try:
        cfg = load_config()
    except Exception as e:
        sys.exit(f"Cannot load config {CONFIG_PATH}: {e}")
    try:
        ai.configure(cfg.get("ai"))
    except ValueError as e:
        sys.exit(f"Config {CONFIG_PATH}: {e}")
    log(f"AI: {ai.describe()}")
    try:
        localtime.configure(cfg.get("timezone"))
        dosing.configure_insulin(cfg.get("insulin"))
        dosing.configure(cfg.get("dosing"))
        basal.configure(cfg.get("basal"))
        configure_targets(cfg.get("targets"))
        correction.configure(cfg.get("correctionAlerts"))
        exercise.configure(cfg.get("exercise"))
    except ValueError as e:
        sys.exit(f"Config {CONFIG_PATH}: {e}")
    log(f"Rapid insulin: peak {dosing.INSULIN_PEAK:g} min, lasts {dosing.INSULIN_DIA:g} min; "
        f"slow meals over {dosing.SLOW_MEAL_MINUTES:g} min")
    log(f"Time zone: {localtime.describe()}; dose limits: {dosing.LIMITS}; basal checks: {basal.LIMITS}; targets: {TARGETS}; correction reminders: {correction.LIMITS}")
    os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
    with db():
        pass
    client = LibreLinkUp(cfg["email"], cfg["password"], cfg.get("baseUrl"), cfg.get("version", "4.16.0"))
    threading.Thread(target=poll_loop, args=(client,), daemon=True).start()
    threading.Thread(target=summary_scheduler, daemon=True).start()
    threading.Thread(target=nutrition_filler, daemon=True).start()
    allowed_hosts.update(h.lower() for h in cfg.get("hosts", []))
    host = "0.0.0.0" if cfg.get("lan") else "127.0.0.1"
    log(f"serving on http://{host}:{PORT}/")
    Server((host, PORT), Handler).serve_forever()


if __name__ == "__main__":
    main()
