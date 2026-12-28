package com.subforge.app.engine

import android.content.Context
import android.net.Uri
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.subforge.app.audio.AudioStreamingDecoder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileWriter
import kotlin.math.abs

enum class SubtitleTask {
    TRANSCRIBE_ENGLISH,
    TRANSLATE_TO_ENGLISH
}

data class TranscriptionProgress(
    val processedMs: Long,
    val totalMs: Long,
    val cuesGenerated: Int,
    val latestCueText: String
)

class TranscriptionEngine {

    private val decoder = AudioStreamingDecoder()
    private val postProcessor = SubtitlePostProcessor()

    suspend fun transcribeToSrt(
        context: Context,
        mediaUri: Uri,
        trackIndex: Int,
        modelDir: File,
        task: SubtitleTask,
        sourceLanguage: String = "en",
        prioritizeCenterChannel: Boolean = true,
        outputSrtFile: File,
        onProgress: (TranscriptionProgress) -> Unit
    ): List<SubtitleCue> {
        val files = modelDir.listFiles()?.filter { it.isFile }.orEmpty()

        val encoderFile = pickPreferredOnnx(files, "encoder")
            ?: error("Missing Whisper encoder .onnx in ${modelDir.name}")
        val decoderFile = pickPreferredOnnx(files, "decoder")
            ?: error("Missing Whisper decoder .onnx in ${modelDir.name}")
        val tokensFile = files.firstOrNull {
            it.name.contains("tokens", ignoreCase = true) && it.name.endsWith(".txt", ignoreCase = true)
        } ?: error("Missing tokens.txt in ${modelDir.name}")

        val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
        val whisperTask = if (task == SubtitleTask.TRANSLATE_TO_ENGLISH) "translate" else "transcribe"
        val whisperLang = if (task == SubtitleTask.TRANSCRIBE_ENGLISH) "en" else sourceLanguage

        val recognizerConfig = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = encoderFile.absolutePath,
                    decoder = decoderFile.absolutePath,
                    language = whisperLang,
                    task = whisperTask,
                    tailPaddings = 1000
                ),
                tokens = tokensFile.absolutePath,
                numThreads = threads,
                debug = false,
                provider = "cpu"
            ),
            decodingMethod = "greedy_search"
        )

        val vadWindowSize = 512
        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "silero_vad.onnx",
                threshold = 0.42f,
                minSilenceDuration = 0.30f,
                minSpeechDuration = 0.20f,
                windowSize = vadWindowSize,
                maxSpeechDuration = 7.0f
            ),
            sampleRate = 16000,
            numThreads = 1,
            provider = "cpu"
        )

        val recognizer = OfflineRecognizer(assetManager = null, config = recognizerConfig)
        val vad = Vad(assetManager = context.assets, config = vadConfig)
        val allCues = mutableListOf<SubtitleCue>()
        postProcessor.reset()

        var basePtsMs = 0L
        var lastTotalMs = 0L
        val residual = FloatArray(vadWindowSize)
        var residualCount = 0

        outputSrtFile.parentFile?.mkdirs()

        FileWriter(outputSrtFile, false).use { writer ->
            try {
                fun drainVadSegments(currentPosMs: Long, totalDurationMs: Long) {
                    while (!vad.empty()) {
                        val segment = vad.front()
                        vad.pop()

                        val boostedAudio = normalizeDialogueSegment(segment.samples)
                        val startMs = basePtsMs + (segment.start * 1000L) / 16_000L
                        val endMs = startMs + (boostedAudio.size * 1000L) / 16_000L

                        val stream = recognizer.createStream()
                        try {
                            stream.acceptWaveform(boostedAudio, 16_000)
                            recognizer.decode(stream)
                            val text = recognizer.getResult(stream).text
                            val cues = postProcessor.processSegment(text, startMs, endMs)
                            for (cue in cues) {
                                allCues.add(cue)
                                writer.write(SubtitlePostProcessor.formatSrtBlock(cue))
                                writer.flush()
                                onProgress(
                                    TranscriptionProgress(
                                        processedMs = currentPosMs,
                                        totalMs = totalDurationMs,
                                        cuesGenerated = allCues.size,
                                        latestCueText = cue.text
                                    )
                                )
                            }
                        } finally {
                            stream.release()
                        }
                    }
                }

                decoder.decodeTo16kMono(
                    context = context,
                    uri = mediaUri,
                    trackIndex = trackIndex,
                    prioritizeCenterChannel = prioritizeCenterChannel,
                    onBasePtsResolved = { pts -> basePtsMs = pts },
                    onPcmChunk = { samples, currentPosMs, totalDurationMs ->
                        currentCoroutineContext().ensureActive()
                        lastTotalMs = totalDurationMs

                        var offset = 0
                        while (offset < samples.size) {
                            val needed = vadWindowSize - residualCount
                            val toCopy = minOf(needed, samples.size - offset)
                            System.arraycopy(samples, offset, residual, residualCount, toCopy)
                            residualCount += toCopy
                            offset += toCopy

                            if (residualCount == vadWindowSize) {
                                vad.acceptWaveform(residual.copyOf())
                                residualCount = 0
                                drainVadSegments(currentPosMs, totalDurationMs)
                            }
                        }
                    }
                )

                if (residualCount > 0) {
                    val padded = FloatArray(vadWindowSize)
                    System.arraycopy(residual, 0, padded, 0, residualCount)
                    vad.acceptWaveform(padded)
                }
                vad.flush()
                drainVadSegments(lastTotalMs, lastTotalMs)
            } finally {
                vad.release()
                recognizer.release()
            }
        }
        return allCues
    }

    private fun pickPreferredOnnx(files: List<File>, keyword: String): File? {
        val matches = files.filter {
            it.name.contains(keyword, ignoreCase = true) && it.name.endsWith(".onnx", ignoreCase = true)
        }
        return matches.firstOrNull { it.name.contains("int8", ignoreCase = true) }
            ?: matches.firstOrNull()
    }

    private fun normalizeDialogueSegment(samples: FloatArray): FloatArray {
        var peak = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        if (peak < 0.015f || peak >= 0.70f) return samples

        val gain = (0.85f / peak).coerceAtMost(6.0f)
        return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-1f, 1f) }
    }
}
