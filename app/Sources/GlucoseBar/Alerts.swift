import Foundation
import UserNotifications

/// Posts macOS notifications for low/high/fast-drop/no-data, repeating every 20 minutes while a condition lasts.
/// During exercise, and for a few hours after it when moderate or hard, heading-low alerts come earlier.
@MainActor
final class AlertManager: NSObject, ObservableObject, UNUserNotificationCenterDelegate {
    enum Condition: String, CaseIterable { case low, high, fastDrop, predictedLow, stale, correction }

    @Published private(set) var snoozedUntil: Date?
    private var lastNotified: [Condition: Date] = [:]
    private let repeatInterval: TimeInterval = 20 * 60
    private let defaults = UserDefaults.standard
    private var center: UNUserNotificationCenter? {
        // UserNotifications crashes outside an app bundle (e.g. `swift run`).
        Bundle.main.bundleIdentifier == nil ? nil : .current()
    }

    override init() {
        super.init()
        let saved = defaults.double(forKey: "snoozedUntil")
        if saved > Date().timeIntervalSince1970 { snoozedUntil = Date(timeIntervalSince1970: saved) }
        guard let center else { return }
        center.delegate = self
        let snooze = UNNotificationAction(identifier: "SNOOZE", title: "Stop alerting for 30 min")
        center.setNotificationCategories([UNNotificationCategory(identifier: "GLUCOSE", actions: [snooze], intentIdentifiers: [])])
        center.requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }

    var isSnoozed: Bool { (snoozedUntil ?? .distantPast) > Date() }

    func snooze(minutes: Double = 30) {
        snoozedUntil = Date().addingTimeInterval(minutes * 60)
        defaults.set(snoozedUntil!.timeIntervalSince1970, forKey: "snoozedUntil")
    }

    func cancelSnooze() {
        snoozedUntil = nil
        defaults.removeObject(forKey: "snoozedUntil")
    }

    func evaluate(reading: Reading?, forecast: Forecast?, postExercise: PostExercise?, stale: Bool, staleSince: Date,
                  correction: CorrectionReminder? = nil) {
        let mmol = defaults.bool(forKey: "useMmol")
        let raise = postExercise?.raise ?? 0
        let lowLimit = defaults.integer(forKey: "alertLow") + raise
        var active: [Condition: (String, String)] = [:]
        if stale {
            let mins = Int(Date().timeIntervalSince(staleSince) / 60)
            active[.stale] = ("No glucose data", mins > 600 ? "No reading received yet." : "No new reading for \(mins) minutes. Check the sensor and phone.")
        } else if let r = reading {
            let value = "\(formatGlucose(r.mgdl, mmol: mmol)) \(r.arrow)"
            if r.mgdl <= defaults.integer(forKey: "alertLow") {
                active[.low] = ("Low glucose: \(value)", "Below your low alert.")
            } else if r.mgdl >= defaults.integer(forKey: "alertHigh") {
                active[.high] = ("High glucose: \(value)", "Above your high alert.")
            }
            if defaults.bool(forKey: "alertFastDrop"), [1, 2].contains(r.trend ?? 3), r.mgdl < 100 + raise, active[.low] == nil {
                active[.fastDrop] = ("Dropping fast: \(value)", "Glucose is falling quickly.")
            }
            if defaults.bool(forKey: "alertPredictedLow"), active[.low] == nil, active[.fastDrop] == nil {
                let when = postExercise?.inProgress == true ? "during" : "after"
                let because = postExercise.map { " Alerting earlier \(when) your \($0.label)." } ?? ""
                if let hit = forecast?.crossing(below: lowLimit),
                   hit.date.timeIntervalSinceNow <= Double(postExercise?.lookahead ?? 20) * 60 {
                    let mins = max(1, Int(hit.date.timeIntervalSinceNow / 60))
                    active[.predictedLow] = ("Heading low: \(value)",
                                             "Projected to reach \(formatGlucose(hit.mgdl, mmol: mmol)) in about \(mins) min (\(hit.date.formatted(date: .omitted, time: .shortened))).\(because)")
                } else if raise > 0, r.mgdl <= lowLimit, (forecast?.slope ?? 0) < 0 {
                    // Already below the raised threshold, so the forecast can't cross it.
                    active[.predictedLow] = ("Falling \(when) exercise: \(value)", "Glucose is still dropping.\(because)")
                }
            }
        }

        // The server decides when a correction is worth suggesting (see server/correction.py).
        if defaults.bool(forKey: "alertCorrection"), active[.low] == nil, active[.fastDrop] == nil, active[.predictedLow] == nil,
           let message = correction?.message(mmol: defaults.bool(forKey: "useMmol")) {
            active[.correction] = message
        }

        for c in Condition.allCases where active[c] == nil { lastNotified[c] = nil }
        guard defaults.bool(forKey: "alertsEnabled"), !isSnoozed else { return }
        for (c, (title, body)) in active where Date().timeIntervalSince(lastNotified[c] ?? .distantPast) > interval(c, correction) {
            lastNotified[c] = Date()
            post(id: c.rawValue, title: title, body: body)
        }
    }

    private func interval(_ c: Condition, _ correction: CorrectionReminder?) -> TimeInterval {
        c == .correction ? (correction?.repeatMinutes ?? 120) * 60 : repeatInterval
    }

    func sendTest() {
        post(id: "test", title: "Test alert", body: "Notifications from GlucoseBar are working.")
    }

    func post(id: String, title: String, body: String) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        content.categoryIdentifier = "GLUCOSE"
        center?.add(UNNotificationRequest(identifier: id, content: content, trigger: nil))
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .sound]
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        if response.actionIdentifier == "SNOOZE" {
            await MainActor.run { snooze() }
        }
    }
}
