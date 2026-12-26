package uk.jj.grab

import androidx.compose.foundation.layout.fillMaxSize
import android.Manifest
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.textclassifier.TextClassifier
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var normalBrowser by mutableStateOf<Browser?>(null)
    private val normal: Browser get() = checkNotNull(normalBrowser)

    /** The private-mode browser, while private mode is on. It has its own cookies, wiped when it is closed. */
    private var privateBrowser by mutableStateOf<Browser?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Browser.wipePrivateData()          // anything private mode left behind if Grab was closed abruptly

        // After Android has closed the app in the background, come back to the page that was open;
        // otherwise start where the setting says.
        val start = savedInstanceState?.getString(KEY_URL) ?: when (Prefs.startPage.value) {
            Prefs.START_GOOGLE -> Browser.GOOGLE
            Prefs.START_LAST -> Prefs.lastUrl.ifBlank { null }
            else -> null                    // Grab's own home page
        }
        normalBrowser = make(start)

        // A shared link is acted on once, not again each time Android rebuilds the screen.
        if (savedInstanceState == null) handleIntent(intent)

        // Animated opening on a cold start from the launcher (not for shared links).
        val firstStart = savedInstanceState == null && !openingOff && intent?.action == Intent.ACTION_MAIN
        setContent {
            var opening by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(firstStart) }
            GrabTheme {
              Box(Modifier.fillMaxSize()) {
                GrabApp(
                    browser = privateBrowser ?: normal,
                    privateOn = privateBrowser != null,
                    setPrivate = ::setPrivate,
                    onClearBrowserData = ::clearBrowserData,
                    onThemeChanged = {
                        // Rebuild the screen so the window and the web pages pick the new light/dark choice up at once.
                        App.applyTheme(this@MainActivity)
                        recreate()
                    },
                )
                if (opening) OpeningScreen("Grab", "Video and audio downloader", MaterialTheme.colorScheme.background, MaterialTheme.colorScheme.onBackground,
                    androidx.compose.ui.graphics.Color(0xFF14B8A6), androidx.compose.ui.graphics.Color(0xFF0F766E), onFinished = { opening = false })
              }
            }
        }
    }

    private fun make(start: String?, profile: String? = null): Browser =
        Browser(this, start, profile).also { b -> b.onGone = { replace(b) } }

    private var lastGone = 0L

    /**
     * A browser's page ended without warning, and its web view can't be used again. Put a new one in its place, on the
     * same page: at once if it is on screen, otherwise when it next is. A page that does it again straight away is left
     * closed rather than tried for ever.
     */
    private fun replace(old: Browser) {
        val wasPrivate = old === privateBrowser
        if (isFinishing || isDestroyed || (!wasPrivate && old !== normalBrowser)) return old.destroy()
        val fresh = try { make(null, old.profile) } catch (_: Throwable) { null } ?: return old.destroy()
        val page = old.url.value.takeIf { !old.home.value && it.startsWith("http") }
        val shown = old === (privateBrowser ?: normal)
        if (wasPrivate) {
            Cookies.privateSession = old.profile?.let { Cookies.PrivateSession(it, fresh.cookieJar) }
            privateBrowser = fresh
        } else normalBrowser = fresh
        old.destroy()
        if (page == null) return
        if (!shown) return fresh.openLater(page)
        val now = SystemClock.elapsedRealtime()
        val again = lastGone > 0 && now - lastGone < 15_000
        lastGone = now
        if (again) { fresh.notes.trySend("That page keeps stopping, so it was closed"); return }
        fresh.openLater(page)
        fresh.notes.trySend("That page stopped working, so it was opened again")
    }

    /** Clears the normal browser and, if private mode is on, that one too. [say] is told what really happened. */
    private fun clearBrowserData(say: (String) -> Unit) {
        val private = privateBrowser
        normal.clearData { ok ->
            if (private == null) say(if (ok) "Browser data cleared" else CLEAR_FAILED)
            else private.clearData { alsoOk ->
                say(if (ok && alsoOk) "Browser data cleared, including private mode" else CLEAR_FAILED)
            }
        }
    }

    /** Turns private mode on or off, and says so once it is true. */
    private fun setPrivate(on: Boolean, say: (String) -> Unit) {
        if (on) {
            if (privateBrowser != null) return say("Private mode is already on")
            if (!Browser.privateModeSupported()) return say("Private mode needs a newer Android System WebView on this phone")
            say(try {
                normal.pause()
                AdBlock.forgetPrivate()
                val profile = Browser.newPrivateProfile()
                val b = make(null, profile)
                Cookies.privateSession = Cookies.PrivateSession(profile, b.cookieJar)
                privateBrowser = b
                "Private mode on"
            } catch (e: Throwable) {
                Browser.wipePrivateData()
                "Private mode could not start on this phone"
            })
            return
        }
        val b = privateBrowser ?: return say("Private mode is already off")
        privateBrowser = null
        Cookies.privateSession = null
        AdBlock.forgetPrivate()
        // Empty it first, while it can still be asked whether it is empty; then take the whole store away.
        b.wipeStores { empty ->
            b.destroy()
            removeStore(0) { gone ->
                say(
                    when {
                        gone -> "Private mode off. Its cookies and logins have been wiped."
                        empty -> "Private mode off. Its cookies and logins have been cleared; the rest goes when Grab next starts."
                        else -> "Private mode off, but its data couldn't be cleared yet. Close Grab and open it again to finish."
                    }
                )
            }
        }
    }

    // A private store can only be deleted once its web view has fully gone, so try now and again shortly after.
    private fun removeStore(tries: Int, done: (Boolean) -> Unit) {
        if (Browser.wipePrivateData(keep = Cookies.privateSession?.id)) return done(true)
        if (tries >= 4) return done(false)
        window.decorView.postDelayed({ removeStore(tries + 1, done) }, 400L * (tries + 1))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The phone switched between light and dark without the screen being rebuilt: re-read the theme.
        theme.applyStyle(R.style.Theme_Grab, true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        (privateBrowser ?: normal).resume()
        Yt.checkDaily(applicationContext)
        // Carry on with anything that was queued or interrupted last time.
        DownloadService.wake(this)
    }

    override fun onStop() {
        normal.pause()
        privateBrowser?.pause()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!normal.home.value && normal.url.value.isNotBlank()) outState.putString(KEY_URL, normal.url.value)
    }

    override fun onDestroy() {
        privateBrowser?.destroy()
        privateBrowser = null
        Cookies.privateSession = null
        AdBlock.forgetPrivate()
        normal.destroy()
        Browser.wipePrivateData()
        super.onDestroy()
    }

    // The clipboard can only be looked at while Grab has the screen.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && Prefs.offerCopied.value) checkClipboard()
    }

    /**
     * If a link was copied in another app since Grab last looked, offer to download it.
     * The clipboard's description is checked first, so Android's "pasted from clipboard" notice
     * only appears when there is a fresh entry that looks like a web address.
     */
    private fun checkClipboard() {
        try {
            val clipboard = getSystemService(ClipboardManager::class.java) ?: return
            val d = clipboard.primaryClipDescription ?: return
            if (d.label?.toString() == OWN_CLIP) return                                   // something Grab copied itself
            if (!d.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) && !d.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)) return
            val stamp = d.timestamp
            if (stamp == 0L || stamp == Prefs.lastClipStamp) return           // already seen
            Prefs.lastClipStamp = stamp
            if (Build.VERSION.SDK_INT >= 31 && d.classificationStatus == ClipDescription.CLASSIFICATION_COMPLETE &&
                d.getConfidenceScore(TextClassifier.TYPE_URL) < 0.5f) return   // Android says it is not a web address
            val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString() ?: return
            val url = linkIn(text) ?: return
            DownloadStore.copiedUrl.value = url
        } catch (_: Exception) { /* clipboard not readable right now */ }
    }

    /** Text shared to Grab from another app: take the first web address in it. */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        // Opened from the recent apps list: Android hands over the last request again, which has been dealt with.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = linkIn(text) ?: return
        DownloadStore.incomingUrl.value = url
    }

    companion object {
        @JvmStatic var openingOff = false
        const val KEY_URL = "browser_url"
        private const val CLEAR_FAILED = "Some browser data couldn't be cleared. Close Grab, open it and try again."
    }
}

