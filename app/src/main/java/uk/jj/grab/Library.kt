package uk.jj.grab

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.util.UUID

/** Saving was called off part way (the download was paused or cancelled). Nothing has been left behind. */
class SaveStopped : Exception("stopped")

/** What became of a change to a saved file. */
enum class FileChange { DONE, COPY_LEFT, FAILED }

/**
 * Where finished downloads live.
 *  - Gallery: Movies/Grab and Music/Grab, through MediaStore, visible to Gallery and other apps.
 *  - Private: a folder inside Grab's own storage that no other app (and so not Gallery) can see.
 *    Those files are removed by Android if Grab is uninstalled.
 */
object Library {
    private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
    private const val STAGING = ".incoming-"

    // Names in the private folder are handed out one at a time, so two downloads never settle on the same one.
    private val names = Any()

    fun privateDir(ctx: Context): File = File(ctx.filesDir, "private").apply { mkdirs() }

    /** The files kept privately. A copy still being written, or a name only just reserved, isn't one yet. */
    fun privateFiles(ctx: Context): List<File> =
        privateDir(ctx).listFiles().orEmpty().filter { it.isFile && !it.name.startsWith(STAGING) && it.length() > 0 }

    /** Clears up after a save that Android cut short. Call at start-up, before any download runs. */
    fun tidy(ctx: Context) {
        privateDir(ctx).listFiles()?.forEach { if (it.isFile && (it.name.startsWith(STAGING) || it.length() == 0L)) it.delete() }
    }

    fun isAudio(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in AUDIO_EXT

    /** Takes the first free name in [dir] by creating it, which only one download can do. */
    private fun reserve(dir: File, name: String): File = synchronized(names) {
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        val base = fitBytes(name.removeSuffix(ext), 240 - ext.toByteArray().size)
        var n = 0
        while (true) {
            val f = File(dir, if (n == 0) "$base$ext" else "$base ($n)$ext")
            if (f.createNewFile()) return f
            n++
        }
        @Suppress("UNREACHABLE_CODE") error("")
    }

    /**
     * Moves a finished file into the private folder, never overwriting an existing one.
     * @param wanted asked now and then; once false, everything is undone and [SaveStopped] is thrown.
     */
    fun keepPrivate(ctx: Context, file: File, wanted: () -> Boolean = { true }): Pair<Uri, String> = keepPrivate(privateDir(ctx), file, wanted)

    internal fun keepPrivate(dir: File, file: File, wanted: () -> Boolean, move: (File, File) -> Boolean = File::renameTo): Pair<Uri, String> {
        val dest = reserve(dir, file.name)
        try {
            if (!wanted()) throw SaveStopped()
            if (!move(file, dest)) {            // different storage volume: copy alongside, then swap it in whole
                val staging = File(dir, STAGING + UUID.randomUUID())
                try {
                    copy(file.inputStream(), staging.outputStream(), wanted)
                    if (staging.length() != file.length()) throw IOException("The copy came out short.")
                    if (!staging.renameTo(dest)) throw IOException("Could not name the private file.")
                } finally {
                    staging.delete()
                }
            }
        } catch (e: Throwable) {
            dest.delete()
            throw e
        }
        return Uri.fromFile(dest) to dest.name
    }

    private fun copy(from: java.io.InputStream, to: java.io.OutputStream, wanted: () -> Boolean) = from.use { input ->
        to.use { out ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                if (!wanted()) throw SaveStopped()
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            out.flush()
        }
    }

    /** Copies a finished file into public media storage and returns its content address and the name it was given. */
    fun publish(ctx: Context, file: File, audio: Boolean, wanted: () -> Boolean = { true }): Pair<Uri, String> {
        val resolver = ctx.contentResolver
        val collection = if (audio) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?: if (audio) "audio/mpeg" else "video/mp4"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, if (audio) "Music/Grab" else "Movies/Grab")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("Could not create the file in ${if (audio) "Music" else "Movies"}/Grab.")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Could not write to shared storage.")
            copy(file.inputStream(), out, wanted)
            // Until this is accepted the file is hidden from everything, and Android throws it away after a week.
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) < 1)
                throw IOException("The phone would not finish saving the file to ${if (audio) "Music" else "Movies"}/Grab.")
        } catch (e: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) { }
            throw e
        }
        return uri to (galleryName(ctx, uri) ?: file.name)
    }

    /** The name a Gallery file really has: the phone adds a number when the one asked for is taken. */
    fun galleryName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) { null }

    /** Is a saved file still where it was put? */
    fun exists(ctx: Context, uri: Uri): Boolean = try {
        if (uri.scheme == "file") uri.path?.let { File(it).isFile } == true
        else ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } == true
    } catch (_: Exception) { false }

    /**
     * Takes a file out of the private folder and puts it in Gallery (Movies/Grab or Music/Grab). The private one
     * is only removed once the Gallery one is finished. The download list and the player's place follow it.
     */
    fun moveToGallery(ctx: Context, file: File): FileChange {
        val old = Uri.fromFile(file)
        val (uri, name) = try { publish(ctx, file, isAudio(file.name)) } catch (_: Exception) { return FileChange.FAILED }
        val removed = file.delete() || !file.exists()
        moved(ctx, old, uri, name, private = false)
        return if (removed) FileChange.DONE else FileChange.COPY_LEFT
    }

    /** Deletes a saved file. Its place in the player and in the list are only cleared once it has really gone. */
    fun delete(ctx: Context, uri: Uri, file: File?): Boolean {
        val gone = try {
            if (file != null) file.delete() || !file.exists()
            else ctx.contentResolver.delete(uri, null, null) > 0 || !exists(ctx, uri)
        } catch (_: Exception) { false }
        if (!gone) return false
        Prefs.setPlayPosition(uri.toString(), 0)
        DownloadStore.fileGone(uri.toString()).forEach { DownloadService.forgetResult(ctx, it) }
        return true
    }

    /** Renames a saved file, keeping its extension. Works for Gallery files (which Grab owns) and private ones. */
    fun rename(ctx: Context, uri: Uri, file: File?, current: String, newName: String): Boolean {
        val base = safeName(newName) ?: return false
        val ext = current.substringAfterLast('.', "")
        val name = if (ext.isEmpty()) base else "$base.$ext"
        if (name == current) return true
        return try {
            if (file != null) {
                val dest = File(file.parentFile, name)
                val ok = synchronized(names) { if (dest.exists()) false else file.renameTo(dest) }
                if (ok) moved(ctx, uri, Uri.fromFile(dest), name, private = true)
                ok
            } else {
                val ok = ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null) > 0
                if (ok) moved(ctx, uri, uri, galleryName(ctx, uri) ?: name, private = false)
                ok
            }
        } catch (_: Exception) { false }
    }

    private fun moved(ctx: Context, from: Uri, to: Uri, name: String, private: Boolean) {
        if (from != to) {
            // The player remembers its place by the file's address, which has just changed.
            Prefs.setPlayPosition(to.toString(), Prefs.playPosition(from.toString()))
            Prefs.setPlayPosition(from.toString(), 0)
        }
        // A "Downloaded" notification still points at the old address or shows the old name.
        DownloadStore.fileMoved(from.toString(), to.toString(), name, private).forEach { DownloadService.forgetResult(ctx, it) }
    }
}
