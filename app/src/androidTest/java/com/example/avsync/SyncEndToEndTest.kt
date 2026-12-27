package com.example.avsync

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * Generates a test video and a separate "computer" recording of the same sound starting 2 s
 * earlier, then runs the same path the Sync & Mux button runs.
 */
@RunWith(AndroidJUnit4::class)
class SyncEndToEndTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val dir = File(app.cacheDir, "e2e").apply { deleteRecursively(); mkdirs() }

    // Irregular on/off beeps so there is exactly one best alignment.
    private val beeps = "sine=f=660:d=30,volume='if(gt(sin(t*3.1)*sin(t*1.7)+0.3*sin(t*7.3),0.35),1,0.02)':eval=frame"

    private fun ff(vararg args: String) {
        val s = FFmpegKit.executeWithArguments(arrayOf(*args))
        assertTrue("ffmpeg ${args.joinToString(" ")} failed:\n${s.allLogsAsString?.takeLast(3000)}",
            ReturnCode.isSuccess(s.returnCode))
    }

    private fun makeInputs(audioExt: String): Pair<File, File> {
        val video = File(dir, "video.mp4")
        val audio = File(dir, "audio.$audioExt")
        // Video audio = the beep track from t=2 s onward.
        ff("-y", "-f", "lavfi", "-i", "testsrc=d=15:s=320x240:r=30", "-f", "lavfi", "-i", beeps,
            "-filter_complex", "[1:a]atrim=start=2,asetpts=PTS-STARTPTS[a]", "-map", "0:v", "-map", "[a]",
            "-c:v", "mpeg4", "-c:a", "aac", "-shortest", video.absolutePath)
        // Computer recording is quiet (about -36 LUFS), like the real test files.
        ff("-y", "-f", "lavfi", "-i", beeps, "-t", "25", "-af", "volume=-30dB", "-ar", "48000", audio.absolutePath)
        return video to audio
    }

    private fun waitIdle(vm: SyncViewModel) = runBlocking {
        val deadline = System.currentTimeMillis() + 180_000
        Thread.sleep(300)
        while (withContext(Dispatchers.Main) { vm.busy || vm.updatingPreview } && System.currentTimeMillis() < deadline) Thread.sleep(250)
    }

    /** Adds the test video to the gallery in DCIM/AVSyncTest, like a camera video. */
    private fun addToGallery(video: File): Uri {
        val resolver = app.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, "avsync_test_${System.nanoTime()}.mp4")
            put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, "DCIM/AVSyncTest")
        }
        val uri = resolver.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
        resolver.openOutputStream(uri)!!.use { out -> video.inputStream().use { it.copyTo(out) } }
        return uri
    }

    private fun runViewModel(video: File, audio: File): SyncViewModel = runBlocking {
        val galleryUri = addToGallery(video)
        val vm = withContext(Dispatchers.Main) {
            SyncViewModel(app).apply {
                setVideo(galleryUri); setAudio(Uri.fromFile(audio)); start()
            }
        }
        waitIdle(vm)
        vm
    }

    /** Integrated loudness of a file's audio, measured the same way the app does. */
    private fun lufs(f: File): Double {
        val s = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-nostats", "-i", f.absolutePath,
            "-vn", "-af", "loudnorm=print_format=json", "-f", "null", "-"))
        val m = Regex("\"input_i\"\\s*:\\s*\"(-?[0-9.]+)\"").findAll(s.allLogsAsString ?: "").lastOrNull()
        return m!!.groupValues[1].toDouble()
    }

    private fun check(audioExt: String) {
        val (video, audio) = makeInputs(audioExt)
        val vm = runViewModel(video, audio)
        Log.i("AVSyncTest", "$audioExt: status=${vm.status} error=${vm.error} result=${vm.result}")
        assertNull("App reported an error: ${vm.error}", vm.error)
        val r = vm.result!!
        assertTrue("Offset ${r.offsetMs} ms, expected about -2000", abs(r.offsetMs + 2000) <= 50)
        assertTrue("Output file missing", vm.outputFile?.let { it.exists() && it.length() > 10_000 } == true)
        assertEquals("Done", vm.status)

        // Default volume is "Pristine": loudest possible with no limiting.
        assertTrue("Loudness not measured", r.loudnessLufs != null && r.truePeakDb != null)
        assertEquals(r.pristineGainDb, vm.savedGainDb!!, 0.01f)
        assertEquals(SyncViewModel.VolumeMode.PRISTINE, vm.volumeMode)
        assertEquals("Pristine must never need the limiter", 0.0, r.limiterReductionDb(r.pristineGainDb), 0.01)
        assertTrue("Video loudness not measured", r.videoLoudnessLufs != null && r.matchGainDb != null)
        val firstOut = vm.outputFile!!
        val pristineLoudness = lufs(firstOut)
        Log.i("AVSyncTest", "$audioExt: input ${r.loudnessLufs} LUFS peak ${r.truePeakDb}, pristine gain ${r.pristineGainDb} -> $pristineLoudness LUFS; match gain ${r.matchGainDb}")

        // Choosing "As recorded" updates the preview by itself (no Apply button): quieter by the pristine gain.
        runBlocking { withContext(Dispatchers.Main) { vm.setVolumeMode(SyncViewModel.VolumeMode.AS_RECORDED) } }
        waitIdle(vm)
        assertNull("Apply volume error: ${vm.error}", vm.error)
        val second = vm.outputFile!!
        assertTrue("New output missing", second.exists() && second != firstOut)
        assertTrue("Old output should be deleted", !firstOut.exists())
        val asRecorded = lufs(second)
        Log.i("AVSyncTest", "$audioExt: as recorded -> $asRecorded LUFS")
        assertEquals(pristineLoudness - r.pristineGainDb, asRecorded, 1.5)

        // Save to Photos with artist, date, title, tags; it should land beside the original video.
        runBlocking {
            withContext(Dispatchers.Main) {
                vm.artist = "Test Artist"; vm.title = "Take $audioExt"; vm.tagsText = "band, rehearsal"
                // As if used on four earlier days: this save's day is the fifth, so the tip card is due.
                app.getSharedPreferences("avsync", android.content.Context.MODE_PRIVATE).edit()
                    .putInt("tip_days", 4).remove("tip_last_day").remove("tip_not_before").remove("tip_stop").commit()
                assertTrue("Tip card before anything was saved", !vm.tipDue)
                vm.save(SyncViewModel.Destination.PHOTOS, null, false)
            }
        }
        waitIdle(vm)
        assertNull("Save to Photos error: ${vm.error}", vm.error)
        val expectedName = Saver.fileName(vm.details)
        val resolver = app.contentResolver
        val collection = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val (uri, path) = resolver.query(collection,
            arrayOf(android.provider.MediaStore.Video.Media._ID, android.provider.MediaStore.Video.Media.RELATIVE_PATH),
            "${android.provider.MediaStore.Video.Media.DISPLAY_NAME} = ?", arrayOf(expectedName), null)?.use { c ->
            if (c.moveToFirst()) android.content.ContentUris.withAppendedId(collection, c.getLong(0)) to c.getString(1) else null to null
        } ?: (null to null)
        Log.i("AVSyncTest", "$audioExt: saved $expectedName in $path; notice=${vm.notice}")
        assertTrue("Video not found in gallery: $expectedName", uri != null)
        assertTrue("Tip card not offered after a save on the fifth day", vm.tipDue)
        runBlocking { withContext(Dispatchers.Main) { vm.tipStop() } }
        val leftovers = File(app.cacheDir, "export").listFiles()?.filter { it.isFile } ?: emptyList()
        assertTrue("Export copy should be deleted after saving: $leftovers", leftovers.isEmpty())
        assertEquals("Should be saved beside the original", "DCIM/AVSyncTest/", path)
        val mmr = android.media.MediaMetadataRetriever()
        try {
            mmr.setDataSource(app, uri!!)
            assertEquals("Take $audioExt", mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE))
            assertEquals("Test Artist", mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST))
        } finally {
            mmr.release()
            resolver.delete(uri!!, null, null)
        }
    }

    /** "Receive from computer": upload a file to the phone's web page and check it's selected. */
    @Test fun receiveFromComputer() {
        val audio = File(dir, "sent.wav")
        ff("-y", "-f", "lavfi", "-i", beeps, "-t", "3", audio.absolutePath)
        val vm = runBlocking { withContext(Dispatchers.Main) { SyncViewModel(app).apply { startReceiving() } } }
        try {
            assertNull("Receive error: ${vm.receiveError}", vm.receiveError)
            assertTrue("No address shown", vm.receiveAddress?.startsWith("http://") == true)
            // Talk HTTP over a plain socket, like a computer's browser would. (Android blocks
            // HttpURLConnection to http:// inside apps, but that doesn't apply to other devices.)
            fun http(head: String, body: ByteArray = ByteArray(0)): String =
                java.net.Socket("127.0.0.1", ReceiveServer.PORT).use { sock ->
                    sock.soTimeout = 15000
                    sock.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
                    sock.getInputStream().bufferedReader().readText()
                }
            val page = http("GET / HTTP/1.1\r\nHost: phone\r\nConnection: close\r\n\r\n")
            assertTrue("Upload page missing", page.contains("Send audio to AV Sync"))

            val boundary = "----avsynctest"
            val body = java.io.ByteArrayOutputStream().apply {
                write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"My Take.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
                write(audio.readBytes())
                write("\r\n--$boundary--\r\n".toByteArray())
            }.toByteArray()
            val reply = http("POST /upload HTTP/1.1\r\nHost: phone\r\nConnection: close\r\n" +
                "Content-Type: multipart/form-data; boundary=$boundary\r\nContent-Length: ${body.size}\r\n\r\n", body)
            Log.i("AVSyncTest", "receive reply: ${reply.lines().first()} / ${reply.lines().last()}")
            assertTrue("Upload rejected: $reply", reply.startsWith("HTTP/1.1 200"))
            // The app selects it on the main thread.
            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline && runBlocking { withContext(Dispatchers.Main) { vm.audioName } } == null) Thread.sleep(100)
            val name = runBlocking { withContext(Dispatchers.Main) { vm.audioName } }
            assertTrue("Received file not selected: $name", name?.startsWith("My Take") == true)
            val received = File(ReceiveServer.receivedDir(app), name!!)
            assertEquals(audio.length(), received.length())
            received.delete()
        } finally {
            runBlocking { withContext(Dispatchers.Main) { vm.stopReceiving() } }
        }
    }

    /** The 720p option shrinks by the short side (portrait stays portrait) and keeps the audio. */
    private fun checkCompress(w: Int, h: Int, expectW: Int, expectH: Int) {
        val src = File(dir, "big_${w}x$h.mp4")
        ff("-y", "-f", "lavfi", "-i", "testsrc=d=4:s=${w}x$h:r=30", "-f", "lavfi", "-i", beeps,
            "-map", "0:v", "-map", "1:a", "-c:v", "mpeg4", "-q:v", "3", "-c:a", "aac", "-t", "4", src.absolutePath)
        val out = File(dir, "small_${w}x$h.mp4")
        runBlocking { Compressor.compress(app, src, out, Compressor.Quality.MEDIUM) }
        val mmr = android.media.MediaMetadataRetriever()
        try {
            mmr.setDataSource(out.absolutePath)
            val sw = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
            val sh = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
            val rot = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            // Size as displayed: portrait video may be stored sideways with a rotation flag.
            val (ow, oh) = if (rot == 90 || rot == 270) sh to sw else sw to sh
            Log.i("AVSyncTest", "compress ${w}x$h stored ${sw}x$sh rotation $rot")
            val audio = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
            Log.i("AVSyncTest", "compress ${w}x$h -> ${ow}x$oh, ${src.length()} -> ${out.length()} bytes, audio=$audio")
            assertEquals(expectW, ow); assertEquals(expectH, oh)
            assertEquals("yes", audio)
        } finally { mmr.release() }
    }

    @Test fun compressLandscape() = checkCompress(1920, 1080, 1280, 720)
    @Test fun compressPortrait() = checkCompress(1080, 1920, 720, 1280)

    /** Picking new audio while a volume change is pending must not bring the old output back. */
    @Test fun newInputCancelsPendingVolumeUpdate() {
        val (video, audio) = makeInputs("wav")
        val vm = runViewModel(video, audio)
        assertNull("App reported an error: ${vm.error}", vm.error)
        val firstOut = vm.outputFile!!
        runBlocking {
            withContext(Dispatchers.Main) {
                vm.gainDb = vm.gainDb - 3f          // schedules a preview update
                vm.setAudio(Uri.fromFile(audio))    // ...then the user picks audio again right away
            }
        }
        Thread.sleep(3000)  // well past the update's start delay
        waitIdle(vm)
        runBlocking {
            withContext(Dispatchers.Main) {
                assertNull("Old result came back", vm.result)
                assertNull("Old output came back: ${vm.outputFile}", vm.outputFile)
                assertTrue("Should not still be updating", !vm.updatingPreview)
            }
        }
        assertTrue("Old preview file should be deleted", !firstOut.exists())
    }

    /** Opens the real screen, saves a video on the fifth day of use, and looks for the tip card. */
    @Test fun tipCardAppearsOnScreen() {
        val (video, audio) = makeInputs("wav")
        val gallery = addToGallery(video)
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        // Compose doesn't answer Android's own find-by-text, so walk the screen's contents.
        fun has(n: android.view.accessibility.AccessibilityNodeInfo?, text: String): Boolean = n != null &&
            (n.text?.contains(text) == true || (0 until n.childCount).any { has(n.getChild(it), text) })
        fun onScreen(text: String): Boolean {
            repeat(40) {
                if (has(ui.rootInActiveWindow, text)) return true
                Thread.sleep(250)
            }
            return false
        }
        androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: SyncViewModel
            scenario.onActivity {
                vm = androidx.lifecycle.ViewModelProvider(it)[SyncViewModel::class.java]
                vm.setVideo(gallery); vm.setAudio(Uri.fromFile(audio)); vm.start()
            }
            waitIdle(vm)
            app.getSharedPreferences("avsync", android.content.Context.MODE_PRIVATE).edit()
                .putInt("tip_days", 4).remove("tip_last_day").remove("tip_not_before").remove("tip_stop").commit()
            scenario.onActivity { vm.title = "Tip test"; vm.save(SyncViewModel.Destination.PHOTOS, null, false) }
            waitIdle(vm)
            assertNull(vm.error)
            val shown = onScreen("made by one guitar maker")
            ui.takeScreenshot()?.let { b ->
                File(app.cacheDir, "tip_card.png").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) }
            }
            assertTrue("Tip card isn't on the screen", shown)
            scenario.onActivity { vm.previewPlaying = true }
            Thread.sleep(1500)
            assertTrue("Tip card shows while the video plays",
                !has(ui.rootInActiveWindow, "made by one guitar maker"))
            scenario.onActivity { vm.previewPlaying = false; vm.tipStop() }
        }
    }

    @Test fun wavAudio() = check("wav")
    @Test fun mp3Audio() = check("mp3")
}
