package com.subforge.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.subforge.app.engine.SubtitleCue
import com.subforge.app.engine.SubtitlePostProcessor
import com.subforge.app.engine.SubtitleTask
import com.subforge.app.engine.TranscriptionEngine
import com.subforge.app.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

data class UiTranscriptionState(
    val isRunning: Boolean = false,
    val statusMessage: String = "Ready",
    val processedMs: Long = 0L,
    val totalMs: Long = 0L,
    val cuesGenerated: Int = 0,
    val recentCues: List<String> = emptyList(),
    val completedCues: List<SubtitleCue> = emptyList(),
    val autoSavedPath: String? = null,
    val errorMessage: String? = null
)

object TranscriptionStateHolder {
    private val _state = MutableStateFlow(UiTranscriptionState())
    val state: StateFlow<UiTranscriptionState> = _state.asStateFlow()

    fun update(transform: (UiTranscriptionState) -> UiTranscriptionState) {
        _state.value = transform(_state.value)
    }
}

class TranscriptionService : Service() {

    companion object {
        const val ACTION_START = "com.subforge.app.START"
        const val ACTION_CANCEL = "com.subforge.app.CANCEL"

        const val EXTRA_TRACK_INDEX = "track_index"
        const val EXTRA_MODEL_DIR = "model_dir"
        const val EXTRA_TASK = "task"
        const val EXTRA_SOURCE_LANG = "source_lang"
        const val EXTRA_CENTER_CHANNEL = "center_channel"
        const val EXTRA_MEDIA_NAME = "media_name"

        private const val CHANNEL_ID = "subforge_transcription"
        private const val NOTIF_ID = 1001
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotificationMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                activeJob?.cancel()
                TranscriptionStateHolder.update {
                    it.copy(isRunning = false, statusMessage = "Cancelled (partial SRT kept on disk)")
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val mediaUri = intent.data ?: return START_NOT_STICKY
                val trackIndex = intent.getIntExtra(EXTRA_TRACK_INDEX, 0)
                val modelDirPath = intent.getStringExtra(EXTRA_MODEL_DIR) ?: return START_NOT_STICKY
                val taskName = intent.getStringExtra(EXTRA_TASK) ?: SubtitleTask.TRANSCRIBE_ENGLISH.name
                val sourceLang = intent.getStringExtra(EXTRA_SOURCE_LANG) ?: "en"
                val prioritizeCenter = intent.getBooleanExtra(EXTRA_CENTER_CHANNEL, true)
                val mediaName = intent.getStringExtra(EXTRA_MEDIA_NAME) ?: "subtitles"

                startJob(
                    mediaUri = mediaUri,
                    trackIndex = trackIndex,
                    modelDir = File(modelDirPath),
                    task = SubtitleTask.valueOf(taskName),
                    sourceLang = sourceLang,
                    prioritizeCenter = prioritizeCenter,
                    mediaName = mediaName
                )
            }
        }
        return START_NOT_STICKY
    }

    private fun startJob(
        mediaUri: Uri,
        trackIndex: Int,
        modelDir: File,
        task: SubtitleTask,
        sourceLang: String,
        prioritizeCenter: Boolean,
        mediaName: String
    ) {
        activeJob?.cancel()

        val initialNotif = buildNotification("Loading Whisper model...", 0, 100, indeterminate = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, initialNotif)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SubForge::TranscriptionLock").apply {
            acquire(6 * 60 * 60 * 1000L) // 6-hour safety timeout
        }

        val baseName = mediaName.substringBeforeLast('.').replace(Regex("""[^\w\-. ]"""), "_").ifBlank { "subtitles" }
        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "SubForgeSubtitles"
        ).apply { mkdirs() }
        val outputFile = File(outDir, "$baseName.srt")

        TranscriptionStateHolder.update {
            UiTranscriptionState(
                isRunning = true,
                statusMessage = "Loading ${modelDir.name}...",
                autoSavedPath = outputFile.absolutePath
            )
        }

        activeJob = serviceScope.launch {
            try {
                val engine = TranscriptionEngine()
                val cues = engine.transcribeToSrt(
                    context = applicationContext,
                    mediaUri = mediaUri,
                    trackIndex = trackIndex,
                    modelDir = modelDir,
                    task = task,
                    sourceLanguage = sourceLang,
                    prioritizeCenterChannel = prioritizeCenter,
                    outputSrtFile = outputFile,
                    onProgress = { progress ->
                        TranscriptionStateHolder.update { prev ->
                            val updatedRecent = (prev.recentCues + progress.latestCueText).takeLast(5)
                            prev.copy(
                                isRunning = true,
                                statusMessage = "Transcribing...",
                                processedMs = progress.processedMs,
                                totalMs = progress.totalMs,
                                cuesGenerated = progress.cuesGenerated,
                                recentCues = updatedRecent
                            )
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastNotificationMs > 1000L) {
                            lastNotificationMs = now
                            val pct = if (progress.totalMs > 0) {
                                ((progress.processedMs * 100) / progress.totalMs).toInt().coerceIn(0, 100)
                            } else 0
                            val text = "${SubtitlePostProcessor.formatTimestamp(progress.processedMs).substringBefore(',')} • ${progress.cuesGenerated} cues"
                            val notif = buildNotification(text, pct, 100, indeterminate = progress.totalMs <= 0)
                            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(NOTIF_ID, notif)
                        }
                    }
                )

                TranscriptionStateHolder.update { prev ->
                    prev.copy(
                        isRunning = false,
                        statusMessage = "Completed (${cues.size} cues)",
                        processedMs = prev.totalMs,
                        cuesGenerated = cues.size,
                        completedCues = cues,
                        autoSavedPath = outputFile.absolutePath
                    )
                }
            } catch (_: CancellationException) {
                // Handled by ACTION_CANCEL
            } catch (t: Throwable) {
                TranscriptionStateHolder.update { prev ->
                    prev.copy(
                        isRunning = false,
                        statusMessage = "Failed",
                        errorMessage = t.message ?: t.javaClass.simpleName
                    )
                }
            } finally {
                runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun buildNotification(text: String, progress: Int, max: Int, indeterminate: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelIntent = PendingIntent.getService(
            this, 1, Intent(this, TranscriptionService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("SubForge Offline")
            .setContentText(text)
            .setProgress(max, progress, indeterminate)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Subtitle Generation",
            NotificationManager.IMPORTANCE_LOW
        )
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        activeJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }
}
