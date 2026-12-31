import SwiftUI
import UniformTypeIdentifiers

/// Adds a meal, insulin or exercise entry, or changes an existing one.
struct EntryEditor: View {
    @ObservedObject var store: GlucoseStore
    let existing: GlucoseEvent?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.controlActiveState) private var activeState

    @State private var kind: String
    @State private var time: Date
    @State private var timeEdited = false
    @State private var note: String
    // meal
    @State private var photo: NSImage?
    @State private var keepsPhoto: Bool
    @State private var carbs: Double?
    @State private var calories: Double?
    @State private var protein: Double?
    @State private var fat: Double?
    @State private var estimate: MealEstimate?
    @State private var estimating = false
    // insulin
    @State private var units: Double
    @State private var unitsEdited: Bool
    @State private var insulinType: String
    // exercise
    @State private var activity: String
    @State private var minutes: Double
    @State private var intensity: String
    @State private var plan = "now"  // a new session is starting "now", "done" or for "later"
    @State private var check: ExerciseCheck?
    @State private var checkError: String?
    // insulin logged together with a new meal
    @State private var suggestion: DoseSuggestion?
    @State private var suggestionCarbs: Double?  // what the suggestion is for
    @State private var suggestionError: String?
    @State private var checkingHistory = false
    @State private var historyError: String?
    @State private var logDose = false
    @State private var doseUnits: Double = 0
    @State private var doseEdited = false

    @State private var error: String?
    @State private var saving = false
    @State private var confirmDelete = false

    init(store: GlucoseStore, existing: GlucoseEvent? = nil) {
        self.store = store
        self.existing = existing
        _kind = State(initialValue: existing?.kind ?? "meal")
        _time = State(initialValue: existing?.timestamp ?? Date())
        _note = State(initialValue: existing?.note ?? "")
        _keepsPhoto = State(initialValue: existing?.photo != nil)
        _carbs = State(initialValue: existing?.carbs)
        _calories = State(initialValue: existing?.calories)
        _protein = State(initialValue: existing?.protein)
        _fat = State(initialValue: existing?.fat)
        _estimate = State(initialValue: existing?.estimate)
        _units = State(initialValue: existing?.units ?? 1)
        _unitsEdited = State(initialValue: existing != nil)
        _insulinType = State(initialValue: existing?.insulinType ?? "rapid")
        _activity = State(initialValue: existing?.activity ?? "walk")
        _minutes = State(initialValue: existing?.minutes ?? 30)
        _intensity = State(initialValue: existing?.intensity ?? "moderate")
    }

    private var isMeal: Bool { kind == "meal" }
    private var isExercise: Bool { kind == "exercise" }

    /// Exercise can be planned a few hours ahead; meals and insulin up to an hour.
    private var latest: Date { Date().addingTimeInterval(isExercise ? 6 * 3600 : 3600) }

    /// Suggestions are for eating now, so they're hidden when logging something from earlier.
    private var suggestsDose: Bool { existing == nil && isMeal && abs(time.timeIntervalSinceNow) < 30 * 60 }

    private var startsNow: Bool { isExercise && existing == nil && plan == "now" }
    private var session: Session { Session(activity: Activity(rawValue: activity) ?? .other, minutes: minutes, intensity: intensity) }

    /// What the exercise check is for; empty when there's none to show. A new reading asks again.
    private var checkKey: String {
        guard isExercise, existing == nil, plan != "done", minutes >= 1 else { return "" }
        return "\(session) \(startsNow ? "now" : "\(time.timeIntervalSince1970)") \(store.reading?.timestamp.timeIntervalSince1970 ?? 0)"
    }

    private var logsDose: Bool { existing == nil && isMeal && logDose }

    /// The button says what it will log.
    private var saveLabel: String {
        if existing != nil { return "Save" }
        switch kind {
        case "meal": return "Add Meal" + (logsDose && doseUnits > 0 ? " and \(formatUnits(doseUnits)) u Rapid" : "")
        case "exercise":
            return "\(plan == "now" ? "Start" : plan == "done" ? "Add" : "Plan") \(formatMinutes(minutes)) \(session.activity.name)"
        default: return "Add \(formatUnits(units)) u \(insulinType == "long" ? "Long-Acting" : "Rapid")"
        }
    }

    private var canSave: Bool {
        guard !saving else { return false }
        switch kind {
        case "meal": return !(logsDose && doseUnits <= 0) && (carbs != nil || !note.isEmpty || photo != nil || keepsPhoto)
        case "exercise": return minutes > 0
        default: return units > 0
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            Form {
                switch kind {
                case "meal": mealSections
                case "exercise": exerciseSection
                default: insulinSection
                }
                if isExercise && existing == nil && plan != "done" { checkSection }
                if !startsNow { Section {
                    DatePicker(isExercise ? (existing == nil && plan == "done" ? "Started" : "Starts") : "Time", selection: Binding { time } set: { time = $0; timeEdited = true }, in: ...latest)
                } footer: {
                    if isExercise && time > Date() {
                        Text("Planned: dose suggestions and low alerts will allow for it.")
                    }
                } }
                if isMeal && existing == nil { doseSection }
            }
            .formStyle(.grouped)

            Divider()
            if let error {
                Label(error, systemImage: "exclamationmark.triangle.fill")
                    .foregroundStyle(.red)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding([.horizontal, .top], 16)
            }
            HStack {
                if existing != nil {
                    Button("Delete…", role: .destructive) { confirmDelete = true }
                }
                Spacer()
                Button("Cancel") { timeEdited = false; dismiss() }.keyboardShortcut(.cancelAction)
                Button(saveLabel) { Task { await save() } }
                    .keyboardShortcut(.defaultAction)
                    .disabled(!canSave)
            }
            .padding(16)
        }
        .frame(width: 460)
        .frame(minHeight: 420, idealHeight: isMeal ? 680 : isExercise ? 620 : 420)
        .confirmationDialog("Delete this entry?", isPresented: $confirmDelete) {
            Button("Delete", role: .destructive) {
                Task {
                    if let existing { await store.deleteEvent(existing.id) }
                    dismiss()
                }
            }
        } message: {
            Text("This can't be undone.")
        }
        .toolbar {
            if existing == nil {
                ToolbarItem(placement: .principal) {
                    Picker("Entry", selection: $kind) {
                        Text("Meal").tag("meal")
                        Text("Insulin").tag("insulin")
                        Text("Exercise").tag("exercise")
                    }
                    .pickerStyle(.segmented)
                }
            }
        }
        // The window keeps its state between uses, so a new entry starts at the current time each
        // time it comes forward unless the time was picked by hand.
        .onAppear { refreshTime() }
        .onChange(of: kind) {
            if time > latest { timeEdited = false }
            refreshTime()
        }
        .onChange(of: plan) { timeEdited = false; refreshTime() }
        .onChange(of: minutes) { refreshTime() }
        .task(id: checkKey) { await loadCheck() }
        .onChange(of: activeState) { if activeState == .key { refreshTime() } }
        .task(id: suggestsDose ? "\(carbs ?? 0) \(note) \(estimate?.description ?? "")" : "") { await loadSuggestion() }
    }

    // MARK: meal

    @ViewBuilder private var mealSections: some View {
        Section {
            if existing == nil, !store.previousMeals.isEmpty { previousMealPicker }
            PhotoWell(image: $photo, existing: keepsPhoto ? existing?.photo : nil) { keepsPhoto = false }
            TextField("Description", text: $note, prompt: Text("e.g. Kimchi jjigae with rice"))
            amount("Carbs", $carbs, "g")
            amount("Calories", $calories, "kcal")
            amount("Protein", $protein, "g")
            amount("Fat", $fat, "g")
        } header: {
            Text("Meal")
        }

        Section {
            Button {
                Task { await runEstimate() }
            } label: {
                HStack {
                    Label("Estimate Carbs and Calories", systemImage: "sparkles")
                    if estimating {
                        Spacer()
                        ProgressView().controlSize(.small)
                    }
                }
            }
            .disabled(estimating || !store.aiAvailable || (photo == nil && note.isEmpty))
            if let estimate {
                ForEach(estimate.items, id: \.name) { item in
                    LabeledContent(item.name, value: item.amounts)
                }
                LabeledContent("Confidence", value: estimate.confidence.capitalized)
            }
        } footer: {
            if !store.aiAvailable {
                Text("AI isn't set up on the server: see AI providers in the README.")
            } else if let note = estimate?.note {
                Text(note)
            } else {
                Text("Uses the photo and description.")
            }
        }
    }

    private func amount(_ label: String, _ value: Binding<Double?>, _ unit: String) -> some View {
        LabeledContent(label) {
            HStack(spacing: 4) {
                TextField(label, value: value, format: .number, prompt: Text("0"))
                    .labelsHidden()
                    .multilineTextAlignment(.trailing)
                    .frame(width: 64)
                Text(unit).foregroundStyle(.secondary).frame(width: 28, alignment: .leading)
            }
        }
    }

    private var previousMealPicker: some View {
        Menu {
            ForEach(store.previousMeals.prefix(25)) { meal in
                Button { usePrevious(meal) } label: {
                    Text(meal.note ?? "Meal")
                    Text(([meal.carbs.map { "\(Int($0)) g carbs" }]
                          + [meal.timestamp.formatted(.relative(presentation: .named))]).compactMap { $0 }.joined(separator: " · "))
                }
            }
        } label: {
            Label("Same as a Previous Meal", systemImage: "clock.arrow.circlepath")
        }
    }

    @ViewBuilder private var doseSection: some View {
        Section {
            if let ex = store.exercise(near: time) {
                Label(ex.isPlanned ? "\(ex.title), planned for \(ex.timestamp.formatted(date: .omitted, time: .shortened))"
                                   : "\(ex.title), \(ex.end > Date() ? "in progress" : "ended \(ex.end.formatted(.relative(presentation: .named)))")",
                      systemImage: ex.symbol)
                    .foregroundStyle(ex.tint)
            }
            if suggestsDose, (carbs ?? 0) > 0 {
                if let s = suggestion {
                    DoseSuggestionView(store: store, suggestion: s, carbs: carbs ?? 0,
                                       checkingHistory: checkingHistory, historyError: historyError)
                } else if let suggestionError {
                    Text(suggestionError).foregroundStyle(.secondary)
                } else {
                    HStack { Text("Working out a dose…").foregroundStyle(.secondary); Spacer(); ProgressView().controlSize(.small) }
                }
            }
            Toggle("Also log rapid insulin", isOn: $logDose)
            if logDose {
                AmountField(label: "Units", unit: "u", value: Binding(get: { doseUnits }, set: { doseUnits = $0; doseEdited = true }),
                            step: 0.5, max: 50)
                if doseUnits <= 0 {
                    Text("Set the units, or turn this off, to add the meal.").font(.footnote).foregroundStyle(.secondary)
                }
            }
        } header: {
            Text("Rapid Insulin")
        } footer: {
            if suggestsDose, (carbs ?? 0) > 0, suggestion != nil {
                Text("An estimate from your own logs, not medical advice. Check it against what your diabetes team has told you.")
            }
        }
    }

    // MARK: insulin

    private var insulinSection: some View {
        Section("Insulin") {
            Picker("Type", selection: $insulinType) {
                Text("Rapid-acting").tag("rapid")
                Text("Long-acting").tag("long")
            }
            .onChange(of: insulinType) {
                // Long-acting is usually the same every day, so start from the last one.
                if !unitsEdited { units = insulinType == "long" ? store.entries.recentUnits("long").first ?? 1 : 1 }
            }
            let edited = Binding(get: { units }, set: { units = $0; unitsEdited = true })
            AmountField(label: "Units", unit: "u", value: edited, step: 0.5, max: 100)
            let recent = store.entries.recentUnits(insulinType)
            if !recent.isEmpty {
                LabeledContent("Recent") {
                    HStack(spacing: 6) {
                        ForEach(recent, id: \.self) { u in Button("\(formatUnits(u)) u") { edited.wrappedValue = u } }
                    }
                    .controlSize(.small)
                }
            }
            TextField("Note", text: $note, prompt: Text("Optional"))
        }
    }

    // MARK: exercise

    private var exerciseSection: some View {
        Section("Exercise") {
            if existing == nil {
                let recent = store.entries.recentSessions()
                if !recent.isEmpty {
                    LabeledContent("Recent") {
                        VStack(alignment: .trailing, spacing: 6) {
                            ForEach(recent, id: \.self) { s in
                                Button { activity = s.activity.rawValue; minutes = s.minutes; intensity = s.intensity } label: {
                                    Label("\(formatMinutes(s.minutes)) · \(s.intensity)", systemImage: s.activity.symbol)
                                }
                            }
                        }
                        .controlSize(.small)
                    }
                }
                Picker("When", selection: $plan) {
                    Text("Starting now").tag("now")
                    Text("Done").tag("done")
                    Text("Later").tag("later")
                }
                .pickerStyle(.segmented)
            }
            Picker("Activity", selection: $activity) {
                ForEach(Activity.allCases, id: \.self) { Label($0.name, systemImage: $0.symbol).tag($0.rawValue) }
            }
            AmountField(label: "Duration", unit: "min", value: $minutes, step: 5, max: 600)
            Picker("Intensity", selection: $intensity) {
                ForEach(intensities, id: \.self) { Text($0.capitalized).tag($0) }
            }
            Text([Activity(rawValue: activity)?.example(intensity).map { "\($0.capitalizedFirst)." }, intensityInfo(intensity)]
                .compactMap { $0 }.joined(separator: " "))
                .font(.footnote)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            TextField("Note", text: $note, prompt: Text("Optional"))
        }
    }

    /// Where glucose is heading during the session, and carbs to take first if that's too low.
    private var checkSection: some View {
        Section {
            if let c = check, !c.available {
                Text(c.reason ?? "").foregroundStyle(.secondary)
            } else if let c = check, let glucose = c.glucose, let lowest = c.lowest {
                let alerts = c.alerts ?? []
                let belowLow = alerts.contains { $0.kind == "belowLow" }
                ForEach(alerts, id: \.self) { alert in
                    Label(alert.text, systemImage: "exclamationmark.triangle.fill")
                        .foregroundStyle(belowLow ? .red : .orange)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if !belowLow {
                    if lowest >= glucose - 3 {
                        Text("Not expected to drop below the \(store.format(glucose)) you're at now")
                    } else {
                        LabeledContent {
                            Text(lowest < 54 ? "under \(store.format(54))" : store.format(lowest))
                                .font(.title2.weight(.semibold)).monospacedDigit()
                        } label: {
                            Text("Lowest expected")
                            Text("Around \((c.lowestTimestamp ?? Date()).formatted(date: .omitted, time: .shortened)), from \(store.format(glucose)) now")
                        }
                    }
                    if let carbs = c.carbs, carbs > 0 {
                        Text("Consider \(carbs) g of fast carbs before you start, to stay above \(store.format(c.keepAbove ?? 90)).").bold()
                    }
                }
            } else if let checkError {
                Text("Couldn't work out where glucose is heading: \(checkError)").foregroundStyle(.secondary)
            } else {
                HStack { Text("Working out where glucose is heading…").foregroundStyle(.secondary); Spacer(); ProgressView().controlSize(.small) }
            }
        } header: {
            Text("Before You Start")
        } footer: {
            if let c = check, c.available { Text("\(checkBasis(c)) An estimate, not medical advice. Keep fast carbs with you and check during it.") }
        }
    }

    private func checkBasis(_ c: ExerciseCheck) -> String {
        var parts: [String] = []
        if let drop = c.drop, drop > 0 { parts.append("this session usually takes off about \(store.format(drop))") }
        if let units = c.activeInsulin, units >= 0.1 { parts.append("\(formatUnits(units)) u of insulin still active") }
        if let carbs = c.carbsOnBoard, carbs > 0 { parts.append("\(carbs) g of carbs still digesting") }
        if let n = c.learnedFrom, n > 0 { parts.append("learned from \(n) of your sessions") } else { parts.append("from the usual rules, until you've logged a few like it") }
        return parts.joined(separator: " · ").capitalizedFirst + "."
    }

    // MARK: actions

    @State private var checked = ""  // the session the check shown is for

    private func loadCheck() async {
        let what = "\(session) \(plan)"
        if checked != what || checkKey.isEmpty { check = nil; checkError = nil }
        guard !checkKey.isEmpty else { return }
        try? await Task.sleep(for: .milliseconds(400))  // still choosing
        guard !Task.isCancelled else { return }
        do {
            let c = try await store.exerciseCheck(session, start: startsNow ? nil : time)
            guard !Task.isCancelled else { return }
            check = c
            checked = what
        } catch {
            guard !Task.isCancelled else { return }
            check = nil
            checkError = error.localizedDescription
        }
    }

    private func loadSuggestion() async {
        checkingHistory = false
        historyError = nil
        if suggestionCarbs != carbs {
            // The old suggestion was for other carbs, so it mustn't show, or be logged, while the new one is worked out.
            suggestion = nil
            suggestionError = nil
            suggestionCarbs = nil
            if !doseEdited { doseUnits = 0 }
        }
        guard suggestsDose, let carbs, carbs > 0 else { return }
        try? await Task.sleep(for: .milliseconds(400))  // typing
        guard !Task.isCancelled else { return }
        do {
            let s = try await store.doseSuggestion(carbs: carbs)
            guard !Task.isCancelled else { return }
            suggestion = s
            suggestionCarbs = carbs
            suggestionError = nil
            if !doseEdited { doseUnits = s.units }
        } catch {
            guard !Task.isCancelled else { return }
            suggestion = nil
            suggestionCarbs = nil
            suggestionError = error.localizedDescription
            return
        }
        // Then the AI's adjustment for how the same food went before, which needs something to match on.
        let text = note.trimmingCharacters(in: .whitespaces)
        guard !text.isEmpty || estimate != nil else { return }
        checkingHistory = true
        try? await Task.sleep(for: .seconds(1))  // still typing the description
        guard !Task.isCancelled else { return }
        do {
            let s = try await store.doseFromHistory(carbs: carbs, note: text.isEmpty ? nil : text, description: estimate?.description)
            guard !Task.isCancelled else { return }
            suggestion = s
            if !doseEdited { doseUnits = s.units }
        } catch {
            guard !Task.isCancelled else { return }
            historyError = "Couldn't compare with past meals: \(error.localizedDescription)"
        }
        checkingHistory = false
    }

    /// Fills in a previous meal's description, carbs, estimate and photo; the time stays now.
    private func usePrevious(_ meal: GlucoseEvent) {
        note = meal.note ?? ""
        carbs = meal.carbs
        calories = meal.calories
        protein = meal.protein
        fat = meal.fat
        estimate = meal.estimate
        photo = nil
        error = nil
        guard let path = meal.photo else { return }
        Task {
            let image = await store.photo(path)
            if note == meal.note, photo == nil { photo = image }
        }
    }

    private func runEstimate() async {
        estimating = true
        error = nil
        defer { estimating = false }
        do {
            let result = try await store.estimateMeal(photoJPEG: await photoJPEG(), text: note.isEmpty ? nil : note)
            estimate = result
            carbs = result.carbs.rounded()
            calories = result.calories?.rounded()
            protein = result.protein?.rounded()
            fat = result.fat?.rounded()
            if note.isEmpty { note = result.description }
        } catch {
            self.error = error.localizedDescription
        }
    }

    private func save() async {
        saving = true
        error = nil
        defer { saving = false }
        do {
            let jpeg = isMeal ? await photoJPEG() : nil
            if let existing {
                try await store.updateEvent(existing.id, change(for: existing, jpeg: jpeg))
            } else {
                try await add(jpeg: jpeg)
            }
            if existing == nil { reset() }
            dismiss()
        } catch {
            self.error = saveProblem(error)
        }
    }

    /// The photo as JPEG, made in the background (resizing and compressing takes a moment).
    private func photoJPEG() async -> Data? {
        guard let photo else { return nil }
        return await Task.detached(priority: .userInitiated) { jpegData(photo) }.value
    }

    private func add(jpeg: Data?) async throws {
        var event = GlucoseStore.NewEvent(kind: kind, timestamp: time, note: note.isEmpty ? nil : note)
        switch kind {
        case "meal":
            event.carbs = carbs
            event.calories = calories
            event.protein = protein
            event.fat = fat
            event.estimate = estimate
            if let data = jpeg {
                event.photo = data.base64EncodedString()
                event.mediaType = "image/jpeg"
            }
        case "exercise":
            event.activity = activity
            event.minutes = minutes
            event.intensity = intensity
            if startsNow {
                event.timestamp = Date()
                event.started = true
            }
        default:
            event.units = units
            event.insulinType = insulinType
        }
        try await store.addEvent(event)
        if logsDose, doseUnits > 0 {
            // The meal is saved by now, so a failure here mustn't leave the window open to add it again.
            do {
                try await store.addEvent(.init(kind: "insulin", timestamp: time, units: doseUnits, insulinType: "rapid"))
            } catch {
                store.alerts.post(id: "save", title: "The meal was saved, but check its insulin",
                                  body: "\(formatUnits(doseUnits)) u rapid. \(saveProblem(error))")
            }
        }
    }

    private func change(for existing: GlucoseEvent, jpeg: Data?) -> GlucoseStore.EventChange {
        var c = GlucoseStore.EventChange(timestamp: time, note: note)
        switch kind {
        case "meal":
            if let carbs { c.carbs = carbs } else { c.cleared.insert(.carbs) }
            // Only the ones that changed: the server keeps track of which it filled in itself.
            if calories != existing.calories { if let calories { c.calories = calories } else { c.cleared.insert(.calories) } }
            if protein != existing.protein { if let protein { c.protein = protein } else { c.cleared.insert(.protein) } }
            if fat != existing.fat { if let fat { c.fat = fat } else { c.cleared.insert(.fat) } }
            if estimate != existing.estimate { c.estimate = estimate }
            if let data = jpeg {
                c.photo = data.base64EncodedString()
                c.mediaType = "image/jpeg"
            } else if existing.photo != nil && !keepsPhoto {
                c.removePhoto = true
            }
        case "exercise":
            c.activity = activity
            c.minutes = minutes
            c.intensity = intensity
        default:
            c.units = units
            c.insulinType = insulinType
        }
        return c
    }

    private func refreshTime() {
        guard existing == nil, !timeEdited else { return }
        // Until a time is picked, it follows from what's being logged.
        time = Date().addingTimeInterval(!isExercise || plan == "now" ? 0 : plan == "done" ? -minutes * 60 : 1800)
    }

    private func reset() {
        note = ""; photo = nil; carbs = nil; calories = nil; protein = nil; fat = nil; estimate = nil; units = 1; unitsEdited = false; insulinType = "rapid"; time = Date(); timeEdited = false
        activity = "walk"; minutes = 30; intensity = "moderate"; plan = "now"
        suggestion = nil; suggestionCarbs = nil; logDose = false; doseUnits = 0; doseEdited = false; checkingHistory = false; historyError = nil
    }
}

