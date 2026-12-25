package uk.jj.grab

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * What is ticked in a list, for deleting several things at once. A long press ticks the first one; from then on a tap
 * ticks or unticks, until nothing is ticked. The list says what it is showing ([show]), so nothing out of sight is ever
 * counted, picked by "Select all" or deleted.
 */
@Stable
class Selection {
    var keys by mutableStateOf(emptySet<String>()); private set

    private var shown by mutableStateOf(emptySet<String>())

    /** Delete was tapped: the list asks before doing it. */
    var asking by mutableStateOf(false)

    val on: Boolean get() = keys.isNotEmpty()
    val everything: Boolean get() = on && shown.all { it in keys }

    operator fun contains(key: String) = key in keys

    fun toggle(key: String) { keys = if (key in keys) keys - key else keys + key }

    /** Ticks everything the list shows, or clears the lot when it is all ticked already. */
    fun all() { if (everything) clear() else keys = shown }

    fun clear() { keys = emptySet(); asking = false }

    /** The list changed: anything no longer in it is no longer ticked. */
    fun show(rows: Collection<String>) {
        shown = rows.toSet()
        if (keys.any { it !in shown }) keys = keys.filter { it in shown }.toSet()
        if (!on) asking = false
    }
}

/**
 * Makes a row one that a long press ticks. While choosing, a tap ticks or unticks it; otherwise a tap does [onOpen]
 * (rows that open nothing leave taps alone).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.pickable(sel: Selection, key: String, shape: Shape = RectangleShape, onOpen: (() -> Unit)? = null): Modifier {
    val haptic = LocalHapticFeedback.current
    val open by rememberUpdatedState(onOpen)
    val hold = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); sel.toggle(key) }
    if (!sel.on && onOpen == null) return clip(shape)
        .pointerInput(sel, key) { detectTapGestures(onLongPress = { hold() }) }
        .semantics(mergeDescendants = true) { onLongClick("Select") { hold(); true } }
    return clip(shape).combinedClickable(
        role = if (sel.on) Role.Checkbox else null,
        onLongClickLabel = if (sel.on) null else "Select",
        onLongClick = hold,
        onClick = { if (sel.on) sel.toggle(key) else open?.invoke() },
    ).then(if (sel.on) Modifier.semantics { toggleableState = ToggleableState(key in sel) } else Modifier)
}

/** A row's colour while it is ticked: [base] with a wash of the theme's own colour, so the text on it reads as before. */
@Composable
fun pickedColor(base: Color): Color = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f).compositeOver(base)

/** The round tick over a picture while choosing: filled when ticked. */
@Composable
fun Tick(on: Boolean, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    Box(
        modifier.size(24.dp).clip(CircleShape).background(if (on) c.primary else Color(0x73000000)).border(2.dp, Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) { if (on) Icon(Icons.Filled.Check, contentDescription = null, tint = c.onPrimary, modifier = Modifier.size(16.dp)) }
}

/** Takes the place of the title bar while choosing: how many are ticked, Select all and Delete. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectBar(sel: Selection) = TopAppBar(
    navigationIcon = { IconButton(onClick = { sel.clear() }) { Icon(Icons.Filled.Close, contentDescription = "Stop selecting") } },
    title = { Text("${sel.keys.size} selected", maxLines = 1, overflow = TextOverflow.Ellipsis) },
    actions = {
        TextButton(onClick = { sel.all() }) { Text(if (sel.everything) "Select none" else "Select all") }
        IconButton(onClick = { sel.asking = true }) { Icon(Icons.Filled.Delete, contentDescription = "Delete selected") }
    },
    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
)

/** Asks before ticked downloads leave the list. Their saved files stay unless the box is ticked. [saved]: how many have one. */
@Composable
fun DeleteDownloadsDialog(picked: List<Task>, saved: Int, onDismiss: () -> Unit, onDelete: (files: Boolean) -> Unit) {
    val n = picked.size
    // A failed one can still carry on from what it has, until it is taken off the list.
    val unfinished = picked.count { !it.finished }
    var files by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (n == 1) "Delete this download?" else "Delete $n downloads?") },
        text = {
            Column {
                Text(if (n == 1) "It will be taken off this list." else "They will be taken off this list.")
                if (unfinished > 0) Text(
                    if (n == 1) "It hasn't finished, so what it has so far will go." else "$unfinished ${if (unfinished == 1) "hasn't" else "haven't"} finished. What ${if (unfinished == 1) "it has" else "they have"} so far will go.",
                    modifier = Modifier.padding(top = 8.dp),
                )
                if (saved > 0) Row(
                    Modifier.fillMaxWidth().padding(top = 12.dp).toggleable(files, role = Role.Checkbox) { files = it }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = files, onCheckedChange = null)
                    Text(if (saved == 1) "Also delete the saved file from this phone" else "Also delete the $saved saved files from this phone", modifier = Modifier.padding(start = 12.dp))
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDelete(files) }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
