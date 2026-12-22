package co.dnk.glucosebar

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.Duration
import java.time.Instant

/** Sessions done lately, to log again with a tap. */
@Composable
fun RecentSessions(recent: List<GlucoseEvent>, activity: Activity, minutes: Double, intensity: String, onPick: (GlucoseEvent) -> Unit) {
    if (recent.isEmpty()) return
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Caption("Recent")
        recent.forEach { e ->
            FilterChip(e.exerciseActivity == activity && e.minutes == minutes && e.intensity == intensity, { onPick(e) },
                { Text("${e.exerciseActivity.emoji} ${formatMinutes(e.minutes ?: 0.0)} · ${e.intensity}") })
        }
    }
}

/** Where glucose is heading during a session, asked again when it or the reading changes; `start` null means now. */
@Composable
fun ExerciseCheckCard(data: Data, settings: Settings, activity: Activity, minutes: Double, intensity: String, start: Instant?, id: Int? = null) {
    var check by remember { mutableStateOf<ExerciseCheck?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(activity, minutes, intensity, start) {
        check = null  // it was for another session
        error = null
    }
    LaunchedEffect(activity, minutes, intensity, start, data.reading?.timestamp, data.entries) {
        if (minutes < 1) return@LaunchedEffect
        delay(300)  // still choosing
        try {
            check = Store.exerciseCheck(activity, minutes, intensity, start, id)
            error = null
        } catch (e: IOException) {
            check = null  // it may be out of date by now
            error = e.message
        }
    }
    val c = check
    if (c == null) {
        Caption(error?.let { "Couldn't work out where glucose is heading: $it" } ?: "Working out where glucose is heading…")
        return
    }
    if (!c.available) {
        c.reason?.let { Caption(it) }
        return
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            c.alerts.forEach { alert ->
                val color = if (alert.kind == "belowLow") Palette.low else Palette.high
                Row {
                    Icon(Icons.Filled.Warning, null, Modifier.size(18.dp), tint = color)
                    Spacer(Modifier.width(8.dp))
                    Text(alert.text, color = color)
                }
            }
            if (c.belowLow) return@Column
            if (c.lowest >= c.glucose - 3) {
                Text("Not expected to drop below the ${settings.format(c.glucose)} you're at now")
            } else Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Lowest expected")
                    Caption("Around ${formatTime(c.lowestTimestamp ?: Instant.now())}, from ${settings.format(c.glucose)} now")
                }
                Text((if (c.lowest < 54) "under ${settings.format(54)}" else settings.format(c.lowest)), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                    color = Palette.of(c.lowest, settings))
            }
            if (c.carbs > 0) {
                Text("Consider ${c.carbs} g of fast carbs ${if (id != null) "now" else "before you start"}, to stay above ${settings.format(c.keepAbove)}.",
                    fontWeight = FontWeight.SemiBold)
            }
            Caption(listOfNotNull(
                "This session usually takes off about ${settings.format(c.drop)}".takeIf { c.drop > 0 },
                "${formatUnits(c.activeInsulin)} u of insulin still active".takeIf { c.activeInsulin >= .1 },
                "${c.carbsOnBoard} g of carbs still digesting".takeIf { c.carbsOnBoard > 0 },
                if (c.learnedFrom > 0) "learned from ${c.learnedFrom} of your sessions" else "from the usual rules, until you've logged a few like it",
            ).joinToString(" · ").capitalizedFirst() + ".")
            Caption("An estimate, not medical advice. Keep fast carbs with you and check during it.")
        }
    }
}

/** The session going on now: how far along it is, where glucose is heading, and a button for when it ends early. */
@Composable
fun InProgress(data: Data, settings: Settings, now: Instant) {
    val e = data.entries.lastOrNull { it.isExercise && it.timestamp <= now && it.end > now } ?: return
    val done = Duration.between(e.timestamp, now).toMinutes()
    var stopping by remember(e.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${e.exerciseActivity.emoji} ${e.exerciseActivity.label} in progress", color = Palette.exercise, fontWeight = FontWeight.SemiBold)
                Caption("$done of ${formatMinutes(e.minutes ?: 0.0)}")
            }
            FilledTonalButton({
                stopping = true
                Store.scope.launch(Dispatchers.Main) {
                    try {
                        val minutes = Duration.between(e.timestamp, Instant.now()).toMinutes()
                        if (minutes < 5 && e.source?.kind == "started") {
                            Store.deleteEvent(e.id)
                            Store.toast("Removed, as it was under 5 minutes.")
                        } else {
                            Store.updateEvent(e.id, EventBody(minutes = maxOf(1, minutes).toDouble()))
                        }
                    } catch (x: IOException) {
                        Store.toast("Couldn't stop it: ${x.message}")
                    } finally {
                        stopping = false
                    }
                }
            }, enabled = !stopping) { Text("Stop") }
        }
        ExerciseCheckCard(data, settings, e.exerciseActivity, e.minutes ?: 0.0, e.intensity ?: "moderate", e.timestamp, e.id)
    }
}
