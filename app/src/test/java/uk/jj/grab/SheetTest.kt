package uk.jj.grab

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The download sheet on a phone held sideways with the text at twice its size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w640dp-h360dp-xhdpi")
class SheetTest {
    @get:Rule val compose = createComposeRule()

    private fun small(content: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent {
        val d = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(d.density, 2f)) {
            Box(Modifier.width(360.dp).height(300.dp)) { content() }
        }
    }

    @Test fun `the buttons stay on screen and everything else can be scrolled to`() {
        var tapped = false
        small {
            SheetFrame(actions = {
                TextButton(onClick = { }) { Text("Cancel") }
                TextButton(onClick = { }) { Text("Rename") }
                Button(onClick = { tapped = true }) { Text("Download") }
            }) { repeat(12) { Text("Quality $it") } }
        }
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Rename").assertIsDisplayed()
        compose.onNodeWithText("Download").assertIsDisplayed().performClick()
        assertTrue(tapped)
        compose.onNodeWithText("Quality 11").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Download").assertIsDisplayed()
    }

    @Test fun `a long list keeps its Download button and its qualities in reach`() {
        var got = 0
        small {
            PlaylistPicker(Lookup.Playlist("List", (1..80).map { Entry("https://x.test/$it", "Video $it", 60) }), above = { Column { Text("Heading") } }) { e, _ -> got = e.size }
        }
        compose.onNodeWithText("Quality").assertIsDisplayed()
        compose.onNodeWithText("Download 80 videos").assertIsDisplayed().performClick()
        assertEquals(80, got)
    }

    // With room to spare the buttons sit right under the content rather than at the foot of the screen.
    @Test fun `a short sheet stays short`() {
        compose.setContent { Box(Modifier.width(360.dp).height(340.dp)) { SheetFrame(actions = { Button(onClick = { }) { Text("Download") } }) { Text("One line") } } }
        val y = compose.onNodeWithText("Download").fetchSemanticsNode().positionInRoot.y / 2      // xhdpi
        assertTrue("$y", y < 80)
    }
}
