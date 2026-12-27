package com.example.avsync

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Saving the finished video to the gallery (Google Photos) or a user-chosen place (e.g. Drive). */
object Saver {
    const val DEFAULT_FOLDER = "Movies/AV Sync"

    /** Android 9 and older need the storage permission to write to the gallery. */
    val needsStoragePermission: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    private fun clean(s: String) =
        s.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), " ").replace(Regex("\\s+"), " ").trim()

    /** e.g. "Artist - Saturday rehearsal (2026-10-24).mp4" */
    fun fileName(d: VideoDetails): String {
        val main = listOf(clean(d.artist), clean(d.title)).filter { it.isNotEmpty() }.joinToString(" - ")
        val date = clean(d.date).let { if (it.isNotEmpty()) " ($it)" else "" }
        return ((main.ifEmpty { "Synced video" } + date).take(120)) + ".mp4"
    }

    data class GallerySave(val uri: Uri?, val folder: String, val name: String)

    /**
     * Adds [file] to the gallery in [relativePath] (e.g. "DCIM/Camera/", the original's folder),
     * or Movies/AV Sync if null.
     */
    suspend fun saveToGallery(
        context: Context, file: File, name: String, d: VideoDetails, recordedAtMs: Long?, relativePath: String?
    ): GallerySave = withContext(Dispatchers.IO) {
        val folder = (relativePath?.trim('/')?.takeIf { it.isNotEmpty() }) ?: DEFAULT_FOLDER
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.TITLE, d.title)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "$folder/")
                if (d.artist.isNotBlank()) put(MediaStore.Video.Media.ARTIST, d.artist)
                if (d.tags.isNotEmpty()) put(MediaStore.Video.Media.DESCRIPTION, "Tags: " + d.tags.joinToString(", "))
                recordedAtMs?.let { put(MediaStore.Video.Media.DATE_TAKEN, it) }
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: throw SyncEngine.SyncException("The gallery refused the video. Is the phone's storage full?")
            try {
                resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out, 65536) } }
                    ?: throw SyncEngine.SyncException("Couldn't write to the gallery.")
                resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Throwable) {
                resolver.delete(uri, null, null); throw e
            }
            GallerySave(uri, folder, name)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStorageDirectory(), folder)
            dir.mkdirs()
            var dest = File(dir, name)
            var n = 2
            while (dest.exists()) dest = File(dir, name.removeSuffix(".mp4") + " ($n).mp4").also { n++ }
            file.copyTo(dest)
            recordedAtMs?.let { dest.setLastModified(it) }
            MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
            GallerySave(null, folder, dest.name)
        }
    }

    /** Writes [file] to a location the user picked in the system "Save to" screen (Drive, etc.). */
    suspend fun saveToUri(context: Context, file: File, uri: Uri) = withContext(Dispatchers.IO) {
        context.contentResolver.openOutputStream(uri, "w")?.use { out -> file.inputStream().use { it.copyTo(out, 65536) } }
            ?: throw SyncEngine.SyncException("Couldn't write to the chosen location.")
    }
}
