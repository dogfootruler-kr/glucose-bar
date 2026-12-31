package co.dnk.glucosebar

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt

/** The recommended amounts for a day, worked out by the server from the profile (see server/nutrition.py). */
@Serializable
data class FoodGoal(val calories: Double, val protein: Double, val fat: Double, val carbs: Double)

/** What the recommendation is worked out from. `calories` is a goal typed by hand, used instead. */
@Serializable
data class Profile(
    val sex: String? = null,
    val birthYear: Int? = null,
    val heightCm: Double? = null,
    val weightKg: Double? = null,
    val activity: String? = null,
    val goal: String? = null,
    val calories: Double? = null,
)

@Serializable
data class ProfileResponse(val profile: Profile? = null, val goal: FoodGoal? = null)

/** What the meals in a list add up to. `missing`: how many of them have no calories yet. */
data class FoodTotal(val meals: Int, val missing: Int, val calories: Double, val protein: Double, val fat: Double, val carbs: Double) {
    companion object {
        fun of(entries: List<GlucoseEvent>): FoodTotal {
            val meals = entries.filter { it.isMeal }
            return FoodTotal(meals.size, meals.count { it.calories == null }, meals.sumOf { it.calories ?: 0.0 },
                meals.sumOf { it.protein ?: 0.0 }, meals.sumOf { it.fat ?: 0.0 }, meals.sumOf { it.carbs ?: 0.0 })
        }
    }
}

fun formatAmount(n: Double): String = "%,d".format(n.roundToInt())

