import SwiftUI

struct Reading: Decodable {
    let mgdl: Int
    let trend: Int?
    let arrow: String
    let delta: Int?
    let timestamp: Date
}

struct Point: Decodable, Identifiable, Equatable {
    let mgdl: Int
    let timestamp: Date
    var id: Date { timestamp }
}

struct Sensor: Decodable {
    let serial: String?
    let activated: Date
}

struct Forecast: Decodable {
    let slope: Double
    let from: Int
    let fromTimestamp: Date
    let points: [Point]

    /// When the projection reaches `threshold` (falling), if within the forecast horizon.
    func crossing(below threshold: Int) -> (date: Date, mgdl: Int)? {
        guard slope < 0, from > threshold else { return nil }
        let minutes = Double(threshold - from) / slope
        guard minutes <= 30 else { return nil }
        return (fromTimestamp.addingTimeInterval(minutes * 60), threshold)
    }

    var in30: Int? { points.last?.mgdl }
}

struct GlucoseEvent: Decodable, Identifiable, Hashable {
    let id: Int
    let timestamp: Date
    let kind: String
    let carbs: Double?
    let calories: Double?
    let protein: Double?
    let fat: Double?
    let units: Double?
    let insulinType: String?
    let note: String?
    let photo: String?
    let estimate: MealEstimate?
    let activity: String?
    let minutes: Double?
    let intensity: String?
    let source: Source?

    /// Where exercise came from when it wasn't logged by hand: "started" in an app, or "import"ed from another one.
    struct Source: Decodable, Hashable { let kind: String; let app: String?; let basis: String?; let heartRate: Int?; let meters: Int? }

    var isMeal: Bool { kind == "meal" }
    var isInsulin: Bool { kind == "insulin" }
    var isExercise: Bool { kind == "exercise" }
    var isRapid: Bool { isInsulin && insulinType != "long" }
    var isLong: Bool { isInsulin && insulinType == "long" }
    /// Exercise logged ahead of time that hasn't started yet.
    var isPlanned: Bool { isExercise && timestamp > Date() }
    var end: Date { timestamp.addingTimeInterval((minutes ?? 0) * 60) }
    var exerciseActivity: Activity { Activity(rawValue: activity ?? "") ?? .other }

    var title: String {
        switch kind {
        case "meal": note ?? "Meal"
        case "exercise": "\(exerciseActivity.name) · \(formatMinutes(minutes ?? 0))"
        default: "\(formatUnits(units ?? 0)) u \(insulinType == "long" ? "long-acting" : "rapid")"
        }
    }

    var label: String {
        switch kind {
        case "meal":
            [note, carbs.map { "\(Int($0)) g carbs" }].compactMap { $0 }.joined(separator: " · ")
        case "exercise":
            (isPlanned ? "Planned: " : "") + [title, intensity, note].compactMap { $0 }.joined(separator: " · ")
        default:
            "\(formatUnits(units ?? 0)) u \(insulinType ?? "rapid")" + (note.map { " · \($0)" } ?? "")
        }
    }

    /// What the chart shows above the entry's marker.
    var shortLabel: String {
        switch kind {
        case "meal": "\(Int(carbs ?? 0))g"
        case "exercise": "\(Int(minutes ?? 0))m"
        default: "\(formatUnits(units ?? 0))u"
        }
    }

    var symbol: String { isMeal ? "fork.knife" : isExercise ? exerciseActivity.symbol : "syringe.fill" }
    var tint: Color { isMeal ? .orange : isExercise ? .teal : isRapid ? .purple : .indigo }
}

enum Activity: String, CaseIterable {
    case walk, run, cycling, strength, swim, sport, other

    var name: String {
        switch self {
        case .strength: "Strength"
        case .other: "Exercise"
        default: rawValue.capitalized
        }
    }

    var symbol: String {
        switch self {
        case .walk: "figure.walk"
        case .run: "figure.run"
        case .cycling: "figure.outdoor.cycle"
        case .strength: "dumbbell.fill"
        case .swim: "figure.pool.swim"
        case .sport: "figure.tennis"
        case .other: "figure.mixed.cardio"
        }
    }

