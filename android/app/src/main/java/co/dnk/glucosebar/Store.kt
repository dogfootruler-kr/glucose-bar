package co.dnk.glucosebar

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.widget.Toast
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** Everything fetched from the server, and what's worked out from it. */
data class Data(
    val state: ServerState? = null,
    val stats: StatsResponse? = null,
    val meals: List<Meal> = emptyList(),
    /** Meals, insulin and exercise from the last 30 days (and exercise planned ahead), oldest first. */
    val entries: List<GlucoseEvent> = emptyList(),
    val sessions: List<Exercise> = emptyList(),
    val summary: Summary? = null,
    val aiAvailable: Boolean = false,
    val fetchError: String? = null,
    val lastSuccess: Instant = Instant.now(),
    val launched: Instant = Instant.now(),
    /** Still what was saved by the last run of the app, until the server answers. Alerts ignore it. */
    val restored: Boolean = false,
) {
    val reading get() = state?.reading
    val events get() = state?.events ?: emptyList()

    /** When data stopped arriving: the last reading, or the last successful server contact if earlier. */
    val staleSince: Instant
        get() {
            val last = reading?.timestamp ?: launched
            return if (fetchError == null) last else minOf(last, lastSuccess)
        }

    fun isStale(settings: Settings, now: Instant = Instant.now()) =
        Duration.between(staleSince, now) > Duration.ofMinutes(settings.staleMinutes.toLong())

    fun range(settings: Settings): Range {
        val r = reading ?: return Range.None
        if (isStale(settings)) return Range.None
        return Range.of(r.mgdl, settings)
    }

    fun title(settings: Settings): String {
        val r = reading ?: return "– –"
        var t = "${settings.format(r.mgdl)} ${r.arrow}"
        if (settings.showDelta && r.delta != null) t += " ${formatDelta(r.delta, settings.useMmol)}"
        return t + if (isStale(settings)) " ⚠︎" else ""
    }

    /** Set while low alerts come earlier after exercise. */
    val postExercise get() = state?.postExercise?.takeIf { it.until > Instant.now() }

    /** The forecast, unless it's from a reading too old to go by. */
    fun forecast(settings: Settings, now: Instant = Instant.now()) = state?.forecast?.takeIf { !isStale(settings, now) }

    /** When and where the forecast crosses the low alert (raised after exercise), within 30 minutes. */
    fun headingLow(settings: Settings) = forecast(settings)?.crossingBelow(settings.alertLow + (postExercise?.raise ?: 0))

    /** Where glucose is heading in 30 minutes, when it's clearly moving. */
    fun in30(settings: Settings): Int? = forecast(settings)?.takeIf { abs(it.slope) >= 1 }?.in30

    fun sensorEnds(settings: Settings): Instant? = state?.sensor?.activated?.plus(Duration.ofDays(settings.sensorDays.toLong()))

    fun history(lastHours: Double): List<Point> {
        val since = Instant.now().minusSeconds((lastHours * 3600).toLong())
        return state?.history.orEmpty().filter { it.timestamp >= since }
    }

    private fun startOfToday() = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant()

    fun insulinToday(): Pair<Double, Double> {
        val start = startOfToday()
        val today = entries.filter { it.isInsulin && it.timestamp >= start }
        return today.filter { it.isRapid }.sumOf { it.units ?: 0.0 } to today.filter { it.isLong }.sumOf { it.units ?: 0.0 }
    }

    fun foodToday(): FoodTotal {
        val start = startOfToday()
        return FoodTotal.of(entries.filter { it.timestamp >= start && it.timestamp < start.plus(Duration.ofDays(1)) })
    }

    /** Minutes of exercise done today, and the next planned session. */
    fun exerciseToday(): Pair<Double, GlucoseEvent?> {
        val start = startOfToday()
        val done = entries.filter { it.isExercise && !it.isPlanned && it.timestamp >= start }.sumOf { it.minutes ?: 0.0 }
        return done to entries.firstOrNull { it.isPlanned }
    }

    /** The exercise closest to `time` that ended up to 3 hours before it or starts up to 2 hours after it. */
    fun exerciseNear(time: Instant): GlucoseEvent? {
        fun gap(e: GlucoseEvent) = maxOf(0L, Duration.between(time, e.timestamp).seconds, Duration.between(e.end, time).seconds)
        return entries.filter { it.isExercise && gap(it) <= (if (it.end < time) 3 else 2) * 3600 }.minByOrNull { gap(it) }
    }

    /** Meals from the last 30 days to log again, newest first, one per description. */
    val previousMeals: List<GlucoseEvent> by lazy {
        val seen = mutableSetOf<String>()
        entries.reversed().filter { e ->
            val note = e.note?.trim().orEmpty()
            e.isMeal && note.isNotEmpty() && seen.add(note.lowercase())
        }
    }

    /** The doses of one type logged lately, newest first, to log again with a tap. */
    fun recentUnits(insulinType: String): List<Double> = entries.asReversed().asSequence()
        .filter { it.isInsulin && it.isLong == (insulinType == "long") }.mapNotNull { it.units }.filter { it > 0 }
        .take(20).distinct().take(4).toList()

    /** Sessions done lately, newest first and one of each kind, to log again with a tap. */
    fun recentSessions(): List<GlucoseEvent> = entries.asReversed().asSequence()
        .filter { it.isExercise && !it.isPlanned && (it.minutes ?: 0.0) >= 5 }.take(30)
        .map { it.copy(minutes = Math.round(it.minutes!! / 5) * 5.0) }  // an imported 43 min is the usual 45
        .distinctBy { Triple(it.exerciseActivity, it.minutes, it.intensity) }.take(4).toList()

    /** With an entry added, or replaced if it's there already, before the server's next answer includes it. */
    fun with(entry: GlucoseEvent): Data {
        fun List<GlucoseEvent>.put() = (filter { it.id != entry.id } + entry).sortedBy { it.timestamp }
        return copy(entries = entries.put(), state = state?.copy(events = state.events.put()))
    }

    fun without(id: Int) = copy(entries = entries.filter { it.id != id }, state = state?.copy(events = state.events.filter { it.id != id }))

    private val entriesById by lazy { entries.associateBy { it.id } }
    private val mealsById by lazy { meals.associateBy { it.id } }
    private val sessionsById by lazy { sessions.associateBy { it.id } }

    fun entry(id: Int) = entriesById[id]
    fun meal(id: Int) = mealsById[id]
    fun exerciseImpact(id: Int) = sessionsById[id]?.impact
}

