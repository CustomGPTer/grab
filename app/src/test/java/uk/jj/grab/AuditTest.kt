package uk.jj.grab

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import androidx.test.core.app.ApplicationProvider
import com.yausername.youtubedl_android.YoutubeDLException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

/** Stands in for the phone's media library. [accept] off: it takes the file but never finishes the job. */
class FakeMedia : android.content.ContentProvider() {
    var accept = true
    var full = false
    private val names = HashMap<Long, String>()
    override fun onCreate() = true
    override fun insert(uri: Uri, values: android.content.ContentValues?): Uri {
        val id = names.size + 1L
        names[id] = values!!.getAsString("_display_name")
        val made = android.content.ContentUris.withAppendedId(uri, id)
        shadowOf(context!!.contentResolver).registerOutputStream(made, object : java.io.OutputStream() {
            override fun write(b: Int) { if (full) throw java.io.IOException("write failed: ENOSPC (No space left on device)") }
        })
        return made
    }
    override fun update(uri: Uri, values: android.content.ContentValues?, s: String?, a: Array<String>?) = if (accept && uri.lastPathSegment!!.toLong() in names) 1 else 0
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = if (names.remove(uri.lastPathSegment!!.toLong()) != null) 1 else 0
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = android.database.MatrixCursor(p).apply {
        names[uri.lastPathSegment!!.toLong()]?.let { n -> addRow(p!!.map { if (it == "_display_name") n else uri.lastPathSegment }) }
    }
    val count get() = names.size
}

