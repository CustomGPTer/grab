package uk.jj.grab

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

enum class Status { QUEUED, RUNNING, PAUSED, DONE, FAILED, CANCELLED }

data class Task(
    val id: String,
    val url: String,
    val title: String,
    val res: Int = 0,                    // 0 = best available
    val audioFormat: String? = null,     // set = audio only
    val cookies: Boolean = false,
    val referer: String? = null,
    val userAgent: String? = null,
    val fixedName: String? = null,
    val pageUrl: String? = null,
    val playlistItem: Int = 0,           // above 0 = download item N of the page at [url]
    val privateFile: Boolean = false,    // keep the finished file inside Grab, hidden from Gallery and other apps
    val privateSession: Boolean = false, // came from the private-mode browser
    val session: String? = null,         // which private session: only that one's logins may ever be used for it
    val section: String? = null,         // "start-end" in seconds: download only that part
    val startAt: Long = 0,               // epoch millis; do not start before this (0 = straight away)
    val created: Long = System.currentTimeMillis(),
    val status: Status = Status.QUEUED,
    val progress: Float = -1f,           // below 0 = not known yet
    val eta: Long = -1,
    val phase: String = "",
    val error: String? = null,
    val log: String? = null,
    val outputUri: String? = null,
    val outputName: String? = null,
    val fileGone: Boolean = false,       // finished, but the file has since been deleted
    val attempt: Int = 0,                // goes up each time it starts, so an old run can tell it has been replaced
) {
    /** Waiting to run or running. */
    val active: Boolean get() = status == Status.QUEUED || status == Status.RUNNING

    /** Not finished one way or another: still shown in the working part of the list. */
    val open: Boolean get() = active || status == Status.PAUSED

    /** Finished and nothing left to do. A failed download isn't: it can still carry on from what it has. */
    val finished: Boolean get() = status == Status.DONE || status == Status.CANCELLED

    /** Its name is kept off notifications and out of copied details. */
    val confidential: Boolean get() = privateFile || privateSession

    fun source() = Source(url, cookies, referer, userAgent, fixedName, privateSession, session)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("url", url); put("title", title); put("res", res)
        putOpt("audioFormat", audioFormat); put("cookies", cookies)
        putOpt("referer", referer); putOpt("userAgent", userAgent); putOpt("fixedName", fixedName)
        putOpt("pageUrl", pageUrl); put("playlistItem", playlistItem)
        put("privateFile", privateFile); put("privateSession", privateSession); putOpt("session", session)
        putOpt("section", section); put("startAt", startAt)
        put("created", created); put("status", status.name); put("progress", progress.toDouble())
        putOpt("error", error); putOpt("log", log); putOpt("outputUri", outputUri); putOpt("outputName", outputName)
        put("fileGone", fileGone); put("attempt", attempt)
    }

    companion object {
        private fun JSONObject.strOrNull(k: String): String? = if (isNull(k)) null else optString(k)

        fun fromJson(o: JSONObject) = Task(
            id = o.getString("id"),
            url = o.getString("url"),
            title = o.optString("title", "Video"),
            res = o.optInt("res", 0),
            audioFormat = o.strOrNull("audioFormat"),
            cookies = o.optBoolean("cookies", false),
            referer = o.strOrNull("referer"),
            userAgent = o.strOrNull("userAgent"),
            fixedName = o.strOrNull("fixedName"),
            pageUrl = o.strOrNull("pageUrl"),
            playlistItem = o.optInt("playlistItem", 0),
            privateFile = o.optBoolean("privateFile", false),
            privateSession = o.optBoolean("privateSession", false),
            session = o.strOrNull("session"),
            section = o.strOrNull("section"),
            startAt = o.optLong("startAt", 0),
            created = o.optLong("created", 0),
            status = try { Status.valueOf(o.optString("status")) } catch (_: Exception) { Status.FAILED },
            progress = o.optDouble("progress", -1.0).toFloat(),
            error = o.strOrNull("error"),
            log = o.strOrNull("log"),
            outputUri = o.strOrNull("outputUri"),
            outputName = o.strOrNull("outputName"),
            fileGone = o.optBoolean("fileGone", false),
            attempt = o.optInt("attempt", 0),
        )
    }
}

/**
 * The download queue and history. Held in memory for the UI and written to the app's private storage
 * on every change of substance, so a closed or killed app picks up where it stopped. Nothing leaves the device.
 */
object DownloadStore {
    private const val KEEP_FINISHED = 200

    private val _tasks = MutableStateFlow<List<Task>>(emptyList())
    val tasks = _tasks.asStateFlow()

    /** Address handed in through the share sheet. */
    val incomingUrl = MutableStateFlow<String?>(null)

    /** A link the user copied in another app, waiting to be offered. */
    val copiedUrl = MutableStateFlow<String?>(null)

