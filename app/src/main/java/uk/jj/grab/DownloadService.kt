package uk.jj.grab

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service that works through the saved queue, as many downloads at a time as the setting allows.
 * Each download runs in its own temp folder (kept on failure or pause so it can resume), and the finished
 * file goes either to Gallery (Movies/Grab, Music/Grab) or to Grab's private folder.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var running = 0
    @Volatile private var stopping = false
    private var wake: PowerManager.WakeLock? = null
    private val lastNotify = AtomicLong(0)
    private val lastTick = ConcurrentHashMap<String, Long>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Wi-Fi only: if the phone drops to mobile data mid-download, or the setting is switched on there, park what is running.
        scope.launch(Dispatchers.Main) {
            Net.allowed.collect { if (!it) park() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIF_ID, progressNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            // Android can refuse (e.g. its daily background allowance is used up). Carry on while the app is open.
            Log.w(App.TAG, "could not enter foreground: ${e.message}")
        }
        DownloadStore.startRefused.value = false
        Scheduler.cancelRetry(this)
        NotificationManagerCompat.from(this).cancel(NOTIF_WAITING)
        pump()
        return START_NOT_STICKY
    }

    /** Starts waiting downloads up to the allowed number; stops the service when nothing is left to do. Main thread only. */
    private fun pump() {
        if (stopping) return
        synchronized(lock) {
            val max = Prefs.parallel.value.coerceIn(1, 3)
            while (running < max && Net.downloadsAllowed) {
                val task = DownloadStore.claimNext() ?: break
                running++
                scope.launch {
                    try {
                        run(task)
                    } catch (e: Exception) {
                        Log.e(App.TAG, "download crashed", e)
                        DownloadStore.settle(task) { copy(status = Status.FAILED, phase = "", error = e.message ?: e.toString()) }
                    } finally {
                        lastTick.remove(task.id)
                        synchronized(lock) { running-- }
                        main.post { pump() }
                    }
                }
            }
            Scheduler.arm(this)          // anything set to start later gets (or keeps) its alarm
            if (running == 0) {
                // Waiting for Wi-Fi: look again now and then, in case Android has closed Grab by the time it's back.
                if (!Net.downloadsAllowed && DownloadStore.anythingDue()) Scheduler.retry(this, soon = false)
                releaseWake()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                acquireWake()
                post(NOTIF_ID, progressNotification())
            }
        }
    }

    /** Puts running downloads back in the queue with their partial files kept (used when Wi-Fi drops). */
    private fun park() {
        DownloadStore.tasks.value.filter { it.status == Status.RUNNING }.forEach {
            DownloadStore.update(it.id, persist = true) { copy(status = Status.QUEUED, eta = -1, phase = "") }
            try { YoutubeDL.getInstance().destroyProcessById(it.id) } catch (_: Exception) { }
        }
    }

    // Resumed at once after a pause, a download could otherwise start again while its last run is still letting go.
    private val turns = ConcurrentHashMap<String, Any>()

    internal fun run(task: Task) = synchronized(turns.getOrPut(task.id) { Any() }) {
        val tmp = File(tmpRoot(this), task.id).apply { mkdirs() }
        try {
            // Finished last time but could not be saved: nothing to download again.
            val file = Yt.ready(tmp) ?: fetch(task, tmp)
            if (file != null) save(task, file, tmp)
        } finally {
            // Cancelled or removed: delete the partial file. Paused or parked: keep it to resume.
            if (gone(task.id)) tmp.deleteRecursively()
        }
    }

    /** Runs the engine. Returns the finished file, or null if the run was stopped or failed (which it then records). */
    private fun fetch(task: Task, tmp: File): File? {
        var withCookies = task.cookies
        // Already known to need a login, and the only one it may use has gone.
        if (withCookies && Cookies.sessionOver(task.privateSession, task.session)) { fail(task, Yt.SESSION_OVER, null, withCookies); return null }
        while (true) {
            val cookieFile = if (withCookies) Cookies.write(this, task.id, listOf(task.pageUrl, task.url, task.referer), task.privateSession, task.session) else null
            try {
                if (!DownloadStore.current(task)) return null
                File(tmp, Yt.RESULT).delete()
                val request = Yt.downloadRequest(task, tmp, cookieFile)
                engine(request, task.id) { progress, eta, line ->
                    // Stopped in the moment before the engine was up and running, so it wasn't there to be ended.
                    if (!DownloadStore.current(task)) stopProcess(task.id) else tick(task.id, progress, eta, line)
                }
                if (!DownloadStore.current(task)) return null
                val file = Yt.finished(tmp) ?: throw IOException("The engine finished, but it isn't clear which file is the whole video. Nothing was saved.")
                File(tmp, Yt.READY).writeText(file.name)
                return file
            } catch (_: YoutubeDL.CanceledException) {
                return null                 // stopped on purpose
            } catch (e: Exception) {
                if (stopping || !DownloadStore.current(task)) return null
                val needsLogin = e is YoutubeDLException && Yt.mayNeedLogin(e.message)
                // "Only if the first try fails": one more go with the browser's login for this site, if it has one.
                if (needsLogin && !withCookies && Cookies.has(task.privateSession, task.session, task.pageUrl, task.url)) {
                    withCookies = true
                    DownloadStore.update(task.id) { copy(phase = "Retrying with your login", progress = -1f) }
                    continue
                }
                val failure = when (e) {
                    is EngineException -> e
                    is YoutubeDLException -> Yt.failure(this, e.message)
                    else -> EngineException(e.message ?: e.toString(), e.stackTraceToString().take(4000))
                }
                val asksLogin = needsLogin && Yt.LOGIN_NEEDED == failure.message && Cookies.sessionOver(task.privateSession, task.session)
                fail(task, if (asksLogin) Yt.SESSION_OVER else failure.message, failure.log, withCookies)
                return null
            } finally {
                cookieFile?.delete()
            }
        }
    }

    /** Puts the finished file where it belongs. A pause or cancel during this undoes it. */
    private fun save(task: Task, file: File, tmp: File) {
        if (!DownloadStore.current(task)) return
        DownloadStore.update(task.id) { copy(phase = "Saving", progress = 100f) }
        val wanted = { DownloadStore.current(task) }
        val (uri, name) = try {
            if (task.privateFile) Library.keepPrivate(this, file, wanted) else Library.publish(this, file, task.audioFormat != null, wanted)
        } catch (_: SaveStopped) {
            return
        } catch (e: Exception) {
            Log.w(App.TAG, "save failed", e)
            val full = "ENOSPC" in e.toString() || "ENOSPC" in e.cause.toString() || "No space" in e.toString() || filesDir.usableSpace < file.length()
            fail(
                task,
                (if (full) "Downloaded, but there isn't enough space on the phone to save it. Free some up, then tap Retry."
                else "Downloaded, but it couldn't be saved. Tap Retry.") + " It won't be downloaded again.",
                e.stackTraceToString().take(4000), task.cookies,
            )
            return
        }
        val done = DownloadStore.settle(task) {
            copy(status = Status.DONE, progress = 100f, phase = "", outputUri = uri.toString(), outputName = name, fileGone = false)
        }
        if (done) {
            tmp.deleteRecursively()
            post(task.id.hashCode(), finishedNotification(task, uri, name))
        } else undo(uri, file)
    }

    /** The download was paused or cancelled as the last of it was being saved: take the saved copy back out. */
    private fun undo(uri: Uri, file: File) {
        try {
            val saved = if (uri.scheme == "file") uri.path?.let(::File) else null
            if (saved == null) contentResolver.delete(uri, null, null)
            else if (file.exists() || !saved.renameTo(file)) saved.delete()      // moved rather than copied: give it back
        } catch (e: Exception) {
            Log.w(App.TAG, "undo save: ${e.message}")
        }
    }

    private fun fail(task: Task, message: String?, log: String?, withCookies: Boolean) {
        val failed = DownloadStore.settle(task) { copy(status = Status.FAILED, phase = "", error = message, log = log, cookies = withCookies) }
        if (failed) post(task.id.hashCode(), if (task.confidential) resultNotification("Private download failed", "Open Grab to see why.", openAppIntent())
        else resultNotification("Download failed", task.title, openAppIntent()))
    }

    private fun stateOf(id: String): Status? = DownloadStore.get(id)?.status

    /** Cancelled or removed from the list: nothing of it should be kept. */
    private fun gone(id: String): Boolean = stateOf(id).let { it == null || it == Status.CANCELLED }

    /** Engine output line -> queue state. Throttled: the engine can print many lines a second. */
    private fun tick(id: String, progress: Float, eta: Long, line: String) {
        val phase = when {
            line.startsWith("[Merger]") || line.startsWith("[VideoRemuxer]") || line.startsWith("[Fixup") ||
                line.startsWith("[EmbedSubtitle]") || line.startsWith("[Metadata]") || line.startsWith("[EmbedThumbnail]") -> "Finishing"
            line.startsWith("[ExtractAudio]") -> "Converting audio"
            line.startsWith("[download]") -> "Downloading"
            else -> null
        }
        val now = System.currentTimeMillis()
        val last = lastTick[id] ?: 0L
        if ((phase == null || phase == "Downloading") && now - last < 400) return
        lastTick[id] = now
        // The library only reports a percentage once the engine prints a time estimate; read it directly as well.
        val percent = PERCENT.find(line)?.groupValues?.get(1)?.toFloatOrNull() ?: progress
        DownloadStore.update(id) {
            if (status != Status.RUNNING) this
            else copy(
                progress = if (phase == "Finishing" || phase == "Converting audio") 100f else if (percent >= 0f) percent else this.progress,
                eta = eta,
                phase = phase ?: this.phase,
            )
        }
        if (now - lastNotify.get() >= 1000) {
            lastNotify.set(now)
            post(NOTIF_ID, progressNotification())
        }
    }

    /** Android 15+ caps this kind of background work at 6 hours a day. Park what is running; it resumes on next open. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopping = true
        park()
        post(NOTIF_ID + 1, resultNotification("Downloads paused", "Android paused your downloads (daily background limit). Open Grab to carry on.", openAppIntent()))
        releaseWake()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releaseWake()
        scope.cancel()
        super.onDestroy()
    }

    // ---- keeping the phone awake ----

    private fun acquireWake() {
        if (wake?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "grab:download").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            Log.w(App.TAG, "wake lock: ${e.message}")
        }
    }

    private fun releaseWake() {
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) { }
        wake = null
    }

    // ---- notifications ----

    private fun post(id: Int, n: Notification) {
        try { NotificationManagerCompat.from(this).notify(id, n) } catch (_: SecurityException) { /* permission declined */ }
    }

    private fun openAppIntent(): PendingIntent = openApp(this)

    /** A private download is never named, and never opens straight from a notification. */
    private fun finishedNotification(task: Task, uri: Uri, name: String): Notification =
        if (task.confidential) resultNotification("Private download finished", "Open Grab to see it.", openAppIntent())
        else resultNotification("Downloaded", name, playIntent(uri, name))

    /** Tapping a "Downloaded" notification plays the file in Grab's own player. */
    private fun playIntent(uri: Uri, name: String): PendingIntent = PendingIntent.getActivity(
        this, uri.hashCode(), PlayerActivity.intent(this, uri, name), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(): Notification {
        val all = DownloadStore.tasks.value
        val active = all.filter { it.status == Status.RUNNING }
        val queued = all.count { it.status == Status.QUEUED }
        val known = active.filter { it.progress >= 0 }
        val pct = if (known.isEmpty()) -1 else known.map { it.progress }.average().toInt()
        val title = when (active.size) {
            0 -> "Preparing downloads"
            1 -> if (active[0].confidential) "Private download" else active[0].title
            else -> "${active.size} downloads running"
        }
        val text = buildString {
            if (active.size == 1) {
                append(active[0].phase.ifBlank { "Starting" })
                if (pct in 0..99) append(" · $pct%")
                fmtEta(active[0].eta).takeIf { it.isNotEmpty() && pct in 0..99 }?.let { append(" · $it") }
            } else if (pct >= 0) append("$pct% overall")
            if (queued > 0) append(if (isEmpty()) "$queued waiting" else " · $queued waiting")
        }
        return NotificationCompat.Builder(this, App.CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
            .setPublicVersion(locked(this, "Downloading"))
            .build()
    }

    private fun resultNotification(title: String, text: String, intent: PendingIntent) = note(this, title, text, intent)

    companion object {
        const val NOTIF_ID = 1
        const val NOTIF_WAITING = 3
        private val PERCENT = Regex("""\[download\]\s+(\d+(?:\.\d+)?)%""")

        /** What shows on a locked screen when the phone is set to hide details there: that something happened, not what. */
        private fun locked(ctx: Context, title: String): Notification =
            NotificationCompat.Builder(ctx, App.CHANNEL).setSmallIcon(R.drawable.ic_download).setContentTitle(title).build()

        private fun note(ctx: Context, title: String, text: String, intent: PendingIntent): Notification =
            NotificationCompat.Builder(ctx, App.CHANNEL)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(intent)
                .setAutoCancel(true)
                .setPublicVersion(locked(ctx, "Grab"))
                .build()

        /** Takes away the "Downloaded" notification of a file that has since been moved, renamed or deleted. */
        fun forgetResult(ctx: Context, t: Task) = try {
            NotificationManagerCompat.from(ctx).cancel(t.id.hashCode())
        } catch (_: Exception) { }

        /**
         * Make sure the service is working through the queue. Call after adding or re-queuing tasks.
         * Android can refuse while Grab is in the background. The queue is untouched, so it is asked again through
         * an alarm (which is allowed to); if even that is refused, a notification says so.
         */
        fun kick(ctx: Context, fromAlarm: Boolean = false) {
            if (!Net.downloadsAllowed) {
                // Nothing may run on this connection. The change back to Wi-Fi starts it; the alarm is there in case Grab is closed by then.
                Scheduler.arm(ctx)
                Scheduler.retry(ctx, soon = false)
                return
            }
            try {
                start(ctx)
            } catch (e: Exception) {
                Log.w(App.TAG, "could not start download service: ${e.message}")
                DownloadStore.startRefused.value = true
                Scheduler.retry(ctx, soon = !fromAlarm)
                if (fromAlarm) try {
                    NotificationManagerCompat.from(ctx).notify(
                        NOTIF_WAITING, note(ctx, "Downloads are waiting", "Android wouldn't let Grab start them by itself. Tap to carry on.", openApp(ctx)),
                    )
                } catch (_: SecurityException) { /* permission declined */ }
            }
        }

        /** Runs one engine command. A test puts its own in place. */
        internal var engine: (YoutubeDLRequest, String, (Float, Long, String) -> Unit) -> Unit = { request, id, line ->
            Yt.engine { YoutubeDL.getInstance().execute(request, id, false, line) }
        }

        /** How the service is started; a test puts a refusal here. */
        internal var start: (Context) -> Unit = { it.startForegroundService(Intent(it, DownloadService::class.java)) }

        private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** Starts what is due, and sets the alarm for what isn't yet. */
        fun wake(ctx: Context) {
            Scheduler.arm(ctx)
            if (DownloadStore.anythingDue()) kick(ctx)
        }

        private fun stopProcess(id: String) {
            try { YoutubeDL.getInstance().destroyProcessById(id) } catch (_: Exception) { }
        }

        /** Stops one download for good. A running one has its engine process ended; its partial file is removed. */
        fun cancel(ctx: Context, id: String) {
            val wasRunning = DownloadStore.get(id)?.status == Status.RUNNING
            DownloadStore.update(id, persist = true) { copy(status = Status.CANCELLED, phase = "", progress = -1f) }
            if (wasRunning) stopProcess(id) else File(tmpRoot(ctx), id).deleteRecursively()
            Scheduler.arm(ctx)
        }

        /**
         * Takes downloads off the list for good, stopping any still going. With [files], what they saved is deleted
         * from the phone too. Returns how many files couldn't be deleted. Call off the main thread.
         */
        fun discard(ctx: Context, ids: Set<String>, files: Boolean): Int {
            val picked = DownloadStore.tasks.value.filter { it.id in ids }
            // Off the list first: a download that is stopped then finds itself gone, and clears up after itself.
            DownloadStore.remove(ids)
            picked.filter { it.status == Status.RUNNING }.forEach { stopProcess(it.id) }
            Scheduler.arm(ctx)
            if (!files) return 0
            return picked.filter { it.status == Status.DONE && it.outputUri != null }.count { t ->
                val uri = Uri.parse(t.outputUri)
                val gone = Library.delete(ctx, uri, if (uri.scheme == "file") File(uri.path ?: "") else null)
                if (gone) forgetResult(ctx, t)
                !gone
            }
        }

        /** Pauses one download, keeping what it has so far. */
        fun pause(ctx: Context, id: String) {
            val t = DownloadStore.get(id) ?: return
            if (!t.active) return
            DownloadStore.update(id, persist = true) { copy(status = Status.PAUSED, eta = -1, phase = "") }
            if (t.status == Status.RUNNING) stopProcess(id)
            Scheduler.arm(ctx)
        }

        /** Carries on a paused download or retries a failed one. One set to start later still waits for its time. */
        fun resume(ctx: Context, id: String) {
            DownloadStore.requeue(id)
            wake(ctx)
        }

        /** Starts a scheduled download now instead. */
        fun startNow(ctx: Context, id: String) {
            DownloadStore.requeue(id, now = true)
            kick(ctx)
        }

        fun pauseAll(ctx: Context) = DownloadStore.tasks.value.filter { it.active }.forEach { pause(ctx, it.id) }

        fun resumeAll(ctx: Context) {
            DownloadStore.tasks.value.filter { it.status == Status.PAUSED }.forEach { DownloadStore.requeue(it.id) }
            wake(ctx)
        }
    }
}
