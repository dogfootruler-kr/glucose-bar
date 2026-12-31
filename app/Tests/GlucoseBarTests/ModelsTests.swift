import XCTest
@testable import GlucoseBar

final class EntryTests: XCTestCase {
    private func events(_ json: String) throws -> [GlucoseEvent] { try Server.decoder.decode([GlucoseEvent].self, from: Data(json.utf8)) }

    func testParseAmount() {
        XCTAssertEqual(parseAmount("22", max: 100), 22)
        XCTAssertEqual(parseAmount(" 4,5 ", max: 100), 4.5)
        XCTAssertEqual(parseAmount("4.", max: 100), 4)
        for text in ["", ".", "-3", "1.2.3", "2e1", "220", "abc"] { XCTAssertNil(parseAmount(text, max: 100), text) }
    }

    func testRecentUnits() throws {
        let list = try events("""
        [{"id":1,"timestamp":"2026-12-01T08:00:00Z","kind":"insulin","units":20,"insulinType":"long"},
         {"id":2,"timestamp":"2026-12-02T08:00:00Z","kind":"insulin","units":22,"insulinType":"long"},
         {"id":3,"timestamp":"2026-12-02T12:00:00Z","kind":"insulin","units":4.5,"insulinType":"rapid"},
         {"id":4,"timestamp":"2026-12-03T08:00:00Z","kind":"insulin","units":22,"insulinType":"long"},
         {"id":5,"timestamp":"2026-12-03T09:00:00Z","kind":"meal","carbs":40}]
        """)
        XCTAssertEqual(list.recentUnits("long"), [22, 20])
        XCTAssertEqual(list.recentUnits("rapid"), [4.5])
    }

    func testRecentSessions() throws {
        let list = try events("""
        [{"id":1,"timestamp":"2026-12-01T08:00:00Z","kind":"exercise","activity":"walk","minutes":45,"intensity":"moderate"},
         {"id":2,"timestamp":"2026-12-02T08:00:00Z","kind":"exercise","activity":"run","minutes":30,"intensity":"hard"},
         {"id":3,"timestamp":"2026-12-03T08:00:00Z","kind":"exercise","activity":"walk","minutes":43,"intensity":"moderate",
          "source":{"kind":"import","app":"Butfit","basis":"speed","heartRate":null,"meters":3900}},
         {"id":4,"timestamp":"2026-12-04T08:00:00Z","kind":"exercise","activity":"walk","minutes":2,"intensity":"light"}]
        """)
        XCTAssertEqual(list.recentSessions(), [Session(activity: .walk, minutes: 45, intensity: "moderate"),
                                               Session(activity: .run, minutes: 30, intensity: "hard")])
        XCTAssertEqual(list[2].source?.meters, 3900)
    }

    func testFoodTotal() throws {
        let list = try events("""
        [{"id":1,"timestamp":"2026-12-01T08:00:00Z","kind":"meal","carbs":60,"calories":650,"protein":30,"fat":20},
         {"id":2,"timestamp":"2026-12-01T12:00:00Z","kind":"meal","carbs":15,
          "estimate":{"description":"Toast","items":[{"name":"Bread","carbs":15}],"carbs":15,"confidence":"high","note":null}},
         {"id":3,"timestamp":"2026-12-01T12:00:00Z","kind":"insulin","units":4}]
        """)
        let total = FoodTotal(list)
        XCTAssertEqual([total.calories, total.protein, total.fat, total.carbs], [650, 30, 20, 75])
        XCTAssertEqual([total.meals, total.missing], [2, 1])
        XCTAssertEqual(list[1].estimate?.items[0].amounts, "15 g carbs")
    }

