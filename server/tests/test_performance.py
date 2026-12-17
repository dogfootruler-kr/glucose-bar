"""Tests that what's kept in memory never differs from what the database says, and for the HTTP
connection handling (kept-open connections, compression, "not modified" answers).

    python3 -m unittest discover -s server/tests
"""
import gzip
import http.client
import json
import os
import sqlite3
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import libre_server  # noqa: E402

H = 3600


class WithDatabase(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        patch = mock.patch.object(libre_server, "DB_PATH", os.path.join(tmp.name, "g.db"))
        patch.start()
        self.addCleanup(patch.stop)
        self.addCleanup(libre_server.close_db)
        self.now = int(time.time())

    def stored(self, since, until=2 ** 40):
        conn = sqlite3.connect(libre_server.DB_PATH)
        rows = conn.execute("SELECT ts, mgdl FROM readings WHERE ts BETWEEN ? AND ? ORDER BY ts", (since, until)).fetchall()
        conn.close()
        return rows

    def fresh(self, fn):
        """fn's answer with nothing remembered."""
        libre_server.close_db()
        libre_server.outcomes.clear()
        libre_server.fit_cache.clear()
        return fn()


class Memory(WithDatabase):
    def test_history_matches_the_database(self):
        now = self.now
        libre_server.store([(now - i * 300, 100 + i % 50, None) for i in range(600)])
        self.assertEqual(libre_server.history(now - 10 * H), self.stored(now - 10 * H))
        libre_server.store([(now + 60, 140, 3)])                                  # a new reading
        libre_server.store([(now - 5 * H - 7, 90, None), (now - 300, 999, None)])  # one filled in later, one already there
        for since, until in ((now - 10 * H, None), (now - 6 * H, now - 4 * H), (now - 40 * 86400, None)):
            self.assertEqual(libre_server.history(since, until), self.stored(since, until or 2 ** 40))

    def test_another_programs_changes_are_seen(self):
        libre_server.store([(self.now - 600, 100, None)])
        libre_server.history(self.now - H)
        version = libre_server.events_version
        conn = sqlite3.connect(libre_server.DB_PATH)
        conn.execute("UPDATE readings SET mgdl = 55")
        conn.commit()
        conn.close()
        self.assertEqual(libre_server.history(self.now - H), [(self.now - 600, 55)])
        self.assertNotEqual(libre_server.events_version, version)

    def test_a_failed_change_is_rolled_back(self):
        with self.assertRaises(RuntimeError), libre_server.db() as conn:
            conn.execute("INSERT INTO readings VALUES (1, 100, NULL)")
            raise RuntimeError
        self.assertEqual(self.stored(0), [])


class KeptOutcomes(WithDatabase):
    def setUp(self):
        super().setUp()
        now = self.now
        libre_server.store([(now - i * 300, 120 + (i * 7) % 60, None) for i in range(12 * 24 * 5)])
        for d in range(1, 5):
            t = now - d * 86400
            self.add(t, kind="insulin", units=18, insulinType="long")
            self.meal = self.add(t + H, kind="meal", carbs=50)["id"]
            self.dose = self.add(t + H, kind="insulin", units=5, insulinType="rapid")["id"]
            self.add(t + 6 * H, kind="exercise", activity="run", minutes=40, intensity="moderate")

    def add(self, ts, **body):
        return libre_server.add_event({"timestamp": libre_server.iso(ts), **body})

    def answers(self):
        since = self.now - 30 * 86400
        return json.dumps([libre_server.meals_with_impact(since, 180), libre_server.exercise_with_impact(since)])

    def check(self):
        """Asked twice with what's kept, then from scratch: all the same."""
        first, again = self.answers(), self.answers()
        self.assertEqual(first, again)
        self.assertEqual(first, self.fresh(self.answers))
        self.answers()
        return first

    def test_changes_are_always_reflected(self):
        seen = [self.check()]
        libre_server.update_event(self.dose, {"units": 9})
        seen.append(self.check())
        libre_server.update_event(self.meal, {"carbs": 20})
        seen.append(self.check())
        libre_server.delete_event(self.dose)
        seen.append(self.check())
        meal_ts = self.now - 4 * 86400 + H
        libre_server.store([(meal_ts + 1800 + 7 * i, 300, None) for i in range(5)])   # readings filled in later
        seen.append(self.check())
        self.assertEqual(len(set(seen)), len(seen))


class Http(WithDatabase):
    def setUp(self):
        super().setUp()
        libre_server.store([(self.now - i * 60, 100 + i % 50, None) for i in range(300)])
        server = libre_server.Server(("127.0.0.1", 0), libre_server.Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.http = http.client.HTTPConnection("127.0.0.1", server.server_address[1], timeout=10)
        self.addCleanup(self.http.close)

    def ask(self, method, path, body=None, **headers):
        self.http.request(method, path, body, {k.replace("_", "-"): v for k, v in headers.items()})
        r = self.http.getresponse()
        return r, r.read()

    def test_connection_is_reused(self):
        self.ask("GET", "/stats")
        sock = self.http.sock
        self.assertIsNotNone(sock)
        self.ask("POST", "/events", json.dumps({"kind": "meal", "carbs": 10}), content_type="application/json")
        self.ask("GET", "/events")
        self.assertIs(self.http.sock, sock)

    def test_unread_body_is_not_taken_for_a_request(self):
        smuggled = "DELETE /events/1 HTTP/1.1\r\nhost: localhost\r\n\r\n"
        for method, path, kind in (("POST", "/events", "text/plain"), ("POST", "/nope", "application/json"),
                                   ("GET", "/stats", "text/plain"), ("DELETE", "/events/99", "text/plain")):
            with self.subTest(method=method, path=path):
                r, _ = self.ask(method, path, smuggled, content_type=kind)
                self.assertEqual(r.getheader("connection"), "close")

    def test_compressed_only_when_asked(self):
        path = f"/readings?start={self.now - 4 * H}&end={self.now}"
        r, plain = self.ask("GET", path)
        self.assertIsNone(r.getheader("content-encoding"))
        r, small = self.ask("GET", path, accept_encoding="gzip")
        self.assertEqual(r.getheader("content-encoding"), "gzip")
        self.assertEqual(gzip.decompress(small), plain)
        self.assertLess(len(small) * 4, len(plain))

    def test_not_modified(self):
        path = "/events?hours=720"
        tag = self.ask("GET", path)[0].getheader("etag")
        r, body = self.ask("GET", path, if_none_match=tag)
        self.assertEqual((r.status, body), (304, b""))
        libre_server.add_event({"kind": "meal", "carbs": 10})
        r, body = self.ask("GET", path, if_none_match=tag)
        self.assertEqual((r.status, len(json.loads(body))), (200, 1))


if __name__ == "__main__":
    unittest.main()
