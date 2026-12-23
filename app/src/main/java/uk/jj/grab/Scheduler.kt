package uk.jj.grab

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/** "Start at a set time": one alarm for the earliest scheduled download; it re-arms itself for the next. */
object Scheduler {
    private const val WAKE = "uk.jj.grab.WAKE"
    private const val RETRY = "uk.jj.grab.RETRY"

    /** How long to wait before asking Android again after it has refused, twice, to let Grab start. */
    private const val LATER_MS = 15 * 60 * 1000L
    private const val SOON_MS = 5_000L

    private fun intent(ctx: Context, action: String): PendingIntent = PendingIntent.getBroadcast(
        ctx, if (action == RETRY) 8 else 7, Intent(ctx, AlarmReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Sets (or clears) the alarm to match the queue. Call whenever scheduled tasks are added, started or removed. */
    fun arm(ctx: Context) {
        val at = DownloadStore.nextScheduled()
        if (at == null) cancel(ctx, WAKE) else set(ctx, WAKE, at)
    }

    /**
     * Something is due but Android would not let Grab start from the background. An alarm is allowed to start
     * it, so ask again through one: at once the first time, then every quarter of an hour until Grab is opened.
     */
    fun retry(ctx: Context, soon: Boolean) = set(ctx, RETRY, System.currentTimeMillis() + if (soon) SOON_MS else LATER_MS)

    fun cancelRetry(ctx: Context) = cancel(ctx, RETRY)

    private fun set(ctx: Context, action: String, at: Long) {
        val alarms = ctx.getSystemService(AlarmManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms())
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent(ctx, action))
            else
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent(ctx, action))     // may run a few minutes late
        } catch (e: Exception) {
            Log.w(App.TAG, "could not set alarm: ${e.message}")
        }
    }

    private fun cancel(ctx: Context, action: String) {
        try { ctx.getSystemService(AlarmManager::class.java)?.cancel(intent(ctx, action)) } catch (_: Exception) { }
    }

    /** When a start time chosen as [hour]:[minute] next comes round. Only a time that has already gone means tomorrow. */
    fun nextAt(hour: Int, minute: Int, now: Long = System.currentTimeMillis()): Long =
        java.util.Calendar.getInstance().apply {
            timeInMillis = now
            set(java.util.Calendar.HOUR_OF_DAY, hour); set(java.util.Calendar.MINUTE, minute)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= now) add(java.util.Calendar.DAY_OF_YEAR, 1)
        }.timeInMillis

    /** "today at 13:00", "tomorrow at 07:30". */
    fun describe(at: Long, now: Long = System.currentTimeMillis()): String {
        val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(at))
        fun day(t: Long) = java.util.Calendar.getInstance().apply { timeInMillis = t }.let { it.get(java.util.Calendar.YEAR) * 1000 + it.get(java.util.Calendar.DAY_OF_YEAR) }
        val tomorrow = java.util.Calendar.getInstance().apply { timeInMillis = now; add(java.util.Calendar.DAY_OF_YEAR, 1) }.timeInMillis
        return when (day(at)) {
            day(now) -> "today at $time"
            day(tomorrow) -> "tomorrow at $time"
            else -> java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(at)) + " at $time"
        }
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // The service takes whatever is now due and arms the alarm again for anything still to come.
        if (DownloadStore.anythingDue()) DownloadService.kick(context, fromAlarm = true) else Scheduler.arm(context)
    }
}

/** The phone has restarted, or Grab has been updated. Both wipe alarms, so set them again from the saved queue. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED && intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Scheduler.arm(context)
        // A start time went by while the phone was off. Android won't allow a download to be started from here, but will from an alarm.
        if (DownloadStore.anythingDue()) Scheduler.retry(context, soon = true)
    }
}