enum class Range {
    None, Low, InRange, High;

    companion object {
        fun of(mgdl: Int, settings: Settings) = when {
            mgdl < settings.targetLow -> Low
            mgdl > settings.targetHigh -> High
            else -> InRange
        }
    }
}

class ServerError(message: String) : IOException(message)

/** The app's one copy of the server data and settings, shared by the screens, the service, the widget and alerts. */
object Store {
    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences

    private val _data = MutableStateFlow(Data())
    val data: StateFlow<Data> = _data
    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings
    private val _generatingSummary = MutableStateFlow(false)
    val generatingSummary: StateFlow<Boolean> = _generatingSummary

    /** True while a screen is showing, so refreshes also fetch what the screens need. */
    @Volatile var uiVisible = false
    private var lastSummaryFetch = Instant.EPOCH
    private val refreshing = Mutex()
    /** Decoded photos, by path and whether it's the small one for lists; limited by memory, not by how many. */
    private val photos = object : LruCache<Pair<String, Boolean>, ImageBitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: Pair<String, Boolean>, value: ImageBitmap) = value.width * value.height * 4
    }

    val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    /** For work that should finish even if the screen that started it closes. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _settings.value = loadSettings()
        // Right away, so it's there by the time the first screen is.
        scope.launch { refreshing.withLock { if (data.value.state == null) restore() } }
    }

    // MARK: settings

    private fun loadSettings(): Settings {
        val d = Settings()
        fun int(key: String, default: Int) = prefs.getInt(key, default)
        fun bool(key: String, default: Boolean) = prefs.getBoolean(key, default)
        return Settings(
            serverURL = prefs.getString("serverURL", null)?.trim()?.takeIf { it.isNotEmpty() } ?: d.serverURL,
            useMmol = bool("useMmol", d.useMmol),
            targetLow = int("targetLow", d.targetLow),
            targetHigh = int("targetHigh", d.targetHigh),
            showDelta = bool("showDelta", d.showDelta),
            showSparkline = bool("showSparkline", d.showSparkline),
            sparklineHours = int("sparklineHours", d.sparklineHours),
            chartHours = int("chartHours", d.chartHours),
            alertsEnabled = bool("alertsEnabled", d.alertsEnabled),
            alertLow = int("alertLow", d.alertLow),
            alertHigh = int("alertHigh", d.alertHigh),
            alertFastDrop = bool("alertFastDrop", d.alertFastDrop),
            alertPredictedLow = bool("alertPredictedLow", d.alertPredictedLow),
            alertCorrection = bool("alertCorrection", d.alertCorrection),
            staleMinutes = int("staleMinutes", d.staleMinutes),
            sensorDays = int("sensorDays", d.sensorDays),
            doseTarget = int("doseTarget", d.doseTarget),
        )
    }

    fun updateSettings(change: (Settings) -> Settings) {
        val s = change(_settings.value)
        _settings.value = s
        prefs.edit()
            .putString("serverURL", s.serverURL)
            .putBoolean("useMmol", s.useMmol)
            .putInt("targetLow", s.targetLow)
            .putInt("targetHigh", s.targetHigh)
            .putBoolean("showDelta", s.showDelta)
            .putBoolean("showSparkline", s.showSparkline)
            .putInt("sparklineHours", s.sparklineHours)
            .putInt("chartHours", s.chartHours)
            .putBoolean("alertsEnabled", s.alertsEnabled)
            .putInt("alertLow", s.alertLow)
            .putInt("alertHigh", s.alertHigh)
            .putBoolean("alertFastDrop", s.alertFastDrop)
            .putBoolean("alertPredictedLow", s.alertPredictedLow)
            .putBoolean("alertCorrection", s.alertCorrection)
            .putInt("staleMinutes", s.staleMinutes)
            .putInt("sensorDays", s.sensorDays)
            .putInt("doseTarget", s.doseTarget)
            .apply()
        scope.launch { GlucoseService.update(app) }
    }

    fun pref(key: String): Long = prefs.getLong(key, 0)
    fun setPref(key: String, value: Long) {
        if (pref(key) != value) prefs.edit().putLong(key, value).apply()
    }

    // MARK: refresh

    /**
     * Fetches the latest reading, and with `full` (a screen is showing) the stats, meals, journal and exercise too.
     * Then posts any alerts and updates the notification and widget. With `polling` (the service's own tick), data a
     * screen fetched a moment ago isn't fetched again.
     */
    suspend fun refresh(full: Boolean = uiVisible, polling: Boolean = false) = withContext(Dispatchers.Default) {  // off the main thread
        refreshing.withLock {
            val d = data.value
            if (d.state == null) restore()
            if (polling && uiVisible && d.state != null && !d.restored && d.fetchError == null &&
                Duration.between(d.lastSuccess, Instant.now()).seconds in 0..20) return@withLock
            val s = settings.value
            try {
                coroutineScope {
                    val state = async { getIfChanged<ServerState>(glucosePath(s, full)) }
                    if (full) {
                        val stats = async { getIfChanged<StatsResponse>(statsPath(s)) }
                        val meals = async { getIfChanged<List<Meal>>(mealsPath(s)) }
                        val entries = async { getIfChanged<List<GlucoseEvent>>(ENTRIES_PATH) }
                        val sessions = async { runCatching { getIfChanged<List<Exercise>>(sessionsPath(s)) }.getOrDefault(emptyList()) }
                        show(state.await())  // the reading as soon as it's here
                        val all = Data(stats = stats.await(), meals = meals.await(), entries = entries.await(), sessions = sessions.await())
                        _data.update { it.copy(stats = all.stats, meals = all.meals, entries = all.entries, sessions = all.sessions) }
                    } else {
                        show(state.await())
                    }
                }
                if (Duration.between(lastSummaryFetch, Instant.now()) > Duration.ofMinutes(10)) refreshSummary()
                _data.update { it.copy(fetchError = null, lastSuccess = Instant.now()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _data.update { it.copy(fetchError = "Server unreachable") }
            }
        }
        Alerts.evaluate(app, data.value, settings.value)
        GlucoseService.update(app)
        Widget.update(app)
    }

    private fun show(state: ServerState) =
        _data.update { it.copy(state = state, aiAvailable = state.aiAvailable, restored = false) }

    // The widget shows up to 6 hours.
    private fun glucosePath(s: Settings, full: Boolean) =
        "/glucose?hours=${if (full) maxOf(s.chartHours, 6) else 6}&high=${s.targetHigh}&low=${s.targetLow}&target=${s.doseTarget}"
    private fun statsPath(s: Settings) = "/stats?low=${s.targetLow}&high=${s.targetHigh}"
    private fun mealsPath(s: Settings) = "/meals?days=30&low=${s.targetLow}&high=${s.targetHigh}"
    private const val ENTRIES_PATH = "/events?hours=720"
    private fun sessionsPath(s: Settings) = "/exercise?days=30&low=${s.targetLow}"

    /** Shows what the last run of the app saved while the server is asked, which also lets it answer "not changed". */
    private fun restore() {
        val s = settings.value
        val state = saved<ServerState>(glucosePath(s, true)) ?: saved<ServerState>(glucosePath(s, false)) ?: return
        // The reading first: the lists take longer to read.
        _data.update { if (it.state != null) it else it.copy(state = state, aiAvailable = state.aiAvailable, restored = true) }
        val old = Data(
            stats = saved<StatsResponse>(statsPath(s)),
            meals = saved<List<Meal>>(mealsPath(s)).orEmpty(),
            entries = saved<List<GlucoseEvent>>(ENTRIES_PATH).orEmpty(),
            sessions = saved<List<Exercise>>(sessionsPath(s)).orEmpty(),
        )
        _data.update {
            if (!it.restored) it else it.copy(stats = old.stats, meals = old.meals, entries = old.entries, sessions = old.sessions)
        }
    }

    suspend fun refreshSummary() {
        val r = runCatching { get<SummaryResponse>("/summary") }.getOrNull() ?: return
        lastSummaryFetch = Instant.now()
        val seen = pref("lastSummarySeen")
        val s = r.summary
        if (s != null && s.id.toLong() != seen) {
            if (seen != 0L) Alerts.summaryReady(app)
            setPref("lastSummarySeen", s.id.toLong())
        }
        _data.update { it.copy(summary = s, aiAvailable = r.aiAvailable) }
    }

    suspend fun generateSummary(): String? {
        _generatingSummary.value = true
        try {
            val s = settings.value
            val summary: Summary = send("POST", "/summary/generate?low=${s.targetLow}&high=${s.targetHigh}", "{}")
            setPref("lastSummarySeen", summary.id.toLong())
            _data.update { it.copy(summary = summary) }
            return null
        } catch (e: IOException) {
            return e.message
        } finally {
            _generatingSummary.value = false
        }
    }

    // MARK: entries

    suspend fun addEvent(event: EventBody) {
        val added: GlucoseEvent = send("POST", "/events", json.encodeToString(EventBody.serializer(), event))
        _data.update { it.with(added) }
        scope.launch { refresh(full = true) }
    }

    suspend fun updateEvent(id: Int, change: EventBody) {
        val body = JsonObject(json.encodeToJsonElement(change).jsonObject + change.cleared.associateWith { JsonNull })
        val changed: GlucoseEvent = send("PATCH", "/events/$id", body.toString())
        if (change.photo != null || change.removePhoto == true) {
            // A new photo has the same path as the one it replaces.
            for (small in listOf(true, false)) photos.remove("/photos/$id" to small)
        }
        _data.update { it.with(changed) }
        scope.launch { refresh(full = true) }
    }

    /** Deletes in the background, so it finishes after the screen closes; if it fails, the entry comes back with a message. */
    fun deleteEvent(id: Int) = scope.launch {
        val entry = data.value.entry(id)
        _data.update { it.without(id) }
        try {
            request("DELETE", "/events/$id")
            refresh(full = true)
        } catch (e: IOException) {
            entry?.let { old -> _data.update { it.with(old) } }
            toast("Couldn't delete the entry: ${e.message}")
        }
    }

    /** A message that shows whichever screen is open. */
    suspend fun toast(text: String) = withContext(Dispatchers.Main) { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }

    suspend fun profile(): ProfileResponse = get("/profile")

    suspend fun saveProfile(profile: Profile): ProfileResponse {
        val saved: ProfileResponse = send("POST", "/profile", json.encodeToString(Profile.serializer(), profile))
        _data.update { it.copy(state = it.state?.copy(foodGoal = saved.goal)) }
        return saved
    }

    suspend fun doseSuggestion(carbs: Double): DoseSuggestion {
        val s = settings.value
        return get("/dose?carbs=$carbs&target=${s.doseTarget}&low=${s.targetLow}")
    }

    /** The dose suggestion adjusted by the AI for how the same food went before; slow, so asked after doseSuggestion. */
    suspend fun doseFromHistory(carbs: Double, note: String?, description: String?): DoseSuggestion {
        val s = settings.value
        val body = DoseHistoryRequest(carbs, note, description, s.doseTarget, s.targetLow, s.targetHigh)
        return send("POST", "/dose/history", json.encodeToString(DoseHistoryRequest.serializer(), body))
    }

    /** Where glucose is heading during a session starting at `start` (null: now). `id` is its entry, if it's in the log. */
    suspend fun exerciseCheck(activity: Activity, minutes: Double, intensity: String, start: Instant?, id: Int?): ExerciseCheck =
        get("/exercise/check?activity=${activity.raw}&minutes=$minutes&intensity=$intensity&low=${settings.value.targetLow}" +
            (start?.let { "&start=${it.truncatedTo(ChronoUnit.SECONDS)}" } ?: "") + (id?.let { "&id=$it" } ?: ""))

    /** Sends workouts other apps recorded; the server adds the ones it doesn't have yet. */
    suspend fun importExercise(sessions: List<ImportedSession>): ImportResult {
        val result: ImportResult = send("POST", "/exercise/import", json.encodeToString(ImportRequest.serializer(), ImportRequest(sessions)))
        if (result.added + result.updated > 0) scope.launch { refresh(full = true) }
        return result
    }

    /** Null when the server can't be reached. */
    suspend fun readings(start: Instant, end: Instant): List<Point>? =
        try { get<List<Point>>("/readings?start=${start.epochSecond}&end=${end.epochSecond}") } catch (e: IOException) { null }

    suspend fun estimateMeal(photoJPEG: String?, text: String?): MealEstimate =
        send("POST", "/meals/estimate", json.encodeToString(EstimateRequest.serializer(), EstimateRequest(photoJPEG, "image/jpeg", text)))

    /** A photo saved with an entry (its server path), cached. `small` is for the lists' icons. */
    suspend fun photo(path: String, small: Boolean): ImageBitmap? {
        photos.get(path to small)?.let { return it }
        val bytes = photoData(path) ?: return null
        return withContext(Dispatchers.Default) {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(size.outWidth, size.outHeight, if (small) SMALL_PHOTO else LARGE_PHOTO)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()?.also { photos.put(path to small, it) }
        }
    }

    /** The photo if it's already loaded, or else the other size of it to show meanwhile. */
    fun cachedPhoto(path: String, small: Boolean): ImageBitmap? = photos.get(path to small) ?: photos.get(path to !small)

    /** The photo's JPEG: kept on disk, so it's only downloaded again if it changed, and still there without a connection. */
    suspend fun photoData(path: String): ByteArray? = withContext(photoLoading) {
        val file = File(photoDir, Integer.toHexString(url(path).hashCode()))
        val old = SavedAnswer.read(file)?.takeIf { it.url == url(path) }
        try {
            var etag: String? = null
            val bytes = fetch("GET", path, etag = old?.etag) { etag = it } ?: return@withContext old?.body
            etag?.let {
                SavedAnswer(url(path), it, bytes).write(file)
                trimPhotos()
            }
            bytes
        } catch (e: ServerError) {
            null  // it's gone
        } catch (e: IOException) {
            old?.body
        }
    }

    /** A few at a time, so scrolling past many photos doesn't hold up the readings; those scrolled past are skipped. */
    private val photoLoading = Dispatchers.IO.limitedParallelism(4)
    private val photoDir by lazy { File(app.cacheDir, "photo-cache").apply { mkdirs() } }

    private fun trimPhotos() {
        val files = photoDir.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var total = 0L
        for (f in files) {
            total += f.length()
            if (total > MAX_PHOTO_CACHE) f.delete()
        }
    }

    suspend fun exportCSV(dest: Uri): String? = runCatching {
        withContext(Dispatchers.IO) {
            val csv = connection("GET", "/export.csv", 60_000).inputStream.use { it.readBytes() }
            app.contentResolver.openOutputStream(dest)?.use { it.write(csv) } ?: throw IOException("Can't write the file")
        }
    }.exceptionOrNull()?.let { "Export failed: ${it.message}" }

    fun url(path: String) = settings.value.serverURL.trimEnd('/') + path

    // MARK: HTTP

    private const val SMALL_PHOTO = 160
    private const val LARGE_PHOTO = 900
    private const val MAX_PHOTO_CACHE = 60_000_000L

    /** An answer the server can say hasn't changed, so it isn't sent or parsed again. */
    private class Answer(val url: String, val etag: String, val value: Any)
    private val answers = ConcurrentHashMap<String, Answer>()

    private val answerDir by lazy { File(app.cacheDir, "answers").apply { mkdirs() } }
    private fun answerFile(slot: String) = File(answerDir, slot.trim('/'))

    /** The answer to this path saved by the last run of the app, if it was from this server with these settings. */
    private inline fun <reified T : Any> saved(path: String): T? = runCatching {
        val slot = path.substringBefore('?')
        val old = SavedAnswer.read(answerFile(slot))?.takeIf { it.url == url(path) } ?: return null
        json.decodeFromString<T>(old.body.decodeToString()).also { answers[slot] = Answer(old.url, old.etag, it) }
    }.getOrNull()

    private suspend inline fun <reified T> get(path: String): T = json.decodeFromString(request("GET", path))

    /** Like get, reusing the last answer when the server says it's the same (servers from v1.6). */
    private suspend inline fun <reified T : Any> getIfChanged(path: String): T {
        val slot = path.substringBefore('?')
        val last = answers[slot]?.takeIf { it.url == url(path) }
        var etag: String? = null
        val url = url(path)
        val body = fetch("GET", path, etag = last?.etag) { etag = it } ?: return last!!.value as T
        val value: T = json.decodeFromString(body.decodeToString())
        etag?.let {
            answers[slot] = Answer(url, it, value)
            // Written less often in the background, where a new reading comes every minute.
            val file = answerFile(slot)
            if (uiVisible || System.currentTimeMillis() - file.lastModified() > 5 * 60_000) SavedAnswer(url, it, body).write(file)
        } ?: answers.remove(slot)
        return value
    }

    private suspend inline fun <reified T> send(method: String, path: String, body: String): T =
        json.decodeFromString(request(method, path, body, timeout = 180_000))

    private fun connection(method: String, path: String, timeout: Int) =
        (URL(url(path)).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = timeout
        }

    /** Sends a request; the server's `{"error": ...}` replies (and other failures) become a ServerError. */
    private suspend fun request(method: String, path: String, body: String? = null, timeout: Int = 20_000): String =
        fetch(method, path, body, timeout)!!.decodeToString()

    /** request, or null when the answer is still the one tagged `etag`. The answer's own tag goes to onEtag. */
    private suspend fun fetch(
        method: String, path: String, body: String? = null, timeout: Int = 20_000, etag: String? = null, onEtag: (String?) -> Unit = {},
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            val c = connection(method, path, timeout)
            // Reading each answer to its end leaves the connection open for the next request.
            var done = false
            try {
                if (etag != null) c.setRequestProperty("if-none-match", etag)
                if (body != null) {
                    val bytes = body.toByteArray()
                    c.doOutput = true
                    c.setRequestProperty("content-type", "application/json")
                    // Sent once only: otherwise a connection lost midway is retried, which could log a dose twice.
                    c.setFixedLengthStreamingMode(bytes.size)
                    c.outputStream.use { it.write(bytes) }
                }
                val code = c.responseCode
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED && etag != null) {
                    c.inputStream.close()
                    done = true
                    return@withContext null
                }
                if (code >= 400) {
                    val text = c.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                    done = true
                    val message = runCatching { json.decodeFromString(ErrorBody.serializer(), text).error }.getOrNull()
                    throw ServerError(message ?: "Server error $code")
                }
                onEtag(c.getHeaderField("etag"))
                c.inputStream.use { it.readBytes() }.also { done = true }
            } finally {
                if (!done) c.disconnect()
            }
        }
}

/** An answer kept in a file: its address and tag on a line each, then the body. Files go in the cache folder, which isn't backed up. */
class SavedAnswer(val url: String, val etag: String, val body: ByteArray) {
    /** Written next to it and then moved over, so it's never half there. */
    fun write(file: File) {
        runCatching {
            val new = File.createTempFile(file.name, ".new", file.parentFile)
            new.outputStream().use { it.write("$url\n$etag\n".toByteArray()); it.write(body) }
            if (!new.renameTo(file)) new.delete()
        }
    }

    companion object {
        fun read(file: File): SavedAnswer? = runCatching {
            val bytes = file.readBytes()
            val first = bytes.indexOf('\n'.code.toByte())
            var second = first + 1
            while (bytes[second] != '\n'.code.toByte()) second++
            SavedAnswer(bytes.decodeToString(0, first), bytes.decodeToString(first + 1, second), bytes.copyOfRange(second + 1, bytes.size))
        }.getOrNull()
    }
}

/** How much to shrink a photo while decoding (a power of two) so its shorter side is still at least `target` pixels. */
fun sampleSize(width: Int, height: Int, target: Int): Int {
    var sample = 1
    while (minOf(width, height) / (sample * 2) >= target) sample *= 2
    return sample
}
