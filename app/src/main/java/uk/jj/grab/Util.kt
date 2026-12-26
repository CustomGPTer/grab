package uk.jj.grab

import android.content.Context
import android.net.Uri
import java.io.File

/** "www.bbc.co.uk" -> "bbc.co.uk": the site a host belongs to (see [Suffixes]). */
fun baseDomain(host: String?): String {
    val h = host?.lowercase()?.trim('.') ?: return ""
    return if (h.isEmpty()) "" else Suffixes.site(h)
}

fun hostOf(url: String?): String? =
    if (url.isNullOrBlank()) null else try { Uri.parse(url).host?.lowercase() } catch (_: Exception) { null }

fun sameSite(a: String?, b: String?): Boolean {
    val x = baseDomain(a)
    return x.isNotEmpty() && x == baseDomain(b)
}

/** "https://example.com/a/b" -> "https://example.com" */
fun originOf(url: String?): String? {
    if (url.isNullOrBlank()) return null
    return try {
        val u = Uri.parse(url)
        val scheme = u.scheme ?: return null
        val host = u.host ?: return null
        if (u.port > 0) "$scheme://$host:${u.port}" else "$scheme://$host"
    } catch (_: Exception) { null }
}

fun fmtEta(s: Long): String = when {
    s <= 0 -> ""
    s < 60 -> "${s}s left"
    s < 3600 -> "${s / 60}m ${s % 60}s left"
    else -> "${s / 3600}h ${(s % 3600) / 60}m left"
}

fun humanSize(b: Long): String {
    val mb = b / 1_048_576.0
    return when {
        mb >= 1024 -> "%.2f GB".format(mb / 1024)
        mb >= 1 -> "%.0f MB".format(mb)
        else -> "%.0f KB".format(b / 1024.0)
    }
}

/**
 * The most a file name may take up, in bytes, without its extension. The phone's limit is 255 for the whole name;
 * the rest is room for the extension, a " (12)" when the name is taken, and the engine's own temporary endings.
 */
const val NAME_BYTES = 180

/** Shortens text to at most [max] bytes as stored on disk, never cutting a character or a joined emoji in half. */
fun fitBytes(text: String, max: Int): String {
    if (text.toByteArray().size <= max) return text
    val edges = java.text.BreakIterator.getCharacterInstance().apply { setText(text) }
    var end = 0
    var used = 0
    var next = edges.next()
    while (next != java.text.BreakIterator.DONE) {
        used += text.substring(end, next).toByteArray().size
        if (used > max) break
        end = next
        next = edges.next()
    }
    // Emoji joined by an invisible joiner belong together; don't leave half of one.
    var cut = text.substring(0, end)
    while (cut.endsWith('\u200D') || (end < text.length && text[end] == '\u200D' && cut.isNotEmpty())) {
        end = cut.offsetByCodePoints(cut.length, -1)
        cut = cut.substring(0, end)
    }
    return cut
}

/** A page title made safe to use as a file name, or null if nothing usable is left. */
fun safeName(raw: String?): String? {
    val s = raw
        ?.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ")
        ?.replace(Regex("""\s+"""), " ")
        ?.trim()?.trimStart('.')
        ?.let { fitBytes(it, NAME_BYTES) }
        ?.trim { it == ' ' || it == '.' }
    return if (s.isNullOrBlank()) null else s
}

// ---- what is safe to copy ----

private val LINK = Regex("""(?i)\b[a-z][a-z0-9+.-]*://[^\s"'<>)\]}]+""")
private val LOOSE_QUERY = Regex("""\?[\w%.~+\[\]-]+=[^\s"'<>)]*""")
private val VIDEO_ID = Regex("""(\[[\w:+.-]+] )(\S+)(:)""")

/** An address with everything that can identify a person or open something taken out of it. */
fun redactUrl(url: String, siteOnly: Boolean = false): String {
    val scheme = url.substringBefore("://")
    val rest = url.substringAfter("://")
    val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
    val host = rest.substring(0, end).substringAfterLast('@')
    if (siteOnly) return "$scheme://$host" + if (end < rest.length) "/…" else ""
    val path = rest.substring(end).substringBefore('#').substringBefore('?')
        .split('/').joinToString("/") { if (it.length > 60 || '=' in it || ';' in it) "…" else it }
    return "$scheme://$host$path" + if ('?' in rest || '#' in rest) "?…" else ""
}

/** Text for sharing: addresses lose their sign-in, query and fragment. [private]: only the site is left, and no video numbers. */
fun redact(text: String, private: Boolean = false): String {
    var t = LINK.replace(text) { redactUrl(it.value, private) }
    t = LOOSE_QUERY.replace(t) { "?…" }
    if (private) t = VIDEO_ID.replace(t) { it.groupValues[1] + "…" + it.groupValues[3] }
    return t
}

/** Where in-progress downloads live. One sub-folder per task so partial files can be resumed. */
fun tmpRoot(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "tmp")

/** Label put on anything Grab itself copies, so its own text is never offered back as "a link you copied". */
const val OWN_CLIP = "grab"

fun copyText(ctx: Context, text: String) {
    try {
        ctx.getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText(OWN_CLIP, text))
    } catch (_: Exception) { /* clipboard refused; nothing useful to do */ }
}

private val SHARED_LINK = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

/** The first web address in [text], without the full stop, comma or bracket that follows it in a sentence. */
fun linkIn(text: String?): String? {
    var u = SHARED_LINK.find(text ?: return null)?.value ?: return null
    while (true) {
        val last = u.last()
        val closes = when (last) { ')' -> '('; ']' -> '['; '}' -> '{'; else -> null }
        val loose = if (closes != null) u.count { it == last } > u.count { it == closes } else last in ".,;:!?'\u2019\u201D\u2026*"
        if (!loose) break
        u = u.dropLast(1)
    }
    val rest = u.substringAfter("://")
    return if (rest.isEmpty()) null else u.substringBefore("://").lowercase() + "://" + rest
}
