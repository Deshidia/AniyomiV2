package eu.kanade.tachiyomi.ui.player.utils

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * A single subtitle line. Times are absolute (relative to the beginning of the video), in milliseconds.
 */
data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * Pure helpers (no Android dependencies) used by [GeminiSubtitleGenerator] to turn what Gemini returns for
 * one audio chunk into clean cues, and to export them as SRT.
 */
object SubtitleCues {

    /** Length of the audio slice that is sent to Gemini in each request. */
    const val CHUNK_SECONDS = 60

    /**
     * Extra audio appended to every slice so that a sentence that crosses a chunk boundary is transcribed
     * completely. Cues that *start* inside the padding belong to the next chunk.
     */
    const val PADDING_SECONDS = 3

    private const val MIN_DURATION_MS = 700L
    private const val MAX_DURATION_MS = 10_000L
    private const val MIN_GAP_MS = 400L
    private const val MS_PER_CHAR = 65L

    fun chunkIndexFor(positionSeconds: Float): Int = (max(0f, positionSeconds) / CHUNK_SECONDS).toInt()

    fun chunkStartSeconds(index: Int): Int = index * CHUNK_SECONDS

    /** Index of the last chunk of a video, or null if its duration isn't known yet. */
    fun lastChunkIndex(durationSeconds: Float): Int? {
        return if (durationSeconds > 0f) chunkIndexFor(max(0f, durationSeconds - 0.5f)) else null
    }

    /**
     * Decides which chunk should be sent next: the first one, starting from where the user is watching and
     * looking at most [lookahead] chunks ahead, for which [skip] is false. Starting from the playback
     * position makes the subtitles show up where they are needed first, and also after a seek.
     * Returns null when there is nothing left to do for now.
     */
    fun nextChunk(positionSeconds: Float, durationSeconds: Float, lookahead: Int, skip: (Int) -> Boolean): Int? {
        val last = lastChunkIndex(durationSeconds) ?: Int.MAX_VALUE
        val current = min(chunkIndexFor(positionSeconds), last)
        val end = min(current + lookahead, last)
        return (current..end).firstOrNull { !skip(it) }
    }

    /** True when every chunk of a video of known duration satisfies [isDone]. */
    fun allChunksDone(durationSeconds: Float, isDone: (Int) -> Boolean): Boolean {
        val last = lastChunkIndex(durationSeconds) ?: return false
        return (0..last).all(isDone)
    }

    /**
     * Parses the timestamps a model is likely to produce: `MM:SS`, `MM:SS.s`, `MM:SS,mmm`, `H:MM:SS(.mmm)`,
     * plain seconds (`12.5`) or seconds with a trailing `s`. Returns null if it isn't a valid time.
     */
    fun parseTimestamp(raw: String): Long? {
        val s = raw.trim().removeSuffix("s").trim().replace(',', '.')
        if (s.isEmpty()) return null
        val parts = s.split(':')
        if (parts.size > 3) return null
        var seconds = 0.0
        for (part in parts) {
            val value = part.trim().toDoubleOrNull() ?: return null
            if (value < 0 || value.isNaN() || value.isInfinite()) return null
            seconds = seconds * 60 + value
        }
        return (seconds * 1000).roundToLong()
    }

    /**
     * Converts the raw cues returned for one chunk into cues with absolute times.
     *
     * @param raw cues as returned by the model, with times relative to the start of the audio slice
     * @param chunkStartMs absolute time at which the audio slice starts
     * @param ownedLengthMs how much of the slice belongs to this chunk (the rest is padding)
     */
    fun normalize(
        raw: List<RawCue>,
        chunkStartMs: Long,
        ownedLengthMs: Long = CHUNK_SECONDS * 1000L,
    ): List<SubtitleCue> {
        val paddedLengthMs = ownedLengthMs + PADDING_SECONDS * 1000L

        val parsed = raw.mapNotNull { cue ->
            val text = cleanText(cue.text)
            if (text.isEmpty()) return@mapNotNull null
            val start = parseTimestamp(cue.start) ?: return@mapNotNull null
            // Cues that start in the padding are handled by the next chunk; the rest are hallucinated times
            if (start >= ownedLengthMs || start > paddedLengthMs) return@mapNotNull null

            val estimated = (MIN_DURATION_MS + text.length * MS_PER_CHAR).coerceAtMost(MAX_DURATION_MS)
            var end = parseTimestamp(cue.end) ?: (start + estimated)
            if (end <= start) end = start + estimated
            end = min(end, start + MAX_DURATION_MS)
            end = min(end, paddedLengthMs + 1_000L)
            if (end - start < MIN_DURATION_MS) end = start + MIN_DURATION_MS

            SubtitleCue(chunkStartMs + start, chunkStartMs + end, text)
        }.sortedBy { it.startMs }

        // Don't let a line stay on screen while the next one is already being spoken
        return parsed.mapIndexed { i, cue ->
            val next = parsed.getOrNull(i + 1)
            if (next != null && cue.endMs > next.startMs && next.startMs - cue.startMs >= MIN_GAP_MS) {
                cue.copy(endMs = next.startMs)
            } else {
                cue
            }
        }
    }

