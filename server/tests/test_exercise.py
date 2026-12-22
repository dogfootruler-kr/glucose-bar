"""Tests for the check before exercise and for workouts imported from other apps.

    python3 -m unittest discover -s server/tests
"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import exercise  # noqa: E402
import libre_server  # noqa: E402
from test_performance import WithDatabase  # noqa: E402

NOW = 1_800_000_000
M = 60


def params(isf=50, icr=10):
    return {"byTime": {k: {"carbRatio": icr} for k in ("morning", "midday", "evening")}, "carbRatio": icr, "sensitivity": isf, "dailyDose": 40}


def session(minutes=30, intensity="moderate", start=0, activity="walk", eid=None):
    return {"id": eid, "kind": "exercise", "ts": NOW + start * M, "minutes": minutes, "activity": activity, "intensity": intensity}


def rapid(ago, units):
    return {"kind": "insulin", "ts": NOW - ago * M, "units": units, "insulinType": "rapid"}


def meal(ago, carbs):
    return {"kind": "meal", "ts": NOW - ago * M, "carbs": carbs}


class Outlook(unittest.TestCase):
    def look(self, s, glucose=130, slope=0.0, events=(), logged=()):
        events = list(events)
        fx = exercise.Effects(list(logged), exercise.default_model(), 50, [e for e in events if e["kind"] == "insulin"])
        return exercise.outlook(s, params(), fx, glucose, slope, events, NOW, 70)

    def test_a_steady_start_needs_no_carbs(self):
        o = self.look(session(30))
        self.assertEqual(o["carbs"], 0)
        self.assertEqual(o["drop"], round(.65 * .8 * 60))   # 30 min at the full rate and as much again while it fades
        self.assertEqual(o["lowest"], 130 - o["drop"])

    def test_active_insulin_means_carbs(self):
        o = self.look(session(45), events=[rapid(60, 3)])
        self.assertLess(o["lowest"], 90)
        self.assertGreater(o["carbs"], 0)
        self.assertEqual(o["carbs"] % 5, 0)
        self.assertLessEqual(o["carbs"], 30)

    def test_carbs_still_digesting_count(self):
        dosed = [rapid(30, 4)]
        self.assertGreater(self.look(session(), events=dosed + [meal(30, 40)])["lowest"], self.look(session(), events=dosed)["lowest"])

    def test_a_fall_is_carried_on_and_a_rise_is_not(self):
        flat = self.look(session())
        self.assertLess(self.look(session(), slope=-1.0)["lowest"], flat["lowest"] - 20)
        self.assertEqual(self.look(session(), slope=2.0)["lowest"], flat["lowest"])

    def test_a_fall_the_session_explains_counts_once(self):
        going = session(60, start=-20, eid=7)
        rate = -.65 * .8
        self.assertAlmostEqual(self.look(going, slope=rate, logged=[going])["lowest"], self.look(going, logged=[going])["lowest"], delta=1)

    def test_starting_doesnt_change_the_answer(self):
        s = session(30, start=-1, eid=7)
        for slope in (-1.0, 0.0):
            before, after = self.look(session(30), slope=slope), self.look(s, slope=slope, logged=[s])
            self.assertAlmostEqual(before["lowest"], after["lowest"], delta=2)

    def test_a_rise_from_exercise_isnt_counted_on(self):
        lifts = session(45, "hard", activity="strength")
        o = self.look(lifts, events=[rapid(60, 3)])
        self.assertEqual(o["drop"], 0)
        going = session(45, "hard", start=-15, activity="strength", eid=7)
        self.assertGreaterEqual(self.look(going, slope=-.5, logged=[going])["lowest"], 130 - .5 * 30 - 10)

    def test_never_carbs_over_the_limit(self):
        o = self.look(session(120, "hard", activity="run"), glucose=100, slope=-1.5, events=[rapid(30, 5)])
        self.assertEqual(o["carbs"], 30)
        self.assertEqual(o["alerts"][0]["kind"], "notEnough")

    def test_low_is_treated_first(self):
        o = self.look(session(), glucose=64)
        self.assertEqual((o["carbs"], o["alerts"][0]["kind"]), (0, "belowLow"))

    def test_advice_fits_a_session_already_going(self):
        going = session(120, "hard", start=-5, activity="run", eid=7)
        text = lambda s, g: self.look(s, glucose=g, slope=-1.5, events=[rapid(30, 5)], logged=[s] if s["id"] else ())["alerts"][0]["text"]
        self.assertIn("stop and treat", text(going, 64))
        self.assertIn("start once", text(session(), 64))
        self.assertIn("stopping early", text(going, 80))

    def test_its_own_entry_and_overlapping_ones_arent_counted_twice(self):
        s = session(30, eid=5)
        self.assertEqual(self.look(s, logged=[s])["lowest"], self.look(s)["lowest"])
        self.assertEqual(self.look(s, logged=[session(40, start=5, eid=6)])["lowest"], self.look(s)["lowest"])

    def test_config(self):
        saved = dict(exercise.LIMITS)
        self.addCleanup(exercise.LIMITS.update, saved)
        for bad in ({"maxCarbs": 500}, {"nope": 1}, {"keepAbove": True}):
            with self.assertRaises(ValueError):
                exercise.configure(bad)
        exercise.configure({"keepAbove": 120})
        self.assertGreater(self.look(session())["carbs"], 0)


class Judge(unittest.TestCase):
    def test_treadmill_is_a_walk_or_a_run_by_its_speed(self):
        self.assertEqual(exercise.judge("treadmill", 60, meters=5500), ("walk", "moderate", "speed"))
        self.assertEqual(exercise.judge("treadmill", 30, meters=5000), ("run", "moderate", "speed"))
        self.assertEqual(exercise.judge("treadmill", 30), ("walk", "moderate", None))

    def test_heart_rate_comes_first(self):
        self.assertEqual(exercise.judge("walk", 60, 150, 3000), ("walk", "hard", "heartRate"))
        self.assertEqual(exercise.judge("strength", 60, 100), ("strength", "light", "heartRate"))

    def test_nonsense_is_ignored(self):
        self.assertEqual(exercise.judge("curling", 60, 0, 900_000), ("other", "moderate", None))


class Alerts(unittest.TestCase):
    def test_light_exercise_only_during(self):
        self.assertEqual(exercise.post_exercise([session(30, "light")], NOW + 10 * M)["raise"], 10)
        self.assertIsNone(exercise.post_exercise([session(120, "light")], NOW + 121 * M))

    def test_in_progress(self):
        self.assertTrue(exercise.post_exercise([session(30)], NOW + 10 * M)["inProgress"])
        self.assertFalse(exercise.post_exercise([session(30)], NOW + 40 * M)["inProgress"])


class Import(WithDatabase):
    def setUp(self):
        super().setUp()
        libre_server.connect().close()

    def at(self, ago):
        return libre_server.iso(self.now - ago * M)

    def workout(self, ext="a", ago=120, minutes=40, **more):
        return {"externalId": ext, "app": "Butfit", "timestamp": self.at(ago), "minutes": minutes, "activity": "treadmill", **more}

    def send(self, *sessions):
        r = libre_server.import_exercise({"sessions": list(sessions)})
        return r["added"], r["updated"]

    def log(self):
        return libre_server.events(self.now - 86400 * 2, "exercise")

    def by_hand(self, ago, minutes, **more):
        return libre_server.add_event({"kind": "exercise", "timestamp": self.at(ago), "minutes": minutes,
                                       "activity": "walk", "intensity": "hard", **more})

    def test_added_once(self):
        self.assertEqual(self.send(self.workout(meters=3800, heartRate=None)), (1, 0))
        version = libre_server.events_version
        self.assertEqual(self.send(self.workout(meters=3800)), (0, 0))
        self.assertEqual(libre_server.events_version, version)
        (e,) = self.log()
        self.assertEqual((e["activity"], e["intensity"], e["minutes"]), ("walk", "moderate", 40))
        self.assertEqual(e["source"], {"kind": "import", "app": "Butfit", "basis": "speed", "heartRate": None, "meters": 3800})

    def test_deleted_stays_deleted(self):
        self.send(self.workout())
        libre_server.delete_event(self.log()[0]["id"])
        self.assertEqual(self.send(self.workout()), (0, 0))
        self.assertEqual(self.log(), [])

    def test_a_correction_updates_it_unless_edited(self):
        self.send(self.workout())
        self.assertEqual(self.send(self.workout(minutes=45, heartRate=150)), (0, 1))
        (e,) = self.log()
        self.assertEqual((e["minutes"], e["intensity"]), (45, "hard"))
        libre_server.update_event(e["id"], {"intensity": "light"})
        self.assertEqual(self.send(self.workout(minutes=50)), (0, 0))
        self.assertEqual(self.log()[0]["minutes"], 45)

    def test_details_that_arrive_later_are_added(self):
        self.send(self.workout())
        self.assertEqual(self.send(self.workout(meters=3600)), (0, 1))
        self.assertEqual(self.log()[0]["source"]["meters"], 3600)
        self.assertEqual(self.send(self.workout(meters=3600)), (0, 0))

    def test_one_started_in_the_app_gets_the_real_times(self):
        self.by_hand(122, 30, started=True, note="gym")
        self.assertEqual(self.send(self.workout(ago=118, minutes=62)), (0, 1))
        (e,) = self.log()
        self.assertEqual((e["ts"], e["minutes"], e["intensity"], e["note"]), (self.now - 118 * M, 62, "hard", "gym"))

    def test_one_logged_by_hand(self):
        self.by_hand(120, 30)
        self.assertEqual(self.send(self.workout(ago=115, minutes=28)), (0, 1))

    def test_part_of_a_longer_one_logged_by_hand(self):
        self.by_hand(180, 120)
        self.assertEqual(self.send(self.workout(ago=170, minutes=20)), (0, 0))
        self.assertEqual([e["minutes"] for e in self.log()], [120])

    def test_the_same_workout_from_two_apps(self):
        self.assertEqual(self.send(self.workout("a"), self.workout("b", ago=121, minutes=41, app="Garmin")), (1, 0))
        self.assertEqual(self.send(self.workout("a"), self.workout("b", ago=121, minutes=41, app="Garmin")), (0, 0))

    def test_two_in_a_row_are_two(self):
        self.assertEqual(self.send(self.workout("a", ago=120, minutes=30), self.workout("b", ago=88, minutes=30)), (2, 0))

    def test_left_out(self):
        self.assertEqual(self.send(self.workout("a", minutes=3), self.workout("b", minutes=900), self.workout("c", ago=10, minutes=60)), (0, 0))
        self.assertEqual(self.send(self.workout("c", ago=61, minutes=60)), (1, 0))   # over by now, so no longer left out

    def test_bad_requests_change_nothing(self):
        for bad in ({"sessions": 3}, {"sessions": [self.workout(), {"externalId": "x"}]}, {"sessions": [self.workout(minutes="40")]}):
            with self.assertRaises(ValueError):
                libre_server.import_exercise(bad)
        self.assertEqual(self.log(), [])


class Check(WithDatabase):
    def check(self, **k):
        return libre_server.exercise_check(**{"activity": "walk", "minutes": 30, "intensity": "moderate", "low": 70, **k})

    def test_says_why_it_cant(self):
        self.assertIn("No recent", self.check()["reason"])
        libre_server.store([(self.now - i * 60, 120, 3) for i in range(30)])
        self.assertIn("Log your rapid", self.check()["reason"])
        self.assertIn("within an hour", self.check(start=self.now + 2 * 3600)["reason"])
        with self.assertRaises(ValueError):
            self.check(activity="curling")

    def test_with_history(self):
        libre_server.store([(self.now - i * 60, 120, 3) for i in range(60)])
        for days in range(1, 4):
            for units, kind in ((20, "long"), (20, "rapid")):
                libre_server.add_event({"kind": "insulin", "units": units, "insulinType": kind,
                                        "timestamp": libre_server.iso(self.now - days * 86400)})
        c = self.check()
        self.assertTrue(c["available"])
        self.assertEqual(c["glucose"], 120)
        self.assertLess(c["lowest"], 120)
        self.assertIn("lowestTimestamp", c)


if __name__ == "__main__":
    unittest.main()
