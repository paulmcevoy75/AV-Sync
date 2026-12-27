package com.example.avsync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The remembered "default audio folder": a folder the user chose once, listed newest first. */
object AudioFolder {
    private const val PREFS = "avsync"
    private const val KEY = "audio_folder_uri"

    private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "m4a", "aac", "flac", "ogg", "opus", "aif", "aiff", "wma", "caf")

    data class AudioFile(val uri: Uri, val name: String, val modifiedMs: Long, val sizeBytes: Long)

    fun saved(context: Context): Uri? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)?.let(Uri::parse)
            // The permission can be lost (e.g. folder deleted); treat that as "not set".
            ?.takeIf { uri -> context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission } }

    /** Remembers [treeUri] and keeps permission to read it across restarts. */
    fun save(context: Context, treeUri: Uri) {
        val resolver = context.contentResolver
        // Release the old folder's permission so they don't pile up.
        saved(context)?.takeIf { it != treeUri }?.let {
            try { resolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }
        resolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, treeUri.toString()).apply()
    }

    fun folderName(context: Context, treeUri: Uri): String = try {
        val doc = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        context.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "Audio folder"
    } catch (_: Exception) {
        "Audio folder"
    }

    fun isAudio(name: String, mime: String?): Boolean =
        mime?.startsWith("audio/") == true || name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS

    /** Audio files directly inside the folder, newest first. */
    suspend fun list(context: Context, treeUri: Uri): List<AudioFile> = withContext(Dispatchers.IO) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val out = mutableListOf<AudioFile>()
        context.contentResolver.query(children, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                val mime = c.getString(2)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR || !isAudio(name, mime)) continue
                out += AudioFile(
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0)),
                    name,
                    if (c.isNull(3)) 0L else c.getLong(3),
                    if (c.isNull(4)) 0L else c.getLong(4),
                )
            }
        }
        out.sortedByDescending { it.modifiedMs }
    }
}