/// An amount to type, or to change with the stepper. It counts as you type, so the save button always says what
/// will be logged; while what's typed isn't an amount up to `max`, it counts as 0.
struct AmountField: View {
    let label: String
    let unit: String
    @Binding var value: Double
    let step: Double
    let max: Double
    @State private var typed: String?

    var body: some View {
        LabeledContent(label) {
            HStack(spacing: 6) {
                TextField(label, text: Binding(get: { shown }, set: { text in
                    guard text != shown else { return }
                    typed = text
                    value = parseAmount(text, max: max) ?? 0
                }))
                .labelsHidden()
                .multilineTextAlignment(.trailing)
                .monospacedDigit()
                .frame(width: 56)
                Text(unit).foregroundStyle(.secondary)
                Stepper(label, value: $value, in: 0...max, step: step).labelsHidden()
            }
        }
    }

    /// What was typed, unless the value has changed since (the stepper, a recent dose, a new suggestion).
    private var shown: String {
        if let typed, (parseAmount(typed, max: max) ?? 0) == value { return typed }
        return formatUnits(value)
    }
}

/// The suggested dose with how it was worked out.
struct DoseSuggestionView: View {
    @ObservedObject var store: GlucoseStore
    let suggestion: DoseSuggestion
    let carbs: Double
    var checkingHistory = false
    var historyError: String?
    @State private var expanded = false