    /** Collapses whitespace, keeps (at most) a line break between lines and removes characters that break SRT. */
    fun cleanText(text: String): String {
        return text
            .replace("\r", "")
            .replace("-->", "–")
            .lines()
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    /** `HH:MM:SS,mmm` */
    fun formatSrtTime(ms: Long): String {
        val total = max(0L, ms)
        val millis = total % 1000
        val seconds = total / 1000 % 60
        val minutes = total / 60_000 % 60
        val hours = total / 3_600_000
        return "%02d:%02d:%02d,%03d".format(Locale.ROOT, hours, minutes, seconds, millis)
    }

    fun toSrt(cues: List<SubtitleCue>): String {
        val sb = StringBuilder()
        cues.forEachIndexed { i, cue ->
            sb.append(i + 1).append('\n')
            sb.append(formatSrtTime(cue.startMs)).append(" --> ").append(formatSrtTime(cue.endMs)).append('\n')
            sb.append(cue.text).append("\n\n")
        }
        return sb.toString()
    }

    /** Fraction of the shorter cue that is covered by the other one (0..1). */
    internal fun overlapRatio(a: SubtitleCue, b: SubtitleCue): Float {
        val overlap = min(a.endMs, b.endMs) - max(a.startMs, b.startMs)
        if (overlap <= 0) return 0f
        val shorter = min(a.endMs - a.startMs, b.endMs - b.startMs).coerceAtLeast(1)
        return overlap.toFloat() / shorter
    }
}

/** A cue exactly as the model returned it (times are still text, relative to the audio slice). */
data class RawCue(
    val start: String,
    val end: String,
    val text: String,
)

/**
 * The cues of one episode, grouped by the chunk they were generated from.
 *
 * Chunks may be completed in any order (the user can seek around), so the final timeline is always
 * rebuilt walking the chunks in order. When a cue repeats what the previous chunk already said (because of
 * the audio padding) the earlier one wins, which makes the result independent of the processing order.
 */
class SubtitleTimeline {

    private val chunks = sortedMapOf<Int, List<SubtitleCue>>()

    @Synchronized
    fun has(index: Int): Boolean = chunks.containsKey(index)

    @Synchronized
    fun isEmpty(): Boolean = chunks.isEmpty()

    @Synchronized
    fun put(index: Int, cues: List<SubtitleCue>) {
        chunks[index] = cues
    }

    /** Last [count] lines before chunk [index], useful to give the model some context. */
    @Synchronized
    fun linesBefore(index: Int, count: Int): List<String> {
        return chunks.headMap(index).values.lastOrNull { it.isNotEmpty() }
            ?.takeLast(count)
            ?.map { it.text.replace('\n', ' ') }
            .orEmpty()
    }

    @Synchronized
    fun cues(): List<SubtitleCue> {
        val result = mutableListOf<SubtitleCue>()
        var previousChunk = emptyList<SubtitleCue>()
        for ((_, cues) in chunks) {
            val kept = cues.filter { cue -> previousChunk.none { SubtitleCues.overlapRatio(it, cue) > 0.5f } }
            result += kept
            if (cues.isNotEmpty()) previousChunk = cues
        }
        return result.sortedBy { it.startMs }
    }

    @Synchronized
    fun toSrt(): String = SubtitleCues.toSrt(cues())

    // Disk cache -------------------------------------------------------------------------------------------

    /**
     * Line based format, so it doesn't need any library:
     * ```
     * v1
     * C<TAB>chunkIndex
     * T<TAB>startMs<TAB>endMs<TAB>escaped text
     * ```
     */
    @Synchronized
    fun serialize(): String {
        val sb = StringBuilder("v1\n")
        for ((index, cues) in chunks) {
            sb.append("C\t").append(index).append('\n')
            for (cue in cues) {
                sb.append("T\t").append(cue.startMs).append('\t').append(cue.endMs).append('\t')
                    .append(escape(cue.text)).append('\n')
            }
        }
        return sb.toString()
    }

    companion object {
        fun deserialize(data: String): SubtitleTimeline? {
            val lines = data.lines()
            if (lines.firstOrNull() != "v1") return null
            val timeline = SubtitleTimeline()
            var index: Int? = null
            var current = mutableListOf<SubtitleCue>()

            fun flush() {
                index?.let { timeline.put(it, current) }
                current = mutableListOf()
            }

            for (line in lines.drop(1)) {
                if (line.isEmpty()) continue
                val fields = line.split('\t', limit = 4)
                when (fields[0]) {
                    "C" -> {
                        flush()
                        index = fields.getOrNull(1)?.toIntOrNull() ?: return null
                    }
                    "T" -> {
                        if (fields.size < 4 || index == null) return null
                        val start = fields[1].toLongOrNull() ?: return null
                        val end = fields[2].toLongOrNull() ?: return null
                        current += SubtitleCue(start, end, unescape(fields[3]))
                    }
                    else -> return null
                }
            }
            flush()
            return timeline
        }

        internal fun escape(text: String): String {
            return buildString {
                for (c in text) {
                    when (c) {
                        '\\' -> append("\\\\")
                        '\n' -> append("\\n")
                        '\t' -> append("\\t")
                        '\r' -> {}
                        else -> append(c)
                    }
                }
            }
        }

        internal fun unescape(text: String): String {
            return buildString {
                var i = 0
                while (i < text.length) {
                    val c = text[i]
                    if (c == '\\' && i + 1 < text.length) {
                        when (text[i + 1]) {
                            'n' -> append('\n')
                            't' -> append('\t')
                            '\\' -> append('\\')
                            else -> append(text[i + 1])
                        }
                        i += 2
                    } else {
                        append(c)
                        i++
                    }
                }
            }
        }
    }
}
