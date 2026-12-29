package eu.kanade.tachiyomi.ui.player.utils

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.ceil
import kotlin.math.min

/**
 * Generates Spanish subtitles for the video that is playing by listening to its audio with Gemini.
 *
 * The audio is processed in chunks of [SubtitleCues.CHUNK_SECONDS] seconds, always starting from where the
 * user is watching (so the subtitles appear as soon as possible, also after a seek) and only a few chunks
 * ahead (so nothing is paid for audio the user never reaches). Every finished chunk is saved on disk, so
 * opening the same episode again doesn't call the API again, and the whole timeline is written to an `.srt`
 * file that the player loads as a normal subtitle track.
 */
class GeminiSubtitleGenerator(
    private val context: Context,
    private val client: GeminiSubtitleClient = GeminiSubtitleClient(),
    private val extractor: AudioChunkExtractor = AudioChunkExtractor(context),
) {

    class Session(
        /** Identifies the episode (+ audio track + model + prompt) in the on-disk cache. */
        val cacheKey: String,
        val source: AudioSource,
        val apiKey: String,
        val model: String,
        val animeTitle: String?,
        val episodeName: String?,
        /** Instructions for Gemini; empty means the built-in default. */
        val prompt: String = "",
    )

    sealed interface Failure {
        data object InvalidKey : Failure
        data class ModelUnavailable(val message: String) : Failure
        data object NoAudio : Failure
        data class Other(val message: String) : Failure
    }

    interface Listener {
        /** The `.srt` was (re)written and contains at least one cue. May be called from any thread. */
        fun onSubtitlesUpdated(srt: File)

        /** Something that can't be fixed by trying again happened; the generator stops after this. */
        fun onFailure(failure: Failure)
    }

    private class NoAudioStreamException : Exception("The video has no audio stream")

    /**
     * Runs until the whole video has been processed, a fatal error happens, or the coroutine is cancelled
     * (which also stops any ffmpeg process and HTTP request in flight).
     */
    suspend fun run(
        session: Session,
        position: () -> Float,
        duration: () -> Float,
        listener: Listener,
    ) {
        val dir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        pruneCache(dir)

        val cacheFile = File(dir, "${session.cacheKey}.cache")
        val srtFile = File(dir, "${session.cacheKey}.srt")

        val timeline = loadCache(cacheFile) ?: SubtitleTimeline()
        var anyChunkDone = !timeline.isEmpty()
        if (timeline.cues().isNotEmpty()) {
            writeAtomically(srtFile, timeline.toSrt())
            listener.onSubtitlesUpdated(srtFile)
        }

        val failedAt = HashMap<Int, Long>()
        var consecutiveFailures = 0

        while (true) {
            currentCoroutineContext().ensureActive()

            val now = System.currentTimeMillis()
            val totalSeconds = duration()
            val target = SubtitleCues.nextChunk(position(), totalSeconds, LOOKAHEAD_CHUNKS) { index ->
                timeline.has(index) || failedAt[index]?.let { now - it < RETRY_FAILED_CHUNK_AFTER_MS } == true
            }

            if (target == null) {
                if (SubtitleCues.allChunksDone(totalSeconds, timeline::has)) return
                delay(IDLE_POLL_MS)
                continue
            }

            try {
                val cues = processChunk(session, dir, target, totalSeconds, timeline)
                timeline.put(target, cues)
                anyChunkDone = true
                consecutiveFailures = 0
                failedAt.remove(target)

                writeAtomically(cacheFile, timeline.serialize())
                val all = timeline.cues()
                if (all.isNotEmpty()) {
                    writeAtomically(srtFile, SubtitleCues.toSrt(all))
                    listener.onSubtitlesUpdated(srtFile)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeminiException.InvalidKey) {
                listener.onFailure(Failure.InvalidKey)
                return
            } catch (e: GeminiException.ModelUnavailable) {
                listener.onFailure(Failure.ModelUnavailable(e.message.orEmpty()))
                return
            } catch (e: GeminiException.BadRequest) {
                listener.onFailure(Failure.Other(e.message.orEmpty()))
                return
            } catch (e: NoAudioStreamException) {
                if (!anyChunkDone) {
                    listener.onFailure(Failure.NoAudio)
                    return
                }
                failedAt[target] = now
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Gemini subtitles: chunk $target failed" }
                failedAt[target] = now
                consecutiveFailures++
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    listener.onFailure(Failure.Other(e.message.orEmpty()))
                    return
                }
                delay(FAILURE_BACKOFF_MS * consecutiveFailures)
            }
        }
    }

    private suspend fun processChunk(
        session: Session,
        dir: File,
        index: Int,
        durationSeconds: Float,
        timeline: SubtitleTimeline,
    ): List<SubtitleCue> {
        val startSeconds = SubtitleCues.chunkStartSeconds(index)
        val maxClip = SubtitleCues.CHUNK_SECONDS + SubtitleCues.PADDING_SECONDS
        val clipSeconds = if (durationSeconds > 0f) {
            min(maxClip, ceil(durationSeconds - startSeconds).toInt()).coerceAtLeast(1)
        } else {
            maxClip
        }

        val wav = File(dir, "${session.cacheKey}_$index.wav")
        try {
            when (val result = extractor.extract(session.source, startSeconds, clipSeconds, wav)) {
                AudioChunkResult.Ready -> Unit
                AudioChunkResult.Empty -> return emptyList()
                is AudioChunkResult.Failed -> {
                    if (result.noAudioStream) throw NoAudioStreamException()
                    throw GeminiException.Transient(result.message)
                }
            }

            val request = GeminiSubtitleClient.Request(
                apiKey = session.apiKey,
                model = session.model,
                audio = wav,
                clipSeconds = clipSeconds,
                animeTitle = session.animeTitle,
                episodeName = session.episodeName,
                previousLines = if (index > 0 && timeline.has(index - 1)) {
                    timeline.linesBefore(index, CONTEXT_LINES)
                } else {
                    emptyList()
                },
                prompt = session.prompt,
            )
            val raw = requestWithRetries(request)
            return SubtitleCues.normalize(raw, startSeconds * 1000L)
        } finally {
            wav.delete()
        }
    }

    private suspend fun requestWithRetries(request: GeminiSubtitleClient.Request): List<RawCue> {
        var attempt = 0
        while (true) {
            try {
                return client.transcribeAndTranslate(request)
            } catch (e: GeminiException.RateLimited) {
                if (++attempt > MAX_RATE_LIMIT_RETRIES) throw e
                delay((e.retryAfterMs ?: (RATE_LIMIT_BASE_DELAY_MS shl (attempt - 1))).coerceIn(1_000L, 120_000L))
            } catch (e: GeminiException.Transient) {
                if (++attempt > MAX_TRANSIENT_RETRIES) throw e
                delay(TRANSIENT_BASE_DELAY_MS * attempt)
            } catch (e: GeminiException.InvalidResponse) {
                // The model occasionally returns broken JSON; asking again almost always fixes it
                if (++attempt > MAX_INVALID_RESPONSE_RETRIES) throw e
                delay(1_000L)
            }
        }
    }

    // Disk ---------------------------------------------------------------------------------------------------

    private fun loadCache(file: File): SubtitleTimeline? {
        return try {
            file.takeIf { it.isFile }?.readText()?.let { SubtitleTimeline.deserialize(it) }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Gemini subtitles: could not read the cache" }
            null
        }
    }

    private fun writeAtomically(target: File, text: String) {
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            target.delete()
            temp.renameTo(target)
        }
    }

    /** Old subtitles are removed after a month, and leftovers of an interrupted extraction after an hour. */
    private fun pruneCache(dir: File) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { file ->
            val maxAge = if (file.extension == "wav" || file.extension == "tmp") ONE_HOUR_MS else ONE_MONTH_MS
            if (now - file.lastModified() > maxAge) file.delete()
        }
    }

    companion object {
        /** The newest Gemini model at the time of writing. Can be changed in the settings. */
        const val DEFAULT_MODEL = "gemini-4-argon"

        private const val CACHE_DIR = "gemini_subtitles"

        /** How many chunks (of [SubtitleCues.CHUNK_SECONDS] each) are prepared ahead of the playback position. */
        private const val LOOKAHEAD_CHUNKS = 3
        private const val CONTEXT_LINES = 3

        private const val IDLE_POLL_MS = 2_000L
        private const val RETRY_FAILED_CHUNK_AFTER_MS = 60_000L
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val FAILURE_BACKOFF_MS = 3_000L

        private const val MAX_RATE_LIMIT_RETRIES = 4
        private const val RATE_LIMIT_BASE_DELAY_MS = 5_000L
        private const val MAX_TRANSIENT_RETRIES = 3
        private const val TRANSIENT_BASE_DELAY_MS = 2_000L
        private const val MAX_INVALID_RESPONSE_RETRIES = 2

        private const val ONE_HOUR_MS = 60 * 60 * 1000L
        private const val ONE_MONTH_MS = 30L * 24 * ONE_HOUR_MS

        /**
         * Name (without extension) of the cache files of an episode. Built from stable identifiers instead of
         * the stream URL, because source URLs usually carry tokens that change on every visit.
         */
        fun cacheKey(vararg parts: Any?): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(parts.joinToString("|").toByteArray())
            return digest.take(12).joinToString("") { String.format(Locale.ROOT, "%02x", it) }
        }
    }
}
