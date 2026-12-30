package eu.kanade.tachiyomi.ui.player.utils

import android.content.Context
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * ahead (so nothing is paid for audio the user never reaches). Two chunks are processed at the same time,
 * which keeps up with playback on slow models. Every finished chunk is saved on disk, so opening the same
 * episode again doesn't call the API again, and the whole timeline is written to an `.srt` file that the
 * player loads as a normal subtitle track.
 *
 * The key/model to use is a *chain*: the main one first, and then every backup model in the order the user
 * wrote them. When Gemini rejects one (bad key, model unavailable, quota exhausted) the next one takes over
 * for the rest of the video, so being left without subtitles needs every single one of them to fail.
 */
class GeminiSubtitleGenerator(
    private val context: Context,
    private val client: GeminiSubtitleClient = GeminiSubtitleClient(),
    private val extractor: AudioChunkExtractor = AudioChunkExtractor(context),
    /** Only used with transcription-only models (gemini-transcribe-1): translates their transcript. */
    private val translator: SubtitleTranslator? = null,
) {

    data class Session(
        /** Identifies the episode (+ audio track + model + prompt) in the on-disk cache. */
        val cacheKey: String,
        val source: AudioSource,
        val apiKey: String,
        val model: String,
        val animeTitle: String?,
        val episodeName: String?,
        /** Instructions for Gemini; empty means the built-in default. */
        val prompt: String = "",
        /** Key tried when the main one is rejected. Empty means "no backup key". */
        val backupApiKey: String = "",
        /** Models tried, in order, when the main one fails or runs out of quota. */
        val backupModels: List<String> = emptyList(),
        /** Where [translator] takes the transcript of transcription-only models to. */
        val googleTranslateTo: String = "es",
    )

    /** One key + model pair of the chain, with the pipeline that model needs. */
    data class Attempt(
        val apiKey: String,
        val model: String,
        /** Transcription-only models don't translate: [translator] (Google) does that step instead. */
        val transcriptionOnly: Boolean,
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

    /** What [processChunk] produced for one chunk. */
    private data class ChunkOutcome(
        val cues: List<SubtitleCue>,
        /** True when the extractor found (almost) no audio at that position: nothing to retry. */
        val silence: Boolean,
    )

    /**
     * Everything the workers of one [run] share. Every read or write of its state happens holding [mutex].
     */
    private class RunState(
        val session: Session,
        val attempts: List<Attempt>,
        private val mutex: Mutex,
        private val listener: Listener,
    ) {
        /** Index into [attempts] being used right now; it only moves forward. */
        private var attemptIndex = 0

        /** Set when a model rejected the compressed audio: everything goes back to WAV. */
        var preferWav = false

        /** Chunk index -> when its last failure happened (retried after RETRY_FAILED_CHUNK_AFTER_MS). */
        val failedAt = HashMap<Int, Long>()

        /** Chunk index -> how many times it came back with no dialogue so far. */
        val emptyAttempts = HashMap<Int, Int>()

        /** Chunks some worker is already processing. */
        val inFlight = mutableSetOf<Int>()

        var consecutiveFailures = 0

        /** Set when the run is over for good (everything done, or the failure was already reported). */
        var finished = false
        private var failureReported = false

        suspend fun <T> locked(block: RunState.() -> T): T = mutex.withLock { block() }

        fun currentAttempt(): Attempt = attempts[attemptIndex]

        /** Moves to the next key/model of the chain; false when there is none left. */
        suspend fun advanceAttempt(): Boolean = locked {
            if (attemptIndex + 1 < attempts.size) {
                attemptIndex++
                true
            } else {
                false
            }
        }

        /** Marks the run as over; the first caller reports the failure (if any) to the listener. */
        suspend fun finish(failure: Failure?) {
            val report = locked {
                if (finished) {
                    false
                } else {
                    finished = true
                    val first = !failureReported
                    failureReported = true
                    first
                }
            }
            if (report && failure != null) listener.onFailure(failure)
        }
    }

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
        if (timeline.cues().isNotEmpty()) {
            writeAtomically(srtFile, timeline.toSrt())
            listener.onSubtitlesUpdated(srtFile)
        }

        val state = RunState(session, buildAttempts(session), Mutex(), listener)

        // Two chunks at a time: one for the position being watched, one keeping the buffer filled
        coroutineScope {
            repeat(WORKERS) {
                launch { workerLoop(state, position, duration, timeline, cacheFile, srtFile, listener) }
            }
        }
    }

    private suspend fun workerLoop(
        state: RunState,
        position: () -> Float,
        duration: () -> Float,
        timeline: SubtitleTimeline,
        cacheFile: File,
        srtFile: File,
        listener: Listener,
    ) {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (state.locked { finished }) return

            val target = state.locked { pickTarget(position(), duration(), timeline) }

            if (target == null) {
                if (SubtitleCues.allChunksDone(duration(), timeline::has)) {
                    state.finish(null)
                    return
                }
                delay(IDLE_POLL_MS)
                continue
            }

            try {
                val outcome = processChunk(state, target, duration(), timeline)
                acceptChunk(state, target, outcome, timeline, cacheFile, srtFile, listener)
            } catch (e: CancellationException) {
                state.locked { inFlight.remove(target) }
                throw e
            } catch (e: GeminiException.AudioFormatRejected) {
                // The model didn't take the compressed audio: this chunk (and the rest of the video)
                // goes back to plain WAV, which every model accepts.
                state.locked {
                    preferWav = true
                    inFlight.remove(target)
                }
                logcat(LogPriority.WARN) { "Gemini subtitles: compressed audio rejected, using WAV" }
            } catch (e: GeminiException.InvalidKey) {
                state.locked { inFlight.remove(target) }
                if (state.advanceAttempt()) {
                    logcat(LogPriority.WARN) { "Gemini subtitles: key rejected, switching to the next key/model" }
                } else {
                    state.finish(Failure.InvalidKey)
                    return
                }
            } catch (e: GeminiException.ModelUnavailable) {
                state.locked { inFlight.remove(target) }
                if (state.advanceAttempt()) {
                    logcat(LogPriority.WARN) { "Gemini subtitles: model unavailable, switching to the next one" }
                } else {
                    state.finish(Failure.ModelUnavailable(e.message.orEmpty()))
                    return
                }
            } catch (e: GeminiException.RateLimited) {
                // Free tiers hit the limit quickly: the next key/model usually has its own quota
                state.locked { inFlight.remove(target) }
                if (state.advanceAttempt()) {
                    logcat(LogPriority.WARN) { "Gemini subtitles: rate limited, switching to the next key/model" }
                    continue
                }
                val failures = state.locked {
                    failedAt[target] = System.currentTimeMillis()
                    consecutiveFailures + 1
                }
                if (failures >= MAX_CONSECUTIVE_FAILURES) {
                    state.finish(Failure.Other(e.message.orEmpty()))
                    return
                }
                delay(FAILURE_BACKOFF_MS * failures)
            } catch (e: GeminiException.BadRequest) {
                state.locked { inFlight.remove(target) }
                if (state.advanceAttempt()) {
                    logcat(LogPriority.WARN) { "Gemini subtitles: request rejected, switching to the next model" }
                } else {
                    state.finish(Failure.Other(e.message.orEmpty()))
                    return
                }
            } catch (e: NoAudioStreamException) {
                val anyDone = state.locked {
                    inFlight.remove(target)
                    !timeline.isEmpty()
                }
                if (!anyDone) {
                    state.finish(Failure.NoAudio)
                    return
                }
                state.locked { failedAt[target] = System.currentTimeMillis() }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Gemini subtitles: chunk $target failed" }
                val failures = state.locked {
                    inFlight.remove(target)
                    failedAt[target] = System.currentTimeMillis()
                    consecutiveFailures + 1
                }
                if (failures >= MAX_CONSECUTIVE_FAILURES) {
                    state.finish(Failure.Other(e.message.orEmpty()))
                    return
                }
                delay(FAILURE_BACKOFF_MS * failures)
            }
        }
    }

    /** Next chunk to work on: the one being watched, then a few ahead; never the same one twice. */
    private fun RunState.pickTarget(
        positionSeconds: Float,
        durationSeconds: Float,
        timeline: SubtitleTimeline,
    ): Int? {
        val now = System.currentTimeMillis()
        return SubtitleCues.nextChunk(positionSeconds, durationSeconds, LOOKAHEAD_CHUNKS) { index ->
            timeline.has(index) ||
                index in inFlight ||
                failedAt[index]?.let { now - it < RETRY_FAILED_CHUNK_AFTER_MS } == true
        }?.also { inFlight.add(it) }
    }

    /** Stores a finished chunk, deciding whether "nobody spoke" should be double-checked or accepted. */
    private suspend fun acceptChunk(
        state: RunState,
        index: Int,
        outcome: ChunkOutcome,
        timeline: SubtitleTimeline,
        cacheFile: File,
        srtFile: File,
        listener: Listener,
    ) {
        val notify = state.locked {
            inFlight.remove(index)
            consecutiveFailures = 0
            failedAt.remove(index)

            if (outcome.cues.isEmpty() && !outcome.silence && (emptyAttempts[index] ?: 0) < 1) {
                // The model said nobody spoke, but that is also what a lazy answer looks like:
                // ask once more before leaving a silent stretch behind.
                emptyAttempts[index] = 1
                // Fresh for EMPTY_RETRY_AFTER_MS (and not for the whole RETRY_FAILED_CHUNK_AFTER_MS)
                failedAt[index] = System.currentTimeMillis() - (RETRY_FAILED_CHUNK_AFTER_MS - EMPTY_RETRY_AFTER_MS)
                return@locked false
            }

            timeline.put(index, outcome.cues)
            writeAtomically(cacheFile, timeline.serialize())
            val all = timeline.cues()
            if (all.isNotEmpty()) {
                writeAtomically(srtFile, SubtitleCues.toSrt(all))
                true
            } else {
                false
            }
        }

        if (notify) listener.onSubtitlesUpdated(srtFile)
    }

    private suspend fun processChunk(
        state: RunState,
        index: Int,
        durationSeconds: Float,
        timeline: SubtitleTimeline,
    ): ChunkOutcome {
        val session = state.session
        val attempt = state.locked { currentAttempt() }
        val startSeconds = SubtitleCues.chunkStartSeconds(index)
        val maxClip = SubtitleCues.CHUNK_SECONDS + SubtitleCues.PADDING_SECONDS
        val clipSeconds = if (durationSeconds > 0f) {
            min(maxClip, ceil(durationSeconds - startSeconds).toInt()).coerceAtLeast(1)
        } else {
            maxClip
        }

        // The compressed M4A travels ~8x faster than a WAV of the same clip; models that don't
        // accept it make the whole session fall back to WAV (see AudioFormatRejected).
        val format = state.locked { if (preferWav) AudioFormat.WAV else AudioFormat.M4A }
        val audioFile = File(
            File(context.cacheDir, CACHE_DIR),
            "${session.cacheKey}_$index.${format.extension}",
        )
        try {
            when (val result = extractor.extract(session.source, startSeconds, clipSeconds, audioFile, format)) {
                AudioChunkResult.Ready -> Unit
                AudioChunkResult.Empty -> return ChunkOutcome(emptyList(), silence = true)
                is AudioChunkResult.Failed -> {
                    if (result.noAudioStream) throw NoAudioStreamException()
                    throw GeminiException.Transient(result.message)
                }
            }

            val request = GeminiSubtitleClient.Request(
                apiKey = attempt.apiKey,
                model = attempt.model,
                audio = audioFile,
                audioMime = format.mime,
                clipSeconds = clipSeconds,
                animeTitle = session.animeTitle,
                episodeName = session.episodeName,
                previousLines = if (index > 0 && timeline.has(index - 1)) {
                    timeline.linesBefore(index, CONTEXT_LINES)
                } else {
                    emptyList()
                },
                prompt = session.prompt,
                transcriptionOnly = attempt.transcriptionOnly,
            )
            val raw = requestWithRetries(request)
            var cues = SubtitleCues.normalize(raw, startSeconds * 1000L)

            // Transcription-only models (gemini-transcribe-1) return the dialogue in its original
            // language: the free Google translator that the app already ships turns it into Spanish.
            if (attempt.transcriptionOnly && translator != null) {
                cues = cues.map { cue -> cue.copy(text = translateCue(cue.text, session.googleTranslateTo)) }
            }
            return ChunkOutcome(cues, silence = false)
        } finally {
            audioFile.delete()
        }
    }

    /** One Google-translate request per line; a line that fails stays in its original language. */
    private suspend fun translateCue(text: String, language: String): String {
        if (text.isBlank()) return text
        val translated = try {
            translator?.translate(text, language)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Gemini subtitles: could not translate a line" }
            null
        }
        return translated?.takeIf { it.isNotBlank() } ?: text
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
            val maxAge = if (file.extension in setOf("wav", "m4a", "tmp")) ONE_HOUR_MS else ONE_MONTH_MS
            if (now - file.lastModified() > maxAge) file.delete()
        }
    }

    companion object {
        /** The newest Gemini model at the time of writing. Can be changed in the settings. */
        const val DEFAULT_MODEL = "gemini-4-argon"

        private const val CACHE_DIR = "gemini_subtitles"

        /** Chunks processed at the same time: one for the position being watched, one looking ahead. */
        private const val WORKERS = 2

        /** How many chunks (of [SubtitleCues.CHUNK_SECONDS] each) are prepared ahead of the playback position. */
        private const val LOOKAHEAD_CHUNKS = 5
        private const val CONTEXT_LINES = 3

        private const val IDLE_POLL_MS = 2_000L
        private const val RETRY_FAILED_CHUNK_AFTER_MS = 60_000L

        /** A chunk that came back with no dialogue is asked again after this long, once. */
        private const val EMPTY_RETRY_AFTER_MS = 20_000L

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
         * The key/model chain of a session: the main pair first, then the backup key with every backup
         * model in the order the user wrote them. Without backup models the backup key (if any) is
         * tried with the main model.
         */
        private fun buildAttempts(session: Session): List<Attempt> {
            return buildList {
                add(session.apiKey to session.model)
                session.backupModels.forEach { model ->
                    add(session.backupApiKey.ifBlank { session.apiKey } to model)
                }
                if (session.backupModels.isEmpty() && session.backupApiKey.isNotBlank()) {
                    add(session.backupApiKey to session.model)
                }
            }.distinct().map { (key, model) ->
                Attempt(key, model, isTranscriptionOnly(model))
            }
        }

        /**
         * Transcription-only models (gemini-transcribe-1, gemini-transcribe-live-1) can't translate:
         * their transcript is translated by the app afterwards. Models that translate themselves
         * (gemini-4-argon, gemini-4-live-translate, gemini-3.8-flash...) do everything in one request.
         */
        fun isTranscriptionOnly(model: String): Boolean =
            model.contains("transcribe", ignoreCase = true) && !model.contains("translate", ignoreCase = true)

        /** "gemini-3.8-flash, gemini-transcribe-1" -> both IDs, in order, without duplicates. */
        fun parseBackupModels(raw: String): List<String> {
            return raw.split(',', ';', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }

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
