package com.example.avsync

import android.media.MediaMetadataRetriever
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** What gets written into the saved video. */
data class VideoDetails(val title: String, val artist: String, val date: String, val tags: List<String>)

object SyncEngine {
    private const val SAMPLE_RATE = 8000
    private const val ENV_RATE = 100           // envelope samples per second (10 ms resolution)
    private const val MIN_OVERLAP_SEC = 2      // never accept a match with less overlap than this

    /** Below this the match is probably wrong; the UI shows a warning. */
    const val LOW_CONFIDENCE = 0.5f

    const val MIN_GAIN_DB = -10f
    const val MAX_GAIN_DB = 30f
    /** Peaks are kept at or below this (dBTP) so nothing clips. */
    const val PEAK_CEILING_DB = -1.0

    /**
     * @param loudnessLufs integrated loudness of the computer audio, or null if unmeasurable.
     * @param truePeakDb true peak of the computer audio in dBTP, or null.
     * @param videoLoudnessLufs loudness of the video's own (phone) audio, or null.
     */
    data class SyncResult(
        val offsetMs: Long,
        val videoDurationMs: Long,
        val confidence: Float,
        val loudnessLufs: Double? = null,
        val truePeakDb: Double? = null,
        val videoLoudnessLufs: Double? = null,
    ) {
        /** Loudest the computer audio can go with no limiter and no clipping. */
        val pristineGainDb: Float
            get() = truePeakDb?.let { (PEAK_CEILING_DB - it).toFloat().coerceIn(MIN_GAIN_DB, MAX_GAIN_DB) } ?: 0f

        /** Gain that makes the computer audio as loud as the video's original audio. */
        val matchGainDb: Float?
            get() = if (loudnessLufs != null && videoLoudnessLufs != null)
                (videoLoudnessLufs - loudnessLufs).toFloat().coerceIn(MIN_GAIN_DB, MAX_GAIN_DB) else null

        /** How far peaks would go over the ceiling at [gainDb]; > 0 means the limiter will act. */
        fun limiterReductionDb(gainDb: Float): Double =
            truePeakDb?.let { (it + gainDb - PEAK_CEILING_DB).coerceAtLeast(0.0) } ?: 0.0
    }

    class SyncException(message: String) : Exception(message)

    /** Finds the offset and measures the computer audio's loudness. Does not write a video. */
    suspend fun analyze(
        videoFile: File, audioFile: File, workDir: File,
        onProgress: (String) -> Unit = {}
    ): SyncResult = withContext(Dispatchers.IO) {
        suspend fun report(message: String) {
            withContext(Dispatchers.Main) { onProgress(message) }
        }

        val phonePcm = File(workDir, "phone.pcm")
        val compPcm = File(workDir, "comp.pcm")
        try {
            report("Extracting audio from video…")
            runFfmpeg(
                listOf("-y", "-i", videoFile.absolutePath, "-vn", "-ac", "1", "-ar", "$SAMPLE_RATE",
                    "-f", "s16le", phonePcm.absolutePath),
                noStreamMessage = "The video has no audio track, so there is nothing to sync the computer audio against."
            )
            ensureActive()

            report("Decoding computer audio…")
            runFfmpeg(
                listOf("-y", "-i", audioFile.absolutePath, "-vn", "-ac", "1", "-ar", "$SAMPLE_RATE",
                    "-f", "s16le", compPcm.absolutePath),
                noStreamMessage = "The selected audio file has no audio track."
            )
            ensureActive()

            report("Analyzing waveforms…")
            val decim = SAMPLE_RATE / ENV_RATE
            val (offsetMs, confidence) = try {
                val phoneEnv = envelopeFromFile(phonePcm, decim)
                val compEnv = envelopeFromFile(compPcm, decim)
                phonePcm.delete(); compPcm.delete()

                val minLen = MIN_OVERLAP_SEC * ENV_RATE
                if (phoneEnv.size < minLen || compEnv.size < minLen) {
                    throw SyncException("Recording too short. Each file needs at least $MIN_OVERLAP_SEC s of audio.")
                }
                if (!normalize(phoneEnv) || !normalize(compEnv)) {
                    throw SyncException("One of the files is silent, so there is nothing to match.")
                }
                ensureActive()
                val (shift, conf) = xcorrFindShift(compEnv, phoneEnv)
                (shift * 1000.0 / ENV_RATE).roundToLong() to conf
            } catch (e: OutOfMemoryError) {
                throw SyncException("The recordings are too long to analyze on this device. Try trimming the computer audio closer to the video.")
            }
            ensureActive()

            report("Measuring volume…")
            val (lufs, peak) = measureLoudness(audioFile)
            val (videoLufs, _) = measureLoudness(videoFile)
            ensureActive()

            SyncResult(offsetMs, getDurationMs(videoFile), confidence, lufs, peak, videoLufs)
        } finally {
            phonePcm.delete(); compPcm.delete()
        }
    }

