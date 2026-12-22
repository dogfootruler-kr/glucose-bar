package co.dnk.glucosebar

import android.content.Context
import android.content.pm.PackageManager
import android.health.connect.AggregateRecordsRequest
import android.health.connect.AggregateRecordsResponse
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.ReadRecordsRequestUsingFilters
import android.health.connect.ReadRecordsResponse
import android.health.connect.TimeInstantRangeFilter
import android.health.connect.datatypes.DataOrigin
import android.health.connect.datatypes.DistanceRecord
import android.health.connect.datatypes.ExerciseSessionRecord
import android.health.connect.datatypes.ExerciseSessionType
import android.health.connect.datatypes.HeartRateRecord
import android.health.connect.datatypes.Record
import android.os.Build
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Sends workouts that other apps saved in Health Connect (the gym's app, a watch) to the server, which adds
 * the ones that aren't in the log yet. Sending one again changes nothing, so there's no need to track which were sent.
 */
object HealthImport {
    private const val PREFIX = "android.permission.health."
    private const val EXERCISE = PREFIX + "READ_EXERCISE"
    private const val BACKGROUND = PREFIX + "READ_HEALTH_DATA_IN_BACKGROUND"
    /** The workouts, what tells how hard they were, and reading them while the app is closed. */
    val permissions = listOfNotNull(EXERCISE, PREFIX + "READ_HEART_RATE", PREFIX + "READ_DISTANCE",
        BACKGROUND.takeIf { Build.VERSION.SDK_INT >= 35 }).toTypedArray()

    /** Health Connect is part of Android since 14. */
    val isAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun isAllowed(context: Context) = isAvailable && granted(context, EXERCISE)
    fun worksInBackground(context: Context) = Build.VERSION.SDK_INT < 35 || granted(context, BACKGROUND)

    /** What the last look found, for the settings. */
    val status = MutableStateFlow<String?>(null)

    private val running = Mutex()
    @Volatile private var lastLook = Instant.EPOCH
    @Volatile private var lastSent: List<ImportedSession>? = null

    /** Looks for new workouts: every minute while a screen is showing, and every 10 minutes otherwise. */
    suspend fun syncIfDue(context: Context) {
        val wait = Duration.ofMinutes(if (Store.uiVisible) 1 else 10).minusSeconds(5)
        if (Duration.between(lastLook, Instant.now()) in Duration.ZERO..wait) return
        if (Store.uiVisible || worksInBackground(context)) sync(context)
    }

    suspend fun sync(context: Context, force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !isAllowed(context)) return
        running.withLock {
            lastLook = Instant.now()
            try {
                // The last 30 days the first time (as far back as Health Connect goes), then a week for watches that sync late.
                val first = Store.pref(SYNCED) == 0L
                val found = read(context, Instant.now().minus(Duration.ofDays(if (first || force) 30 else 7)))
                if (found == lastSent && !force) return
                val result = if (found.isEmpty()) ImportResult() else Store.importExercise(found)
                lastSent = found
                Store.setPref(SYNCED, Instant.now().epochSecond)
                val last = found.maxByOrNull { it.timestamp }
                status.value = when {
                    last == null -> "No workouts found yet. Check that the other app is allowed to write to Health Connect."
                    result.added > 0 -> "Added ${result.added} workout${if (result.added == 1) "" else "s"}."
                    else -> "Up to date. Last workout: ${formatMinutes(last.minutes)}, ${ago(last.timestamp, Instant.now())}" +
                        (last.app?.let { " from $it" } ?: "") + "."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.value = "Couldn't import workouts: ${e.message ?: "unknown error"}"
            }
        }
    }

    private const val SYNCED = "healthSynced"

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun read(context: Context, since: Instant): List<ImportedSession> {
        val manager = context.getSystemService(HealthConnectManager::class.java) ?: return emptyList()
        val now = Instant.now()
        return records(manager, ExerciseSessionRecord::class.java, since, now).filter { it.endTime <= now && it.startTime < it.endTime }.sortedBy { it.startTime }.map { r ->
            val origin = r.metadata.dataOrigin
            ImportedSession(
                externalId = r.metadata.id,
                app = appName(context, origin.packageName),
                timestamp = r.startTime,
                minutes = Duration.between(r.startTime, r.endTime).seconds / 60.0,
                activity = importedActivity(r.exerciseType),
                // From any app, as a watch measures it best; the distance only from the app the workout is from,
                // because a phone in a pocket guesses one too.
                heartRate = heartRate(manager, r)?.toDouble(),
                meters = distance(manager, r),
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun <T : Record> records(
        manager: HealthConnectManager, type: Class<T>, start: Instant, end: Instant, origin: DataOrigin? = null,
    ): List<T> {
        val found = mutableListOf<T>()
        var page = -1L
        do {
            val request = ReadRecordsRequestUsingFilters.Builder(type)
                .setTimeRangeFilter(TimeInstantRangeFilter.Builder().setStartTime(start).setEndTime(end).build())
                .setPageSize(500)
                .apply {
                    origin?.let { addDataOrigins(it) }
                    if (page != -1L) setPageToken(page)
                }
                .build()
            val response = answer<ReadRecordsResponse<T>> { manager.readRecords(request, executor, it) }
            found += response.records
            page = response.nextPageToken
        } while (page != -1L && found.size < 5000)
        return found
    }

    /** Metres covered in the workout by the app it's from. Added up here, as Health Connect's own total leaves out
     *  apps that aren't on its priority list. */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun distance(manager: HealthConnectManager, r: ExerciseSessionRecord): Double? = orNull {
        records(manager, DistanceRecord::class.java, r.startTime, r.endTime, r.metadata.dataOrigin)
            .filter { it.startTime >= r.startTime && it.endTime <= r.endTime }.sumOf { it.distance.inMeters }.takeIf { it > 0 }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun heartRate(manager: HealthConnectManager, r: ExerciseSessionRecord): Long? = orNull {
        val range = TimeInstantRangeFilter.Builder().setStartTime(r.startTime).setEndTime(r.endTime).build()
        val request = AggregateRecordsRequest.Builder<Long>(range).addAggregationType(HeartRateRecord.BPM_AVG).build()
        answer<AggregateRecordsResponse<Long>> { manager.aggregate(request, executor, it) }.get(HeartRateRecord.BPM_AVG)
    }

    /** Null when there is none, or it isn't allowed: a workout is still worth having without it. */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private inline fun <T> orNull(ask: () -> T?): T? = try {
        ask()
    } catch (e: HealthConnectException) {
        null
    } catch (e: SecurityException) {
        null
    }

    private val executor = Dispatchers.IO.asExecutor()

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun <T : Any> answer(ask: (OutcomeReceiver<T, HealthConnectException>) -> Unit): T = suspendCancellableCoroutine { c ->
        ask(object : OutcomeReceiver<T, HealthConnectException> {
            override fun onResult(result: T) = c.resume(result)
            override fun onError(error: HealthConnectException) = c.resumeWithException(error)
        })
    }

    /** Known apps by name, as Android hides other apps from this one; any other just isn't named. */
    private fun appName(context: Context, packageName: String): String? = APPS[packageName]
        ?: runCatching { context.packageManager.run { getApplicationLabel(getApplicationInfo(packageName, 0)).toString() } }.getOrNull()

    private val APPS = mapOf(
        "com.butfitseoul.managementuser" to "Butfit",
        "com.garmin.android.apps.connectmobile" to "Garmin Connect",
        "com.fitbit.FitbitMobile" to "Fitbit",
        "com.google.android.apps.fitness" to "Google Fit",
        "com.sec.android.app.shealth" to "Samsung Health",
        "com.strava" to "Strava",
    )
}

/** The server's activity for a Health Connect exercise type. Only the server can tell whether a treadmill was walked or run on, by the speed. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
fun importedActivity(type: Int): String = when (type) {
    ExerciseSessionType.EXERCISE_SESSION_TYPE_RUNNING_TREADMILL -> "treadmill"
    ExerciseSessionType.EXERCISE_SESSION_TYPE_WALKING, ExerciseSessionType.EXERCISE_SESSION_TYPE_HIKING -> "walk"
    ExerciseSessionType.EXERCISE_SESSION_TYPE_RUNNING -> "run"
    ExerciseSessionType.EXERCISE_SESSION_TYPE_BIKING, ExerciseSessionType.EXERCISE_SESSION_TYPE_BIKING_STATIONARY -> "cycling"
    ExerciseSessionType.EXERCISE_SESSION_TYPE_STRENGTH_TRAINING, ExerciseSessionType.EXERCISE_SESSION_TYPE_WEIGHTLIFTING,
    ExerciseSessionType.EXERCISE_SESSION_TYPE_CALISTHENICS -> "strength"
    ExerciseSessionType.EXERCISE_SESSION_TYPE_SWIMMING_POOL, ExerciseSessionType.EXERCISE_SESSION_TYPE_SWIMMING_OPEN_WATER -> "swim"
    ExerciseSessionType.EXERCISE_SESSION_TYPE_BADMINTON, ExerciseSessionType.EXERCISE_SESSION_TYPE_BASKETBALL,
    ExerciseSessionType.EXERCISE_SESSION_TYPE_SOCCER, ExerciseSessionType.EXERCISE_SESSION_TYPE_SQUASH,
    ExerciseSessionType.EXERCISE_SESSION_TYPE_TABLE_TENNIS, ExerciseSessionType.EXERCISE_SESSION_TYPE_TENNIS,
    ExerciseSessionType.EXERCISE_SESSION_TYPE_VOLLEYBALL -> "sport"
    else -> "other"
}
