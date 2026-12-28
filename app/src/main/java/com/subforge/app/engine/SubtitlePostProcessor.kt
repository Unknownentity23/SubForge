package com.subforge.app.engine

import java.util.Locale

data class SubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String
)

class SubtitlePostProcessor(
    private val maxCharsPerLine: Int = 42,
    private val maxLinesPerCue: Int = 2,
    private val minCueDurationMs: Long = 900L,
    private val cueGapMs: Long = 25L
) {
    private val hallucinationPhrases = setOf(
        "thank you", "thank you.", "thanks for watching", "thanks for watching.",
        "thanks for watching!", "thank you for watching.", "please subscribe",
        "subtitles by", "amara.org", "you", "you.", "bye.", "bye-bye.",
        "mbc", "music", "[music]", "(music)", "[silence]", "(silence)"
    )

    private val repeatedPhraseRegex = Regex("""\b(\w+(?:\s+\w+){0,3})(?:\s+\1){3,}\b""", RegexOption.IGNORE_CASE)
    private var lastEndMs = 0L
    private var nextIndex = 1

    fun reset() {
        lastEndMs = 0L
        nextIndex = 1
    }

    fun processSegment(rawText: String, startMs: Long, endMs: Long): List<SubtitleCue> {
        val cleaned = cleanText(rawText) ?: return emptyList()
        val maxCharsPerCue = maxCharsPerLine * maxLinesPerCue

        val chunks = if (cleaned.length <= maxCharsPerCue) {
            listOf(cleaned)
        } else {
            splitIntoReadableChunks(cleaned, maxCharsPerCue)
        }

        val totalChars = chunks.sumOf { it.length }.coerceAtLeast(1)
        val totalDuration = (endMs - startMs).coerceAtLeast(minCueDurationMs)

        val result = mutableListOf<SubtitleCue>()
        var cursorMs = maxOf(startMs, lastEndMs + cueGapMs)

        for ((i, chunk) in chunks.withIndex()) {
            val shareMs = if (i == chunks.lastIndex) {
                (endMs - cursorMs).coerceAtLeast(minCueDurationMs)
            } else {
                ((totalDuration * chunk.length) / totalChars).coerceAtLeast(minCueDurationMs)
            }

            val cueStart = cursorMs
            val cueEnd = maxOf(cueStart + minCueDurationMs, cueStart + shareMs)
            val balancedText = balanceTwoLines(chunk, maxCharsPerLine)

            result.add(
                SubtitleCue(
                    index = nextIndex++,
                    startMs = cueStart,
                    endMs = cueEnd,
                    text = balancedText
                )
            )
            cursorMs = cueEnd + cueGapMs
            lastEndMs = cueEnd
        }

        return result
    }

    private fun cleanText(raw: String): String? {
        var text = raw.replace(Regex("""\s+"""), " ").trim()
        // Strip Whisper non-speech tokens or stray music notes
        text = text.replace(Regex("""\[[^\]]*\]"""), "").trim()
        text = text.replace("♪", "").trim()

        if (text.isBlank()) return null
        if (text.lowercase(Locale.ROOT) in hallucinationPhrases) return null
        if (repeatedPhraseRegex.containsMatchIn(text)) return null

        return text
    }

    private fun splitIntoReadableChunks(text: String, maxLen: Int): List<String> {
        // First try splitting on sentence boundaries
        val sentences = text.split(Regex("""(?<=[.!?])\s+"""))
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (sentence in sentences) {
            if (current.isNotEmpty() && current.length + 1 + sentence.length > maxLen) {
                chunks.add(current.toString().trim())
                current.clear()
            }
            if (sentence.length <= maxLen) {
                if (current.isNotEmpty()) current.append(' ')
                current.append(sentence)
            } else {
                // Hard-split overly long run-on sentence on commas or spaces
                val words = sentence.split(" ")
                for (word in words) {
                    if (current.isNotEmpty() && current.length + 1 + word.length > maxLen) {
                        chunks.add(current.toString().trim())
                        current.clear()
                    }
                    if (current.isNotEmpty()) current.append(' ')
                    current.append(word)
                }
            }
        }
        if (current.isNotEmpty()) chunks.add(current.toString().trim())
        return chunks
    }

    private fun balanceTwoLines(text: String, maxLineLen: Int): String {
        if (text.length <= maxLineLen) return text

        val mid = text.length / 2
        var bestSplit = -1
        var bestScore = Int.MAX_VALUE

        for (i in text.indices) {
            if (text[i] == ' ') {
                val leftLen = i
                val rightLen = text.length - i - 1
                if (leftLen <= maxLineLen && rightLen <= maxLineLen) {
                    var score = kotlin.math.abs(mid - i)
                    // Prefer splitting right after punctuation
                    if (i > 0 && text[i - 1] in charArrayOf(',', '.', '?', '!', ';', ':')) {
                        score -= 8
                    }
                    if (score < bestScore) {
                        bestScore = score
                        bestSplit = i
                    }
                }
            }
        }

        return if (bestSplit != -1) {
            text.substring(0, bestSplit).trim() + "\n" + text.substring(bestSplit + 1).trim()
        } else {
            text
        }
    }

    companion object {
        fun formatSrtBlock(cue: SubtitleCue, offsetMs: Long = 0L): String {
            val start = (cue.startMs + offsetMs).coerceAtLeast(0L)
            val end = (cue.endMs + offsetMs).coerceAtLeast(start + 200L)
            return "${cue.index}\n${formatTimestamp(start)} --> ${formatTimestamp(end)}\n${cue.text}\n\n"
        }

        fun formatTimestamp(ms: Long): String {
            val hours = ms / 3_600_000
            val minutes = (ms % 3_600_000) / 60_000
            val seconds = (ms % 60_000) / 1_000
            val millis = ms % 1_000
            return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
        }
    }
}