    /**
     * Writes the video with the computer audio shifted by [r].offsetMs and its volume changed by
     * [gainDb]. A limiter keeps boosted audio from clipping. Fast: the video is copied, not re-encoded.
     */
    suspend fun mux(
        videoFile: File, audioFile: File, r: SyncResult, gainDb: Float, outputFile: File,
        onProgress: (String) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        withContext(Dispatchers.Main) { onProgress("Saving video (offset ${r.offsetMs} ms, volume ${formatDb(gainDb)})…") }
        try {
            val chain = mutableListOf<String>()
            // Positive offset: each sound happens later in the video than in the computer audio,
            // so delay the computer audio. Negative: cut the start off the computer audio.
            if (r.offsetMs > 0) chain += "adelay=${r.offsetMs}:all=1"
            if (r.offsetMs < 0) {
                chain += "atrim=start=" + String.format(Locale.US, "%.3f", -r.offsetMs / 1000.0)
                chain += "asetpts=PTS-STARTPTS"
            }
            if (abs(gainDb) >= 0.05f) chain += "volume=" + String.format(Locale.US, "%.1f", gainDb) + "dB"
            // The limiter only switches on if this gain would push peaks past the ceiling;
            // otherwise the audio is just made louder or quieter, untouched. latency=1 keeps sync exact.
            if (gainDb > 0f && (r.truePeakDb == null || r.limiterReductionDb(gainDb) > 0.0)) {
                chain += "alimiter=limit=0.891:level=0:latency=1"
            }
            chain += "apad"
            val filter = "[1:a:0]" + chain.joinToString(",") + "[a]"

            val args = mutableListOf(
                "-y", "-i", videoFile.absolutePath, "-i", audioFile.absolutePath,
                "-filter_complex", filter,
                "-map", "0:v:0", "-map", "[a]",
                "-c:v", "copy",
                // AAC can't encode above 96 kHz; 48 kHz stereo is the standard for video.
                "-c:a", "aac", "-b:a", "256k", "-ar", "48000",
                "-movflags", "+faststart"
            )
            // apad makes the audio endless; cap the output at the video's length.
            if (r.videoDurationMs > 0) {
                args += listOf("-t", String.format(Locale.US, "%.3f", r.videoDurationMs / 1000.0))
            } else {
                args += "-shortest"
            }
            args += outputFile.absolutePath
            runFfmpeg(args)
            ensureActive()
        } catch (e: Throwable) {
            outputFile.delete()
            throw e
        }
    }

