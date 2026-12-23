package uk.jj.grab

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Which part of a host name belongs to one owner. "one.github.io" and "two.github.io" are different people's
 * sites although they share an ending, and only a list can say so: assets/public_suffixes.txt is the Public
 * Suffix List (publicsuffix.org), including the endings that hosting companies hand out to their customers.
 */
object Suffixes {
    private class Rules(val plain: Set<String>, val wild: Set<String>, val except: Set<String>)

    @Volatile private var rules: Rules? = null
    private val loaded = CountDownLatch(1)
    @Volatile private var loading = false

    fun init(ctx: Context) {
        loading = true
        thread(name = "suffix-load", isDaemon = true) {
            try {
                ctx.assets.open("public_suffixes.txt").bufferedReader().use { load(it) }
            } catch (e: Exception) {
                Log.w(App.TAG, "suffix list load failed", e)
            } finally {
                loaded.countDown()
            }
        }
    }

    internal fun load(r: BufferedReader) {
        val plain = HashSet<String>(16_000)
        val wild = HashSet<String>()
        val except = HashSet<String>()
        r.forEachLine { line ->
            val l = line.trim()
            when {
                l.isEmpty() || l.startsWith("#") -> Unit
                l.startsWith("!") -> except += l.substring(1)
                l.startsWith("*.") -> wild += l.substring(2)
                else -> plain += l
            }
        }
        rules = Rules(plain, wild, except)
    }

    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

    /** An address written as numbers. It belongs to nobody but itself, so it is only ever compared whole. */
    fun isAddress(host: String): Boolean = ':' in host || host.startsWith("[") || IPV4.matches(host)

    /** The site a host belongs to: the public ending plus one more name. A bare ending is a site of its own. */
    fun site(host: String): String {
        if (isAddress(host)) return host
        // The list is read in a moment at start-up; the first page of all may have to wait for it.
        if (rules == null && loading) try { loaded.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        // Without the list nothing is grouped at all: treating two sites as one is the mistake that matters.
        val r = rules ?: return host
        val parts = host.split('.')
        if (parts.size < 2) return host
        for (i in parts.indices) {
            val rest = parts.subList(i, parts.size).joinToString(".")
            // An exception is itself somebody's site; everything else that matches is an ending.
            if (rest in r.except) return rest
            val ending = rest in r.plain || (i + 1 < parts.size && parts.subList(i + 1, parts.size).joinToString(".") in r.wild)
            if (ending) return if (i == 0) host else parts.subList(i - 1, parts.size).joinToString(".")
        }
        return parts.takeLast(2).joinToString(".")          // an ending the list does not know
    }
}