    var body: some View {
        let s = suggestion
        LabeledContent {
            Text("\(formatUnits(s.units)) u\(s.capped == true ? " (capped)" : "")")
                .font(.title2.weight(.semibold)).monospacedDigit()
                .foregroundStyle(s.capped == true ? .orange : .primary)
        } label: {
            Text("Suggested dose")
            Text(basis)
        }
        ForEach(s.shownAlerts, id: \.self) { alert in
            Label {
                VStack(alignment: .leading, spacing: 2) {
                    if let title = alert.title { Text(title).fontWeight(.semibold) }
                    Text(alert.text)
                }
            } icon: {
                Image(systemName: alert.symbol)
            }
            .foregroundStyle(alert.level == .danger ? .red : alert.level == .caution ? .orange : .secondary)
            .fixedSize(horizontal: false, vertical: true)
        }
        if let h = s.history {
            Label(h.reason, systemImage: "clock.arrow.circlepath")
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        } else if checkingHistory {
            HStack { Text("Checking how similar meals went…").foregroundStyle(.secondary); Spacer(); ProgressView().controlSize(.small) }
        } else if let historyError {
            Text(historyError).font(.footnote).foregroundStyle(.secondary)
        }
        DisclosureGroup("How it's worked out", isExpanded: $expanded) {
            Grid(alignment: .leading, horizontalSpacing: 12, verticalSpacing: 6) {
                step("\(Int(carbs)) g at 1 u per \(formatUnits(s.periodCarbRatio)) g (\(s.period))", s.carbUnits)
                if let g = s.glucose {
                    step("Now \(store.format(g)), target \(store.format(s.target)), 1 u per \(store.format(s.sensitivity))", s.correctionUnits)
                }
                if s.trendUnits != 0 { step("Where the trend is heading in 30 min", s.trendUnits) }
                if s.activeDeducted > 0 {
                    step("Insulin still active: \(formatUnits(s.activeInsulin)) u, less what \(s.carbsOnBoard) g still digesting needs", -s.activeDeducted)
                }
                if let ex = s.exercise { step(ex.label, -ex.units) }
                if let h = s.history, h.units != 0 {
                    step("How \(h.meals) similar \(h.meals == 1 ? "meal" : "meals") went before", h.units)
                }
                Divider().gridCellUnsizedAxes(.horizontal)
                GridRow {
                    Text("Rounded down to the nearest half unit").foregroundStyle(.secondary)
                    Text("\(formatUnits(s.units)) u").bold().gridColumnAlignment(.trailing)
                }
            }
            .font(.callout)
            .monospacedDigit()
            .padding(.vertical, 4)
        }
    }