    /// What `intensity` looks like for this activity, e.g. "brisk, 5 to 6 km/h" for a moderate walk.
    func example(_ intensity: String) -> String? {
        switch (self, intensity) {
        case (.walk, "light"): "strolling, under 4 km/h"
        case (.walk, "moderate"): "brisk, 5 to 6 km/h"
        case (.walk, "hard"): "uphill, hiking or 7 km/h and up"
        case (.run, "light"): "a very easy jog"
        case (.run, "moderate"): "a steady pace you could keep up for an hour"
        case (.run, "hard"): "intervals, tempo runs or races"
        case (.cycling, "light"): "an easy ride on the flat"
        case (.cycling, "moderate"): "a steady commuting pace"
        case (.cycling, "hard"): "hills or a fast group ride"
        case (.strength, "light"): "light weights, lots of reps"
        case (.strength, "moderate"): "working sets with rests between"
        case (.strength, "hard"): "heavy lifts close to failure"
        case (.swim, "light"): "easy laps with rests"
        case (.swim, "moderate"): "steady laps without stopping"
        case (.swim, "hard"): "fast sets"
        case (.sport, "light"): "a casual knock-about"
        case (.sport, "moderate"): "a friendly game"
        case (.sport, "hard"): "a competitive match"
        default: nil
        }
    }
}

let intensities = ["light", "moderate", "hard"]

/// How to tell an intensity apart (the talk test) and what the app does with it.
func intensityInfo(_ intensity: String) -> String {
    switch intensity {
    case "light": "You could chat or sing. Glucose dips a little; alerts stay as usual."
    case "moderate": "You can talk but not sing; breathing faster, warm. Glucose falls during it, and low alerts come earlier for 4 hours after."
    default: "Only a few words at a time. Sprints and heavy lifts can push glucose up at first, then it can drop for hours: low alerts come earlier for 6 hours after."
    }
}

struct MealImpact: Decodable {
    let baseline: Int
    let peak: Int
    let rise: Int
    let minutesToPeak: Int
    let minutesAboveHigh: Int
    let minutesToBaseline: Int?
    let score: Int
    let earlyRise: Int?
    let foodScore: Int?
    /// mg/dL exercise took off glucose in the first 90 minutes, when it was 10 or more.
    let exerciseEffect: Int?
    let complete: Bool
}

/// How the rapid insulin around a meal worked out (see server/dosing.py).
struct MealDose: Decodable, Hashable {
    let units: Double
    let minutesFromMeal: Int?
    let laterUnits: Double
    let carbs: Double
    let sharedWith: Int
    let suggested: Double?
    let verdict: String?
    let reason: String?

    var verdictLabel: String? {
        switch verdict {
        case "ok": "Dose about right"
        case "tooLittle": "Dose too low"
        case "tooMuch": "Dose too high"
        case "none": "No insulin logged"
        default: nil
        }
    }
}

struct DoseSuggestion: Decodable {
    struct Period: Decodable { let carbRatio: Double; let meals: Int }
    let units: Double
    let carbUnits: Double
    let correctionUnits: Double
    let trendUnits: Double
    let activeInsulin: Double
    let carbsOnBoard: Int
    let activeDeducted: Double
    let glucose: Int?
    let target: Int
    let warning: String?
    let period: String
    let periodCarbRatio: Double
    let carbRatio: Double
    let sensitivity: Int
    let byTime: [String: Period]
    let exercise: ExerciseAdjustment?
    let rulesCarbRatio: Double
    let rulesSensitivity: Int
    let dailyDose: Double
    let meals: Int
    let corrections: Int
    let days: Double
    /// Set when the AI adjusted the dose for how similar meals went (POST /dose/history).
    let formulaUnits: Double?
    let history: DoseHistory?
    /// The warnings with what each is about (servers from before v1.4 send only `warning`).
    let alerts: [DoseAlert]?
    let capped: Bool?
    let maxUnits: Double?

    /// What to show under the dose, most serious first; the exercise warning last.
    var shownAlerts: [DoseAlert] {
        var out = alerts ?? (warning.map { [DoseAlert(kind: "other", text: $0)] } ?? [])
        if let w = exercise?.warning { out.append(DoseAlert(kind: "exercise", text: w)) }
        return out.sorted { $0.level.rawValue > $1.level.rawValue }
    }
}

/// One warning on a dose suggestion. kind: belowLow, headingLow, capped, missedLong, noGlucose, exercise or other.
struct DoseAlert: Decodable, Hashable {
    enum Level: Int { case info, caution, danger }
    let kind: String
    let text: String

    var level: Level {
        switch kind {
        case "belowLow", "headingLow": .danger
        case "capped", "missedLong", "exercise", "other": .caution
        default: .info
        }
    }

    var title: String? {
        switch kind {
        case "belowLow": "Below range"
        case "headingLow": "Heading low"
        case "capped": "Dose capped"
        case "missedLong": "Long-acting not logged"
        case "noGlucose": "No recent reading"
        default: nil
        }
    }

