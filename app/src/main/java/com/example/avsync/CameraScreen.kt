package com.example.avsync

import android.annotation.SuppressLint
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.camera.core.CameraSelector
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.camera.view.video.AudioConfig
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-screen video recorder: front/back camera and zoom, nothing else.
 * Videos go to DCIM/Camera, so they show up in Google Photos like any camera video.
 */
@SuppressLint("MissingPermission") // Camera and microphone permissions are checked before this opens.
@Composable
fun CameraScreen(onRecorded: (Uri, String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = remember {
        LifecycleCameraController(context).apply {
            setEnabledUseCases(CameraController.VIDEO_CAPTURE)
            cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
        }
    }
    var front by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var elapsedSec by remember { mutableLongStateOf(0L) }
    var zoom by remember { mutableFloatStateOf(0f) }        // 0..1 (linear zoom)
    var zoomRatio by remember { mutableFloatStateOf(1f) }   // e.g. 1.0x .. 10x

    DisposableEffect(lifecycleOwner) {
        controller.bindToLifecycle(lifecycleOwner)
        val observer = androidx.lifecycle.Observer<androidx.camera.core.ZoomState> { zs ->
            zoom = zs.linearZoom; zoomRatio = zs.zoomRatio
        }
        controller.zoomState.observe(lifecycleOwner, observer)
        onDispose {
            recording?.stop()
            controller.zoomState.removeObserver(observer)
            controller.unbind()
        }
    }

    fun stop() { recording?.stop(); recording = null }
    BackHandler { if (recording != null) stop() else onClose() }

    fun start() {
        val name = "AVSync_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
        }
        val options = MediaStoreOutputOptions.Builder(context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        elapsedSec = 0
        recording = controller.startRecording(options, AudioConfig.create(true), ContextCompat.getMainExecutor(context)) { e ->
            when (e) {
                is VideoRecordEvent.Status -> elapsedSec = e.recordingStats.recordedDurationNanos / 1_000_000_000
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    if (e.hasError() && e.error != VideoRecordEvent.Finalize.ERROR_NONE &&
                        e.error != VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE
                    ) {
                        Toast.makeText(context, "Recording failed (error ${e.error}).", Toast.LENGTH_LONG).show()
                    } else {
                        onRecorded(e.outputResults.outputUri, name)
                    }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx -> PreviewView(ctx).apply { this.controller = controller } },
            modifier = Modifier.fillMaxSize()  // pinch to zoom works on the preview too
        )

        // Top bar: close + timer
        Row(
            Modifier.fillMaxWidth().systemBarsPadding().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = { if (recording == null) onClose() }, enabled = recording == null) {
                Text("✕ Close", color = Color.White)
            }
            Spacer(Modifier.weight(1f))
            if (recording != null) {
                Text(
                    "● %d:%02d".format(elapsedSec / 60, elapsedSec % 60),
                    color = Color.White,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xCCD32F2F)).padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        // Bottom controls: zoom slider, flip, record
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
                .background(Color(0x66000000)).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Zoom %.1fx".format(zoomRatio), color = Color.White)
            Slider(value = zoom, onValueChange = { controller.setLinearZoom(it) }, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f))
                // Record / stop button: red circle, turns into a rounded square while recording
                Box(
                    Modifier.size(76.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape)
                        .clickable { if (recording != null) stop() else start() },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier.size(if (recording != null) 30.dp else 58.dp)
                            .clip(if (recording != null) RoundedCornerShape(6.dp) else CircleShape)
                            .background(Color(0xFFE53935))
                    )
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    OutlinedButton(
                        onClick = {
                            front = !front
                            controller.cameraSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                        },
                        enabled = recording == null
                    ) { Text(if (front) "Back" else "Selfie", color = Color.White) }
                }
            }
        }
    }
}