    /** Set while Android is refusing to let Grab start downloading from the background. */
    val startRefused = MutableStateFlow(false)

    private var file: File? = null
    private var tmp: File? = null
    private val disk = Executors.newSingleThreadExecutor()

    fun init(ctx: Context) {
        val root = tmpRoot(ctx)
        val f = File(ctx.filesDir, "queue.json")
        file = f
        tmp = root
        val found = load(f)
        // Anything that was mid-download when the app stopped goes back in the queue; its partial file is kept.
        _tasks.value = found.tasks.map {
            if (it.status == Status.RUNNING) it.copy(status = Status.QUEUED) else it
        }
        disk.execute { cleanTemp(root, found.sound) }
        if (!found.sound) save()
    }

    /** @param sound false if any of the list could not be read, so nothing may be thrown away on its say-so. */
    internal class Loaded(val tasks: List<Task>, val sound: Boolean)

    /** Reads one saved list. Each entry stands or falls by itself: one bad one never costs the others. */
    internal fun read(text: String): Loaded {
        val whole = try { JSONArray(text) } catch (_: Exception) { null }
        var sound = whole != null
        val entries: List<JSONObject?> = whole?.let { a -> (0 until a.length()).map { i -> a.optJSONObject(i) } } ?: salvage(text)
        val tasks = entries.mapNotNull { o ->
            try { if (o == null) null else Task.fromJson(o) } catch (_: Exception) { null }.also { if (it == null) sound = false }
        }
        return Loaded(tasks.distinctBy { it.id }, sound)
    }