    private var basis: String {
        let s = suggestion
        if s.meals < 3 {
            return "Mostly the usual rules for your \(formatUnits(s.dailyDose)) u a day, until more meals are logged"
        }
        return "Learned from \(s.meals) meals over \(Int(s.days.rounded())) days"
    }

    private func step(_ label: String, _ units: Double) -> some View {
        GridRow {
            Text(label).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            Text((units >= 0 ? "+" : "−") + formatUnits(abs(units)) + " u").gridColumnAlignment(.trailing)
        }
    }
}

/// JPEG, longest side at most 1568 px (what the API uses anyway).
func jpegData(_ image: NSImage, maxSide: CGFloat = 1568) -> Data? {
    guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else { return nil }
    let scale = min(1, maxSide / CGFloat(max(cg.width, cg.height)))
    let w = Int(CGFloat(cg.width) * scale), h = Int(CGFloat(cg.height) * scale)
    guard let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                              space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
    ctx.interpolationQuality = .high
    ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
    guard let resized = ctx.makeImage() else { return nil }
    return NSBitmapImageRep(cgImage: resized).representation(using: .jpeg, properties: [.compressionFactor: 0.85])
}

struct PhotoWell: View {
    @Binding var image: NSImage?
    /// Server path of a photo already saved with the entry.
    var existing: String?
    var onRemoveExisting: () -> Void = {}
    @State private var targeted = false

