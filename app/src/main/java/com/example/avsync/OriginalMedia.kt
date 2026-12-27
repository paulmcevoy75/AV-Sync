package com.example.avsync

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat

/**
 * Finds the original video's entry in the phone's gallery (MediaStore), so the synced copy can be
 * saved in the same folder and the original moved to the trash if the user asks.
 *
 * Works for videos recorded in this app, and for videos on the phone picked through Google Photos
 * or the file browser. Cloud-only Google Photos videos have no entry on the phone.
 */
object OriginalMedia {
    data class Entry(val uri: Uri, val relativePath: String?, val displayName: String?)

    /** Permission needed to look up videos this app didn't create. */
    val readPermission: String
        get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    fun hasReadPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, readPermission) == PackageManager.PERMISSION_GRANTED

    /** Moving the original to the trash needs Android 11+. */
    val canTrash: Boolean get() = Build.VERSION.SDK_INT >= 30

    fun find(context: Context, picked: Uri, displayName: String?, sizeBytes: Long?): Entry? {
        // 1. Already a gallery URI (e.g. recorded in this app).
        if (picked.authority == MediaStore.AUTHORITY && picked.pathSegments.firstOrNull() != "picker") {
            query(context, picked)?.let { return it }
        }
        // 2. Google Photos URIs carry the gallery URI inside them for videos stored on the phone,
        //    e.g. content://com.google.android.apps.photos.contentprovider/-1/2/content%3A%2F%2Fmedia%2F.../ORIGINAL/NONE/...
        picked.pathSegments.firstOrNull { it.startsWith("content://media/") }?.let { inner ->
            query(context, Uri.parse(inner))?.let { return it }
        }
        // 3. Documents-provider URIs for gallery items: "video:1234".
        try {
            val docId = android.provider.DocumentsContract.getDocumentId(picked)
            if (docId.startsWith("video:")) {
                val id = docId.removePrefix("video:").toLong()
                query(context, ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id))?.let { return it }
            }
        } catch (_: Exception) {}
        // 4. Look it up by name (and size, if known).
        if (displayName != null) byName(context, displayName, sizeBytes)?.let { return it }
        return null
    }

    private fun projection() = buildList {
        add(MediaStore.Video.Media._ID)
        add(MediaStore.Video.Media.DISPLAY_NAME)
        if (Build.VERSION.SDK_INT >= 29) add(MediaStore.Video.Media.RELATIVE_PATH)
    }.toTypedArray()

    private fun query(context: Context, uri: Uri): Entry? = try {
        context.contentResolver.query(uri, projection(), null, null, null)?.use { c ->
            if (!c.moveToFirst()) null else Entry(
                ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(0)),
                if (Build.VERSION.SDK_INT >= 29) c.getString(2) else null,
                c.getString(1),
            )
        }
    } catch (_: Exception) {
        null
    }

    private fun byName(context: Context, name: String, size: Long?): Entry? = try {
        val sel = StringBuilder("${MediaStore.Video.Media.DISPLAY_NAME} = ?")
        val args = mutableListOf(name)
        if (size != null && size > 0) { sel.append(" AND ${MediaStore.Video.Media.SIZE} = ?"); args += size.toString() }
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection(), sel.toString(), args.toTypedArray(),
            "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { c ->
            if (!c.moveToFirst()) null else Entry(
                ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(0)),
                if (Build.VERSION.SDK_INT >= 29) c.getString(2) else null,
                c.getString(1),
            )
        }
    } catch (_: Exception) {
        null
    }

    /** System dialog asking the user to move the original to the trash (Android 11+). */
    fun trashRequest(context: Context, uri: Uri): android.app.PendingIntent? =
        if (Build.VERSION.SDK_INT >= 30) MediaStore.createTrashRequest(context.contentResolver, listOf(uri), true) else null
}
