package uk.jj.grab

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import java.io.File

/**
 * Hands the in-app browser's cookies for one site to the download engine, as a temporary
 * Netscape-format cookie file. Only used after a download has already failed without them.
 * The file lives in the app's private cache and is deleted as soon as the engine has run.
 *
 * Every cookie keeps the limits its site gave it: the same hosts, the same part of the site, and
 * encrypted connections only where it asked for that.
 */
object Cookies {

    /** One private-mode session. Its logins are for the downloads started in it, and for nothing else. */
    class PrivateSession(val id: String, val jar: CookieManager?)

    /** The private session that is open now, if any. */
    @Volatile var privateSession: PrivateSession? = null

    /** The cookies that belong to a download: the normal browser's, or those of the very session it came from. */
    private fun jar(private: Boolean, session: String?): CookieManager? = try {
        if (private) privateSession?.takeIf { it.id == session }?.jar else CookieManager.getInstance()
    } catch (_: Throwable) { null }

    /** True when a download came from a private session that has since been closed. Its logins are gone for good. */
    fun sessionOver(private: Boolean, session: String?): Boolean = private && (session == null || privateSession?.id != session)

    private fun raw(jar: CookieManager?, url: String?): String? =
        if (jar == null || url.isNullOrBlank()) null else try { jar.getCookie(url) } catch (_: Throwable) { null }

    /** Does the browser hold any cookies for any of these addresses? */
    fun has(private: Boolean, session: String?, vararg urls: String?): Boolean {
        val jar = jar(private, session)
        return urls.any { !raw(jar, it).isNullOrBlank() }
    }

    @SuppressLint("RequiresFeature")
    private fun lines(jar: CookieManager, url: String, expiry: Long): List<String> {
        val host = hostOf(url) ?: return emptyList()
        val full = try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) CookieManagerCompat.getCookieInfo(jar, url) else null
        } catch (_: Throwable) { null }
        if (full != null) return full.mapNotNull { scoped(it, host, expiry) }
        // An older web view gives the values but not the limits, so assume the tightest ones.
        return raw(jar, url).orEmpty().split(';').mapNotNull { strict(it, url, host, expiry) }
    }

    /** One cookie with its attributes ("a=b; domain=.x.com; path=/; secure") as a line of the engine's cookie file. */
    internal fun scoped(cookie: String, host: String, expiry: Long): String? {
        val parts = cookie.split(';').map { it.trim() }
        val (name, value) = pair(parts.first()) ?: return null
        var domain = host
        var wide = false
        var path = "/"
        var secure = false
        for (p in parts.drop(1)) {
            val key = p.substringBefore('=').trim().lowercase()
            val v = p.substringAfter('=', "").trim()
            when (key) {
                "domain" -> if (v.isNotEmpty()) { wide = v.startsWith("."); domain = v.trim('.').lowercase() }
                "path" -> if (v.startsWith("/")) path = v
                "secure" -> secure = true
            }
        }
        // Never wider than the page it was read from.
        if (domain != host && !(wide && host.endsWith(".$domain"))) return null
        if (path.any { it == '\t' || it == '\n' || it == '\r' }) return null
        return line(domain, wide, path, secure, expiry, name, value)
    }

    /** A cookie whose limits are unknown: this host, this folder, encrypted only. Nothing at all for a plain http page. */
    internal fun strict(cookie: String, url: String, host: String, expiry: Long): String? {
        if (!url.startsWith("https://", ignoreCase = true)) return null
        val (name, value) = pair(cookie) ?: return null
        val path = url.substringAfter("://").substringBefore('?').substringBefore('#').let { r ->
            val slash = r.indexOf('/')
            if (slash < 0) "/" else r.substring(slash).substringBeforeLast('/').ifEmpty { "/" }
        }
        return line(host, false, path, true, expiry, name, value)
    }

    private fun pair(text: String): Pair<String, String>? {
        val eq = text.indexOf('=')
        if (eq <= 0) return null
        val name = text.substring(0, eq).trim()
        val value = text.substring(eq + 1).trim()
        val bad = { s: String -> s.any { it == '\t' || it == '\n' || it == '\r' } }
        return if (name.isEmpty() || bad(name) || bad(value)) null else name to value
    }

    // domain, include subdomains, path, encrypted only, expiry, name, value
    private fun line(domain: String, wide: Boolean, path: String, secure: Boolean, expiry: Long, name: String, value: String) =
        listOf(if (wide) ".$domain" else domain, flag(wide), path, flag(secure), expiry, name, value).joinToString("\t")

    private fun flag(on: Boolean) = if (on) "TRUE" else "FALSE"

    fun write(ctx: Context, id: String, urls: List<String?>, private: Boolean, session: String?): File? {
        val jar = jar(private, session) ?: return null
        val expiry = System.currentTimeMillis() / 1000 + 86_400
        val lines = LinkedHashSet<String>()
        for (url in urls.filterNotNull().filter { it.isNotBlank() }.distinct()) lines += lines(jar, url, expiry)
        if (lines.isEmpty()) return null
        val f = File(ctx.cacheDir, "ck-$id.txt")
        f.writeText("# Netscape HTTP Cookie File\n" + lines.joinToString("\n") + "\n")
        return f
    }
}