    var body: some View {
        HStack(spacing: 14) {
            ZStack {
                RoundedRectangle(cornerRadius: 10)
                    .fill(.quaternary.opacity(0.5))
                RoundedRectangle(cornerRadius: 10)
                    .strokeBorder(style: StrokeStyle(lineWidth: 1, dash: hasPhoto ? [] : [4]))
                    .foregroundStyle(targeted ? Color.accentColor : Color.secondary.opacity(0.5))
                if let image {
                    Image(nsImage: image).resizable().scaledToFill()
                } else if let existing, let url = URL(string: existing, relativeTo: GlucoseStore.server) {
                    ServerPhoto(url: url, points: 76) { ProgressView().controlSize(.small) }
                } else {
                    Image(systemName: "camera").font(.title2).foregroundStyle(.secondary)
                }
            }
            .frame(width: 76, height: 76)
            .clipShape(RoundedRectangle(cornerRadius: 10))
            .onDrop(of: [.image, .fileURL], isTargeted: $targeted) { providers in
                load(providers)
                return true
            }
            VStack(alignment: .leading, spacing: 6) {
                Text(hasPhoto ? "Photo" : "Drop a photo of the meal").foregroundStyle(hasPhoto ? .primary : .secondary)
                HStack {
                    Button(hasPhoto ? "Replace…" : "Choose…", action: choose)
                    Button("Paste", action: paste)
                    if hasPhoto {
                        Button("Remove") { image = nil; onRemoveExisting() }
                    }
                }
                .controlSize(.small)
            }
        }
        .padding(.vertical, 2)
    }

