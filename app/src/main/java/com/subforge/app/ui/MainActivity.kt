package com.subforge.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.subforge.app.audio.AudioStreamingDecoder
import com.subforge.app.audio.AudioTrackInfo
import com.subforge.app.engine.SubtitlePostProcessor
import com.subforge.app.engine.SubtitleTask
import com.subforge.app.service.TranscriptionService
import com.subforge.app.service.TranscriptionStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SubForgeScreen()
                }
            }
        }
    }
}

@Composable
private fun SubForgeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by TranscriptionStateHolder.state.collectAsState()

    var hasStorageAccess by remember { mutableStateOf(checkAllFilesPermission()) }
    var modelFolders by remember { mutableStateOf<List<File>>(emptyList()) }
    var selectedModelDir by remember { mutableStateOf<File?>(null) }

    var selectedMediaUri by remember { mutableStateOf<Uri?>(null) }
    var selectedMediaName by remember { mutableStateOf<String?>(null) }
    var audioTracks by remember { mutableStateOf<List<AudioTrackInfo>>(emptyList()) }
    var selectedTrackIndex by remember { mutableStateOf<Int?>(null) }
    var inspectError by remember { mutableStateOf<String?>(null) }

    var task by remember { mutableStateOf(SubtitleTask.TRANSCRIBE_ENGLISH) }
    var sourceLanguage by remember { mutableStateOf("") } // "" = auto-detect
    var prioritizeCenter by remember { mutableStateOf(true) }
    var syncOffsetMs by remember { mutableLongStateOf(0L) }
    var exportStatus by remember { mutableStateOf<String?>(null) }

    fun refreshModels() {
        hasStorageAccess = checkAllFilesPermission()
        if (hasStorageAccess) {
            val found = scanWhisperModels()
            modelFolders = found
            if (selectedModelDir == null || selectedModelDir !in found) {
                selectedModelDir = found.firstOrNull()
            }
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        refreshModels()
    }

    val mediaPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            selectedMediaUri = uri
            selectedMediaName = resolveDisplayName(context, uri)
            inspectError = null
            exportStatus = null

            scope.launch(Dispatchers.IO) {
                val result = runCatching {
                    AudioStreamingDecoder().inspectAudioTracks(context, uri)
                }
                withContext(Dispatchers.Main) {
                    result.onSuccess { tracks ->
                        audioTracks = tracks
                        selectedTrackIndex = tracks.firstOrNull()?.trackIndex
                        if (tracks.isEmpty()) {
                            inspectError = "No supported audio track found. Extract audio to M4A/MP3/WAV and retry."
                        }
                    }.onFailure { err ->
                        audioTracks = emptyList()
                        selectedTrackIndex = null
                        inspectError = "Unsupported container/codec: ${err.message}"
                    }
                }
            }
        }
    }

    val srtExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-subrip")
    ) { outUri ->
        if (outUri != null) {
            scope.launch(Dispatchers.IO) {
                val result = runCatching {
                    context.contentResolver.openOutputStream(outUri)?.bufferedWriter()?.use { writer ->
                        for (cue in uiState.completedCues) {
                            writer.write(SubtitlePostProcessor.formatSrtBlock(cue, syncOffsetMs))
                        }
                    } ?: error("Cannot open output file")
                }
                withContext(Dispatchers.Main) {
                    exportStatus = result.fold(
                        onSuccess = { "Exported ${uiState.completedCues.size} cues (offset ${syncOffsetMs}ms)" },
                        onFailure = { "Export error: ${it.message}" }
                    )
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "SubForge Offline",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "100% on-device Whisper + Silero VAD subtitle generator",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // 1. Model Selection Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. Whisper Model (/SubForgeModels/)", fontWeight = FontWeight.SemiBold)

                if (!hasStorageAccess) {
                    Text(
                        "Grant All Files Access so ONNX Runtime can load your models without copying gigabytes of data.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { openAllFilesPermission(context) }) {
                            Text("Grant Storage Access")
                        }
                        OutlinedButton(onClick = { refreshModels() }) {
                            Text("Refresh")
                        }
                    }
                } else {
                    if (modelFolders.isEmpty()) {
                        Text(
                            "No models found yet. Extract a sherpa-onnx Whisper model into Internal Storage/SubForgeModels/<model-name>/ and tap Refresh.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            modelFolders.forEach { dir ->
                                FilterChip(
                                    selected = selectedModelDir == dir,
                                    onClick = { selectedModelDir = dir },
                                    label = { Text(dir.name) }
                                )
                            }
                        }
                    }
                    OutlinedButton(onClick = { refreshModels() }) {
                        Text("Refresh Models")
                    }
                }
            }
        }

        // 2. Media & Track Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("2. Video or Audio File", fontWeight = FontWeight.SemiBold)

                Button(
                    onClick = { mediaPicker.launch(arrayOf("video/*", "audio/*")) },
                    enabled = !uiState.isRunning
                ) {
                    Text(if (selectedMediaUri == null) "Pick Video or Audio" else "Change Media File")
                }

                selectedMediaName?.let {
                    Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                }

                inspectError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                if (audioTracks.isNotEmpty()) {
                    Text("Audio Track:", style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        audioTracks.forEachIndexed { idx, track ->
                            val label = "#${idx + 1} ${track.language.uppercase()} • ${track.channelCount}ch • ${track.mime.substringAfter('/')}"
                            FilterChip(
                                selected = selectedTrackIndex == track.trackIndex,
                                onClick = { selectedTrackIndex = track.trackIndex },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }
        }

        // 3. Mode & Quality Options
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("3. Mode & Dialogue Tuning", fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = task == SubtitleTask.TRANSCRIBE_ENGLISH,
                        onClick = { task = SubtitleTask.TRANSCRIBE_ENGLISH },
                        label = { Text("English Subtitles") }
                    )
                    FilterChip(
                        selected = task == SubtitleTask.TRANSLATE_TO_ENGLISH,
                        onClick = { task = SubtitleTask.TRANSLATE_TO_ENGLISH },
                        label = { Text("Translate → English") }
                    )
                }

                if (task == SubtitleTask.TRANSLATE_TO_ENGLISH) {
                    Text(
                        "Source language (use Whisper Medium/Large, not Turbo, for translation):",
                        style = MaterialTheme.typography.bodySmall
                    )
                    val langs = listOf("" to "Auto", "ja" to "Japanese", "ko" to "Korean", "hi" to "Hindi", "es" to "Spanish", "fr" to "French")
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        langs.forEach { (code, name) ->
                            FilterChip(
                                selected = sourceLanguage == code,
                                onClick = { sourceLanguage = code },
                                label = { Text(name) }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("5.1 Center-Channel Dialogue Boost", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Isolates movie dialogue from background music & SFX",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = prioritizeCenter, onCheckedChange = { prioritizeCenter = it })
                }
            }
        }

        // 4. Action Buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val canStart = !uiState.isRunning && selectedModelDir != null && selectedMediaUri != null && selectedTrackIndex != null
            Button(
                modifier = Modifier.weight(1f),
                enabled = canStart,
                onClick = {
                    val intent = Intent(context, TranscriptionService::class.java).apply {
                        action = TranscriptionService.ACTION_START
                        data = selectedMediaUri
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        putExtra(TranscriptionService.EXTRA_TRACK_INDEX, selectedTrackIndex!!)
                        putExtra(TranscriptionService.EXTRA_MODEL_DIR, selectedModelDir!!.absolutePath)
                        putExtra(TranscriptionService.EXTRA_TASK, task.name)
                        putExtra(TranscriptionService.EXTRA_SOURCE_LANG, sourceLanguage)
                        putExtra(TranscriptionService.EXTRA_CENTER_CHANNEL, prioritizeCenter)
                        putExtra(TranscriptionService.EXTRA_MEDIA_NAME, selectedMediaName ?: "subtitles")
                    }
                    ContextCompat.startForegroundService(context, intent)
                }
            ) {
                Text(if (uiState.isRunning) "Running..." else "Generate Subtitles")
            }

            if (uiState.isRunning) {
                OutlinedButton(onClick = {
                    context.startService(Intent(context, TranscriptionService::class.java).apply {
                        action = TranscriptionService.ACTION_CANCEL
                    })
                }) {
                    Text("Cancel")
                }
            }
        }

        // 5. Progress & Export Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Status: ${uiState.statusMessage}", fontWeight = FontWeight.SemiBold)

                if (uiState.isRunning) {
                    if (uiState.totalMs > 0) {
                        val frac = (uiState.processedMs.toFloat() / uiState.totalMs.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                        Text(
                            "${SubtitlePostProcessor.formatTimestamp(uiState.processedMs).substringBefore(',')} / " +
                                "${SubtitlePostProcessor.formatTimestamp(uiState.totalMs).substringBefore(',')} • ${uiState.cuesGenerated} cues",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }

                uiState.errorMessage?.let {
                    Text("Error: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                uiState.autoSavedPath?.let {
                    Text("Auto-save path: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                if (uiState.recentCues.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Live Preview:", style = MaterialTheme.typography.labelMedium)
                    uiState.recentCues.forEach { line ->
                        Text("• ${line.replace('\n', ' ')}", style = MaterialTheme.typography.bodySmall)
                    }
                }

                if (uiState.completedCues.isNotEmpty() && !uiState.isRunning) {
                    HorizontalDivider()
                    Text("Sync Offset: ${if (syncOffsetMs >= 0) "+$syncOffsetMs" else syncOffsetMs} ms", fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { syncOffsetMs -= 250 }) { Text("-250ms") }
                        OutlinedButton(onClick = { syncOffsetMs -= 50 }) { Text("-50ms") }
                        OutlinedButton(onClick = { syncOffsetMs = 0 }) { Text("Reset") }
                        OutlinedButton(onClick = { syncOffsetMs += 50 }) { Text("+50ms") }
                        OutlinedButton(onClick = { syncOffsetMs += 250 }) { Text("+250ms") }
                    }
                    Button(
                        onClick = {
                            val defaultName = (selectedMediaName?.substringBeforeLast('.') ?: "subtitles") + ".srt"
                            srtExporter.launch(defaultName)
                        }
                    ) {
                        Text("Export .SRT As...")
                    }
                    exportStatus?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

private fun checkAllFilesPermission(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

private fun openAllFilesPermission(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        context.startActivity(intent)
    }
}

private fun scanWhisperModels(): List<File> {
    val root = File(Environment.getExternalStorageDirectory(), "SubForgeModels")
    if (!root.exists()) root.mkdirs()
    val dirs = root.listFiles()?.filter { it.isDirectory } ?: return emptyList()
    return dirs.filter { dir ->
        val files = dir.listFiles()?.map { it.name.lowercase() }.orEmpty()
        files.any { it.contains("encoder") && it.endsWith(".onnx") } &&
            files.any { it.contains("decoder") && it.endsWith(".onnx") } &&
            files.any { it.contains("tokens") && it.endsWith(".txt") }
    }.sortedBy { it.name }
}

private fun resolveDisplayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return cursor.getString(idx)
        }
    }
    return uri.lastPathSegment ?: "media"
}
