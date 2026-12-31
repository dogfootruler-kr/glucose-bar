"""Tests for the daily calorie goal, and for the calories, protein and fat of logged meals.

    python3 -m unittest discover -s server/tests
"""
import json
import os
import sqlite3
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import ai  # noqa: E402
import libre_server  # noqa: E402
import nutrition  # noqa: E402
from test_performance import WithDatabase  # noqa: E402

YEAR = 2026
PROFILE = {"sex": "male", "birthYear": 1986, "heightCm": 180, "weightKg": 80, "activity": "light", "goal": "keep", "calories": None}


class Goal(unittest.TestCase):
    def goal(self, **changes):
        return nutrition.goal(nutrition.validate_profile({**PROFILE, **changes}, YEAR), YEAR)

    def test_mifflin_st_jeor(self):
        self.assertEqual(self.goal()["calories"], 2380)                  # (800 + 1125 - 200 + 5) * 1.375 = 2378.75
        self.assertEqual(self.goal(sex="female")["calories"], 2150)      # (800 + 1125 - 200 - 161) * 1.375 = 2150.5

    def test_goal_weight_changes_it(self):
        self.assertEqual(self.goal(goal="lose")["calories"], 2020)
        self.assertEqual(self.goal(goal="gain")["calories"], 2620)
        self.assertEqual(self.goal(goal=None), self.goal(goal="keep"))

    def test_never_calculated_too_low(self):
        small = dict(sex="female", birthYear=1940, heightCm=145, weightKg=40, activity="sedentary", goal="lose")
        self.assertEqual(self.goal(**small)["calories"], 1200)

    def test_protein_fat_and_carbs_add_up(self):
        for changes in ({}, {"goal": "lose"}, {"weightKg": 200}, {"weightKg": 40}, {"calories": 1500}):
            g = self.goal(**changes)
            self.assertAlmostEqual(4 * g["protein"] + 9 * g["fat"] + 4 * g["carbs"], g["calories"], delta=3)
            self.assertLessEqual(4 * g["protein"], .25 * g["calories"] + 2)
            self.assertGreaterEqual(4 * g["protein"], .12 * g["calories"] - 2)
        self.assertEqual(self.goal()["protein"], 96)

    def test_a_typed_goal_wins_and_needs_nothing_else(self):
        self.assertEqual(self.goal(calories=1800)["calories"], 1800)
        self.assertFalse(self.goal(calories=1800)["calculated"])
        only = nutrition.goal({"calories": 2000}, YEAR)
        self.assertEqual((only["calories"], only["protein"]), (2000, 100))

    def test_nothing_until_enough_is_known(self):
        self.assertIsNone(nutrition.goal(None, YEAR))
        for key in ("sex", "birthYear", "heightCm", "weightKg", "activity"):
            self.assertIsNone(self.goal(**{key: None}), key)

    def test_nonsense_is_refused(self):
        for changes in ({"sex": "x"}, {"birthYear": 2015}, {"heightCm": 1.8}, {"weightKg": True}, {"weightKg": "80"},
                        {"activity": "lots"}, {"calories": 100}, {"calories": float("nan")}):
            with self.assertRaises(ValueError, msg=changes):
                self.goal(**changes)