/** Calories, protein, fat and carbs eaten today, next to the recommended amounts. */
@Composable
fun FoodToday(food: FoodTotal, goal: FoodGoal?, setGoal: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Food today", style = MaterialTheme.typography.labelSmall, color = muted)
            Row {
                Text(formatAmount(food.calories), Modifier.alignByBaseline(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(if (goal == null) " kcal" else " of ${formatAmount(goal.calories)} kcal", Modifier.weight(1f).alignByBaseline(),
                    style = MaterialTheme.typography.bodyMedium, color = muted)
                goal?.let {
                    val left = it.calories - food.calories
                    Text("${formatAmount(abs(left))} ${if (left >= 0) "left" else "over"}", Modifier.alignByBaseline(),
                        style = MaterialTheme.typography.bodyMedium, color = muted)
                }
            }
            goal?.let { Bar(food.calories, it.calories) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Macro("Protein", food.protein, goal?.protein, Modifier.weight(1f))
            Macro("Fat", food.fat, goal?.fat, Modifier.weight(1f))
            Macro("Carbs", food.carbs, goal?.carbs, Modifier.weight(1f))
        }
        if (food.missing > 0) {
            Caption("${food.missing} of ${food.meals} meal${if (food.meals == 1) "" else "s"} without calories, so the real total is higher.")
        }
        if (goal == null) TextButton(setGoal) { Text("Set your recommended calories") }
    }
}

@Composable
private fun Macro(name: String, eaten: Double, goal: Double?, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row {
            Text(formatAmount(eaten), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(if (goal == null) " g" else " / ${formatAmount(goal)} g", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        goal?.let { Bar(eaten, it) }
    }
}

@Composable
private fun Bar(value: Double, of: Double) {
    val shape = RoundedCornerShape(3.dp)
    Box(Modifier.fillMaxWidth().height(6.dp).background(MaterialTheme.colorScheme.outlineVariant, shape)) {
        Box(Modifier.fillMaxWidth((value / of).coerceIn(0.0, 1.0).toFloat()).height(6.dp).background(Palette.meal, shape))
    }
}

private val activityLevels = listOf(
    "sedentary" to "Mostly sitting, little exercise",
    "light" to "Light: exercise 1 to 3 days a week",
    "moderate" to "Moderate: exercise 3 to 5 days a week",
    "active" to "Active: exercise 6 or 7 days a week",
    "veryActive" to "Very active: physical job or training twice a day",
)

/** The profile on the server, to change. */
@Composable
fun GoalSettings(serverURL: String) {
    val scope = rememberCoroutineScope()
    var loaded by remember(serverURL) { mutableStateOf<ProfileResponse?>(null) }
    var message by remember(serverURL) { mutableStateOf<String?>(null) }
    LaunchedEffect(serverURL) {
        try { loaded = Store.profile() } catch (e: IOException) { message = "Couldn't load your goal: ${e.message}" }
    }
    // Only once it's known what's saved, or saving would replace it.
    val start = loaded ?: return Caption(message ?: "Loading…")
    var profile by remember(start) { mutableStateOf(start.profile ?: Profile(goal = "keep")) }
    var year by remember(start) { mutableStateOf(profile.birthYear?.toString().orEmpty()) }
    var height by remember(start) { mutableStateOf(profile.heightCm?.let(::formatUnits).orEmpty()) }
    var weight by remember(start) { mutableStateOf(profile.weightKg?.let(::formatUnits).orEmpty()) }
    var calories by remember(start) { mutableStateOf(profile.calories?.let(::formatUnits).orEmpty()) }
    var goal by remember(start) { mutableStateOf(start.goal) }
    var saving by remember { mutableStateOf(false) }

    Segmented(listOf("female" to "Female", "male" to "Male"), profile.sex) { profile = profile.copy(sex = it) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("Year of birth", "", year, Modifier.weight(1.2f)) { year = it }
        NumberField("Height", "cm", height, Modifier.weight(1f)) { height = it }
        NumberField("Weight", "kg", weight, Modifier.weight(1f)) { weight = it }
    }
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth()) {
            Text(activityLevels.firstOrNull { it.first == profile.activity }?.second ?: "Choose your usual activity")
        }
        DropdownMenu(open, { open = false }) {
            activityLevels.forEach { (key, label) ->
                DropdownMenuItem({ Text(label) }, { profile = profile.copy(activity = key); open = false })
            }
        }
    }
    Caption("Count your workouts in it: exercise you log isn't added on top.")
    Segmented(listOf("lose" to "Lose weight", "keep" to "Keep", "gain" to "Gain"), profile.goal ?: "keep") { profile = profile.copy(goal = it) }
    NumberField("My own goal instead (optional)", "kcal", calories, Modifier.fillMaxWidth()) { calories = it }
    val typed = listOf(year, height, weight, calories)
    val valid = typed.all { it.isBlank() || parseAmount(it, 10_000.0) != null } && (year.isBlank() || year.trim().toIntOrNull() != null)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button({
            saving = true
            message = null
            val new = profile.copy(birthYear = year.trim().toIntOrNull(), heightCm = parseAmount(height, 10_000.0),
                weightKg = parseAmount(weight, 10_000.0), calories = parseAmount(calories, 10_000.0))
            scope.launch {
                try {
                    goal = Store.saveProfile(new).goal
                    message = if (goal == null) "Saved. Fill in the rest, or type your own goal, to get a recommendation." else "Saved"
                } catch (e: IOException) {
                    message = "Not saved: ${e.message}"
                } finally {
                    saving = false
                }
            }
        }, enabled = valid && !saving) { Text("Save goal") }
        Caption(if (valid) message.orEmpty() else "These should be numbers.")
    }
    goal?.let {
        Text("${formatAmount(it.calories)} kcal a day: ${formatAmount(it.protein)} g protein, ${formatAmount(it.fat)} g fat, ${formatAmount(it.carbs)} g carbs",
            style = MaterialTheme.typography.bodyMedium)
    }
    Caption("A general estimate for adults (Mifflin-St Jeor), not medical advice. If your care team gave you a goal, or you're pregnant or have " +
        "kidney disease, use theirs. It doesn't change insulin suggestions. Saved on your own server.")
}

@Composable
fun NumberField(label: String, unit: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, modifier, label = { Text(label, maxLines = 1) }, singleLine = true,
        suffix = if (unit.isEmpty()) null else { { Text(unit) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
}
