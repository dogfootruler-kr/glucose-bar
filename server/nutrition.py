"""Recommended calories, protein, fat and carbs for a day, from the profile entered in the apps.

Calories: the Mifflin-St Jeor equation for resting energy, times the usual activity level (which includes
workouts, so logged exercise isn't added on top), less 15% to lose weight or 10% more to gain it.
Protein goes by body weight, fat is 30% of the calories and carbs are the rest.
These are general rules for adults, not medical advice, and nothing here affects the insulin suggestions.
"""

ACTIVITY = {"sedentary": 1.2, "light": 1.375, "moderate": 1.55, "active": 1.725, "veryActive": 1.9}
GOALS = {"lose": .85, "keep": 1.0, "gain": 1.10}
LEAST = {"female": 1200, "male": 1500}             # a calculated goal is never lower than this
PROTEIN_PER_KG = {"lose": 1.6, "keep": 1.2, "gain": 1.6}
PROTEIN_SHARE = (.12, .25)                         # of the calories, whatever the weight says
FAT_SHARE = .30
KCAL = {"carbs": 4, "protein": 4, "fat": 9}        # per gram

NUMBERS = {"heightCm": (100, 250), "weightKg": (30, 350), "calories": (800, 6000)}
CHOICES = {"sex": LEAST, "activity": ACTIVITY, "goal": GOALS}
FIELDS = ("sex", "birthYear", "heightCm", "weightKg", "activity", "goal", "calories")
AMOUNTS = {"calories": 10000, "protein": 1000, "fat": 1000}   # the most one meal can have


def number(value, name, low, high):
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not low <= value <= high:
        raise ValueError(f"{name} must be a number from {low} to {high}")
    return value


def validate_profile(body, year):
    """The profile in a request, with None for what's left out. "calories" is a goal typed by hand,
    used instead of the calculated one."""
    if not isinstance(body, dict):
        raise ValueError("the profile must be an object")
    out = {k: body.get(k) for k in FIELDS}
    for key, choices in CHOICES.items():
        if out[key] is not None and out[key] not in choices:
            raise ValueError(f"{key} must be {', '.join(choices)}")
    for key, (low, high) in NUMBERS.items():
        if out[key] is not None:
            number(out[key], key, low, high)
    if out["birthYear"] is not None:
        out["birthYear"] = int(number(out["birthYear"], "birthYear", year - 110, year - 18))
    return out


def goal(profile, year):
    """{"calories", "protein", "fat", "carbs", "calculated"} for a day, or None until enough of the profile is known."""
    p = profile or {}
    calories = p.get("calories")
    if not calories:
        if any(not p.get(k) for k in ("sex", "birthYear", "heightCm", "weightKg", "activity")):
            return None
        resting = 10 * p["weightKg"] + 6.25 * p["heightCm"] - 5 * (year - p["birthYear"]) + (5 if p["sex"] == "male" else -161)
        calories = max(LEAST[p["sex"]], resting * ACTIVITY[p["activity"]] * GOALS[p.get("goal") or "keep"])
    calories = round(calories / 10) * 10
    low, high = (share * calories / KCAL["protein"] for share in PROTEIN_SHARE)
    wanted = p["weightKg"] * PROTEIN_PER_KG[p.get("goal") or "keep"] if p.get("weightKg") else .2 * calories / KCAL["protein"]
    protein = round(max(low, min(high, wanted)))
    fat = round(FAT_SHARE * calories / KCAL["fat"])
    carbs = round((calories - protein * KCAL["protein"] - fat * KCAL["fat"]) / KCAL["carbs"])
    return {"calories": calories, "protein": protein, "fat": fat, "carbs": carbs, "calculated": not p.get("calories")}


def amounts(body):
    """The calories, protein and fat of a meal that are in a request; None clears one."""
    found = {k: body[k] for k in AMOUNTS if k in body}
    for key, value in found.items():
        if value is not None:
            number(value, key, 0, AMOUNTS[key])
    return found