    /** When the video was recorded (from its metadata), or null if unknown. */
    fun recordedAtMs(file: File): Long? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            val raw = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE) ?: return null
            listOf("yyyyMMdd'T'HHmmss.SSS'Z'", "yyyyMMdd'T'HHmmss'Z'").firstNotNullOfOrNull { pattern ->
                try {
                    java.text.SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = java.util.TimeZone.getTimeZone("UTC")
                    }.parse(raw)?.time
                } catch (_: Exception) { null }
            }?.takeIf { it > 315532800000L }  // ignore placeholder dates before 1980
        } catch (_: Exception) {
            null
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    /**
     * Copies [input] to [output] (no re-encoding) with a title, tags and the original recording
     * date written into the MP4, so Photos files it by when it was recorded.
     */
    suspend fun writeTagged(
        input: File, output: File, details: VideoDetails, recordedAtMs: Long?
    ) = withContext(Dispatchers.IO) {
        val args = mutableListOf("-y", "-i", input.absolutePath, "-map", "0", "-c", "copy")
        fun meta(k: String, v: String) { if (v.isNotBlank()) args += listOf("-metadata", "$k=${v.trim()}") }
        meta("title", details.title)
        meta("artist", details.artist)
        meta("date", details.date)
        if (details.tags.isNotEmpty()) {
            val t = details.tags.joinToString(", ")
            meta("keywords", t); meta("comment", "Tags: $t"); meta("description", "Tags: $t")
        }
        recordedAtMs?.let {
            val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(it))
            meta("creation_time", iso)
        }
        args += listOf("-movflags", "+faststart", output.absolutePath)
        try {
            runFfmpeg(args)
        } catch (e: Throwable) {
            output.delete(); throw e
        }
    }

    fun formatDb(db: Float): String =
        (if (db > 0) "+" else "") + String.format(Locale.US, "%.1f", db) + " dB"

    /** Integrated loudness (LUFS) and true peak (dBTP) via FFmpeg's loudnorm analysis. */
    private fun measureLoudness(audioFile: File): Pair<Double?, Double?> = try {
        val logs = runFfmpeg(
            listOf("-hide_banner", "-nostats", "-i", audioFile.absolutePath, "-vn",
                "-af", "loudnorm=print_format=json", "-f", "null", "-")
        )
        fun field(name: String) = Regex("\"$name\"\\s*:\\s*\"(-?[0-9.]+)\"").findAll(logs)
            .lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
        field("input_i")?.takeIf { it > -70 } to field("input_tp")
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null to null  // Volume measurement is a nice-to-have; never fail the sync over it.
    }

    fun cancel() {
        FFmpegKit.cancel()
    }

    /** Runs FFmpeg and returns its log. Throws [SyncException] with a readable message on failure. */
    private fun runFfmpeg(args: List<String>, noStreamMessage: String? = null): String {
        val s = FFmpegKit.executeWithArguments(args.toTypedArray())
        val rc = s.returnCode
        val logs = s.allLogsAsString ?: ""
        if (ReturnCode.isSuccess(rc)) return logs
        if (ReturnCode.isCancel(rc)) throw kotlinx.coroutines.CancellationException("Cancelled")
        if (noStreamMessage != null &&
            (logs.contains("does not contain any stream") || logs.contains("matches no streams"))
        ) {
            throw SyncException(noStreamMessage)
        }
        if (logs.contains("No space left on device")) {
            throw SyncException("The phone ran out of storage space while processing.")
        }
        // Keep the tail of the log; the full log can be thousands of lines.
        throw SyncException("FFmpeg failed (code $rc):\n" + logs.trim().takeLast(1500))
    }

    private fun getDurationMs(file: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    /** RMS loudness of each block of [decim] 16-bit samples. */
    private fun envelopeFromFile(file: File, decim: Int): FloatArray {
        val numEnv = (file.length() / 2 / decim).toInt()
        val out = FloatArray(numEnv)
        file.inputStream().buffered(65536).use { input ->
            val buf = ByteArray(decim * 2)
            for (i in 0 until numEnv) {
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n < 0) return out.copyOf(i)
                    read += n
                }
                var sum = 0.0
                for (j in 0 until decim) {
                    val lo = buf[j * 2].toInt() and 0xFF
                    val hi = buf[j * 2 + 1].toInt()
                    val s = ((hi shl 8) or lo).toShort().toDouble()
                    sum += s * s
                }
                out[i] = sqrt(sum / decim).toFloat()
            }
        }
        return out
    }

    /** Zero-mean, unit-variance in place. Returns false if the signal is flat (silent). */
    private fun normalize(a: FloatArray): Boolean {
        if (a.isEmpty()) return false
        var mean = 0.0; for (v in a) mean += v; mean /= a.size
        var vs = 0.0; for (v in a) vs += (v - mean) * (v - mean)
        val std = sqrt(vs / a.size)
        if (std < 1e-3) return false
        for (i in a.indices) a[i] = ((a[i] - mean) / std).toFloat()
        return true
    }

    /**
     * Finds the shift s (in envelope samples) maximizing sum_m a[m] * b[m + s], i.e. a sound at
     * time t in [a] appears at time t + s in [b]. All shifts are considered as long as the two
     * signals overlap by a reasonable amount, so a short video inside a long audio recording
     * (or vice versa) is found no matter where it sits.
     *
     * Returns the shift (with sub-sample refinement) and a confidence in 0..1, which is the
     * correlation coefficient of the envelopes over their overlap at the best shift.
     */
    private fun xcorrFindShift(a: FloatArray, b: FloatArray): Pair<Double, Float> {
        val na = a.size; val nb = b.size
        val n = na + nb - 1
        var size = 1
        while (size < n) size = size shl 1
        val aRe = FloatArray(size); val aIm = FloatArray(size)
        val bRe = FloatArray(size); val bIm = FloatArray(size)
        for (i in a.indices) aRe[na - 1 - i] = a[i]
        for (i in b.indices) bRe[i] = b[i]
        fft(aRe, aIm, false); fft(bRe, bIm, false)
        for (i in 0 until size) {
            val r = aRe[i] * bRe[i] - aIm[i] * bIm[i]
            val im = aRe[i] * bIm[i] + aIm[i] * bRe[i]
            aRe[i] = r; aIm[i] = im
        }
        fft(aRe, aIm, true)
        // aRe[i] now holds the correlation for shift = i - (na - 1).

        fun overlap(shift: Int) = min(na, nb - shift) - max(0, -shift)

        val minOverlap = max(MIN_OVERLAP_SEC * ENV_RATE, min(na, nb) / 4)
        var bestIdx = -1; var bestVal = -Float.MAX_VALUE
        for (i in 0 until n) {
            val shift = i - (na - 1)
            if (overlap(shift) < minOverlap) continue
            val v = aRe[i]
            if (v > bestVal) { bestVal = v; bestIdx = i }
        }
        if (bestIdx < 0) throw SyncException("The recordings don't overlap enough to sync.")

        // Parabolic interpolation around the peak for sub-10 ms precision.
        var frac = 0.0
        if (bestIdx in 1 until n - 1) {
            val y0 = aRe[bestIdx - 1].toDouble(); val y1 = aRe[bestIdx].toDouble(); val y2 = aRe[bestIdx + 1].toDouble()
            val denom = y0 - 2 * y1 + y2
            if (abs(denom) > 1e-9) frac = (0.5 * (y0 - y2) / denom).coerceIn(-0.5, 0.5)
        }
        val shift = bestIdx - (na - 1)
        val conf = (bestVal / overlap(shift)).coerceIn(0f, 1f)
        return (shift + frac) to conf
    }

    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        // Twiddle table computed in double precision. The previous code built twiddles by
        // repeated float multiplication, which drifts badly on long FFTs.
        val sign = if (inverse) 1.0 else -1.0
        val half = n / 2
        val twRe = FloatArray(max(half, 1)); val twIm = FloatArray(max(half, 1))
        for (k in 0 until half) {
            val ang = sign * 2.0 * Math.PI * k / n
            twRe[k] = cos(ang).toFloat(); twIm[k] = sin(ang).toFloat()
        }
        var len = 2
        while (len <= n) {
            val h = len / 2
            val step = n / len
            var i = 0
            while (i < n) {
                for (k in 0 until h) {
                    val wRe = twRe[k * step]; val wIm = twIm[k * step]
                    val uRe = re[i + k]; val uIm = im[i + k]
                    val tRe = re[i + k + h]; val tIm = im[i + k + h]
                    val vRe = tRe * wRe - tIm * wIm
                    val vIm = tRe * wIm + tIm * wRe
                    re[i + k] = uRe + vRe; im[i + k] = uIm + vIm
                    re[i + k + h] = uRe - vRe; im[i + k + h] = uIm - vIm
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) for (i in 0 until n) { re[i] /= n; im[i] /= n }
    }
}