@Composable
fun GrabTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val choice by Prefs.theme.flow.collectAsStateWithLifecycle()
    val dark = when (choice) {
        Prefs.THEME_DARK -> true
        Prefs.THEME_LIGHT -> false
        else -> isSystemInDarkTheme()
    }
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private enum class Tab(val label: String, val icon: Int?) {
    BROWSER("Browser", R.drawable.ic_globe),
    DOWNLOADS("Downloads", R.drawable.ic_download),
    FILES("Files", R.drawable.ic_folder),
    SETTINGS("Settings", null),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GrabApp(
    browser: Browser,
    privateOn: Boolean,
    setPrivate: (Boolean, (String) -> Unit) -> Unit,
    onClearBrowserData: ((String) -> Unit) -> Unit,
    onThemeChanged: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableIntStateOf(Tab.BROWSER.ordinal) }
    // What is ticked in Downloads or Files; each tab starts with nothing ticked.
    val sel = remember(tab) { Selection() }
    BackHandler(enabled = sel.on) { sel.clear() }
    var target by remember { mutableStateOf<Target?>(null) }
    var showHistory by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<CopyDetails?>(null) }
    val tasks by DownloadStore.tasks.collectAsStateWithLifecycle()
    val openCount = tasks.count { it.open }
    val home by browser.home.collectAsStateWithLifecycle()
    val pageUrl by browser.url.collectAsStateWithLifecycle()
    val bookmarks by Places.bookmarks.collectAsStateWithLifecycle()

    fun say(text: String) { scope.launch { snack.showSnackbar(text) } }

    // Notification permission (Android 13+) so download progress is visible.
    val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // A link arriving from the share sheet.
    val incoming by DownloadStore.incomingUrl.collectAsStateWithLifecycle()
    LaunchedEffect(incoming) {
        incoming?.let {
            target = Target(it, userAgent = browser.userAgent)
            tab = Tab.DOWNLOADS.ordinal
            DownloadStore.incomingUrl.value = null
        }
    }

    // A link copied in another app: offer it, once. A newer one takes the place of an offer still on screen.
    val busy by rememberUpdatedState(target != null)
    LaunchedEffect(Unit) {
        DownloadStore.copiedUrl.filterNotNull().collectLatest { url ->
            DownloadStore.copiedUrl.value = null           // taken; it must not be offered again
            if (busy) return@collectLatest
            val result = snack.showSnackbar("Download the link you copied? ${hostOf(url) ?: ""}", actionLabel = "Download", duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) target = Target(url, userAgent = browser.userAgent)
        }
    }

    LaunchedEffect(browser) { for (note in browser.notes) say(note) }

    // Pop-ups and redirects the browser stopped: say so, and let the user open one if it was wanted.
    LaunchedEffect(browser) {
        browser.blocked.collect { url ->
            snack.currentSnackbarData?.dismiss()
            scope.launch {
                val result = snack.showSnackbar("Pop-up blocked: ${hostOf(url) ?: "unknown site"}", actionLabel = "Open", duration = SnackbarDuration.Short)
                if (result == SnackbarResult.ActionPerformed) browser.load(url)
            }
        }
    }

    // The menu on the browser's address bar.
    val browserMenu: @Composable () -> Unit = {
        var open by remember { mutableStateOf(false) }
        val onPage = !home && pageUrl.startsWith("http")
        val saved = bookmarks.any { it.url == pageUrl }
        Box {
            IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Menu") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text("Back") }, enabled = !home, onClick = { open = false; browser.back() })
                DropdownMenuItem(text = { Text("Forward") }, onClick = { open = false; browser.forward() })
                if (onPage) DropdownMenuItem(
                    text = { Text(if (saved) "Remove from home page" else "Add to home page") },
                    onClick = {
                        open = false
                        if (saved) { Places.removeBookmark(pageUrl); say("Removed from home page") }
                        else { Places.addBookmark(browser.title.value, pageUrl); say("Added to home page") }
                    },
                )
                DropdownMenuItem(text = { Text("History") }, onClick = { open = false; showHistory = true })
                DropdownMenuItem(
                    text = { Text(if (privateOn) "Leave private mode" else "Private mode") },
                    onClick = { open = false; setPrivate(!privateOn, ::say) },
                )
                HorizontalDivider()
                // For a page left dimmed and dead by one of its own pop-ups.
                DropdownMenuItem(text = { Text("Remove page overlay") }, enabled = onPage, onClick = {
                    open = false
                    browser.removeOverlay { n ->
                        say(if (n > 0) "Removed $n overlay${if (n == 1) "" else "s"}. Reloading the page brings them back." else "Nothing found covering this page")
                    }
                })
                DropdownMenuItem(text = { Text("Copy page report") }, enabled = onPage, onClick = {
                    open = false
                    browser.report { full, safe -> details = CopyDetails("Page report", full, safe) }
                })
            }
        }
    }

    Scaffold(
        topBar = {
            // The browser tab has its own address bar; the others get a plain title bar.
            if (sel.on) SelectBar(sel)
            else if (tab != Tab.BROWSER.ordinal) TopAppBar(title = { Text(Tab.entries[tab].label) })
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t.ordinal,
                        onClick = { tab = t.ordinal },
                        label = { Text(if (t == Tab.DOWNLOADS && openCount > 0) "${t.label} ($openCount)" else t.label, maxLines = 1) },
                        icon = {
                            if (t.icon != null) Icon(painterResource(t.icon), contentDescription = null)
                            else Icon(Icons.Filled.Settings, contentDescription = null)
                        },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { padding ->
        when (Tab.entries[tab]) {
            Tab.BROWSER -> BrowserScreen(padding, browser, browserMenu, ::say) { target = it }
            Tab.DOWNLOADS -> DownloadsScreen(padding, ::say, sel) { target = Target(it, userAgent = browser.userAgent) }
            Tab.FILES -> FilesScreen(padding, sel) { say(it) }
            Tab.SETTINGS -> SettingsScreen(padding, { onClearBrowserData(::say) }, onThemeChanged) { say(it) }
        }
    }

    target?.let { t ->
        DownloadSheet(
            target = t,
            onDismiss = { target = null },
            onQueued = { what ->
                target = null
                tab = Tab.DOWNLOADS.ordinal
                say("Queued: $what")
            },
            onOpenInBrowser = { url ->
                target = null
                browser.load(url)
                tab = Tab.BROWSER.ordinal
            },
        )
    }

    details?.let { d -> CopyDetailsDialog(d) { details = null } }

    if (showHistory) HistoryDialog(onDismiss = { showHistory = false }) { url ->
        showHistory = false
        browser.load(url)
    }
}

/** Every page visited (outside private mode), newest first. */
@Composable
private fun HistoryDialog(onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    val history by Places.history.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("History") },
        text = {
            if (history.isEmpty()) Text("No pages visited yet. Pages opened in private mode are never listed here.")
            else LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(history, key = { it.url }) { place ->
                    Column(Modifier.fillMaxWidth().clickable { onOpen(place.url) }.padding(vertical = 8.dp)) {
                        Text(place.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            hostOf(place.url) ?: place.url, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = { if (history.isNotEmpty()) TextButton(onClick = { Places.clearHistory() }) { Text("Clear") } },
    )
}

/** Shown in place of an empty list. */
@Composable
fun EmptyState(title: String, body: String) {
    Column(Modifier.fillMaxWidth().padding(32.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(body, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
    }
}

/** Technical details on offer for copying: [full] as they are, [safe] with addresses cut down and nothing personal. */
data class CopyDetails(val title: String, val full: String, val safe: String)

/** Shows what is about to be copied. Private parts are left out unless they are asked for. */
@Composable
fun CopyDetailsDialog(d: CopyDetails, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var everything by remember(d) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(d.title) },
        text = {
            Column {
                Text(
                    if (everything) "Includes full web addresses, which can hold sign-in details and show what you were watching."
                    else "Web addresses have been shortened so nothing private is copied.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    if (everything) d.full else d.safe, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp).weight(1f, fill = false).heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                )
                if (d.full != d.safe) Row(
                    Modifier.fillMaxWidth().toggleable(value = everything, role = Role.Checkbox) { everything = it }.padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = everything, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                    Text("Include everything", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = { TextButton(onClick = { copyText(ctx, if (everything) d.full else d.safe); onDismiss() }) { Text("Copy") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
