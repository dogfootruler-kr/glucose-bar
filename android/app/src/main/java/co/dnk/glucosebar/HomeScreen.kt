package co.dnk.glucosebar

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Vaccines
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The main screen, laid out like the Mac menu bar popup: reading, chart, stats, recent entries, then menu rows. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(nav: Nav) {
    val data by Store.data.collectAsState()
    val settings by Store.settings.collectAsState()
    ReportDrawnWhen { data.reading != null }  // startup is over once the reading shows
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val now = currentTime()
    fun refresh() {
        if (refreshing) return
        refreshing = true
        scope.launch { try { Store.refresh(full = true) } finally { refreshing = false } }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("GlucoseBar") },
                actions = {
                    IconButton({ nav.open(Screen.Journal) }) { Icon(Icons.AutoMirrored.Filled.List, "Journal") }
                    IconButton({ nav.open(Screen.Settings) }) { Icon(Icons.Filled.Settings, "Settings") }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton({ nav.open(Screen.Entry()) }) { Icon(Icons.Filled.Add, "Log a meal, insulin or exercise") }
        },
    ) { padding ->
        PullToRefreshBox(refreshing, ::refresh, Modifier.fillMaxSize().padding(padding)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Problem(data, refreshing, ::refresh, nav)
                Current(data, settings, now)
                InProgress(data, settings, now)
                Chart(data, settings, now)
                StatTiles(data, settings)
                val food = remember(data.entries, now) { data.foodToday() }
                if (food.meals > 0 || data.state?.foodGoal != null) FoodToday(food, data.state?.foodGoal) { nav.open(Screen.Settings) }
                InfoRows(data, settings, now)
                Recent(data, settings, nav)
                HorizontalDivider()
                Menu(data, nav, now)
                Spacer(Modifier.height(72.dp))
            }
        }
    }
}

/** The time, updated twice a minute while the screen shows, so ages and countdowns are right even when no new data comes. */
@Composable
private fun currentTime(): Instant {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(Instant.now(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = Instant.now()
                delay(30_000)
            }
        }
    }.value
}

/** Why there's no new data, above the reading so it isn't missed, with what to do about it. */
@Composable
private fun Problem(data: Data, refreshing: Boolean, retry: () -> Unit, nav: Nav) {
    val message = data.fetchError ?: data.state?.error ?: return
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(scheme.errorContainer, RoundedCornerShape(12.dp)).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Warning, null, Modifier.size(18.dp), tint = scheme.onErrorContainer)
        Spacer(Modifier.width(10.dp))
        Text(message, Modifier.weight(1f).padding(vertical = 14.dp), color = scheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
        if (data.fetchError != null && data.reading == null) {
            TextButton({ nav.open(Screen.Settings) }) { Text("Settings", color = scheme.onErrorContainer) }
        }
        TextButton(retry, enabled = !refreshing) { Text("Retry", color = scheme.onErrorContainer) }
    }
}

