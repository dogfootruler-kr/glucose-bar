import SwiftUI

/// The recommended amounts for a day, worked out by the server from the profile (see server/nutrition.py).
struct FoodGoal: Decodable, Hashable {
    let calories: Double
    let protein: Double
    let fat: Double
    let carbs: Double
}

/// What the recommendation is worked out from. `calories` is a goal typed by hand, used instead.
struct Profile: Codable, Hashable {
    var sex: String?
    var birthYear: Int?
    var heightCm: Double?
    var weightKg: Double?
    var activity: String?
    var goal: String?
    var calories: Double?
}

struct ProfileResponse: Decodable {
    let profile: Profile?
    let goal: FoodGoal?
}

/// What the meals in a list add up to.
struct FoodTotal: Equatable {
    var meals = 0
    /// How many of the meals have no calories yet.
    var missing = 0
    var calories = 0.0
    var protein = 0.0
    var fat = 0.0
    var carbs = 0.0

    init(_ entries: [GlucoseEvent]) {
        for e in entries where e.isMeal {
            meals += 1
            if e.calories == nil { missing += 1 }
            calories += e.calories ?? 0
            protein += e.protein ?? 0
            fat += e.fat ?? 0
            carbs += e.carbs ?? 0
        }
    }
}

func formatAmount(_ n: Double) -> String { Int(n.rounded()).formatted() }

/// Calories, protein, fat and carbs eaten today, next to the recommended amounts.
struct FoodToday: View {
    let food: FoodTotal
    let goal: FoodGoal?
    let setGoal: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("Food today").font(.caption2).foregroundStyle(.secondary)
            HStack(alignment: .firstTextBaseline, spacing: 4) {
                Text(formatAmount(food.calories)).font(.system(.title3, design: .rounded).weight(.semibold))
                Text(goal.map { "of \(formatAmount($0.calories)) kcal" } ?? "kcal").foregroundStyle(.secondary)
                Spacer()
                if let goal {
                    let left = goal.calories - food.calories
                    Text("\(formatAmount(abs(left))) \(left >= 0 ? "left" : "over")").foregroundStyle(.secondary)
                }
            }
            if let goal { FoodBar(value: food.calories, goal: goal.calories) }
            HStack(alignment: .top, spacing: 10) {
                macro("Protein", food.protein, goal?.protein)
                macro("Fat", food.fat, goal?.fat)
                macro("Carbs", food.carbs, goal?.carbs)
            }
            if food.missing > 0 {
                Text("\(food.missing) of \(food.meals) meal\(food.meals == 1 ? "" : "s") without calories, so the real total is higher.")
                    .font(.caption2).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
            if goal == nil {
                Button("Set Your Recommended Calories…", action: setGoal).buttonStyle(.link).font(.caption)
            }
        }
        .font(.callout)
        .monospacedDigit()
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(.quaternary.opacity(0.6), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
    }

    private func macro(_ name: String, _ eaten: Double, _ goal: Double?) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(name).font(.caption2).foregroundStyle(.secondary)
            HStack(spacing: 0) {
                Text(formatAmount(eaten)).fontWeight(.semibold)
                Text(goal.map { " / \(formatAmount($0)) g" } ?? " g").foregroundStyle(.secondary)
            }
            .font(.caption)
            .lineLimit(1)
            if let goal { FoodBar(value: eaten, goal: goal) }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }
}

private struct FoodBar: View {
    let value: Double
    let goal: Double

    var body: some View {
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                Capsule().fill(.quaternary)
                Capsule().fill(.orange).frame(width: geo.size.width * min(1, max(0, value / goal)))
            }
        }
        .frame(height: 5)
        .accessibilityHidden(true)
    }
}

/// The Food tab in Settings: the profile on the server, to change.
struct GoalSettings: View {
    @ObservedObject var store: GlucoseStore
    @State private var profile: Profile?   // nil until it's known what's saved, or saving would replace it
    @State private var goal: FoodGoal?
    @State private var message: String?
    @State private var saving = false

    private static let activities = [
        ("sedentary", "Mostly sitting, little exercise"),
        ("light", "Light: exercise 1 to 3 days a week"),
        ("moderate", "Moderate: exercise 3 to 5 days a week"),
        ("active", "Active: exercise 6 or 7 days a week"),
        ("veryActive", "Very active: physical job or training twice a day"),
    ]

    var body: some View {
        Form {
            if profile != nil {
                fields
            } else if let message {
                Text(message).foregroundStyle(.secondary)
            } else {
                ProgressView().controlSize(.small)
            }
        }
        .task { await load() }
    }

    @ViewBuilder private var fields: some View {
        Section {
            Picker("Sex", selection: field(\.sex)) {
                Text("Choose").tag(String?.none)
                Text("Female").tag(String?.some("female"))
                Text("Male").tag(String?.some("male"))
            }
            TextField("Year of birth", value: field(\.birthYear), format: .number.grouping(.never), prompt: Text("e.g. 1985"))
            TextField("Height (cm)", value: field(\.heightCm), format: .number, prompt: Text("cm"))
            TextField("Weight (kg)", value: field(\.weightKg), format: .number, prompt: Text("kg"))
            Picker("Usual activity", selection: field(\.activity)) {
                Text("Choose").tag(String?.none)
                ForEach(Self.activities, id: \.0) { Text($0.1).tag(String?.some($0.0)) }
            }
            Picker("Weight goal", selection: field(\.goal)) {
                Text("Lose weight").tag(String?.some("lose"))
                Text("Keep my weight").tag(String?.some("keep"))
                Text("Gain weight").tag(String?.some("gain"))
            }
            TextField("My own goal instead (kcal)", value: field(\.calories), format: .number, prompt: Text("Calculated"))
        } header: {
            Text("Recommended Calories")
        } footer: {
            Text("Count your workouts in your usual activity: exercise you log isn't added on top.")
        }
        Section {
            if let goal {
                LabeledContent("A day", value: "\(formatAmount(goal.calories)) kcal")
                LabeledContent("Protein, fat, carbs", value: "\(formatAmount(goal.protein)) g, \(formatAmount(goal.fat)) g, \(formatAmount(goal.carbs)) g")
            }
            HStack {
                Button("Save Goal") { Task { await save() } }.disabled(saving)
                if let message { Text(message).foregroundStyle(.secondary) }
            }
        } footer: {
            Text("A general estimate for adults (Mifflin-St Jeor), not medical advice. If your care team gave you a goal, or you're pregnant or have kidney disease, use theirs. It doesn't change insulin suggestions. Saved on your own server.")
        }
    }

    private func field<T>(_ key: WritableKeyPath<Profile, T?>) -> Binding<T?> {
        Binding { profile?[keyPath: key] } set: { profile?[keyPath: key] = $0 }
    }

    private func load() async {
        do {
            let saved = try await store.profile()
            var p = saved.profile ?? Profile()
            if p.goal == nil { p.goal = "keep" }
            profile = p
            goal = saved.goal
            message = nil
        } catch {
            message = "Couldn't load your goal: \(error.localizedDescription)"
        }
    }

    private func save() async {
        guard let profile else { return }
        saving = true
        defer { saving = false }
        do {
            goal = try await store.saveProfile(profile).goal
            message = goal == nil ? "Saved. Fill in the rest, or type your own goal, to get a recommendation." : "Saved"
        } catch {
            message = "Not saved: \(error.localizedDescription)"
        }
    }
}
