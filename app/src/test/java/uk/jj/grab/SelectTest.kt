package uk.jj.grab

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Long press to choose several downloads or files, Select all, and Delete. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-xhdpi")
class SelectTest {
    @get:Rule val ui = createComposeRule()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()
    private val said = mutableListOf<String>()

    @Before fun setUp() {
        Prefs.init(ctx)
        DownloadStore.setForTest(emptyList(), File(ctx.cacheDir, "tmp").apply { mkdirs() })
        Library.privateDir(ctx).listFiles()?.forEach { it.delete() }
    }

    private fun private(name: String) = File(Library.privateDir(ctx), name).apply { writeText("x".repeat(2000)) }
    private fun done(id: String, uri: String?, status: Status = Status.DONE) =
        Task(id, "https://a.test/$id", "Title $id", status = status, outputUri = uri, outputName = "$id.mp4", created = 1000L + id.hashCode())

    private fun downloads() = ui.setContent {
        val sel = remember { Selection() }
        Column { if (sel.on) SelectBar(sel); DownloadsScreen(PaddingValues(), { said += it }, sel) { } }
    }

    private fun files() {
        ui.setContent { val sel = remember { Selection() }; Column { if (sel.on) SelectBar(sel); FilesScreen(PaddingValues(), sel) { said += it } } }
        tap("Private")
    }

    private fun hold(text: String) { ui.onNodeWithText(text).performTouchInput { longClick() }; ui.waitForIdle() }
    private fun tap(text: String) { ui.onNodeWithText(text).performClick(); ui.waitForIdle() }
    private fun until(what: () -> Boolean) = ui.waitUntil(5000) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); what() }

    @Test fun `long press, tap and Select all clear the download list`() {
        DownloadStore.setForTest(listOf(done("a", null), done("b", null), done("c", null, Status.FAILED)))
        downloads()
        ui.onAllNodesWithContentDescription("Remove from list").assertCountEquals(3)
        hold("Title a")
        ui.onNodeWithText("1 selected").assertIsDisplayed()
        // The row's own buttons and the + are out of the way, so a tap can only tick.
        ui.onAllNodesWithContentDescription("Remove from list").assertCountEquals(0)
        ui.onAllNodesWithContentDescription("Paste a link").assertCountEquals(0)
        tap("Title b"); ui.onNodeWithText("2 selected").assertIsDisplayed()
        tap("Title b"); ui.onNodeWithText("1 selected").assertIsDisplayed()
        tap("Select all"); ui.onNodeWithText("3 selected").assertIsDisplayed()
        ui.onNodeWithContentDescription("Delete selected").performClick()
        ui.onNodeWithText("Delete 3 downloads?").assertIsDisplayed()
        ui.onAllNodesWithText("Also delete", substring = true).assertCountEquals(0)
        tap("Delete")
        until { DownloadStore.tasks.value.isEmpty() }
        ui.onNodeWithText("Nothing queued").assertIsDisplayed()
        until { said.isNotEmpty() }
        assertEquals(listOf("3 downloads deleted"), said)
    }

    @Test fun `saved files stay unless the box is ticked`() {
        val a = private("a.mp4"); val b = private("b.mp4")
        DownloadStore.setForTest(listOf(done("a", Uri.fromFile(a).toString()), done("b", Uri.fromFile(b).toString())))
        downloads()
        hold("Title a")
        ui.onNodeWithContentDescription("Delete selected").performClick()
        until { ui.onAllNodesWithText("Also delete the saved file from this phone").fetchSemanticsNodes().isNotEmpty() }
        tap("Delete")
        until { DownloadStore.get("a") == null }
        assertTrue(a.exists())
        hold("Title b")
        ui.onNodeWithContentDescription("Delete selected").performClick()
        until { ui.onAllNodesWithText("Also delete the saved file from this phone").fetchSemanticsNodes().isNotEmpty() }
        tap("Also delete the saved file from this phone"); tap("Delete")
        until { !b.exists() }
        assertNull(DownloadStore.get("b")); assertTrue(a.exists())
    }

    @Test fun `one that goes while choosing is no longer counted`() {
        DownloadStore.setForTest(listOf(done("a", null), done("b", null)))
        downloads()
        hold("Title a"); tap("Title b")
        ui.runOnIdle { DownloadStore.remove("a") }; ui.waitForIdle()
        ui.onNodeWithText("1 selected").assertIsDisplayed()
        ui.runOnIdle { DownloadStore.remove("b") }; ui.waitForIdle()
        ui.onAllNodesWithText("selected", substring = true).assertCountEquals(0)
    }

    @Test fun `a part-finished download goes with what it had`() {
        val tmp = File(ctx.cacheDir, "tmp"); File(tmp, "p").apply { mkdirs() }.resolve("x.part").writeText("half")
        DownloadStore.setForTest(listOf(done("p", null, Status.PAUSED), done("k", null)))
        assertEquals(0, DownloadService.discard(ctx, setOf("p"), files = true))
        DownloadStore.settleDisk()
        assertFalse(File(tmp, "p").exists()); assertEquals(listOf("k"), DownloadStore.tasks.value.map { it.id })
    }

    @Test fun `one, several or all files are deleted, and the list knows`() {
        val f = (1..4).map { private("clip$it.mp4") }
        DownloadStore.setForTest(listOf(done("a", Uri.fromFile(f[0]).toString())))
        files()
        until { ui.onAllNodesWithText("clip", substring = true).fetchSemanticsNodes().size == 4 }
        hold("clip1.mp4"); tap("clip2.mp4")
        ui.onNodeWithText("2 selected").assertIsDisplayed()
        ui.onNodeWithContentDescription("Delete selected").performClick()
        ui.onNodeWithText("Delete 2 files?").assertIsDisplayed()
        tap("Delete")
        until { !f[0].exists() && !f[1].exists() && ui.onAllNodesWithText("clip", substring = true).fetchSemanticsNodes().size == 2 }
        assertTrue(f[2].exists() && f[3].exists()); assertTrue(DownloadStore.get("a")!!.fileGone)
        hold("clip3.mp4"); tap("Select all")
        ui.onNodeWithContentDescription("Delete selected").performClick(); tap("Delete")
        until { ui.onAllNodesWithText("No private files").fetchSemanticsNodes().isNotEmpty() }
        assertFalse(f[2].exists() || f[3].exists())
    }

    @Test fun `the three dots keep the same options, choosing or not`() {
        private("clip1.mp4"); private("clip2.mp4")
        files()
        until { ui.onAllNodesWithText("clip", substring = true).fetchSemanticsNodes().size == 2 }
        for (choosing in listOf(false, true)) {
            if (choosing) hold("clip2.mp4")
            ui.onAllNodesWithContentDescription("More").assertCountEquals(2)
            ui.onAllNodesWithContentDescription("More").onFirst().performClick(); ui.waitForIdle()
            listOf("Move to Gallery", "Rename", "Delete").forEach { ui.onNode(hasText(it) and hasClickAction()).assertIsDisplayed() }
            // It acts on that one file, whatever else is ticked.
            ui.onNode(hasText("Delete") and hasClickAction()).performClick(); ui.waitForIdle()
            ui.onNodeWithText("Delete this file?").assertIsDisplayed()
            tap("Cancel")
        }
    }
}