    var symbol: String {
        switch kind {
        case "belowLow", "headingLow": "arrow.down.circle.fill"
        case "capped": "hand.raised.fill"
        case "missedLong": "syringe.fill"
        case "noGlucose": "questionmark.circle"
        default: "exclamationmark.triangle.fill"
        }
    }
}

/// The AI's change to the formula's dose, from past meals of the same food.
struct DoseHistory: Decodable {
    let units: Double
    let reason: String
    let meals: Int
}

extension MealImpact: Hashable {}

struct Meal: Decodable, Identifiable, Hashable {
    let id: Int
    let timestamp: Date
    let carbs: Double?
    let note: String?
    let photo: String?
    let impact: MealImpact?
    let dose: MealDose?
    let exercise: MealExercise?

    /// The score shown for a meal: how gently glucose rose in the first 90 minutes, which says more
    /// about the food than the later hours, when a wrong dose shows.
    var score: Int? { impact.map { $0.foodScore ?? $0.score } }
}

/// Exercise around a meal and how much it lowered glucose over the 3 hours after it.
struct MealExercise: Decodable, Hashable {
    let items: [String]
    let effect: Int
}

/// How much less rapid insulin a meal needs because of exercise (see server/exercise.py).
struct ExerciseAdjustment: Decodable {
    let units: Double
    let label: String
    let warning: String?
}

/// How glucose responded to one exercise session, during it and in the 12 hours after.
struct ExerciseImpact: Decodable, Hashable {
    struct Low: Decodable, Hashable {
        let mgdl: Int
        let timestamp: Date
        let minutesAfter: Int?  // lowAfter only
    }
    let startGlucose: Int?
    let endGlucose: Int?
    let change: Int?
    let expectedDrop: Int
    let exerciseDrop: Int?
    let lowest: Low?
    let lowAfter: Low?
    let lowDuring: Bool
    let inProgress: Bool
    let complete: Bool
}

struct Exercise: Decodable, Identifiable {
    let id: Int
    let impact: ExerciseImpact?
}

/// Low alerts come earlier during exercise, and for a while after it when moderate or hard.
struct PostExercise: Decodable {
    let until: Date
    let label: String
    let raise: Int
    let lookahead: Int
    let inProgress: Bool?
}

struct MealEstimate: Codable, Hashable {
    struct Item: Codable, Hashable {
        let name: String
        let carbs: Double
        let calories: Double?
        let protein: Double?
        let fat: Double?

        var amounts: String { "\(Int(carbs)) g carbs" + (calories.map { " · \(formatAmount($0)) kcal" } ?? "") }
    }
    let description: String
    let items: [Item]
    let carbs: Double
    // Estimates from before calories were included don't have these.
    let calories: Double?
    let protein: Double?
    let fat: Double?
    let confidence: String
    let note: String?
}

struct Summary: Decodable {
    let id: Int
    let created: Date
    let periodStart: Date
    let periodEnd: Date
    let text: String
}

struct SummaryResponse: Decodable {
    let summary: Summary?
    let aiAvailable: Bool
}

struct Session: Hashable {
    let activity: Activity
    let minutes: Double
    let intensity: String
}

/// Where glucose is heading if a session is done, and carbs to take first if that's too low (see server/exercise.py).
struct ExerciseCheck: Decodable, Sendable {
    let available: Bool
    /// Why not, when it isn't available.
    let reason: String?
    let glucose: Int?
    let activeInsulin: Double?
    let carbsOnBoard: Int?
    let drop: Int?
    let lowest: Int?
    let lowestTimestamp: Date?
    let keepAbove: Int?
    let carbs: Int?
    let learnedFrom: Int?
    let alerts: [DoseAlert]?
}

extension [GlucoseEvent] {
    /// With an entry added, or replaced if it's there already, in order of time.
    func with(_ entry: GlucoseEvent) -> [GlucoseEvent] {
        (filter { $0.id != entry.id } + [entry]).sorted { $0.timestamp < $1.timestamp }
    }

    /// Sessions done lately, newest first and one of each kind, to log again with a click.
    func recentSessions() -> [Session] {
        var found: [Session] = []
        for e in reversed().filter({ $0.isExercise && !$0.isPlanned && ($0.minutes ?? 0) >= 5 }).prefix(30) {
            // An imported 43 min is the usual 45.
            let s = Session(activity: e.exerciseActivity, minutes: ((e.minutes ?? 0) / 5).rounded() * 5, intensity: e.intensity ?? "moderate")
            if !found.contains(s), found.count < 4 { found.append(s) }
        }
        return found
    }