class Meals(WithDatabase):
    def add(self, **fields):
        return libre_server.add_event({"kind": "meal", "note": "Rice and beef", "carbs": 60, **fields})

    def entry(self, eid):
        return next(e for e in libre_server.events(0) if e["id"] == eid)

    def fill(self, answer):
        """fill_nutrition with this answer from the AI; also returns what the AI was asked about."""
        asked = []

        def estimate(meals):
            asked.extend(meals)
            return {"meals": [{"id": m["id"], **answer} for m in meals] if answer else []}
        with mock.patch.object(ai, "available", return_value=True), mock.patch.object(ai, "estimate_nutrition", estimate):
            return libre_server.fill_nutrition(), asked

    def test_logged_with_the_meal(self):
        e = self.add(calories=650, protein=30, fat=20)
        self.assertEqual((e["calories"], e["protein"], e["fat"]), (650, 30, 20))
        self.assertEqual(self.fill({"calories": 1, "protein": 1, "fat": 1}), (0, []))
        for bad in ({"calories": -1}, {"protein": "30"}, {"fat": 5000}):
            with self.assertRaises(ValueError):
                self.add(**bad)

    def test_missing_ones_are_filled_in_and_nothing_else_changes(self):
        before = self.add(estimate={"description": "Bulgogi", "items": [{"name": "Rice", "carbs": 55}], "carbs": 60})
        count, asked = self.fill({"calories": 700, "protein": 35, "fat": 25})
        self.assertEqual((count, asked[0]["dish"], asked[0]["items"]), (1, "Bulgogi", [{"name": "Rice", "carbs": 55}]))
        self.assertEqual(self.entry(before["id"]), {**before, "calories": 700, "protein": 35, "fat": 25})
        self.assertEqual(self.fill({"calories": 1, "protein": 1, "fat": 1})[0], 0)

    def test_only_asked_once_when_the_ai_cant_tell(self):
        eid = self.add()["id"]
        self.assertEqual(self.fill(None)[0], 1)
        self.assertEqual(self.fill(None)[0], 0)
        self.assertIsNone(self.entry(eid)["calories"])
        eid = self.add()["id"]
        self.fill({"calories": -5, "protein": 1, "fat": 1})
        self.assertIsNone(self.entry(eid)["calories"])

    def test_not_asked_about_old_or_undescribed_meals(self):
        self.add(timestamp=libre_server.iso(self.now - 31 * 86400))
        self.add(note=None)
        self.assertEqual(self.fill(None)[0], 0)

    def test_corrections_by_hand_stay(self):
        eid = self.add()["id"]
        self.fill({"calories": 700, "protein": 35, "fat": 25})
        libre_server.update_event(eid, {"calories": 500})
        libre_server.update_event(eid, {"note": "Rice and tofu"})
        self.assertEqual(self.fill(None)[0], 0)
        self.assertEqual((self.entry(eid)["calories"], self.entry(eid)["protein"]), (500, 35))
        self.assertIsNone(libre_server.update_event(eid, {"calories": None})["calories"])
        self.assertEqual(self.fill(None)[0], 0)

    def test_filled_in_again_when_the_food_changes(self):
        eid = self.add()["id"]
        self.fill({"calories": 700, "protein": 35, "fat": 25})
        libre_server.update_event(eid, {"note": "Rice and beef", "carbs": 60})   # saved without a change
        self.assertEqual(self.fill(None)[0], 0)
        libre_server.update_event(eid, {"carbs": 30})
        self.assertEqual(self.fill({"calories": 400, "protein": 20, "fat": 15})[0], 1)
        self.assertEqual(self.entry(eid)["calories"], 400)

    def test_a_change_meanwhile_isnt_overwritten(self):
        eid = self.add()["id"]

        def estimate(meals):
            libre_server.update_event(eid, {"calories": 900, "protein": 1, "fat": 2})
            return {"meals": [{"id": eid, "calories": 5, "protein": 5, "fat": 5}]}
        with mock.patch.object(ai, "available", return_value=True), mock.patch.object(ai, "estimate_nutrition", estimate):
            libre_server.fill_nutrition()
        self.assertEqual(self.entry(eid)["calories"], 900)

    def test_an_older_database_is_upgraded(self):
        conn = sqlite3.connect(libre_server.DB_PATH)
        conn.execute("""CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, kind TEXT NOT NULL,
                        carbs REAL, units REAL, insulin_type TEXT, note TEXT, photo TEXT, estimate TEXT)""")
        conn.execute("INSERT INTO events (ts, kind, carbs, note) VALUES (?, 'meal', 40, 'Toast')", (self.now - 60,))
        conn.commit()
        conn.close()
        self.assertIsNone(libre_server.events(0)[0]["calories"])
        self.fill({"calories": 250, "protein": 8, "fat": 5})
        self.assertEqual([libre_server.events(0)[0][k] for k in ("carbs", "calories")], [40, 250])

    def test_profile_is_kept(self):
        self.assertIsNone(libre_server.food_goal())
        saved = libre_server.save_profile(PROFILE)
        libre_server.close_db()
        self.assertEqual(libre_server.get_profile(), PROFILE)
        self.assertEqual(libre_server.food_goal(), saved["goal"])
        with self.assertRaises(ValueError):
            libre_server.save_profile({"weightKg": 5})
        self.assertEqual(libre_server.get_profile(), PROFILE)


class Schema(unittest.TestCase):
    def test_everything_is_required(self):
        """Strict JSON schemas (OpenAI) need every property listed as required."""
        def check(s):
            if s.get("type") == "object":
                self.assertEqual(sorted(s["properties"]), sorted(s["required"]))
                for p in s["properties"].values():
                    check(p)
            elif s.get("type") == "array":
                check(s["items"])
        for schema in (ai.MEAL_SCHEMA, ai.NUTRITION_SCHEMA):
            check(schema)
            json.dumps(schema)


if __name__ == "__main__":
    unittest.main()