    /** The complete entries out of a list that breaks off or is damaged part way. */
    private fun salvage(text: String): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        var depth = 0
        var start = -1
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quoted) { if (c == '\\') i++ else if (c == '"') quoted = false }
            else when (c) {
                '"' -> quoted = true
                '{' -> if (depth++ == 0) start = i
                '}' -> if (depth > 0 && --depth == 0) try { out += JSONObject(text.substring(start, i + 1)) } catch (_: Exception) { }
            }
            i++
        }
        return out
    }

    internal fun load(f: File): Loaded {
        val spare = File(f.parentFile, f.name + ".bak")
        fun from(x: File): Loaded? = if (!x.exists()) null else try { read(x.readText()) } catch (e: Exception) {
            Log.w(App.TAG, "queue load failed", e)
            Loaded(emptyList(), false)
        }
        val main = from(f)
        if (main != null && main.sound) return main
        val older = from(spare)
        if (main == null) return if (older == null) Loaded(emptyList(), true) else Loaded(older.tasks, false)
        // Keep the damaged list to one side, and fill its gaps from the one before it.
        try { f.copyTo(File(f.parentFile, f.name + ".damaged"), overwrite = true) } catch (_: Exception) { }
        val have = main.tasks.map { it.id }.toSet()
        return Loaded(older?.tasks.orEmpty().filter { it.id !in have } + main.tasks, false)
    }

    private fun save() {
        val snapshot = _tasks.value
        val f = file ?: return
        disk.execute { write(f, snapshot) }
    }

    internal fun write(f: File, list: List<Task>) {
        try {
            val part = File(f.parentFile, f.name + ".new")
            java.io.FileOutputStream(part).use { out ->
                out.write(JSONArray().apply { list.forEach { put(it.toJson()) } }.toString().toByteArray())
                out.fd.sync()
            }
            // The list as it was stays as a spare. If Grab is stopped between these two lines, the spare is read instead.
            if (f.exists()) f.renameTo(File(f.parentFile, f.name + ".bak"))
            if (!part.renameTo(f)) part.copyTo(f, overwrite = true)
        } catch (e: Exception) {
            Log.w(App.TAG, "queue save failed", e)
        }
    }

    /**
     * Removes temp folders that no longer belong to a waiting, running, paused or resumable (failed) task.
     * After a list that could not be fully read, a folder nobody claims may be a download worth having:
     * those are set aside for a fortnight instead.
     */
    internal fun cleanTemp(root: File, sound: Boolean, now: Long = System.currentTimeMillis()) {
        val keep = _tasks.value.filter { !it.finished }.map { it.id }.toSet()
        val aside = File(root.parentFile, "tmp-unclaimed")
        root.listFiles()?.filter { it.name !in keep }?.forEach {
            if (sound) it.deleteRecursively()
            else { aside.mkdirs(); if (it.renameTo(File(aside, it.name))) File(aside, it.name).setLastModified(now) }
        }
        aside.listFiles()?.filter { now - it.lastModified() > 14L * 24 * 60 * 60 * 1000 }?.forEach { it.deleteRecursively() }
        if (aside.list()?.isEmpty() == true) aside.delete()
    }

    private fun dropTemp(ids: List<String>) {
        val root = tmp ?: return
        disk.execute { ids.forEach { File(root, it).deleteRecursively() } }
    }

    fun get(id: String): Task? = _tasks.value.firstOrNull { it.id == id }

    fun add(new: List<Task>) {
        _tasks.update { old ->
            val all = old + new
            // Only what is over and done with makes way. A failed download still has a part file to carry on from.
            val finished = all.filter { it.finished }
            if (finished.size <= KEEP_FINISHED) all
            else {
                val drop = finished.sortedBy { it.created }.take(finished.size - KEEP_FINISHED).map { it.id }.toSet()
                all.filterNot { it.id in drop }
            }
        }
        save()
    }

    /** @param persist write to disk too. Progress ticks pass false; status changes pass true. */
    fun update(id: String, persist: Boolean = false, f: Task.() -> Task) {
        _tasks.update { l -> l.map { if (it.id == id) it.f() else it } }
        if (persist) save()
    }

    /** Atomically takes the next waiting task whose start time has come and marks it running. */
    @Synchronized
    fun claimNext(): Task? {
        val now = System.currentTimeMillis()
        val next = _tasks.value.firstOrNull { it.status == Status.QUEUED && it.startAt <= now } ?: return null
        update(next.id, persist = true) {
            if (status != Status.QUEUED) this
            else copy(status = Status.RUNNING, attempt = attempt + 1, eta = -1, phase = "Starting", error = null, log = null)
        }
        return get(next.id)?.takeIf { it.status == Status.RUNNING }
    }

    /** Is this still the run in charge of the task, and is it still wanted? */
    fun current(t: Task): Boolean = get(t.id).let { it != null && it.status == Status.RUNNING && it.attempt == t.attempt }

    /**
     * Ends a run, but only if it is still in charge: a pause or cancel that got in first stands.
     * @return false if it wasn't, in which case nothing was changed.
     */
    fun settle(t: Task, f: Task.() -> Task): Boolean {
        var done = false
        _tasks.update { l ->
            done = false
            l.map { if (it.id == t.id && it.status == Status.RUNNING && it.attempt == t.attempt) { done = true; it.f() } else it }
        }
        if (done) save()
        return done
    }

    /** The earliest future start time among waiting tasks, or null if nothing is scheduled. */
    fun nextScheduled(): Long? {
        val now = System.currentTimeMillis()
        return _tasks.value.filter { it.status == Status.QUEUED && it.startAt > now }.minOfOrNull { it.startAt }
    }

    /** Is anything waiting that could start now? */
    fun anythingDue(): Boolean {
        val now = System.currentTimeMillis()
        return _tasks.value.any { it.status == Status.QUEUED && it.startAt <= now }
    }

    /** Back into the queue, for Retry and Resume. A start time still to come is kept, unless [now] ("Start now"). */
    fun requeue(id: String, now: Boolean = false) =
        update(id, persist = true) {
            copy(status = Status.QUEUED, startAt = if (now) 0 else startAt, eta = -1, phase = "", error = null, log = null)
        }

    /** A saved file has a new address or name. Returns the tasks it belongs to. */
    fun fileMoved(from: String, to: String, name: String, private: Boolean): List<Task> {
        val hit = _tasks.value.filter { it.outputUri == from }
        if (hit.isEmpty()) return hit
        _tasks.update { l -> l.map { if (it.outputUri == from) it.copy(outputUri = to, outputName = name, privateFile = private) else it } }
        save()
        return hit
    }

    /** A saved file has been deleted: its entry stays as history, but can no longer be played. Returns those tasks. */
    fun fileGone(uri: String): List<Task> {
        val hit = _tasks.value.filter { it.outputUri == uri }
        if (hit.isEmpty()) return hit
        _tasks.update { l -> l.map { if (it.outputUri == uri) it.copy(outputUri = null, fileGone = true) else it } }
        save()
        return hit
    }

    fun remove(id: String) = remove(setOf(id))

    /** Takes several off the list at once, with anything they had so far. */
    fun remove(ids: Set<String>) {
        _tasks.update { l -> l.filterNot { it.id in ids } }
        dropTemp(ids.toList())
        save()
    }

    /** Takes completed and cancelled downloads off the list. Failed ones stay, with what they have so far. */
    fun clearFinished() {
        val gone = _tasks.value.filter { it.finished }.map { it.id }
        _tasks.update { l -> l.filter { it.id !in gone } }
        dropTemp(gone)
        save()
    }

    /** Takes failed downloads off the list and deletes what they had so far. */
    fun clearFailed() {
        val gone = _tasks.value.filter { it.status == Status.FAILED }.map { it.id }
        _tasks.update { l -> l.filter { it.id !in gone } }
        dropTemp(gone)
        save()
    }

    internal fun setForTest(list: List<Task>, temp: File? = tmp) { _tasks.value = list; tmp = temp }
    internal fun settleDisk() = disk.submit { }.get()
}
