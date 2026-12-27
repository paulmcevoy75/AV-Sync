package com.example.avsync

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Optional smaller files for sharing/saving. Uses the phone's own hardware video encoder
 * (via Media3 Transformer). The audio is passed through untouched.
 */
object Compressor {
    enum class Quality(val label: String, val shortSide: Int?, val videoBps: Int?) {
        ORIGINAL("Original", null, null),
        HIGH("1080p", 1080, 8_000_000),
        MEDIUM("720p", 720, 4_000_000),
        SMALL("540p", 540, 2_000_000),
    }

    /** Rough output size in MB, for showing next to the choice. */
    fun estimateMb(q: Quality, durationMs: Long, originalBytes: Long): Double =
        if (q.videoBps == null || durationMs <= 0) originalBytes / 1_000_000.0
        else min(originalBytes.toDouble(), (q.videoBps + 256_000) * (durationMs / 1000.0) / 8.0) / 1_000_000.0

    private data class Dims(val width: Int, val height: Int)

    /** Display size (rotation applied) of a video. */
    private fun displayDims(file: File): Dims? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) Dims(h, w) else Dims(w, h)
        } catch (_: Exception) {
            null
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    private fun even(x: Double) = (x / 2).roundToInt() * 2

    @OptIn(UnstableApi::class)
    suspend fun compress(
        context: Context, input: File, output: File, q: Quality, onProgress: (Int) -> Unit = {}
    ) {
        val bps = q.videoBps ?: return input.copyTo(output, overwrite = true).let { }
        output.delete()

        // Scale so the SHORT side matches the target (works for portrait and landscape).
        val effects = mutableListOf<androidx.media3.common.Effect>()
        displayDims(input)?.let { d ->
            val short = min(d.width, d.height)
            if (q.shortSide != null && short > q.shortSide) {
                val scale = q.shortSide.toDouble() / short
                effects += Presentation.createForWidthAndHeight(
                    even(d.width * scale), even(d.height * scale), Presentation.LAYOUT_SCALE_TO_FIT
                )
            }
        }

        coroutineScope {
            withContext(Dispatchers.Main) {
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setEncoderFactory(
                        DefaultEncoderFactory.Builder(context)
                            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bps).build())
                            .build()
                    )
                    .build()
                val item = EditedMediaItem.Builder(MediaItem.fromUri(android.net.Uri.fromFile(input)))
                    .setEffects(Effects(emptyList(), effects))
                    .build()

                val progressJob = launch {
                    val holder = ProgressHolder()
                    while (true) {
                        delay(500)
                        if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                    }
                }
                try {
                    suspendCancellableCoroutine<Unit> { cont ->
                        transformer.addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                if (cont.isActive) cont.resume(Unit)
                            }
                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                output.delete()
                                if (cont.isActive) cont.resumeWithException(
                                    SyncEngine.SyncException("Couldn't make the smaller ${q.label} version: ${exportException.message}. Try Original.")
                                )
                            }
                        })
                        transformer.start(item, output.absolutePath)
                        cont.invokeOnCancellation { transformer.cancel(); output.delete() }
                    }
                } finally {
                    progressJob.cancel()
                }
            }
        }
    }
}