/** One test for each fault put right in 2.2.4, so none of them can come back unnoticed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AuditTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val service by lazy { Robolectric.buildService(DownloadService::class.java).create().get() }
    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java))
    private val notes get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val temp get() = tmpRoot(app).apply { mkdirs() }
    private lateinit var media: FakeMedia
    private var runs = 0
    private val realEngine = DownloadService.engine
    private val realStart = DownloadService.start

    @Before fun setUp() {
        Prefs.init(app)
        Prefs.wifiOnly.value = false
        Prefs.adBlock.value = true
        Net.wifi.value = true
        File("src/main/assets/public_suffixes.txt").bufferedReader().use { Suffixes.load(it) }
        app.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(App.CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        DownloadStore.init(app)
        DownloadStore.setForTest(emptyList(), temp)
        DownloadStore.startRefused.value = false
        Cookies.privateSession = null
        DownloadService.start = { }
        media = Robolectric.buildContentProvider(FakeMedia::class.java).create("media").get()
    }

    @After fun tearDown() {
        DownloadService.engine = realEngine
        DownloadService.start = realStart
        CookieManager.getInstance().removeAllCookies(null)
        DownloadStore.settleDisk()
    }

    private fun task(id: String = "t", status: Status = Status.QUEUED, private: Boolean = true) =
        Task(id = id, url = "https://site.example/v", title = "Holiday clip", pageUrl = "https://site.example/v", privateFile = private, status = status)

    private fun put(vararg t: Task) = DownloadStore.setForTest(t.toList(), temp)

    /** Stands in for the engine: writes [name] and says it is the finished file. */
    private fun engineMakes(name: String = "clip.mp4", bytes: Int = 1000, also: (File) -> Unit = { }) {
        DownloadService.engine = { req, _, _ ->
            runs++
            val dir = File(req.buildCommand().let { it[it.indexOf("-o") + 1] }).parentFile!!
            also(dir)
            File(dir, name).writeBytes(ByteArray(bytes) { 7 })
            File(dir, Yt.RESULT).writeText(File(dir, name).absolutePath + "\n")
        }
    }

    private fun privateFiles() = Library.privateFiles(app)
    private fun noteText() = notes.allNotifications.joinToString("\n") { n -> n.extras.keySet().joinToString { "${n.extras.get(it)}" } }

    @Test fun `a private download never uses the ordinary login or a later session's`() {
        CookieManager.getInstance().setCookie("https://site.example/v", "login=ordinary")
        assertTrue(Cookies.has(false, null, "https://site.example/v"))
        assertFalse(Cookies.has(true, "private-1", "https://site.example/v"))
        assertNull(Cookies.write(app, "x", listOf("https://site.example/v"), true, "private-1"))
        // Another private session is open now. It still isn't the one this came from.
        Cookies.privateSession = Cookies.PrivateSession("private-2", CookieManager.getInstance())
        assertFalse(Cookies.has(true, "private-1", "https://site.example/v"))
        assertTrue(Cookies.has(true, "private-2", "https://site.example/v"))

        put(task().copy(privateSession = true, session = "private-1"))
        DownloadService.engine = { _, _, _ -> runs++; throw YoutubeDLException("ERROR: Please log in to watch") }
        service.run(DownloadStore.claimNext()!!)
        assertEquals(1, runs)                       // no second go with somebody else's cookies
        assertEquals(Yt.SESSION_OVER, DownloadStore.get("t")!!.error)
        // One already known to need that login doesn't go out at all.
        put(task().copy(privateSession = true, session = "private-1", cookies = true))
        service.run(DownloadStore.claimNext()!!)
        assertEquals(1, runs)
        assertEquals("private-1", Task.fromJson(JSONObject(DownloadStore.get("t")!!.toJson().toString())).session)
    }

    @Test fun `cookies keep the limits their site gave them`() {
        assertEquals("private.example.com\tFALSE\t/account\tTRUE\t99\tid\tabc", Cookies.scoped("id=abc; path=/account; secure; httponly", "private.example.com", 99))
        assertEquals(".example.com\tTRUE\t/\tFALSE\t99\tid\ta=b", Cookies.scoped("id=a=b; domain=.example.com; path=/", "www.example.com", 99))
        assertNull(Cookies.scoped("id=abc; domain=.other.com", "www.example.com", 99))
        // When the web view can't say what the limits are, the tightest are assumed.
        assertEquals("a.example.com\tFALSE\t/films\tTRUE\t99\tid\tabc", Cookies.strict(" id=abc", "https://a.example.com/films/one?x=1", "a.example.com", 99))
        assertNull(Cookies.strict("id=abc", "http://a.example.com/films/one", "a.example.com", 99))
        CookieManager.getInstance().setCookie("https://site.example/v", "login=1")
        val lines = Cookies.write(app, "x", listOf("https://site.example/v"), false, null)!!.readLines().drop(1)
        assertTrue(lines.isNotEmpty() && lines.all { it.startsWith("site.example\tFALSE\t") && it.split('\t')[3] == "TRUE" })
    }

    @Test fun `private saves with the same name at the same moment never share a file`() {
        for (copying in listOf(false, true)) {
            val dir = File(app.cacheDir, "saves$copying").apply { mkdirs() }
            val got = java.util.Collections.synchronizedList(ArrayList<Pair<File, String>>())
            repeat(50) { round ->
                val gate = CyclicBarrier(2)
                (0..1).map { n ->
                    thread {
                        val from = File(app.cacheDir, "from-$copying-$round-$n").apply { mkdirs() }
                        val f = File(from, "Same name.mp4").apply { writeText("$round/$n") }
                        gate.await()
                        val (uri, _) = Library.keepPrivate(dir, f, { true }) { a, b -> if (copying) false else a.renameTo(b) }
                        got += File(uri.path!!) to "$round/$n"
                    }
                }.forEach { it.join() }
            }
            assertEquals(100, got.map { it.first.path }.toSet().size)
            got.forEach { (f, text) -> assertEquals(text, f.readText()) }
            assertTrue(dir.list()!!.none { it.startsWith(".") })
        }
    }

    @Test fun `one bad entry never costs the rest of the queue or a part-finished download`() {
        val file = File(app.filesDir, "queue.json")
        val good = task("good", Status.PAUSED)
        val part = File(temp, "good/clip.mp4.part").apply { parentFile!!.mkdirs(); writeText("half") }
        fun start(text: String) {
            File(app.filesDir, "queue.json.bak").delete()
            file.writeText(text)
            DownloadStore.init(app)
            DownloadStore.settleDisk()
        }
        start(JSONArray().put(good.toJson()).put(JSONObject()).toString())
        assertEquals(listOf("good"), DownloadStore.tasks.value.map { it.id })
        assertTrue(part.exists())
        // Cut off in the middle of the second entry.
        start("[" + good.toJson() + "," + task("other").toJson().toString().take(60))
        assertEquals(listOf("good"), DownloadStore.tasks.value.map { it.id })
        assertTrue(part.exists())
        assertTrue(File(app.filesDir, "queue.json.damaged").exists())
        // Nothing readable at all: the folder is set aside, not deleted.
        start("rubbish")
        assertTrue(DownloadStore.tasks.value.isEmpty())
        assertEquals("half", File(temp.parentFile, "tmp-unclaimed/good/clip.mp4.part").readText())
        // The list before this one fills the gap.
        DownloadStore.write(file, listOf(good)); DownloadStore.write(file, listOf(good))
        file.writeText("rubbish")
        assertEquals(listOf("good"), DownloadStore.load(file).tasks.map { it.id })
        file.delete()
        assertEquals(listOf("good"), DownloadStore.load(file).tasks.map { it.id })
    }

    @Test fun `a pause or cancel while saving stands, and nothing is left behind`() {
        for (action in listOf<(Context) -> Unit>({ DownloadService.cancel(it, "t") }, { DownloadService.pause(it, "t") })) {
            runs = 0
            put(task())
            engineMakes()
            val t = DownloadStore.claimNext()!!
            var asked = 0
            // The last check passes, then the user acts, then the save finishes.
            val file = File(temp, "t/clip.mp4").apply { parentFile!!.mkdirs(); writeText("whole film") }
            try { Library.keepPrivate(Library.privateDir(app), file, { if (++asked == 2) action(app); DownloadStore.current(t) }) { _, _ -> false } } catch (_: SaveStopped) { }
            assertEquals(0, privateFiles().size)
            assertFalse(DownloadStore.settle(t) { copy(status = Status.DONE) })
            assertTrue(DownloadStore.get("t")!!.status != Status.DONE)
            assertTrue(notes.allNotifications.isEmpty())
        }
        // Paused at the very end, after the engine had finished: resuming saves it once, without another download.
        put(task())
        engineMakes()
        DownloadService.engine.let { make -> DownloadService.engine = { a, b, c -> make(a, b, c); File(File(temp, "t"), Yt.READY).writeText("clip.mp4"); DownloadService.pause(app, "t") } }
        service.run(DownloadStore.claimNext()!!)
        assertEquals(Status.PAUSED, DownloadStore.get("t")!!.status)
        assertEquals(0, privateFiles().size)
        DownloadService.resume(app, "t")
        val before = runs
        service.run(DownloadStore.claimNext()!!)
        assertEquals(before, runs)
        assertEquals(Status.DONE, DownloadStore.get("t")!!.status)
        assertEquals(1, privateFiles().size)
    }

    @Test fun `the engine's own finished file is saved, whatever else is lying about`() {
        put(task())
        engineMakes("final.mp4", 500) { File(it, "prior.f137.mp4").writeBytes(ByteArray(9000)) }
        service.run(DownloadStore.claimNext()!!)
        assertEquals(listOf("final.mp4"), privateFiles().map { it.name })
        assertEquals(500L, privateFiles().single().length())

        val dir = File(temp, "x").apply { mkdirs() }
        File(dir, "a.f137.mp4").writeText("picture"); File(dir, "a.f140.m4a").writeText("sound"); File(dir, "a.mp4.part").writeText("p")
        assertNull(Yt.finished(dir))
        File(dir, "a.mp4").writeText("whole")
        assertEquals("a.mp4", Yt.finished(dir)!!.name)
        File(dir, "b.mp4").writeText("another")
        assertNull(Yt.finished(dir))                         // can't be told apart: better to say so
        File(dir, Yt.RESULT).writeText("${dir.absolutePath}/b.mp4\n")
        assertEquals("b.mp4", Yt.finished(dir)!!.name)
        File(dir, Yt.RESULT).writeText("/etc/hostname\n")
        assertNull(Yt.finished(dir))                         // only ever a file of its own
        val cmd = Yt.downloadRequest(task(), dir, null).buildCommand()
        assertEquals(listOf("after_move:filepath", "${dir.absolutePath}/grab-result.txt"), cmd.subList(cmd.indexOf("--print-to-file") + 1, cmd.indexOf("--print-to-file") + 3))
    }

    @Test fun `clearing finished downloads and trimming the history keep failed ones`() {
        val part = File(temp, "failed/clip.mp4.part").apply { parentFile!!.mkdirs(); writeText("half") }
        put(task("done", Status.DONE), task("failed", Status.FAILED), task("cancelled", Status.CANCELLED), task("paused", Status.PAUSED))
        DownloadStore.clearFinished()
        DownloadStore.settleDisk()
        assertEquals(setOf("failed", "paused"), DownloadStore.tasks.value.map { it.id }.toSet())
        DownloadStore.add((1..250).map { task("d$it", Status.DONE).copy(created = 10_000L + it) })
        DownloadStore.settleDisk()
        assertNotNull(DownloadStore.get("failed"))
        assertEquals(200, DownloadStore.tasks.value.count { it.finished })
        assertTrue(part.exists())
        DownloadStore.clearFailed()
        DownloadStore.settleDisk()
        assertNull(DownloadStore.get("failed"))
        assertFalse(part.exists())
    }

    @Test fun `resuming everything leaves a scheduled download on its schedule`() {
        val later = System.currentTimeMillis() + 3_600_000
        put(task("later").copy(startAt = later), task("now"))
        DownloadService.pauseAll(app)
        assertTrue(DownloadStore.tasks.value.all { it.status == Status.PAUSED })
        DownloadService.resumeAll(app)
        assertEquals("now", DownloadStore.claimNext()!!.id)
        assertNull(DownloadStore.claimNext())
        assertEquals(later, DownloadStore.get("later")!!.startAt)
        assertEquals(later, alarms.scheduledAlarms.minOf { it.triggerAtTime })
        DownloadService.startNow(app, "later")
        assertEquals("later", DownloadStore.claimNext()!!.id)
    }

    @Test fun `Wi-Fi only takes effect the moment it is changed`() {
        Net.wifi.value = false
        put(task("a"))
        val t = DownloadStore.claimNext()!!
        service                                                    // running, on mobile data
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(DownloadStore.current(t))
        Prefs.wifiOnly.value = true
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(Status.QUEUED, DownloadStore.get("a")!!.status)
        assertFalse(Net.downloadsAllowed)
        Prefs.wifiOnly.value = false
        assertTrue(Net.downloadsAllowed)
        assertEquals("a", DownloadStore.claimNext()!!.id)
    }

    @Test fun `only a time that has gone means tomorrow`() {
        fun at(h: Int, m: Int, s: Int) = Calendar.getInstance().apply { set(2026, Calendar.JUNE, 10, h, m, s); set(Calendar.MILLISECOND, 0) }.timeInMillis
        val one = at(13, 0, 0)
        assertEquals(one, Scheduler.nextAt(13, 0, at(12, 59, 29)))
        assertEquals(one, Scheduler.nextAt(13, 0, at(12, 59, 45)))
        assertEquals(one + 86_400_000, Scheduler.nextAt(13, 0, at(13, 0, 1)))
        assertTrue(Scheduler.describe(one, at(12, 59, 45)).startsWith("today at "))
        assertTrue(Scheduler.describe(one + 86_400_000, at(13, 0, 1)).startsWith("tomorrow at "))
    }

    @Test fun `the download list follows a file that is renamed or deleted`() {
        put(task())
        engineMakes("Clip.mp4")
        service.run(DownloadStore.claimNext()!!)
        val f = privateFiles().single()
        val old = Uri.fromFile(f)
        Prefs.setPlayPosition(old.toString(), 5000)
        assertEquals(1, notes.allNotifications.size)
        assertTrue(Library.rename(app, old, f, f.name, "Better name"))
        val t = DownloadStore.get("t")!!
        val now = privateFiles().single()
        assertEquals("Better name.mp4", t.outputName)
        assertEquals(Uri.fromFile(now).toString(), t.outputUri)
        assertEquals(5000L, Prefs.playPosition(t.outputUri!!))
        assertEquals(0L, Prefs.playPosition(old.toString()))
        assertEquals(0, notes.allNotifications.size)             // it pointed at the old name

        // A file that won't go keeps its place in the player and in the list.
        val stuck = File(Library.privateDir(app), "folder.mp4").apply { mkdirs(); File(this, "x").writeText("x") }
        Prefs.setPlayPosition(Uri.fromFile(stuck).toString(), 9)
        assertFalse(Library.delete(app, Uri.fromFile(stuck), stuck))
        assertEquals(9L, Prefs.playPosition(Uri.fromFile(stuck).toString()))

        assertTrue(Library.delete(app, Uri.fromFile(now), now))
        assertNull(DownloadStore.get("t")!!.outputUri)
        assertTrue(DownloadStore.get("t")!!.fileGone)
        assertFalse(Library.exists(app, Uri.fromFile(now)))
        // Another file taking the old name has nothing to do with this entry.
        now.writeText("something else")
        assertNull(DownloadStore.get("t")!!.outputUri)
    }

    @Test fun `a move to Gallery that isn't confirmed leaves the private file alone`() {
        val f = File(Library.privateDir(app), "Keep me.mp4").apply { writeText("film") }
        put(task(status = Status.DONE).copy(outputUri = Uri.fromFile(f).toString(), outputName = f.name))
        media.accept = false
        assertEquals(FileChange.FAILED, Library.moveToGallery(app, f))
        assertEquals("film", f.readText())
        assertEquals(Uri.fromFile(f).toString(), DownloadStore.get("t")!!.outputUri)
        assertTrue(DownloadStore.get("t")!!.privateFile)
        assertEquals(0, media.count)                              // and nothing half-made in Gallery
        media.accept = true
        Prefs.setPlayPosition(Uri.fromFile(f).toString(), 7000)
        assertEquals(FileChange.DONE, Library.moveToGallery(app, f))
        assertFalse(f.exists())
        val t = DownloadStore.get("t")!!
        assertTrue(t.outputUri!!.startsWith("content://media/") && !t.privateFile)
        assertEquals(7000L, Prefs.playPosition(t.outputUri!!))
    }

    @Test fun `each private session has a store of its own`() {
        assertTrue((1..100).map { Browser.newPrivateProfile() }.toSet().size == 100)
        assertTrue(Browser.wipePrivateData())                     // nothing there: nothing left behind
    }

    @Test fun `one site's video is never offered on the next site`() {
        val s = Sniffer()
        s.pageChanged("https://a.example/watch")
        s.offer(Uri.parse("https://cdn-a.example/film.mp4"), "https://a.example/watch")
        assertEquals(1, s.list().size)
        s.pageChanged("https://b.test/page")
        assertTrue(s.list().isEmpty())
        // A last request from the page being left.
        s.offer(Uri.parse("https://cdn-a.example/film2.mp4"), "https://a.example/watch")
        assertTrue(s.list().isEmpty())
        // The new page's own, and one asked for just before it moved on within its own site.
        s.offer(Uri.parse("https://cdn-b.test/film.mp4"), "https://b.test/page")
        s.pageChanged("https://b.test/next")
        assertEquals(listOf("https://cdn-b.test/film.mp4"), s.list().map { it.url })
    }

    @Test fun `an age check is never put down to a VPN`() {
        for (vpn in listOf(true, false)) {
            Net.vpn.value = vpn
            val age = Yt.failure(app, "ERROR: [youtube] x: Sign in to confirm your age. This video may be inappropriate for some users.")
            assertFalse(age.botCheck)
            assertTrue("age-restricted" in age.message!! && "VPN" !in age.message!!)
            val members = Yt.failure(app, "ERROR: [youtube] x: Join this channel to get access to members-only content")
            assertFalse(members.botCheck || "VPN" in members.message!!)
            val bot = Yt.failure(app, "ERROR: [youtube] x: Sign in to confirm you’re not a bot.")
            assertTrue(bot.botCheck)
            assertEquals(vpn, "VPN" in bot.message!!)
        }
        Net.vpn.value = false
    }

    @Test fun `different people's sites are never treated as one`() {
        assertFalse(sameSite("one.github.io", "two.github.io"))
        assertTrue(sameSite("a.one.github.io", "one.github.io"))
        assertFalse(sameSite("10.0.5.6", "192.168.5.6"))
        assertTrue(sameSite("192.168.5.6", "192.168.5.6"))
        assertFalse(sameSite("[2001:db8::1]", "[2001:db8::2]"))
        assertEquals("bbc.co.uk", baseDomain("www.bbc.co.uk"))
        assertEquals("youtube.com", baseDomain("m.youtube.com"))
        assertEquals("github.io", baseDomain("github.io"))
        assertEquals("www.ck", baseDomain("www.ck"))                 // an exception in the list
        assertEquals("shop.foo.ck", baseDomain("a.shop.foo.ck"))     // a wildcard
        assertTrue(AdBlock.toggle("one.github.io"))
        assertFalse(AdBlock.enabled("one.github.io"))
        assertTrue(AdBlock.enabled("two.github.io"))
        // Private mode has its own exceptions, kept nowhere.
        assertTrue(AdBlock.enabled("one.github.io", private = true))
        assertTrue(AdBlock.toggle("news.example.com", private = true))
        assertFalse(AdBlock.enabled("news.example.com", private = true))
        assertTrue(AdBlock.enabled("news.example.com"))
        assertFalse("example.com" in Prefs.adblockOff)
        AdBlock.forgetPrivate()
        assertTrue(AdBlock.enabled("news.example.com", private = true))
        AdBlock.toggle("one.github.io")
    }

    @Test fun `a full phone is neither a login problem nor a reason to download again`() {
        CookieManager.getInstance().setCookie("https://site.example/v", "login=1")
        put(task(private = false))
        engineMakes()
        media.full = true
        service.run(DownloadStore.claimNext()!!)
        val t = DownloadStore.get("t")!!
        assertEquals(Status.FAILED, t.status)
        assertFalse(t.cookies)
        assertTrue("won't be downloaded again" in t.error!!)
        assertEquals(1, runs)
        assertTrue("enough space" in t.error!!)
        assertEquals(0, media.count)
        // Retry only saves.
        media.full = false
        DownloadService.resume(app, "t")
        service.run(DownloadStore.claimNext()!!)
        assertEquals(1, runs)
        assertEquals(Status.DONE, DownloadStore.get("t")!!.status)

        for (local in listOf("ERROR: unable to write data: [Errno 28] No space left on device", "ERROR: Postprocessing: Conversion failed!", "ERROR: unable to open for writing: [Errno 36] File name too long", "ERROR: Unable to download webpage: timed out"))
            assertFalse(local, Yt.mayNeedLogin(local))
        for (remote in listOf("ERROR: HTTP Error 403: Forbidden", "ERROR: Please sign in", "ERROR: This video is only available for registered users", "ERROR: Private video"))
            assertTrue(remote, Yt.mayNeedLogin(remote))
        assertEquals(Yt.NO_SPACE, Yt.failure(app, "ERROR: unable to write data: [Errno 28] No space left on device").message)
    }

    // A real refusal still gets its one go with the login.
    @Test fun `a refusal by the site is tried again with the login`() {
        CookieManager.getInstance().setCookie("https://site.example/v", "login=1")
        put(task())
        var withCookies = false
        engineMakes()
        val make = DownloadService.engine
        DownloadService.engine = { a, b, c -> if ("--cookies" in a.buildCommand()) { withCookies = true; make(a, b, c) } else throw YoutubeDLException("ERROR: HTTP Error 403: Forbidden") }
        service.run(DownloadStore.claimNext()!!)
        assertTrue(withCookies)
        assertEquals(Status.DONE, DownloadStore.get("t")!!.status)
    }

    @Test fun `the shield can't save an exception while blocking is off altogether`() {
        Prefs.adBlock.value = false
        assertFalse(AdBlock.toggle("news.example.com"))
        assertFalse(AdBlock.enabled("news.example.com"))
        Prefs.adBlock.value = true
        assertTrue(AdBlock.enabled("news.example.com"))
    }

    @Test fun `a private download is never named in a notification`() {
        put(task())
        engineMakes("Holiday clip.mp4")
        service.run(DownloadStore.claimNext()!!)
        put(task())
        DownloadService.engine = { _, _, _ -> throw YoutubeDLException("ERROR: gone") }
        service.run(DownloadStore.claimNext()!!)
        put(task(status = Status.RUNNING))
        service.onStartCommand(null, 0, 1)
        val said = noteText() + notes.allNotifications.joinToString { n -> n.publicVersion?.extras.toString() } +
            shadowOf(service).lastForegroundNotification?.extras.toString()
        assertTrue(said.isNotBlank())
        assertFalse("Holiday" in said)
        // An ordinary one is, but not on a locked screen that hides details.
        put(task(private = false))
        service.run(DownloadStore.claimNext()!!)
        val n = notes.getNotification("t".hashCode())
        assertEquals("Holiday clip", n.extras.getString("android.text"))
        assertFalse("Holiday" in n.publicVersion.extras.toString())
    }

    @Test fun `copied details carry no private parts of an address`() {
        val text = "https://jon:secret@cdn.example.com/films/one.mp4?token=abc123&u=jon#frag\nERROR: [vimeo] 998877: see https://x.test/a?sig=zzz (opened /watch?v=ABCDEF)"
        val safe = redact(text)
        for (bad in listOf("secret", "jon", "abc123", "frag", "zzz", "ABCDEF")) assertFalse("$bad in $safe", bad in safe)
        assertTrue("https://cdn.example.com/films/one.mp4?…" in safe && "ERROR: [vimeo] 998877" in safe)
        val private = redact(text, private = true)
        for (bad in listOf("films", "998877", "one.mp4")) assertFalse("$bad in $private", bad in private)
        assertTrue("https://cdn.example.com/…" in private)
    }

    @Test fun `a restart puts the next start time back`() {
        val later = System.currentTimeMillis() + 3_600_000
        put(task("one").copy(startAt = later), task("two").copy(startAt = later + 60_000))
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(listOf(later), alarms.scheduledAlarms.map { it.triggerAtTime })
        // Its time went by while the phone was off: an alarm in a few seconds starts it.
        put(task("one").copy(startAt = System.currentTimeMillis() - 5_000))
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(alarms.scheduledAlarms.single().triggerAtTime - System.currentTimeMillis() < 10_000)
        val receivers = app.packageManager.queryBroadcastReceivers(Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(app.packageName), 0)
        assertEquals(listOf("uk.jj.grab.RestartReceiver"), receivers.map { it.activityInfo.name })
    }

    @Test fun `a refused start is asked for again and said out loud`() {
        put(task())
        DownloadService.start = { throw IllegalStateException("not allowed") }
        DownloadService.kick(app)
        assertTrue(DownloadStore.startRefused.value)
        assertEquals(Status.QUEUED, DownloadStore.get("t")!!.status)
        assertTrue(alarms.scheduledAlarms.single().triggerAtTime - System.currentTimeMillis() < 10_000)
        assertEquals(0, notes.allNotifications.size)
        AlarmReceiver().onReceive(app, Intent())                  // refused again, by alarm this time
        assertEquals(1, notes.allNotifications.size)
        assertTrue(alarms.scheduledAlarms.single().triggerAtTime - System.currentTimeMillis() > 10 * 60_000)
        // Opened later: it starts, once, and all of that is cleared away.
        var started = 0
        DownloadService.start = { started++ }
        DownloadService.wake(app)
        assertEquals(1, started)
        engineMakes()
        service.onStartCommand(null, 0, 1)
        assertFalse(DownloadStore.startRefused.value)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun `minutes and seconds only go up to 59`() {
        assertEquals(119, Yt.parseClock("1:59"))
        assertNull(Yt.parseClock("1:60"))
        assertNull(Yt.parseClock("1:90"))
        assertNull(Yt.parseClock("1:61:00"))
        assertEquals(150, Yt.parseClock("150"))
        assertEquals(5400, Yt.parseClock("90:00"))
    }

    @Test fun `long names fit on the phone in any language`() {
        for (title in listOf("日本語の長い題名".repeat(20), "👨‍👩‍👧‍👦".repeat(40), "é".repeat(400), "🎬 film ".repeat(60))) {
            val name = safeName(title)!!
            assertTrue(name.toByteArray().size <= NAME_BYTES)
            assertTrue(title.startsWith(name))
            assertFalse(name.last().isHighSurrogate() || name.endsWith('\u200D'))
            val dir = File(app.cacheDir, "names").apply { mkdirs() }
            repeat(12) {
                val f = File(app.cacheDir, "$name.mp4").apply { writeText("x") }
                val (uri, saved) = Library.keepPrivate(dir, f, { true }) { _, _ -> false }
                assertTrue(File(uri.path!!).isFile && saved.endsWith(".mp4"))
            }
        }
        assertEquals("👨‍👩‍👧‍👦", fitBytes("👨‍👩‍👧‍👦👨‍👩‍👧‍👦", 30))
        assertEquals("a film", safeName("..a film. "))
    }
}