    private var hasPhoto: Bool { image != nil || existing != nil }

    private func choose() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image]
        if panel.runModal() == .OK, let url = panel.url { image = NSImage(contentsOf: url) }
    }

    private func paste() {
        if let img = NSImage(pasteboard: .general) { image = img }
    }

    private func load(_ providers: [NSItemProvider]) {
        for p in providers {
            if p.canLoadObject(ofClass: NSImage.self) {
                _ = p.loadObject(ofClass: NSImage.self) { obj, _ in
                    if let img = obj as? NSImage { DispatchQueue.main.async { image = img } }
                }
                return
            }
            _ = p.loadObject(ofClass: URL.self) { url, _ in
                if let url, let img = NSImage(contentsOf: url) { DispatchQueue.main.async { image = img } }
            }
        }
    }
}

/// The edit window for one entry, opened from the menu bar popup.
struct EditEntryWindow: View {
    @ObservedObject var store: GlucoseStore
    let id: Int?

    var body: some View {
        Group {
            if let id, let entry = store.entry(id) {
                EntryEditor(store: store, existing: entry).id(entry.id)
            } else {
                ContentUnavailableView("Entry not found", systemImage: "questionmark.circle",
                                       description: Text("It may have been deleted, or is older than 30 days."))
                    .frame(width: 360, height: 240)
            }
        }
        .activatesWindow("edit-\(id ?? 0)")
    }
}
