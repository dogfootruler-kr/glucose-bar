package co.dnk.glucosebar

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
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
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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

    /** When and where the forecast crosses the low alert (raised after exercise), within 30 minutes. */
    fun headingLow(settings: Settings) = state?.forecast?.crossingBelow(settings.alertLow + (postExercise?.raise ?: 0))

    /** Where glucose is heading in 30 minutes, when it's clearly moving. */
    val in30: Int? get() = state?.forecast?.takeIf { abs(it.slope) >= 1 }?.in30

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
        GlucoseService.update(app)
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
            if (polling && uiVisible && d.state != null && d.fetchError == null &&
                Duration.between(d.lastSuccess, Instant.now()).seconds in 0..20) return@withLock
            val s = settings.value
            try {
                // The widget shows up to 6 hours.
                val hours = if (full) maxOf(s.chartHours, 6) else 6
                val state: ServerState = get("/glucose?hours=$hours&high=${s.targetHigh}&low=${s.targetLow}&target=${s.doseTarget}")
                _data.update { it.copy(state = state, aiAvailable = state.aiAvailable) }
                if (full) coroutineScope {
                    val stats = async { getIfChanged<StatsResponse>("/stats?low=${s.targetLow}&high=${s.targetHigh}") }
                    val meals = async { getIfChanged<List<Meal>>("/meals?days=30&low=${s.targetLow}&high=${s.targetHigh}") }
                    val entries = async { getIfChanged<List<GlucoseEvent>>("/events?hours=720") }
                    val sessions = async {
                        runCatching { getIfChanged<List<Exercise>>("/exercise?days=30&low=${s.targetLow}") }.getOrDefault(emptyList())
                    }
                    val all = Data(stats = stats.await(), meals = meals.await(), entries = entries.await(), sessions = sessions.await())
                    _data.update { it.copy(stats = all.stats, meals = all.meals, entries = all.entries, sessions = all.sessions) }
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
        send<GlucoseEvent>("POST", "/events", json.encodeToString(EventBody.serializer(), event))
        refresh(full = true)
    }

    suspend fun updateEvent(id: Int, change: EventBody) {
        var body = json.encodeToJsonElement(change).jsonObject
        if (change.clearCarbs) body = JsonObject(body + ("carbs" to JsonNull))
        send<GlucoseEvent>("PATCH", "/events/$id", body.toString())
        refresh(full = true)
    }

    /** Deletes in the background, so it finishes after the screen closes; a failure shows as the error on the home screen. */
    fun deleteEvent(id: Int) = scope.launch {
        try {
            request("DELETE", "/events/$id")
            refresh(full = true)
        } catch (e: IOException) {
            _data.update { it.copy(fetchError = "Couldn't delete the entry: ${e.message}") }
        }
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

    suspend fun readings(start: Instant, end: Instant): List<Point> =
        runCatching { get<List<Point>>("/readings?start=${start.epochSecond}&end=${end.epochSecond}") }.getOrDefault(emptyList())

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

    suspend fun photoData(path: String): ByteArray? = runCatching {
        withContext(Dispatchers.IO) { connection("GET", path, 20_000).inputStream.use { it.readBytes() } }
    }.getOrNull()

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

    /** An answer the server can say hasn't changed, so it isn't sent or parsed again. */
    private class Answer(val url: String, val etag: String, val value: Any)
    private val answers = ConcurrentHashMap<String, Answer>()

    private suspend inline fun <reified T> get(path: String): T = json.decodeFromString(request("GET", path))

    /** Like get, reusing the last answer when the server says it's the same (servers from v1.6). */
    private suspend inline fun <reified T : Any> getIfChanged(path: String): T {
        val slot = path.substringBefore('?')
        val last = answers[slot]?.takeIf { it.url == url(path) }
        var etag: String? = null
        val url = url(path)
        val text = fetch("GET", path, etag = last?.etag) { etag = it } ?: return last!!.value as T
        val value: T = json.decodeFromString(text)
        etag?.let { answers[slot] = Answer(url, it, value) } ?: answers.remove(slot)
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
        fetch(method, path, body, timeout)!!

    /** request, or null when the answer is still the one tagged `etag`. The answer's own tag goes to onEtag. */
    private suspend fun fetch(
        method: String, path: String, body: String? = null, timeout: Int = 20_000, etag: String? = null, onEtag: (String?) -> Unit = {},
    ): String? =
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
                c.inputStream.use { it.readBytes().decodeToString() }.also { done = true }
            } finally {
                if (!done) c.disconnect()
            }
        }
}

/** How much to shrink a photo while decoding (a power of two) so its shorter side is still at least `target` pixels. */
fun sampleSize(width: Int, height: Int, target: Int): Int {
    var sample = 1
    while (minOf(width, height) / (sample * 2) >= target) sample *= 2
    return sample
}
