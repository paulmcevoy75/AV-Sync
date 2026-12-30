package com.example.avsync

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import java.io.File
import java.util.Locale

private const val GOOGLE_PHOTOS = "com.google.android.apps.photos"
private const val GOOGLE_DRIVE = "com.google.android.apps.docs"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val scheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize()) { AppRoot() }
            }
        }
    }
}

@Composable
private fun AppRoot(vm: SyncViewModel = viewModel()) {
    var showCamera by rememberSaveable { mutableStateOf(false) }
    if (showCamera) {
        CameraScreen(
            onRecorded = { uri, name -> vm.setVideo(uri, name); showCamera = false },
            onClose = { showCamera = false }
        )
    } else {
        SyncScreen(vm, openCamera = { showCamera = true })
    }
}

/** "Save to" picker that starts in the folder used last time (e.g. a Drive folder). */
private class CreateVideoDocument : ActivityResultContracts.CreateDocument("video/mp4") {
    var initialUri: Uri? = null
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).apply {
            if (Build.VERSION.SDK_INT >= 26) initialUri?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
        }
}

@Composable
fun SyncScreen(vm: SyncViewModel, openCamera: () -> Unit) {
    val context = LocalContext.current

    // ---------- Video pickers ----------
    val fileVideoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.setVideo(uri)
    }
    val googlePhotosPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        res.data?.data?.let { vm.setVideo(it) }
    }
    val systemPhotoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.setVideo(uri)
    }
    fun pickVideoFromPhotos() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply { type = "video/*"; setPackage(GOOGLE_PHOTOS) }
        try {
            googlePhotosPicker.launch(intent)
        } catch (_: ActivityNotFoundException) {
            systemPhotoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
    }
    val cameraPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) openCamera()
        else Toast.makeText(context, "The camera and microphone are needed to record.", Toast.LENGTH_LONG).show()
    }
    fun startCamera() {
        val needed = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) openCamera() else cameraPermissions.launch(needed.toTypedArray())
    }

    // ---------- Audio pickers ----------
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.setAudio(uri)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.setAudioFolder(uri)
    }
    val drivePicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        res.data?.data?.let { vm.setAudio(it) }
    }
    fun pickAudioFromDrive() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply { type = "audio/*"; setPackage(GOOGLE_DRIVE) }
        try {
            drivePicker.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "Google Drive isn't installed. Opening the file browser instead.", Toast.LENGTH_LONG).show()
            audioPicker.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream"))
        }
    }

    // ---------- Saving ----------
    var saveDialogFor by remember { mutableStateOf<SyncViewModel.Destination?>(null) }
    var pendingDest by remember { mutableStateOf<SyncViewModel.Destination?>(null) }
    var pendingReplace by remember { mutableStateOf(false) }
    val createDoc = remember { CreateVideoDocument() }
    val saveToPicker = rememberLauncherForActivityResult(createDoc) { uri ->
        val d = pendingDest
        if (uri != null && d != null) vm.save(d, uri, pendingReplace)
    }
    fun launchFolderPicker() {
        createDoc.initialUri = vm.lastSaveLocation
        saveToPicker.launch(vm.suggestedFileName)
    }
    // Permissions for Photos saves: write (Android 9-) and read (to find the original's folder).
    val savePermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val d = pendingDest ?: return@rememberLauncherForActivityResult
        if (Saver.needsStoragePermission && granted[Manifest.permission.WRITE_EXTERNAL_STORAGE] == false) {
            Toast.makeText(context, "Storage permission is needed to save to Photos on this Android version.", Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        // Read permission is optional: without it the copy goes to Movies/AV Sync instead of beside the original.
        if (d == SyncViewModel.Destination.PHOTOS) vm.save(d, null, pendingReplace) else launchFolderPicker()
    }
    fun proceedSave(d: SyncViewModel.Destination, replace: Boolean) {
        pendingDest = d; pendingReplace = replace
        if (d == SyncViewModel.Destination.FOLDER) { launchFolderPicker(); return }
        val needed = buildList {
            if (Saver.needsStoragePermission) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            add(OriginalMedia.readPermission)
        }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) savePermissions.launch(needed.toTypedArray())
        else if (d == SyncViewModel.Destination.PHOTOS) vm.save(d, null, replace)
        else launchFolderPicker()
    }
    val trashConfirm = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        vm.onTrashResult(res.resultCode == Activity.RESULT_OK)
    }
    LaunchedEffect(vm.pendingTrash) {
        vm.pendingTrash?.let { trashConfirm.launch(IntentSenderRequest.Builder(it.intentSender).build()) }
    }

    saveDialogFor?.let { dest ->
        SaveDialog(vm, dest,
            onCancel = { saveDialogFor = null },
            onConfirm = { replace -> saveDialogFor = null; proceedSave(dest, replace) })
    }

    val showTip = vm.tipDue && !vm.previewPlaying && !vm.busy && vm.pendingTrash == null
    Box(Modifier.fillMaxSize().systemBarsPadding()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("AV Sync v${appVersion(context)}", style = MaterialTheme.typography.headlineMedium)
        CrashReportCard()
        // Only before the work starts, so it never moves the screen under a preview, and never with the tip card.
        vm.newVersion?.let { if (vm.outputFile == null && !vm.busy && !vm.tipDue) UpdateNote(it, onDismiss = { vm.dismissUpdate() }) }

        // ---------- 1. Video ----------
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("1. Video", style = MaterialTheme.typography.titleMedium)
                SelectedLine(vm.videoName)
                Spacer(Modifier.height(8.dp))
                Button(onClick = { startCamera() }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Record video") }
                OutlinedButton(onClick = { pickVideoFromPhotos() }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Pick from Google Photos")
                }
                TextButton(onClick = { fileVideoPicker.launch(arrayOf("video/*")) }, enabled = !vm.busy) {
                    Text("Browse files instead", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // ---------- 2. Audio ----------
        AudioSection(
            vm,
            onChooseFolder = { folderPicker.launch(null) },
            onPickDrive = { pickAudioFromDrive() },
            // Some file managers label .wav/.m4a oddly, so accept a few likely types.
            onPickOther = { audioPicker.launch(arrayOf("audio/*", "video/*", "application/ogg", "application/octet-stream")) }
        )

        // ---------- 3. Sync ----------
        if (vm.busy) {
            OutlinedButton(onClick = { vm.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Button(
                onClick = { vm.start() },
                enabled = vm.videoUri != null && vm.audioUri != null,
                modifier = Modifier.fillMaxWidth()
            ) { Text("3. Sync & Mux") }
        }
        if (vm.status.isNotEmpty()) Text(vm.status, style = MaterialTheme.typography.bodyMedium)

        vm.error?.let {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Error", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                    SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        vm.notice?.let {
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }

        vm.result?.let { r ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Result", style = MaterialTheme.typography.titleMedium)
                    Text("Offset: ${r.offsetMs} ms")
                    Text("Match strength: ${String.format(Locale.US, "%.2f", r.confidence)}")
                    if (r.confidence < SyncEngine.LOW_CONFIDENCE) {
                        Text(
                            "Weak match. Check the result: the two recordings may not contain the same sound.",
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        vm.outputFile?.let { f ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val original = vm.originalVideoFile
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("Output", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Checkbox(
                            checked = vm.playPhoneAudio && original != null,
                            onCheckedChange = { vm.playPhoneAudio = it },
                            enabled = original != null
                        )
                        Text("Original audio", style = MaterialTheme.typography.bodyMedium)
                    }
                    VideoPlayer(if (vm.playPhoneAudio && original != null) original else f, onPlaying = { vm.previewPlaying = it })
                    Text(
                        if (vm.playPhoneAudio) "Playing the video's original phone audio, for comparison."
                        else "Playing with the synced computer audio.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(Modifier.height(4.dp))
                    Text("Video file size", style = MaterialTheme.typography.labelLarge)
                    Compressor.Quality.values().forEach { q ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            RadioButton(selected = vm.quality == q, onClick = { vm.updateQuality(q) }, enabled = !vm.busy)
                            Text(q.label, modifier = Modifier.weight(1f))
                            Text(
                                vm.estimateMb(q)?.let { (if (q == Compressor.Quality.ORIGINAL) "" else "about ") + formatMb(it) } ?: "",
                                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Text(
                        "Original keeps the phone camera's full quality, which makes big files. The others are " +
                            "re-compressed by the phone when you save or share. Audio is never changed.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    Button(onClick = { saveDialogFor = SyncViewModel.Destination.PHOTOS }, enabled = !vm.busy && !vm.updatingPreview, modifier = Modifier.fillMaxWidth()) {
                        Text("Save to Photos")
                    }
                    Button(onClick = { saveDialogFor = SyncViewModel.Destination.BOTH }, enabled = !vm.busy && !vm.updatingPreview, modifier = Modifier.fillMaxWidth()) {
                        Text("Save to Photos AND Drive or folder")
                    }
                    OutlinedButton(onClick = { saveDialogFor = SyncViewModel.Destination.FOLDER }, enabled = !vm.busy && !vm.updatingPreview, modifier = Modifier.fillMaxWidth()) {
                        Text("Save to Drive or folder")
                    }
                    Text(
                        "For Drive: on the save screen tap ☰ (top left), choose Drive and a folder. It opens in the last folder you used.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(onClick = { vm.prepareShare { shareFile(context, it) } }, enabled = !vm.busy && !vm.updatingPreview) { Text("Share…") }
                }
            }
        }

        vm.result?.let { r -> if (vm.outputFile != null) VolumeCard(vm, r) }

        TextButton(onClick = { openTipPage(context) }) { Text("Support AV Sync", style = MaterialTheme.typography.bodySmall) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = vm.checkForUpdates, onCheckedChange = { vm.switchUpdateCheck(it) })
            Text("Check for new versions (asks GitHub once a day)", style = MaterialTheme.typography.bodySmall)
        }
        // Room to scroll everything clear of the tip card.
        if (showTip) Spacer(Modifier.height(220.dp))
    }
    if (showTip) {
        TipCard(onLater = { vm.tipLater() }, onStop = { vm.tipStop() },
            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp))
    }
    }
}

@Composable
private fun SelectedLine(name: String?) {
    Text(
        name?.let { "Selected: $it" } ?: "Nothing selected yet",
        style = MaterialTheme.typography.bodyMedium,
        color = if (name != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    )
}

// ======================= Save dialog =======================

@Composable
private fun SaveDialog(
    vm: SyncViewModel,
    dest: SyncViewModel.Destination,
    onCancel: () -> Unit,
    onConfirm: (replaceOriginal: Boolean) -> Unit,
) {
    var replace by remember { mutableStateOf(false) }
    val includesPhotos = dest != SyncViewModel.Destination.FOLDER
    val first = vm.firstSave
    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(when (dest) {
                SyncViewModel.Destination.PHOTOS -> "Save to Photos"
                SyncViewModel.Destination.FOLDER -> "Save to Drive or folder"
                SyncViewModel.Destination.BOTH -> "Save to Photos and Drive"
            })
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (first) Text("First save: enter your artist name once. It's remembered for next time.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(vm.artist, { vm.artist = it }, label = { Text("Artist") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(vm.date, { vm.date = it }, label = { Text("Date") }, singleLine = true,
                    supportingText = { Text("Recording date, filled in automatically") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(vm.title, { vm.title = it }, label = { Text("Video title") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(vm.tagsText, { vm.tagsText = it }, label = { Text("Tags (comma separated)") }, singleLine = true,
                    placeholder = { Text("band, rehearsal") }, modifier = Modifier.fillMaxWidth())
                Text("File name: ${vm.suggestedFileName}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                if (includesPhotos && OriginalMedia.canTrash) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = replace, onCheckedChange = { replace = it })
                        Column {
                            Text("Replace original")
                            Text("Moves the original video to the trash after saving (you'll be asked to confirm).",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(replace) }, enabled = vm.title.isNotBlank()) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } }
    )
}

// ======================= Volume =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VolumeCard(vm: SyncViewModel, r: SyncEngine.SyncResult) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("Volume", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(SyncViewModel.VolumeMode.PRISTINE, SyncViewModel.VolumeMode.MATCH, SyncViewModel.VolumeMode.AS_RECORDED).forEach { m ->
                    val available = vm.gainFor(m) != null
                    FilterChip(
                        selected = vm.volumeMode == m,
                        onClick = { vm.setVolumeMode(m) },
                        enabled = !vm.busy && available,
                        label = { Text(m.label) }
                    )
                }
            }
            Text(
                when (vm.volumeMode) {
                    SyncViewModel.VolumeMode.PRISTINE -> "As loud as it can go with the audio untouched: no limiter, no clipping."
                    SyncViewModel.VolumeMode.MATCH -> "As loud as the video's own audio" +
                        (r.videoLoudnessLufs?.let { " (${String.format(Locale.US, "%.1f", it)} LUFS)" } ?: "") + "."
                    SyncViewModel.VolumeMode.AS_RECORDED -> "Exactly the level it was recorded at."
                    SyncViewModel.VolumeMode.CUSTOM -> "Custom level."
                },
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(6.dp))
            Text(SyncEngine.formatDb(vm.gainDb), style = MaterialTheme.typography.titleLarge)
            Slider(
                value = vm.gainDb,
                onValueChange = { vm.gainDb = (it * 2).toInt() / 2f },
                valueRange = SyncEngine.MIN_GAIN_DB..SyncEngine.MAX_GAIN_DB,
                enabled = !vm.busy
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.gainDb = (vm.gainDb - 1f).coerceAtLeast(SyncEngine.MIN_GAIN_DB) }, enabled = !vm.busy) { Text("−1 dB") }
                OutlinedButton(onClick = { vm.gainDb = (vm.gainDb + 1f).coerceAtMost(SyncEngine.MAX_GAIN_DB) }, enabled = !vm.busy) { Text("+1 dB") }
            }
            val limit = r.limiterReductionDb(vm.gainDb)
            if (limit > 0.05) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Limiter on: at this level the loudest peaks would clip, so they're turned down by up to " +
                        String.format(Locale.US, "%.1f", limit) + " dB. Choose Pristine to avoid this.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall
                )
            } else {
                Text("Limiter off: the recording is unchanged apart from volume.", style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(8.dp))
            if (vm.updatingPreview) {
                Spacer(Modifier.height(6.dp))
                Text("Updating the preview at this volume…", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

// ======================= Audio =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioSection(
    vm: SyncViewModel,
    onChooseFolder: () -> Unit,
    onPickDrive: () -> Unit,
    onPickOther: () -> Unit,
) {
    var showAll by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("2. Computer audio", style = MaterialTheme.typography.titleMedium)
            SelectedLine(vm.audioName)
            Spacer(Modifier.height(8.dp))

            // Suggest the newest file (folder or received) when nothing is chosen yet.
            if (vm.audioUri == null) {
                val newestFolder = vm.audioFolderFiles.firstOrNull()
                val newestReceived = vm.receivedFiles.firstOrNull()
                val pickReceived = newestReceived != null &&
                    (newestFolder == null || newestReceived.lastModified() >= newestFolder.modifiedMs)
                val name = if (pickReceived) newestReceived!!.name else newestFolder?.name
                val time = if (pickReceived) newestReceived!!.lastModified() else newestFolder?.modifiedMs
                if (name != null) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp)) {
                            Text("Newest recording", style = MaterialTheme.typography.labelLarge)
                            Text(name, fontWeight = FontWeight.SemiBold)
                            Text(formatTime(time ?: 0), style = MaterialTheme.typography.bodySmall)
                            Text("Is this the one you just recorded?", style = MaterialTheme.typography.bodySmall)
                            Button(onClick = {
                                if (pickReceived) vm.pickReceived(newestReceived!!) else vm.pickFromFolder(newestFolder!!)
                            }, enabled = !vm.busy) { Text("Yes, use it") }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }

            // Default folder
            if (vm.audioFolderUri == null) {
                Text("Choose a folder once and its audio files will be listed here, newest first.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onChooseFolder, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Choose default audio folder")
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("📁 ${vm.audioFolderName ?: "Audio folder"}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { vm.refreshAudioFolder() }, enabled = !vm.busy && !vm.audioFolderLoading) { Text("Refresh") }
                    TextButton(onClick = onChooseFolder, enabled = !vm.busy) { Text("Change") }
                }
                when {
                    vm.audioFolderLoading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    vm.audioFolderError != null -> Text(vm.audioFolderError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    vm.audioFolderFiles.isEmpty() -> Text("No audio files in this folder yet.", style = MaterialTheme.typography.bodySmall)
                    else -> {
                        val files = if (showAll) vm.audioFolderFiles else vm.audioFolderFiles.take(5)
                        files.forEach { f ->
                            FileRow(f.name, fileDetails(f.modifiedMs, f.sizeBytes), vm.audioUri == f.uri, !vm.busy) { vm.pickFromFolder(f) }
                        }
                        if (vm.audioFolderFiles.size > 5) {
                            TextButton(onClick = { showAll = !showAll }) {
                                Text(if (showAll) "Show fewer" else "Show all ${vm.audioFolderFiles.size}")
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onPickDrive, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Pick from Google Drive") }

            // Receive from computer
            Spacer(Modifier.height(8.dp))
            ReceiveSection(vm)

            TextButton(onClick = onPickOther, enabled = !vm.busy) { Text("Other location…", style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun ReceiveSection(vm: SyncViewModel) {
    Text("Receive from computer (Wi-Fi)", style = MaterialTheme.typography.titleSmall)
    val address = vm.receiveAddress
    if (address == null) {
        Text("No Drive needed: send the file from any computer's web browser on the same Wi-Fi.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { vm.startReceiving() }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Receive from computer") }
        vm.receiveError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    } else {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(10.dp)) {
                Text("On the computer, open this address in a web browser:", style = MaterialTheme.typography.bodySmall)
                SelectionContainer { Text(address, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace) }
                Text("Then drop the audio file onto the page. Keep this screen open until it arrives.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { vm.stopReceiving() }) { Text("Stop receiving") }
            }
        }
    }
    Text(
        "Other ways without Drive: the free LocalSend app (Windows, Mac, Linux, Android), or Quick Share on Windows PCs.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (vm.receivedFiles.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Text("Received", style = MaterialTheme.typography.labelLarge)
        vm.receivedFiles.take(5).forEach { f ->
            val selected = vm.audioUri == Uri.fromFile(f)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    FileRow(f.name, fileDetails(f.lastModified(), f.length()), selected, !vm.busy) { vm.pickReceived(f) }
                }
                TextButton(onClick = { vm.deleteReceived(f) }, enabled = !vm.busy) { Text("Delete") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileRow(name: String, details: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text((if (selected) "✓ " else "") + name, style = MaterialTheme.typography.bodyMedium)
            Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun formatTime(ms: Long): String =
    if (ms <= 0) "" else java.text.SimpleDateFormat("EEE d MMM yyyy, h:mm a", Locale.getDefault()).format(java.util.Date(ms))

private fun fileDetails(modifiedMs: Long, sizeBytes: Long): String {
    val size = when {
        sizeBytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", sizeBytes / 1_000_000.0)
        sizeBytes > 0 -> "${sizeBytes / 1000} KB"
        else -> ""
    }
    return listOf(formatTime(modifiedMs), size).filter { it.isNotEmpty() }.joinToString(" · ")
}

// ======================= Misc =======================

@Composable
private fun CrashReportCard() {
    val context = LocalContext.current
    var lastCrash by remember { mutableStateOf(CrashLog.read(context)) }
    lastCrash?.let { report ->
        val clipboard = LocalClipboardManager.current
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("Problem report", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                Text("Something went wrong last time. Copy this and send it to whoever is fixing the app.", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text(report.take(3000), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { clipboard.setText(AnnotatedString(report)) }) { Text("Copy") }
                    OutlinedButton(onClick = { CrashLog.clear(context); lastCrash = null }) { Text("Dismiss") }
                }
            }
        }
    }
}

/** Reads versionName from the build file, so the title always matches the installed build. */
internal fun appVersion(context: Context): String = try {
    @Suppress("DEPRECATION")
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
} catch (_: Exception) {
    "?"
}

private fun shareFile(context: Context, file: File) {
    if (!file.exists()) {
        Toast.makeText(context, "The output file is no longer there. Run Sync & Mux again.", Toast.LENGTH_LONG).show()
        return
    }
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share synced video"))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app available to share the video.", Toast.LENGTH_LONG).show()
    } catch (e: IllegalArgumentException) {
        Toast.makeText(context, "Couldn't share the file: ${e.message}", Toast.LENGTH_LONG).show()
    }
}

private fun formatMb(mb: Double) = if (mb >= 1000) String.format(Locale.US, "%.1f GB", mb / 1000) else "${mb.toInt().coerceAtLeast(1)} MB"

/**
 * Video player (Media3/ExoPlayer). Switching between the synced file and the original keeps
 * the playback position, so you can compare the two audio tracks at the same moment.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun VideoPlayer(file: File, onPlaying: (Boolean) -> Unit) {
    val context = LocalContext.current
    val player = remember { androidx.media3.exoplayer.ExoPlayer.Builder(context).build() }
    DisposableEffect(Unit) {
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) = onPlaying(isPlaying)
        })
        onDispose { player.release(); onPlaying(false) }
    }
    // Pause when the app goes to the background, so the sound doesn't keep playing.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) player.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(file.absolutePath, file.lastModified()) {
        val pos = player.currentPosition
        val wasPlaying = player.isPlaying
        player.setMediaItem(androidx.media3.common.MediaItem.fromUri(Uri.fromFile(file)))
        player.prepare()
        if (pos > 0) player.seekTo(pos)
        player.playWhenReady = wasPlaying
    }
    AndroidView(
        modifier = Modifier.fillMaxWidth().height(280.dp).clipToBounds(),
        factory = { ctx ->
            (android.view.LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as androidx.media3.ui.PlayerView).apply {
                this.player = player
            }
        }
    )
}
