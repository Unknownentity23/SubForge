package com.subforge.app.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteOrder

data class AudioTrackInfo(
    val trackIndex: Int,
    val mime: String,
    val language: String,
    val channelCount: Int,
    val sampleRate: Int,
    val durationMs: Long
)

class AudioStreamingDecoder {

    companion object {
        const val TARGET_SAMPLE_RATE = 16_000
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }

    fun inspectAudioTracks(context: Context, uri: Uri): List<AudioTrackInfo> {
        val tracks = mutableListOf<AudioTrackInfo>()
        val extractor = MediaExtractor()
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Cannot open media file")

        try {
            extractor.setDataSource(pfd.fileDescriptor)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    tracks.add(
                        AudioTrackInfo(
                            trackIndex = i,
                            mime = mime,
                            language = format.getString(MediaFormat.KEY_LANGUAGE) ?: "und",
                            channelCount = format.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2),
                            sampleRate = format.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 48_000),
                            durationMs = format.getLongOrDefault(MediaFormat.KEY_DURATION, 0L) / 1000L
                        )
                    )
                }
            }
        } finally {
            extractor.release()
            pfd.close()
        }
        return tracks
    }

    suspend fun decodeTo16kMono(
        context: Context,
        uri: Uri,
        trackIndex: Int,
        prioritizeCenterChannel: Boolean = true,
        onBasePtsResolved: (Long) -> Unit,
        onPcmChunk: suspend (samples: FloatArray, currentPosMs: Long, totalDurationMs: Long) -> Unit
    ) {
        val extractor = MediaExtractor()
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Cannot open media file")

        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(pfd.fileDescriptor)
            extractor.selectTrack(trackIndex)

            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("Unknown audio MIME type")
            val totalDurationMs = inputFormat.getLongOrDefault(MediaFormat.KEY_DURATION, 0L) / 1000L

            var currentSampleRate = inputFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 48_000)
            var currentChannels = inputFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var currentPcmEncoding = inputFormat.getIntegerOrDefault(
                MediaFormat.KEY_PCM_ENCODING,
                AudioFormat.ENCODING_PCM_16BIT
            )

            var resampler = LinearResampler(currentSampleRate, TARGET_SAMPLE_RATE)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var basePtsSet = false

            while (!outputDone) {
                currentCoroutineContext().ensureActive()

                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inIndex)!!
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                            codec.queueInputBuffer(inIndex, 0, sampleSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        currentSampleRate = outFmt.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, currentSampleRate)
                        currentChannels = outFmt.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, currentChannels)
                        currentPcmEncoding = outFmt.getIntegerOrDefault(
                            MediaFormat.KEY_PCM_ENCODING,
                            AudioFormat.ENCODING_PCM_16BIT
                        )
                        resampler = LinearResampler(currentSampleRate, TARGET_SAMPLE_RATE)
                    }
                    outIndex >= 0 -> {
                        if (bufferInfo.size > 0) {
                            val outBuffer = codec.getOutputBuffer(outIndex)!!
                            outBuffer.position(bufferInfo.offset)
                            outBuffer.limit(bufferInfo.offset + bufferInfo.size)

                            if (!basePtsSet) {
                                onBasePtsResolved(bufferInfo.presentationTimeUs / 1000L)
                                basePtsSet = true
                            }

                            val monoFloat = extractMonoFloat(
                                buffer = outBuffer,
                                channels = currentChannels,
                                encoding = currentPcmEncoding,
                                prioritizeCenter = prioritizeCenterChannel
                            )
                            val pcm16k = resampler.process(monoFloat)
                            if (pcm16k.isNotEmpty()) {
                                onPcmChunk(pcm16k, bufferInfo.presentationTimeUs / 1000L, totalDurationMs)
                            }
                        }

                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
            pfd.close()
        }
    }

    private fun extractMonoFloat(
        buffer: java.nio.ByteBuffer,
        channels: Int,
        encoding: Int,
        prioritizeCenter: Boolean
    ): FloatArray {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val isFloat = encoding == AudioFormat.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val totalSamples = buffer.remaining() / bytesPerSample
        val frameCount = totalSamples / channels.coerceAtLeast(1)
        val mono = FloatArray(frameCount)

        val readSample: () -> Float = if (isFloat) {
            { buffer.float.coerceIn(-1f, 1f) }
        } else {
            { (buffer.short.toFloat() / 32768f).coerceIn(-1f, 1f) }
        }

        for (i in 0 until frameCount) {
            mono[i] = when {
                channels == 1 -> readSample()
                channels == 2 -> (readSample() + readSample()) * 0.5f
                (channels == 6 || channels == 8) && prioritizeCenter -> {
                    // MPEG/Android surround layout: 0=FL, 1=FR, 2=Center, 3=LFE, 4+=Surrounds
                    val fl = readSample()
                    val fr = readSample()
                    val fc = readSample()
                    repeat(channels - 3) { readSample() } // discard LFE + surrounds
                    (fc * 0.70f + fl * 0.15f + fr * 0.15f).coerceIn(-1f, 1f)
                }
                else -> {
                    var sum = 0f
                    repeat(channels) { sum += readSample() }
                    (sum / channels).coerceIn(-1f, 1f)
                }
            }
        }
        return mono
    }

    private class LinearResampler(private val inRate: Int, private val outRate: Int) {
        private val step = inRate.toDouble() / outRate.toDouble()
        private var phase = 0.0
        private var prevSample = 0f
        private var hasPrev = false

        fun process(input: FloatArray): FloatArray {
            if (inRate == outRate || input.isEmpty()) return input

            val estimatedOut = ((input.size / step) + 2).toInt()
            val out = FloatArray(estimatedOut)
            var outIdx = 0

            if (!hasPrev) {
                prevSample = input[0]
                hasPrev = true
            }

            while (phase < input.size) {
                val i0 = kotlin.math.floor(phase).toInt()
                val frac = (phase - i0).toFloat()
                val s0 = if (i0 < 0) prevSample else input[i0]
                val s1 = if (i0 + 1 < input.size) input[i0 + 1] else s0

                if (outIdx < out.size) {
                    out[outIdx++] = s0 + frac * (s1 - s0)
                }
                phase += step
            }

            phase -= input.size
            prevSample = input.last()
            return out.copyOf(outIdx)
        }
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default

    private fun MediaFormat.getLongOrDefault(key: String, default: Long): Long =
        if (containsKey(key)) getLong(key) else default
}