@Composable
private fun Current(data: Data, settings: Settings, now: Instant) {
    val r = data.reading
    if (r == null) {
        Text(if (data.fetchError == null && data.state == null) "Loading…" else "No reading yet", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 8.dp))
        return
    }
    val color = Palette.of(data.range(settings))
    Column {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(settings.format(r.mgdl), color = color, fontSize = 64.sp, fontWeight = FontWeight.SemiBold, lineHeight = 64.sp)
            Spacer(Modifier.width(8.dp))
            Text(r.arrow, color = color, fontSize = 40.sp, modifier = Modifier.padding(bottom = 6.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.padding(bottom = 10.dp)) {
                r.delta?.let { Text(formatDelta(it, settings.useMmol), color = color, style = MaterialTheme.typography.bodyMedium) }
                Text(settings.unit, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
        Text(
            "Measured ${ago(r.timestamp, now)}" + if (data.isStale(settings)) " ⚠︎" else "",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val hit = data.headingLow(settings)
        val in30 = data.in30(settings)
        if (hit != null) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                    Icon(Icons.Filled.Warning, null, Modifier.size(16.dp), tint = Palette.low)
                    Spacer(Modifier.width(4.dp))
                    Text("Heading low: ${settings.format(hit.second)} around ${formatTime(hit.first)}",
                        color = Palette.low, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                }
        } else if (in30 != null) {
            Text("About ${settings.format(in30)} in 30 min if the trend continues",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp))
        }
    }
}

/** History, 30-minute forecast, meal/insulin/exercise markers (and exercise planned soon). */
@Composable
private fun Chart(data: Data, settings: Settings, now: Instant) {
    val scope = rememberCoroutineScope()
    val hours = settings.chartHours
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val options = listOf(3, 6, 12, 24)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { i, h ->
                SegmentedButton(
                    selected = hours == h,
                    onClick = {
                        Store.updateSettings { it.copy(chartHours = h) }
                        scope.launch { Store.refresh(full = true) }
                    },
                    shape = SegmentedButtonDefaults.itemShape(i, options.size),
                    icon = {},
                ) { Text("${h}h") }
            }
        }
        // Worked out again only for new data or as time passes, so the chart isn't redrawn for anything else.
        val w = remember(data.state, data.fetchError, settings, now) { ChartWindow.of(data, settings, now) }
        GlucoseChart(w.points, w.start, w.end, settings, Modifier.semantics { contentDescription = w.description },
            forecast = w.forecast, events = w.events)
        val first = w.points.firstOrNull()
        if (hours > 12 && first != null && first.timestamp > w.start.plusSeconds(1800)) {
            Text("History builds up from the first time the server ran.",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** What the home chart shows: the last hours, the forecast, and entries including exercise planned soon. */
private class ChartWindow(
    val points: List<Point>, val start: Instant, val end: Instant, val forecast: List<Point>, val events: List<GlucoseEvent>, val description: String,
) {
    companion object {
        fun of(data: Data, settings: Settings, now: Instant): ChartWindow {
            val hours = settings.chartHours
            val start = now.minusSeconds(hours * 3600L)
            val points = data.history(hours.toDouble())
            val forecast = data.forecast(settings)?.points.orEmpty()
            val events = data.events.filter { it.end >= start }
            val planned = events.filter { it.isPlanned && it.timestamp <= now.plusSeconds(minOf(hours * 900L, 3 * 3600L)) }
            val end = maxOf(now, forecast.lastOrNull()?.timestamp ?: now, (planned.maxOfOrNull { it.timestamp } ?: Instant.EPOCH).plusSeconds(600))
            val description = "Glucose over the last $hours hours" + if (points.isEmpty()) ": no readings" else
                ": lowest ${settings.format(points.minOf { it.mgdl })}, highest ${settings.format(points.maxOf { it.mgdl })} ${settings.unit}"
            return ChartWindow(points, start, end, forecast, events.filter { it.timestamp <= end }, description)
        }
    }
}

@Composable
private fun StatTiles(data: Data, settings: Settings) {
    val today = data.stats?.today
    val week = data.stats?.week
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatTile("In range", today?.let { "${it.inRange}%" }, week?.let { "${it.inRange}%" }, Modifier.weight(1f))
        StatTile("Average", today?.let { settings.format(it.average) }, week?.let { settings.format(it.average) }, Modifier.weight(1f))
        StatTile("A1c est.", today?.let { "%.1f%%".format(it.gmi) }, week?.let { "%.1f%%".format(it.gmi) }, Modifier.weight(1f))
    }
}

@Composable
private fun StatTile(title: String, today: String?, week: String?, modifier: Modifier) {
    Column(
        modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(today ?: "–", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text("7 days ${week ?: "–"}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun InfoRows(data: Data, settings: Settings, now: Instant) {
    val (rapid, long) = remember(data.entries, now) { data.insulinToday() }
    val (exercised, next) = remember(data.entries, now) { data.exerciseToday() }
    val post = data.postExercise
    val sensorEnds = data.sensorEnds(settings)
    val dayTime = DateTimeFormatter.ofPattern("EEE HH:mm").withZone(ZoneId.systemDefault())
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (rapid + long > 0) InfoRow(Icons.Filled.Vaccines, "Insulin today", "${formatUnits(rapid)} u rapid · ${formatUnits(long)} u long")
        if (exercised > 0) InfoRow(Icons.AutoMirrored.Filled.DirectionsRun, "Exercise today", formatMinutes(exercised))
        next?.let {
            InfoRow(Icons.Filled.CalendarMonth, "Planned ${it.exerciseActivity.label.lowercase()}",
                "${formatTime(it.timestamp)} · ${formatMinutes(it.minutes ?: 0.0)}")
        }
        post?.let { InfoRow(Icons.Filled.NotificationsActive, "Low alerts come earlier", "until ${formatTime(it.until)}") }
        sensorEnds?.let { ends ->
            val left = Duration.between(now, ends)
            val text = if (left.isNegative) "Sensor expired" else "Sensor ends in " +
                (if (left.toDays() > 0) "${left.toDays()}d " else "") + "${left.toHoursPart()}h"
            InfoRow(Icons.Filled.Sensors, text, dayTime.format(ends),
                color = if (left < Duration.ofDays(1)) Palette.high else MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun InfoRow(icon: ImageVector, text: String, value: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Text(text, color = color, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Recent(data: Data, settings: Settings, nav: Nav) {
    val recent = data.entries.filter { (it.isMeal || it.isExercise) && !it.isPlanned }.takeLast(3).reversed()
    if (recent.isEmpty()) return
    Column {
        Text("Recent", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        recent.forEach { entry ->
            EntryRow(data, settings, entry, compact = true, modifier = Modifier.clickable { nav.open(Screen.Detail(entry.id)) }.padding(vertical = 4.dp))
        }
    }
}

@Composable
private fun Menu(data: Data, nav: Nav, now: Instant) {
    val context = LocalContext.current
    val snoozes by Alerts.snoozeChanges.collectAsState()
    val snoozedUntil = remember(now, snoozes) { Alerts.snoozedUntil }
    Column {
        MenuRow(Icons.AutoMirrored.Filled.List, "Journal") { nav.open(Screen.Journal) }
        if (data.summary != null || data.aiAvailable) {
            MenuRow(Icons.Filled.AutoAwesome, "Weekly summary",
                data.summary?.let { DateTimeFormatter.ofPattern("EEEE").withZone(ZoneId.systemDefault()).format(it.created) }) {
                nav.open(Screen.Summary)
            }
        }
        if (snoozedUntil != null) {
            MenuRow(Icons.Filled.Notifications, "Resume alerts", "Off until ${formatTime(snoozedUntil)}") { Alerts.cancelSnooze(context) }
        } else {
            MenuRow(Icons.Filled.NotificationsOff, "Snooze alerts for 30 minutes") { Alerts.snooze(context) }
        }
        MenuRow(Icons.Filled.Language, "Open web page") {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Store.url("/"))))
        }
    }
}

@Composable
private fun MenuRow(icon: ImageVector, title: String, detail: String? = null, action: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        leadingContent = { Icon(icon, null) },
        trailingContent = detail?.let { { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = action),
    )
}