    /// The doses of one type logged lately, newest first and without repeats, to log again with a click.
    func recentUnits(_ insulinType: String) -> [Double] {
        var units: [Double] = []
        let doses = reversed().filter { $0.isInsulin && ($0.insulinType == "long") == (insulinType == "long") && ($0.units ?? 0) > 0 }
        for dose in doses.prefix(20) {
            if let u = dose.units, !units.contains(u), units.count < 4 { units.append(u) }
        }
        return units
    }
}

/// An amount as typed ("22", "4.5" or "4,5"); nil when it isn't a number from 0 to `max`.
func parseAmount(_ text: String, max: Double) -> Double? {
    let t = text.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: ",", with: ".")
    guard !t.isEmpty, t.allSatisfy({ $0 == "." || ("0"..."9").contains($0) }), let value = Double(t), value <= max else { return nil }
    return value
}

/// What to say when saving failed. If the answer got lost, the entry may be there, and adding it again would log a dose twice.
func saveProblem(_ error: Error) -> String {
    let neverSent: Set<URLError.Code> = [.cannotConnectToHost, .cannotFindHost, .dnsLookupFailed, .notConnectedToInternet, .badURL, .unsupportedURL]
    if let e = error as? URLError, !neverSent.contains(e.code) {
        return "The server didn't answer, so this may have been saved. Check the journal before trying again."
    }
    return "Not saved: \(error.localizedDescription)"
}

struct ServerState: Decodable {
    let reading: Reading?
    let sensor: Sensor?
    let history: [Point]
    let forecast: Forecast?
    var events: [GlucoseEvent]?
    let postExercise: PostExercise?
    /// Whether to remind about a correction dose (servers from v1.5).
    let correction: CorrectionReminder?
    /// What's recommended to eat in a day, once the profile is filled in.
    var foodGoal: FoodGoal?
    let aiAvailable: Bool?
    let error: String?
}

/// The server's view on whether glucose has been high long enough, without coming down, to suggest a correction.
struct CorrectionReminder: Decodable {
    let due: Bool
    let reason: String?
    let units: Double?
    let glucose: Int?
    let high: Int?
    let since: Double?
    let minutesHigh: Int?
    let text: String?
    let repeatMinutes: Double?

    /// Notification title and body in the user's units, or nil when no reminder is due.
    func message(mmol: Bool) -> (title: String, body: String)? {
        guard due, let units, let glucose, let high, let minutesHigh else { return nil }
        return ("Correction suggested: \(formatUnits(units)) u",
                "Glucose has been above \(formatGlucose(high, mmol: mmol)) for \(minutesHigh) min (now \(formatGlucose(glucose, mmol: mmol))) "
                + "and isn't coming down. If you haven't taken insulin you didn't log, consider \(formatUnits(units)) u. Check before dosing.")
    }
}

struct Stats: Decodable {
    let count: Int
    let average: Int
    let inRange: Int
    let below: Int
    let above: Int
    let gmi: Double
}

struct StatsResponse: Decodable {
    let today: Stats?
    let week: Stats?
}

/// All user settings, stored in UserDefaults. Glucose values are always mg/dL.
enum SettingDefaults {
    static let values: [String: Any] = [
        "useMmol": false,
        "targetLow": 70, "targetHigh": 180,
        "showDelta": true,
        "showSparkline": true, "sparklineHours": 2,
        "dotWhenInRange": false,
        "chartHours": 12,
        "alertsEnabled": true,
        "alertLow": 70, "alertHigh": 250,
        "alertFastDrop": true,
        "alertPredictedLow": true,
        "alertCorrection": true,
        "staleMinutes": 20,
        "sensorDays": 14,
        "doseTarget": 120,
    ]
}

func formatGlucose(_ mgdl: Int, mmol: Bool) -> String {
    mmol ? String(format: "%.1f", Double(mgdl) / 18.0182) : "\(mgdl)"
}

func formatDelta(_ delta: Int, mmol: Bool) -> String {
    let sign = delta >= 0 ? "+" : "−"
    return sign + (mmol ? String(format: "%.1f", Double(abs(delta)) / 18.0182) : "\(abs(delta))")
}

func formatUnits(_ u: Double) -> String {
    u == u.rounded() ? String(Int(u)) : String(format: "%.1f", u)
}

func formatMinutes(_ m: Double) -> String {
    let m = Int(m.rounded())
    return m < 60 ? "\(m) min" : "\(m / 60) h" + (m % 60 > 0 ? " \(m % 60) min" : "")
}

extension String {
    var capitalizedFirst: String { prefix(1).uppercased() + dropFirst() }
}
