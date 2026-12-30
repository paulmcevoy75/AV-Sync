package com.example.avsync

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Holds all screen state and runs the work. Living in a ViewModel means jobs and results
 * survive screen rotation, dark-mode switches and the app being briefly backgrounded.
 */
class SyncViewModel(app: Application) : AndroidViewModel(app) {
    private val context: Context get() = getApplication()
    private val prefs get() = context.getSharedPreferences("avsync", Context.MODE_PRIVATE)

    // ---- Inputs ----
    var videoUri by mutableStateOf<Uri?>(null); private set
    var videoName by mutableStateOf<String?>(null); private set
    private var videoSize: Long? = null
    var audioUri by mutableStateOf<Uri?>(null); private set
    var audioName by mutableStateOf<String?>(null); private set

    // ---- Progress / results ----
    var status by mutableStateOf(""); private set
    var busy by mutableStateOf(false); private set
    var result by mutableStateOf<SyncEngine.SyncResult?>(null); private set
    var outputFile by mutableStateOf<File?>(null); private set
    var error by mutableStateOf<String?>(null); private set
    /** Short confirmation shown after saving etc. */
    var notice by mutableStateOf<String?>(null); private set

    // ---- Tip card ----
    private val tip = TipPrompt(prefs)
    /** True after a save, once in a while; the screen then shows the small tip card. */
    var tipDue by mutableStateOf(false); private set
    /** Whether the preview is playing; the tip card never shows while it is. */
    var previewPlaying by mutableStateOf(false)
    fun tipLater() { tipDue = false; tip.later(System.currentTimeMillis()) }
    fun tipStop() { tipDue = false; tip.stop() }
    // ---- "A new version is available" note ----
    private val updates = UpdateCheck(prefs, appVersion(context))
    var newVersion by mutableStateOf(updates.available); private set
    var checkForUpdates by mutableStateOf(updates.enabled); private set
    fun dismissUpdate() { updates.dismiss(); newVersion = null }
    fun switchUpdateCheck(on: Boolean) { updates.enabled = on; checkForUpdates = on; newVersion = updates.available; if (on) lookForUpdate() }
    private fun lookForUpdate() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { updates.check(System.currentTimeMillis()) }
            newVersion = updates.available
        }
    }

    private fun countUse() = tip.countUse(TipPrompt.today(System.currentTimeMillis()))

    // ---- Volume ----
    enum class VolumeMode(val label: String) {
        PRISTINE("Pristine"), MATCH("Match video"), AS_RECORDED("As recorded"), CUSTOM("Custom")
    }
    /** Volume change for the computer audio, in dB. */
    private var gainState by mutableStateOf(0f)
    /** Changing this re-makes the preview automatically (after a short pause), so you hear it. */
    var gainDb: Float
        get() = gainState
        set(v) { gainState = v; scheduleVolumeUpdate() }
    /** True while the preview is being re-made at a new volume. */
    var updatingPreview by mutableStateOf(false); private set
    private var previewJob: Job? = null
    private var previewMuxRunning = false
    /** The volume the current output file was saved with. */
    var savedGainDb by mutableStateOf<Float?>(null); private set

    fun gainFor(mode: VolumeMode): Float? = when (mode) {
        VolumeMode.PRISTINE -> result?.pristineGainDb
        VolumeMode.MATCH -> result?.matchGainDb
        VolumeMode.AS_RECORDED -> 0f
        VolumeMode.CUSTOM -> null
    }

    val volumeMode: VolumeMode
        get() = listOf(VolumeMode.PRISTINE, VolumeMode.MATCH, VolumeMode.AS_RECORDED)
            .firstOrNull { m -> gainFor(m)?.let { abs(it - gainDb) < 0.05f } == true } ?: VolumeMode.CUSTOM

    fun setVolumeMode(mode: VolumeMode) { gainFor(mode)?.let { gainDb = it } }

    // ---- Details written into the saved video ----
    var title by mutableStateOf("")
    var artist by mutableStateOf(prefs.getString("artist", "") ?: "")
    var date by mutableStateOf("")
    var tagsText by mutableStateOf("")
    private var recordedAtMs: Long? = null
    val tags: List<String> get() = tagsText.split(',', ';', '#').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val details: VideoDetails get() = VideoDetails(title, artist, date, tags)
    val suggestedFileName: String get() = Saver.fileName(details)
    /** True until the artist name has been saved once; the first save asks for it. */
    val firstSave: Boolean get() = !prefs.contains("artist")

    /** Where "Save to Drive or folder" saved last time, to start the picker there. */
    val lastSaveLocation: Uri? get() = prefs.getString("last_save_uri", null)?.let(Uri::parse)

    /** File size for saved/shared copies. The preview is always Original; shrinking happens on save. */
    var quality by mutableStateOf(
        runCatching { Compressor.Quality.valueOf(prefs.getString("quality", "HIGH")!!) }.getOrDefault(Compressor.Quality.HIGH)
    ); private set
    fun updateQuality(q: Compressor.Quality) { quality = q; prefs.edit().putString("quality", q.name).apply() }
    fun estimateMb(q: Compressor.Quality): Double? {
        val out = outputFile ?: return null
        return Compressor.estimateMb(q, result?.videoDurationMs ?: 0, out.length())
    }

    /** Player toggle: false = synced computer audio, true = the video's original phone audio. */
    var playPhoneAudio by mutableStateOf(false)
    /** The original video (with phone audio), while it's still cached. */
    val originalVideoFile: File? get() = videoCopy.takeIf { it.exists() && result != null }

    /** Set when the system must confirm moving the original to the trash; the screen launches it. */
    var pendingTrash by mutableStateOf<PendingIntent?>(null); private set

    // ---- Default audio folder ----
    var audioFolderUri by mutableStateOf<Uri?>(null); private set
    var audioFolderName by mutableStateOf<String?>(null); private set
    var audioFolderFiles by mutableStateOf<List<AudioFolder.AudioFile>>(emptyList()); private set
    var audioFolderLoading by mutableStateOf(false); private set
    var audioFolderError by mutableStateOf<String?>(null); private set

    // ---- Receive from computer ----
    var receiveAddress by mutableStateOf<String?>(null); private set
    var receiveError by mutableStateOf<String?>(null); private set
    var receivedFiles by mutableStateOf<List<File>>(emptyList()); private set
    private var server: ReceiveServer? = null

    private val workDir: File get() = File(context.cacheDir, "avsync_work")
    private val videoCopy: File get() = File(workDir, "video_input")
    private val audioCopy: File get() = File(workDir, "audio_input")
    private var job: Job? = null

    init {
        lookForUpdate()
        // A new screen state means no preview is referenced any more: remove leftover previews
        // and export copies from earlier runs. Each can be hundreds of MB, and nothing else
        // ever deleted them, so they piled up in the app's storage.
        val openedAt = System.currentTimeMillis()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val leftovers = (context.getExternalFilesDir(null)?.let { File(it, "synced").listFiles() } ?: emptyArray()) +
                    (File(context.cacheDir, "export").listFiles() ?: emptyArray())
                leftovers.filter { it.isFile && it.lastModified() < openedAt }.forEach { it.delete() }
            }
        }
        audioFolderUri = AudioFolder.saved(context)
        refreshAudioFolder()
        refreshReceived()
    }

    // ================= Inputs =================

    fun setVideo(uri: Uri, name: String? = null) {
        videoUri = uri
        videoName = name ?: queryName(uri) ?: "selected video"
        videoSize = querySize(uri)
        clearResult()
    }

    fun setAudio(uri: Uri, name: String? = null) {
        audioUri = uri; audioName = name ?: queryName(uri) ?: "selected audio"; clearResult()
    }

    fun pickFromFolder(f: AudioFolder.AudioFile) = setAudio(f.uri, f.name)
    fun pickReceived(f: File) = setAudio(Uri.fromFile(f), f.name)

    private fun clearResult() {
        // Stop a volume update still running for the old result; otherwise it could finish
        // afterwards and bring back the old video as the output.
        previewJob?.cancel(); previewJob = null
        if (previewMuxRunning) SyncEngine.cancel()
        updatingPreview = false
        // The old preview file is no longer shown; free its space.
        outputFile?.let { old -> viewModelScope.launch(Dispatchers.IO) { old.delete() } }
        result = null; error = null; outputFile = null; status = ""; savedGainDb = null; notice = null
        playPhoneAudio = false
    }

    // ================= Default audio folder =================

    fun setAudioFolder(treeUri: Uri) {
        try {
            AudioFolder.save(context, treeUri)
            audioFolderUri = treeUri
            refreshAudioFolder()
        } catch (e: Exception) {
            audioFolderError = "Couldn't use that folder: ${e.message}"
        }
    }

    fun refreshAudioFolder() {
        val tree = audioFolderUri ?: return
        audioFolderLoading = true; audioFolderError = null
        viewModelScope.launch {
            try {
                audioFolderName = withContext(Dispatchers.IO) { AudioFolder.folderName(context, tree) }
                audioFolderFiles = AudioFolder.list(context, tree)
            } catch (e: Exception) {
                audioFolderFiles = emptyList()
                audioFolderError = "Couldn't read the folder. Choose it again. (${e.javaClass.simpleName})"
            } finally {
                audioFolderLoading = false
            }
        }
    }

    // ================= Receive from computer =================

    fun startReceiving() {
        if (server != null) return
        receiveError = null
        val ip = ReceiveServer.localIp()
        if (ip == null) {
            receiveError = "The phone isn't on Wi-Fi. Connect to the same Wi-Fi as the computer and try again."
            return
        }
        try {
            server = ReceiveServer(context) { file ->
                viewModelScope.launch {
                    refreshReceived()
                    if (busy) {
                        // Don't swap the audio out from under a running sync or save.
                        notice = "Received ${file.name} from the computer. It's in the Received list; pick it when this job finishes."
                    } else {
                        setAudio(Uri.fromFile(file), file.name)
                        notice = "Received ${file.name} from the computer. It's selected as the audio."
                    }
                }
            }.also { it.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
            receiveAddress = "http://$ip:${ReceiveServer.PORT}"
        } catch (e: Exception) {
            server = null
            receiveError = "Couldn't start receiving: ${e.message}"
        }
    }

    fun stopReceiving() {
        server?.stop(); server = null; receiveAddress = null
    }

    fun refreshReceived() {
        receivedFiles = ReceiveServer.receivedDir(context).listFiles()?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    fun deleteReceived(f: File) {
        f.delete(); refreshReceived()
        if (audioUri == Uri.fromFile(f)) { audioUri = null; audioName = null }
    }

    // ================= Sync =================

    fun start() {
        val v = videoUri ?: return
        val a = audioUri ?: return
        if (busy) return
        busy = true; clearResult(); title = ""; status = "Preparing…"

        job = viewModelScope.launch {
            var ok = false
            try {
                status = "Copying files…"
                withContext(Dispatchers.IO) {
                    workDir.deleteRecursively(); workDir.mkdirs()
                    copyUri(v, videoCopy); copyUri(a, audioCopy)
                }
                val r = SyncEngine.analyze(videoCopy, audioCopy, workDir) { status = it }
                recordedAtMs = withContext(Dispatchers.IO) { SyncEngine.recordedAtMs(videoCopy) }
                date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(recordedAtMs ?: System.currentTimeMillis()))
                gainState = r.pristineGainDb   // default: as loud as possible with the audio untouched
                val out = newOutputFile()
                SyncEngine.mux(videoCopy, audioCopy, r, gainDb, out) { status = it }
                result = r
                outputFile = out
                savedGainDb = gainDb
                countUse()
                status = "Done"
                ok = true
            } catch (e: CancellationException) {
                status = "Cancelled"
            } catch (e: SyncEngine.SyncException) {
                error = e.message; status = "Failed"
            } catch (e: SecurityException) {
                error = "Lost permission to read the selected file. Please pick it again."; status = "Failed"
            } catch (e: IOException) {
                error = if (e.message?.contains("ENOSPC") == true || e.message?.contains("No space") == true)
                    "The phone ran out of storage space while copying the files."
                else "Could not read or write a file: ${e.message}"
                status = "Failed"
            } catch (e: OutOfMemoryError) {
                error = "Ran out of memory. Try shorter recordings."; status = "Failed"
            } catch (e: Throwable) {
                // Catch Errors too (e.g. UnsatisfiedLinkError) so the app shows them instead of closing.
                CrashLog.save(context, e, "Sync & Mux at step: $status")
                error = "${e.javaClass.simpleName}: ${e.message ?: ""}\n\n" +
                    e.stackTraceToString().lines().take(25).joinToString("\n")
                status = "Failed"
            } finally {
                // Keep the input copies after a successful sync so the volume can be changed
                // without syncing again. They're removed on the next sync or when the app closes.
                if (!ok) withContext(Dispatchers.IO + NonCancellable) { workDir.deleteRecursively() }
                busy = false
                job = null
            }
        }
    }

    /** Re-makes the preview at the current volume right away (normally this happens automatically). */
    fun applyVolume() = scheduleVolumeUpdate(0)

    private fun scheduleVolumeUpdate(delayMs: Long = 600) {
        val r = result ?: return
        if (busy) return
        // Stop any update already running; only the latest volume matters.
        previewJob?.cancel()
        if (previewMuxRunning) SyncEngine.cancel()
        updatingPreview = true; error = null
        val thisJob = viewModelScope.launch {
            try {
                delay(delayMs)
                if (savedGainDb?.let { abs(it - gainState) < 0.05f } == true) return@launch
                if (!videoCopy.exists() || !audioCopy.exists()) {
                    throw SyncEngine.SyncException("The original files are no longer cached. Tap Sync & Mux again.")
                }
                val gain = gainState
                val previous = outputFile
                val out = newOutputFile()
                previewMuxRunning = true
                try {
                    SyncEngine.mux(videoCopy, audioCopy, r, gain, out)
                } finally {
                    previewMuxRunning = false
                }
                outputFile = out
                savedGainDb = gain
                if (previous != null && previous != out) withContext(Dispatchers.IO) { previous.delete() }
            } catch (e: CancellationException) {
                // A newer volume change replaced this one.
            } catch (e: SyncEngine.SyncException) {
                error = e.message
            } catch (e: Throwable) {
                CrashLog.save(context, e, "Update volume")
                error = "${e.javaClass.simpleName}: ${e.message ?: ""}"
            }
        }
        previewJob = thisJob
        thisJob.invokeOnCompletion {
            viewModelScope.launch { if (previewJob === thisJob) { updatingPreview = false; previewJob = null } }
        }
    }

    // ================= Saving =================

    enum class Destination { PHOTOS, FOLDER, BOTH }

    /** Makes a copy of the output with the title, artist, date, tags and recording time written in. */
    private suspend fun tagged(): File {
        val out = outputFile ?: throw SyncEngine.SyncException("Nothing to save yet. Tap Sync & Mux first.")
        if (!out.exists()) throw SyncEngine.SyncException("The synced video is gone. Tap Sync & Mux again.")
        val dir = File(context.cacheDir, "export")
        withContext(Dispatchers.IO) { dir.deleteRecursively(); dir.mkdirs() }
        var source = out
        if (quality != Compressor.Quality.ORIGINAL) {
            val q = quality
            status = "Making the smaller ${q.label} version…"
            val small = File(dir, "compressed.mp4")
            Compressor.compress(context, out, small, q) { pct -> status = "Making the smaller ${q.label} version… ${pct}%" }
            source = small
            status = "Adding title and details…"
        }
        val dest = File(dir, suggestedFileName)
        SyncEngine.writeTagged(source, dest, details, recordedAtMs)
        if (source != out) source.delete()
        return dest
    }

    private fun runJob(label: String, block: suspend () -> String) {
        if (busy) return
        busy = true; error = null; notice = null; status = label
        job = viewModelScope.launch {
            try {
                notice = block().ifEmpty { null }; status = "Done"
            } catch (e: CancellationException) {
                status = "Cancelled"
            } catch (e: SyncEngine.SyncException) {
                error = e.message; status = "Failed"
            } catch (e: SecurityException) {
                error = "Permission to save was refused."; status = "Failed"
            } catch (e: Throwable) {
                CrashLog.save(context, e, label)
                error = "${e.javaClass.simpleName}: ${e.message ?: ""}"; status = "Failed"
            } finally {
                busy = false; job = null
            }
        }
    }

    /**
     * Saves to Photos, a chosen folder ([folderUri], e.g. in Drive), or both.
     * Photos copies go in the original video's folder when it can be found on the phone.
     */
    fun save(dest: Destination, folderUri: Uri?, replaceOriginal: Boolean) = runJob("Saving…") {
        prefs.edit().putString("artist", artist.trim()).apply()
        val file = tagged()
        val name = file.name
        val msgs = mutableListOf<String>()

        if (dest == Destination.PHOTOS || dest == Destination.BOTH) {
            status = "Saving to Photos…"
            val original = videoUri?.let { uri ->
                withContext(Dispatchers.IO) { OriginalMedia.find(context, uri, videoName, videoSize) }
            }
            val saved = Saver.saveToGallery(context, file, name, details, recordedAtMs, original?.relativePath)
            msgs += "Saved to Photos in ${saved.folder}/ as ${saved.name}."
            if (replaceOriginal) {
                when {
                    !OriginalMedia.canTrash -> msgs += "Replacing the original needs Android 11 or newer, so the original was kept."
                    original == null -> msgs += "Couldn't find the original video on this phone (it may only be in the cloud), so it was kept. Delete it in Google Photos if you want."
                    else -> pendingTrash = OriginalMedia.trashRequest(context, original.uri)
                }
            }
        }
        if (dest == Destination.FOLDER || dest == Destination.BOTH) {
            val target = folderUri ?: throw SyncEngine.SyncException("No folder was chosen.")
            status = "Saving to the chosen folder…"
            Saver.saveToUri(context, file, target)
            prefs.edit().putString("last_save_uri", target.toString()).apply()
            msgs += "Saved to the chosen folder. If that was Google Drive, it uploads in the background."
        }
        // The titled copy has been copied out; don't leave a second full-size copy in the cache.
        withContext(Dispatchers.IO) { file.delete() }
        countUse()
        val now = System.currentTimeMillis()
        if (tip.isDue(now)) { tip.later(now); tipDue = true }
        msgs.joinToString("\n")
    }

    /** Called after the system "move to trash?" dialog closes. */
    fun onTrashResult(confirmed: Boolean) {
        pendingTrash = null
        notice = (notice?.let { "$it\n" } ?: "") +
            if (confirmed) "The original was moved to the trash (recoverable for 30 days)." else "The original was kept."
    }

    /** Prepares the titled copy, then hands it to [onReady] (e.g. to open the share sheet). */
    fun prepareShare(onReady: (File) -> Unit) = runJob("Preparing to share…") {
        val f = tagged()
        withContext(Dispatchers.Main) { onReady(f) }
        ""
    }

    // ================= Misc =================

    private fun newOutputFile() = File(outputDir(), "synced_${System.currentTimeMillis()}.mp4")

    fun cancel() {
        SyncEngine.cancel()
        job?.cancel()
        previewJob?.cancel()
    }

    override fun onCleared() {
        if (busy) SyncEngine.cancel()
        stopReceiving()
        workDir.deleteRecursively()
        super.onCleared()
    }

    private fun outputDir(): File {
        val base = context.getExternalFilesDir(null)
            ?: throw SyncEngine.SyncException("Phone storage isn't available right now.")
        return File(base, "synced").apply { mkdirs() }
    }

    private fun queryName(uri: Uri): String? = queryColumn(uri, OpenableColumns.DISPLAY_NAME)?.let { it as? String }
    private fun querySize(uri: Uri): Long? = queryColumn(uri, OpenableColumns.SIZE)?.let { (it as? Long) ?: (it as? String)?.toLongOrNull() }

    private fun queryColumn(uri: Uri, col: String): Any? = try {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            if (col == OpenableColumns.DISPLAY_NAME) f.name else f.length()
        } else context.contentResolver.query(uri, arrayOf(col), null, null, null)?.use { c ->
            val idx = c.getColumnIndex(col)
            if (idx < 0 || !c.moveToFirst() || c.isNull(idx)) null
            else if (col == OpenableColumns.SIZE) c.getLong(idx) else c.getString(idx)
        }
    } catch (_: Exception) {
        null
    }

    private fun copyUri(uri: Uri, dest: File) {
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output, 65536) }
        } ?: throw SyncEngine.SyncException("Could not open the selected file. Please pick it again.")
    }
}
