package co.dnk.glucosebar

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageEventsQuery
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The gym's app being opened or closed. */
data class AppMoment(val time: Instant, val opened: Boolean)

/** Time at the gym, between checking in and out. */
data class GymVisit(val start: Instant, val end: Instant) {
    val minutes: Int get() = Duration.between(start, end).toMinutes().toInt()
}

private val VISIT_MINUTES = 20L..180L

/**
 * The gym visit to ask about, if there's a new one: the gym's app is opened to check in and again when leaving, so
 * the workout is the time in between. Looking at the app at home, before or after, makes such gaps too. So within
 * two hours of the one already `asked` about, only a longer one counts.
 */
fun gymVisit(moments: List<AppMoment>, asked: GymVisit?): GymVisit? {
    var best = asked
    moments.sortedBy { it.time }.zipWithNext { a, b ->
        val gap = GymVisit(a.time, b.time)
        val last = best
        if (!a.opened && b.opened && Duration.between(a.time, b.time).toMinutes() in VISIT_MINUTES && (last == null ||
                gap.start >= last.end.plus(Duration.ofHours(2)) || gap.start >= last.start && gap.minutes > last.minutes)) best = gap
    }
    return best.takeIf { it != asked }
}

/**
 * Asks to log a workout after a visit to the gym, as Butfit doesn't share those with Health Connect. It only asks: when
 * the app was opened is a guess at when you exercised, and exercise lowers the suggested doses.
 */
object GymVisits {
    const val PACKAGE = "com.butfitseoul.managementuser"
    const val APP = "Butfit"
    private const val NOTIFICATION_ID = 202
    private const val START = "gymStart"
    private const val END = "gymEnd"
    private val choices = listOf(Activity.Walk, Activity.Run, Activity.Strength)
    @Volatile private var lastLook = Instant.EPOCH

    fun isInstalled(context: Context) = runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess

    fun isAllowed(context: Context) = context.getSystemService(AppOpsManager::class.java)
        .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED

    /** Looks for a visit in the last day, every 3 minutes. */
    fun askIfDue(context: Context) {
        val now = Instant.now()
        if (Duration.between(lastLook, now) in Duration.ZERO..Duration.ofSeconds(175) || !isAllowed(context)) return
        lastLook = now
        val asked = Store.pref(END).takeIf { it > 0 }?.let { GymVisit(Instant.ofEpochSecond(Store.pref(START)), Instant.ofEpochSecond(it)) }
        val visit = gymVisit(moments(context, now.minus(Duration.ofDays(1)), now), asked) ?: return
        Store.setPref(START, visit.start.epochSecond)
        Store.setPref(END, visit.end.epochSecond)
        // The server also leaves out what's already in the log, for when this phone doesn't know about it yet.
        val logged = Store.data.value.entries.any { it.isExercise && it.timestamp < visit.end && it.end > visit.start }
        if (!logged) ask(context, visit)
    }

    private fun moments(context: Context, start: Instant, end: Instant): List<AppMoment> {
        val usage = context.getSystemService(UsageStatsManager::class.java)
        val events = (if (Build.VERSION.SDK_INT >= 35) {
            usage.queryEvents(UsageEventsQuery.Builder(start.toEpochMilli(), end.toEpochMilli()).setPackageNames(PACKAGE).build())
        } else usage.queryEvents(start.toEpochMilli(), end.toEpochMilli())) ?: return emptyList()
        return buildList {
            val event = UsageEvents.Event()
            while (events.getNextEvent(event)) {
                if (event.packageName != PACKAGE) continue
                val opened = when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> true
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> false
                    else -> continue
                }
                add(AppMoment(Instant.ofEpochSecond(event.timeStamp / 1000), opened))
            }
        }
    }

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    private fun ask(context: Context, visit: GymVisit, problem: String? = null) {
        val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
        val text = problem ?: ("${time.format(visit.start)} to ${time.format(visit.end)}, ${formatMinutes(visit.minutes.toDouble())}. " +
            "Pick one to log it as moderate, or tap to change it first. Dose suggestions then allow for it.")
        val builder = Notification.Builder(context, Alerts.WORKOUT_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Log your $APP workout?")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(MainActivity.workoutIntent(context, visit))
            .setAutoCancel(true)
        for (activity in choices) {
            builder.addAction(Notification.Action.Builder(null, activity.label, GymReceiver.intent(context, visit, activity)).build())
        }
        manager(context).notify(NOTIFICATION_ID, builder.build())
    }

    /** Sent like a workout from another app, so tapping twice or trying again never adds it twice. */
    suspend fun log(context: Context, visit: GymVisit, activity: Activity) {
        try {
            val result = withTimeout(9_000) {
                Store.importExercise(listOf(ImportedSession(
                    externalId = "gym-visit-${visit.start.epochSecond}", app = APP, timestamp = visit.start,
                    minutes = visit.minutes.toDouble(), activity = activity.raw,
                )))
            }
            val what = "${activity.label}, ${formatMinutes(visit.minutes.toDouble())}"
            manager(context).notify(NOTIFICATION_ID, Notification.Builder(context, Alerts.WORKOUT_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(if (result.added > 0) "Logged: $what" else "Already in the log")
                .setContentIntent(MainActivity.intent(context))
                .setOnlyAlertOnce(true).setAutoCancel(true).setTimeoutAfter(10_000).build())
        } catch (e: IOException) {
            ask(context, visit, "Not logged: ${e.message}. Try again.")
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            ask(context, visit, "The server didn't answer. Trying again won't log it twice.")
        }
    }
}

/** An activity picked in the notification. */
class GymReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Store.init(context)
        val visit = GymVisit(Instant.ofEpochSecond(intent.getLongExtra("start", 0)), Instant.ofEpochSecond(intent.getLongExtra("end", 0)))
        val activity = Activity.entries.firstOrNull { it.raw == intent.getStringExtra("activity") } ?: return
        val pending = goAsync()
        Store.scope.launch {
            try { GymVisits.log(context.applicationContext, visit, activity) } finally { pending.finish() }
        }
    }

    companion object {
        fun intent(context: Context, visit: GymVisit, activity: Activity): PendingIntent = PendingIntent.getBroadcast(
            context, activity.ordinal,
            Intent(context, GymReceiver::class.java).putExtra("activity", activity.raw)
                .putExtra("start", visit.start.epochSecond).putExtra("end", visit.end.epochSecond),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
