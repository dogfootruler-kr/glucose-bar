package co.dnk.glucosebar

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The screens, in a simple back stack. */
@Serializable
sealed interface Screen {
    @Serializable data object Home : Screen
    /** An existing entry, a new one, or a new one for a workout from `start` (epoch seconds). */
    @Serializable data class Entry(val id: Int? = null, val start: Long? = null, val minutes: Int? = null) : Screen
    @Serializable data object Journal : Screen
    @Serializable data class Detail(val id: Int) : Screen
    @Serializable data object Summary : Screen
    @Serializable data object Settings : Screen
}

/** A screen in the back stack; the key tells two of the same screen apart, and names what the screen remembers. */
@Serializable
data class Page(val key: Int, val screen: Screen)

class MainActivity : ComponentActivity() {
    private val stack = mutableStateListOf(Page(0, Screen.Home))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Android may close the app in the background (while taking a meal photo, say): come back to the same screen.
        val saved = savedInstanceState?.getString(STACK)?.let { runCatching { Json.decodeFromString<List<Page>>(it) }.getOrNull() }
        if (!saved.isNullOrEmpty()) {
            stack.clear()
            stack.addAll(saved)
        }
        if (savedInstanceState == null) open(intent)
        setContent {
            GlucoseTheme {
                BackHandler(stack.size > 1) { back() }
                val nav = remember { Nav(::push, ::back) }
                // Keeps what the screens below remember (scroll position, filters) for when you come back to them.
                val holder = rememberSaveableStateHolder()
                val page = stack.last()
                holder.SaveableStateProvider(page.key) {
                    when (val screen = page.screen) {
                        Screen.Home -> HomeScreen(nav)
                        is Screen.Entry -> EntryEditor(nav, screen)
                        Screen.Journal -> JournalView(nav)
                        is Screen.Detail -> EntryDetailScreen(nav, screen.id)
                        Screen.Summary -> SummaryView(nav)
                        Screen.Settings -> SettingsView(nav)
                    }
                }
                val keys = stack.map { it.key }
                val known = remember { mutableSetOf<Int>() }
                LaunchedEffect(keys) {
                    (known - keys.toSet()).forEach { holder.removeState(it) }
                    known.clear()
                    known.addAll(keys)
                }
                FirstRun()
            }
        }
        GlucoseService.start(this)
        // Poll every 30 seconds while a screen is showing, with the stats and journal as well.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Store.uiVisible = true
                try {
                    while (true) {
                        Store.refresh(full = true)
                        launch { HealthImport.syncIfDue(applicationContext) }
                        delay(30_000)
                    }
                } finally {
                    Store.uiVisible = false
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STACK, Json.encodeToString(stack.toList()))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        open(intent)
    }

    private fun open(intent: Intent) {
        // Android's health permission page asks what the data is for; the settings say so.
        val asked = if (intent.action == Intent.ACTION_VIEW_PERMISSION_USAGE) "settings" else intent.getStringExtra(EXTRA_SCREEN)
        val screen = when (asked) {
            "log" -> Screen.Entry()
            "workout" -> Screen.Entry(start = intent.getLongExtra("start", 0), minutes = intent.getIntExtra("minutes", 0))
            "summary" -> Screen.Summary
            "settings" -> Screen.Settings
            else -> return
        }
        if (stack.last().screen == screen) return  // "Log" while an entry is being written keeps it
        val home = stack.first()
        stack.clear()
        stack.add(home)
        push(screen)
    }

    private fun push(screen: Screen) {
        if (stack.last().screen != screen) stack.add(Page(stack.maxOf { it.key } + 1 + pushes++, screen))  // a double tap opens it once
    }
    private var pushes = 0
    private fun back() { if (stack.size > 1) stack.removeAt(stack.lastIndex) else finish() }

    companion object {
        private const val EXTRA_SCREEN = "screen"
        private const val STACK = "stack"
        private val screens = listOf(null, "log", "summary", "settings")

        /** Opens the app, optionally on one screen ("log", "summary" or "settings"). */
        fun intent(context: Context, screen: String? = null): PendingIntent = PendingIntent.getActivity(
            context, screens.indexOf(screen),
            Intent(context, MainActivity::class.java).putExtra(EXTRA_SCREEN, screen).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** Opens a new entry filled in with a workout. */
        fun workoutIntent(context: Context, visit: GymVisit): PendingIntent = PendingIntent.getActivity(
            context, screens.size,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_SCREEN, "workout").putExtra("start", visit.start.epochSecond)
                .putExtra("minutes", visit.minutes).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

/** Moving between screens. */
class Nav(val open: (Screen) -> Unit, val back: () -> Unit)

/** Asks once for notifications and to keep polling in battery saving (Doze), so alerts come through with the screen off. */
@Composable
private fun FirstRun() {
    val context = LocalContext.current as ComponentActivity
    LaunchedEffect(Unit) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            context.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        } else if (Store.pref("askedBattery") == 0L &&
            !context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)) {
            Store.setPref("askedBattery", 1)
            requestBatteryExemption(context)
        }
    }
}

fun requestBatteryExemption(context: Context) {
    context.startActivity(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
}

/** Range and entry colours, matching the web page. */
object Palette {
    val low = Color(0xFFDC2626)
    val high = Color(0xFFEA580C)
    val ok = Color(0xFF16A34A)
    val meal = Color(0xFFEA580C)
    val insulin = Color(0xFF9333EA)
    val longInsulin = Color(0xFF4F46E5)
    val exercise = Color(0xFF0D9488)

    fun of(range: Range): Color = Color(rangeColor(range))
    fun of(mgdl: Int, settings: Settings): Color = of(Range.of(mgdl, settings))
}

@Composable
fun GlucoseTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context),
        content = content,
    )
}