    func testClearedFieldsAreSentAsNull() throws {
        var change = GlucoseStore.EventChange()
        change.protein = 30
        change.cleared = [.calories]
        let sent = try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(change)) as? [String: Any])
        XCTAssertEqual(Set(sent.keys), ["protein", "calories"])
        XCTAssertTrue(sent["calories"] is NSNull)
    }

    func testExerciseCheck() throws {
        let c = try Server.decoder.decode(ExerciseCheck.self, from: Data(#"{"available":false,"reason":"No recent reading"}"#.utf8))
        XCTAssertEqual(c.reason, "No recent reading")
    }

    func testWithEntry() throws {
        let list = try events("""
        [{"id":1,"timestamp":"2026-12-01T08:00:00Z","kind":"meal"},{"id":2,"timestamp":"2026-12-01T10:00:00Z","kind":"meal"}]
        """)
        let changed = try events(#"[{"id":1,"timestamp":"2026-12-01T11:00:00Z","kind":"meal"}]"#)[0]
        XCTAssertEqual(list.with(changed).map(\.id), [2, 1])
        let new = try events(#"[{"id":3,"timestamp":"2026-12-01T09:00:00Z","kind":"meal"}]"#)[0]
        XCTAssertEqual(list.with(new).map(\.id), [1, 3, 2])
    }

    func testSaveProblem() {
        XCTAssertTrue(saveProblem(URLError(.timedOut)).contains("may have been saved"))
        XCTAssertTrue(saveProblem(URLError(.networkConnectionLost)).contains("may have been saved"))
        XCTAssertTrue(saveProblem(URLError(.cannotConnectToHost)).hasPrefix("Not saved"))
        XCTAssertTrue(saveProblem(Server.Failure(error: "units too high")).hasPrefix("Not saved"))
    }
}

final class FormattingTests: XCTestCase {
    func testUnits() {
        XCTAssertEqual(formatUnits(5), "5")
        XCTAssertEqual(formatUnits(2.5), "2.5")
        XCTAssertEqual(formatUnits(0), "0")
    }

    func testGlucose() {
        XCTAssertEqual(formatGlucose(120, mmol: false), "120")
        XCTAssertEqual(formatGlucose(180, mmol: true), "10.0")
        XCTAssertEqual(formatGlucose(70, mmol: true), "3.9")
    }

    func testDelta() {
        XCTAssertEqual(formatDelta(5, mmol: false), "+5")
        XCTAssertEqual(formatDelta(-9, mmol: false), "−9")
        XCTAssertEqual(formatDelta(-18, mmol: true), "−1.0")
    }

    func testMinutes() {
        XCTAssertEqual(formatMinutes(45), "45 min")
        XCTAssertEqual(formatMinutes(60), "1 h")
        XCTAssertEqual(formatMinutes(95), "1 h 35 min")
    }

    func testCapitalizedFirst() {
        XCTAssertEqual("walk".capitalizedFirst, "Walk")
        XCTAssertEqual("".capitalizedFirst, "")
    }
}

final class DoseSuggestionTests: XCTestCase {
    private func suggestion(_ extra: String = "", exercise: String = "null") throws -> DoseSuggestion {
        let json = """
        {"units": 10, "carbUnits": 60, "correctionUnits": 4.6, "trendUnits": 0, "activeInsulin": 0,
         "carbsOnBoard": 0, "activeDeducted": 0, "glucose": 350, "target": 120,
         "warning": "Capped at 10 u. No long-acting insulin logged in the last 30 h.",
         "period": "midday", "periodCarbRatio": 10, "carbRatio": 10, "sensitivity": 50,
         "byTime": {"midday": {"carbRatio": 10, "meals": 3}}, "exercise": \(exercise),
         "rulesCarbRatio": 12.5, "rulesSensitivity": 45, "dailyDose": 40, "meals": 12, "corrections": 2, "days": 30
         \(extra)}
        """
        return try JSONDecoder().decode(DoseSuggestion.self, from: Data(json.utf8))
    }

    func testOlderServerWithoutAlertsStillShowsTheWarning() throws {
        let s = try suggestion()
        XCTAssertNil(s.alerts)
        XCTAssertNil(s.capped)
        XCTAssertEqual(s.shownAlerts.map(\.kind), ["other"])
        XCTAssertEqual(s.shownAlerts.first?.text, s.warning)
    }

    func testAlertsAreShownMostSeriousFirst() throws {
        let s = try suggestion("""
            , "capped": true, "maxUnits": 10, "alerts": [
              {"kind": "noGlucose", "text": "No recent glucose reading."},
              {"kind": "capped", "text": "Capped at 10 u."},
              {"kind": "headingLow", "text": "You're heading low."}]
            """, exercise: #"{"units": 1, "label": "30 min moderate walk", "warning": "Keep fast carbs to hand."}"#)
        XCTAssertEqual(s.capped, true)
        XCTAssertEqual(s.maxUnits, 10)
        XCTAssertEqual(s.shownAlerts.map(\.kind), ["headingLow", "capped", "exercise", "noGlucose"])
    }

    func testAlertPresentation() {
        let low = DoseAlert(kind: "headingLow", text: "")
        XCTAssertEqual(low.level, .danger)
        XCTAssertEqual(low.title, "Heading low")
        XCTAssertEqual(DoseAlert(kind: "belowLow", text: "").level, .danger)
        XCTAssertEqual(DoseAlert(kind: "capped", text: "").title, "Dose capped")
        XCTAssertEqual(DoseAlert(kind: "missedLong", text: "").level, .caution)
        XCTAssertEqual(DoseAlert(kind: "missedLong", text: "").symbol, "syringe.fill")
        XCTAssertEqual(DoseAlert(kind: "noGlucose", text: "").level, .info)
        XCTAssertNil(DoseAlert(kind: "somethingNew", text: "").title)
    }
}

final class CorrectionReminderTests: XCTestCase {
    private func decode(_ json: String) throws -> CorrectionReminder {
        try JSONDecoder().decode(CorrectionReminder.self, from: Data(json.utf8))
    }

    func testDueReminderInEitherUnit() throws {
        let c = try decode(#"{"due": true, "units": 2.5, "glucose": 250, "high": 180, "since": 1800000000, "minutesHigh": 40, "repeatMinutes": 120}"#)
        let mg = try XCTUnwrap(c.message(mmol: false))
        XCTAssertEqual(mg.title, "Correction suggested: 2.5 u")
        XCTAssertTrue(mg.body.contains("above 180 for 40 min (now 250)"))
        XCTAssertTrue(mg.body.contains("Check before dosing."))
        XCTAssertTrue(try XCTUnwrap(c.message(mmol: true)).body.contains("above 10.0 for 40 min (now 13.9)"))
    }

    func testNotDueHasNoMessage() throws {
        XCTAssertNil(try decode(#"{"due": false, "reason": "recentInsulin"}"#).message(mmol: false))
    }

    func testOlderServerHasNoReminder() throws {
        let state = try JSONDecoder().decode(ServerState.self, from: Data(#"{"history": []}"#.utf8))
        XCTAssertNil(state.correction)
    }
}
