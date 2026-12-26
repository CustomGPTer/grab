package uk.jj.grab

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import androidx.activity.ComponentActivity
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** One test for each fault put right in 2.2.6, so none of them can come back unnoticed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FixesTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val crashed = object : RenderProcessGoneDetail() { override fun didCrash() = true; override fun rendererPriorityAtExit() = 0 }

    @Before fun setUp() {
        Prefs.init(app); Places.init(app)
        DownloadStore.incomingUrl.value = null
        MainActivity.openingOff = true
    }

    private fun browser(url: String) = Browser(Robolectric.buildActivity(ComponentActivity::class.java).setup().get(), url)
    private fun shared(text: String, flags: Int = 0): String? {
        Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).addFlags(flags)).create()
        return DownloadStore.incomingUrl.value.also { DownloadStore.incomingUrl.value = null }
    }

    /** Android ends the whole app, downloads and all, unless it is told the crash has been dealt with. */
    @Test fun aCrashedPageDoesNotCloseGrab() {
        val b = browser("https://example.com/a")
        assertTrue(shadowOf(b.webView).webViewClient.onRenderProcessGone(b.webView, crashed))
    }

    @Test fun aPageWithNoTitleDoesNotKeepTheLastOnes() {
        val b = browser("https://example.com/a"); val c = shadowOf(b.webView).webViewClient
        c.onPageStarted(b.webView, "https://example.com/a", null)
        shadowOf(b.webView).webChromeClient.onReceivedTitle(b.webView, "First page")
        assertEquals("First page", b.title.value)
        c.onPageStarted(b.webView, "https://example.com/a", null)              // the same page again keeps its name
        assertEquals("First page", b.title.value)
        c.onPageStarted(b.webView, "https://example.com/b", null)
        assertEquals("", b.title.value)
    }

    @Test fun aSharedLinkLosesThePunctuationAfterIt() {
        assertEquals("https://example.com/a", shared("Have a look at https://example.com/a."))
        assertEquals("https://example.com/a", shared("(it's at https://example.com/a), honestly"))
        assertEquals("https://example.com/a?x=1&y=2", shared("https://example.com/a?x=1&y=2"))
        assertEquals("https://en.wikipedia.org/wiki/Snooker_(game)", shared("See https://en.wikipedia.org/wiki/Snooker_(game)."))
    }

    @Test fun openingFromRecentAppsDoesNotRepeatAnOldShare() {
        assertNull(shared("https://example.com/a", Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertEquals("https://example.com/a", shared("https://example.com/a"))
    }

    @Test fun theScreenMayGoOffOnceAVideoIsPaused() {
        val a = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, Uri.fromFile(File(app.filesDir, "v.mp4")), "v")).create().get()
        val p = PlayerActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(a) as ExoPlayer
        fun awake() = shadowOf(Looper.getMainLooper()).idle().let { a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0 }
        assertTrue("kept on while it plays", a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
        p.pause()
        assertFalse("may go off once paused", awake())
    }

    /** The page comes back in a new web view. One that keeps stopping is closed, not tried for ever. */
    @Test fun aCrashedPageIsOpenedAgainOnce() {
        android.os.SystemClock.sleep(60_000)
        val c = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).create()
        val a = c.get()
        fun now() = MainActivity::class.java.getDeclaredMethod("getNormal").apply { isAccessible = true }.invoke(a) as Browser
        val first = now()
        first.load("https://example.com/a"); first.url.value = "https://example.com/a"
        assertTrue(shadowOf(first.webView).webViewClient.onRenderProcessGone(first.webView, crashed))
        val second = now()
        assertTrue("a new browser", second !== first)
        assertTrue(shadowOf(first.webView).wasDestroyCalled())
        assertFalse(second.home.value)
        assertEquals("https://example.com/a", second.url.value)
        second.resume()
        assertEquals("https://example.com/a", shadowOf(second.webView).lastLoadedUrl)
        assertEquals("That page stopped working, so it was opened again", second.notes.tryReceive().getOrNull())
        shadowOf(second.webView).webViewClient.onRenderProcessGone(second.webView, crashed)
        val third = now()
        assertTrue("left on the home page", third !== second && third.home.value)
        assertEquals("That page keeps stopping, so it was closed", third.notes.tryReceive().getOrNull())
    }

    /** wdrmaus.de is a real site, and those three letters in its name don't make a video protected. */
    @Test fun aSiteNameIsNotMistakenForProtection() {
        fun why(line: String) = Yt.failure(app, line).message.orEmpty()
        assertEquals("The site says this page or video no longer exists (404).", why("ERROR: Unable to download webpage https://www.wdrmaus.de/x: HTTP Error 404: Not Found"))
        assertEquals("The site says this page or video no longer exists (404).", why("ERROR: https://example.com/george.html: HTTP Error 404: Not Found"))
        assertTrue("DRM" in why("ERROR: This video is DRM protected"))
        assertTrue("region" in why("ERROR: This video is geo-restricted"))
        assertFalse(Yt.mayNeedLogin("ERROR: This video is DRM protected"))
    }
}
