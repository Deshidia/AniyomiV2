package eu.kanade.tachiyomi.ui.player.utils

import android.util.Base64
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** Errors that [GeminiSubtitleClient] can report, split by how the caller should react to them. */
sealed class GeminiException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The key is missing, malformed, revoked... Retrying is pointless. */
    class InvalidKey(message: String) : GeminiException(message)

    /** Model doesn't exist / isn't available for this key (e.g. free tier). Retrying is pointless. */
    class ModelUnavailable(message: String) : GeminiException(message)

    /** HTTP 429. Worth retrying after a while. */
    class RateLimited(message: String, val retryAfterMs: Long?) : GeminiException(message)

    /** Network problems or 5xx. Worth retrying. */
    class Transient(message: String, cause: Throwable? = null) : GeminiException(message, cause)

    /** The service answered, but not with something we can read. */
    class InvalidResponse(message: String) : GeminiException(message)

    /**
     * The request was rejected for another reason. [thinkingRejected] and [schemaRejected] let the
     * caller retry without those options; [audioRejected] means the model didn't take the audio
     * format of this request (the caller can retry with WAV).
     */
    class BadRequest(
        message: String,
        val thinkingRejected: Boolean = false,
        val schemaRejected: Boolean = false,
        val audioRejected: Boolean = false,
    ) : GeminiException(message)

    /** The model refused the compressed (M4A) audio; sending the same clip as WAV usually works. */
    class AudioFormatRejected(message: String) : GeminiException(message)
}

/**
 * Sends a slice of audio to Gemini and gets back the dialogue with timestamps, in a single request.
 *
 * Two pipelines live here, both through the Interactions API (`POST /v1beta/interactions`, the one
 * recommended for the Gemini 4 / 3.x models, with `store = false` so the audio isn't kept on Google's
 * servers):
 *
 *  - **Translating models** (gemini-4-argon, gemini-3.8-flash, gemini-4-live-translate...) transcribe
 *    and translate to Spanish in one step. That is what [DEFAULT_PROMPT] asks for.
 *  - **Transcription-only models** (gemini-transcribe-1...) can't translate; they get
 *    [buildTranscriptionPrompt] and the app translates their transcript afterwards (Google Translate).
 *
 * Answers that ignore the requested JSON shape (or plain text from any model) are still used: the text
 * is split into sentences and spread over the length of the clip, which is better than nothing.
 */
class GeminiSubtitleClient {

    private val network: NetworkHelper by injectLazy()
    private val json: Json by injectLazy()

    // Dedicated client: much longer timeouts than the default one (big models can take a while) and no network
    // interceptors, so the API key sent as a header can never end up in the verbose HTTP logs.
    private val client by lazy {
        network.client.newBuilder()
            .cache(null)
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.MINUTES)
            .readTimeout(4, TimeUnit.MINUTES)
            .callTimeout(5, TimeUnit.MINUTES)
            .apply { networkInterceptors().clear() }
            .build()
    }

    data class Request(
        val apiKey: String,
        val model: String,
        val audio: File,
        /** Mime type of [audio]: `audio/mp4` (compressed) or `audio/wav`. */
        val audioMime: String = "audio/mp4",
        /** Real length of [audio], in seconds (the model is told so it can bound its timestamps). */
        val clipSeconds: Int,
        val animeTitle: String?,
        val episodeName: String?,
        /** Last lines already generated just before this slice, to keep names and sentences coherent. */
        val previousLines: List<String>,
        /**
         * Instructions for the model, as the user wrote them in the settings. May contain the placeholders
         * of [buildPrompt]. Empty means the built-in prompt of the pipeline.
         */
        val prompt: String = "",
        /** True for transcription-only models: transcribe, but never translate. */
        val transcriptionOnly: Boolean = false,
    )

    /**
     * @return the cues of the slice (times relative to the start of the audio), empty if nobody speaks.
     * @throws GeminiException
     */
    suspend fun transcribeAndTranslate(request: Request): List<RawCue> {
        val audioBase64 = Base64.encodeToString(request.audio.readBytes(), Base64.NO_WRAP)
        val prompt = if (request.transcriptionOnly) {
            buildTranscriptionPrompt(request)
        } else {
            buildPrompt(request)
        }

        // Models that don't know `thinking_level` or `response_format` say so with HTTP 400: asking
        // again without the offending option takes care of them.
        val responseBody = try {
            post(request, audioBase64, prompt, useThinkingLevel = true, useSchema = true)
        } catch (e: GeminiException.BadRequest) {
            when {
                e.thinkingRejected -> post(request, audioBase64, prompt, useThinkingLevel = false, useSchema = true)
                e.schemaRejected -> post(request, audioBase64, prompt, useThinkingLevel = false, useSchema = false)
                else -> throw e
            }
        }

        return parseCues(responseBody, json, request.clipSeconds)
    }

    private suspend fun post(
        request: Request,
        audioBase64: String,
        prompt: String,
        useThinkingLevel: Boolean,
        useSchema: Boolean,
    ): String {
        val body = buildJsonObject {
            put("model", request.model)
            put("store", false)
            putJsonArray("input") {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", prompt)
                    },
                )
                add(
                    buildJsonObject {
                        put("type", "audio")
                        put("data", audioBase64)
                        put("mime_type", request.audioMime)
                    },
                )
            }
            if (useSchema) put("response_format", responseSchema())
            // `temperature`, `top_p` and `top_k` are deprecated on the current models, so they are not sent.
            putJsonObject("generation_config") {
                if (useThinkingLevel) put("thinking_level", "low")
                // Thinking tokens count towards this limit, so keep it well above what the cues need
                put("max_output_tokens", MAX_OUTPUT_TOKENS)
            }
        }.toString()

        val httpRequest = POST(
            url = ENDPOINT,
            headers = Headers.Builder()
                .add("x-goog-api-key", request.apiKey)
                .build(),
            body = body.toRequestBody(JSON_MEDIA_TYPE),
        )

        val response = try {
            client.newCall(httpRequest).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw GeminiException.Transient(e.message ?: "Network error", e)
        }

        response.use {
            val text = try {
                it.body.string()
            } catch (e: IOException) {
                throw GeminiException.Transient(e.message ?: "Network error", e)
            }
            if (it.isSuccessful) return text
            throw mapError(it.code, text, it.header("Retry-After")?.toLongOrNull()?.times(1000), request.audioMime)
        }
    }

    private fun mapError(code: Int, body: String, retryAfterMs: Long?, audioMime: String): GeminiException {
        val message = extractErrorMessage(body, json) ?: "HTTP $code"
        val lower = message.lowercase()
        val keyProblem = code == 401 ||
            (code in setOf(400, 403) && (lower.contains("api key") || lower.contains("api_key")))
        return when {
            keyProblem -> GeminiException.InvalidKey(message)
            code == 404 -> GeminiException.ModelUnavailable(message)
            // "limit: 0" is what free tier projects get on models that are not included in the free tier
            code == 429 && (lower.contains("limit: 0") || lower.contains("free tier")) ->
                GeminiException.ModelUnavailable(message)
            code == 429 -> GeminiException.RateLimited(message, retryAfterMs)
            code == 403 -> GeminiException.ModelUnavailable(message)
            code == 400 -> {
                val thinkingRejected = lower.contains("thinking")
                val schemaRejected = !thinkingRejected &&
                    (lower.contains("response_format") || lower.contains("schema") || lower.contains("structured"))
                // The compressed audio isn't taken by every model: WAV is the format they all accept
                val audioRejected = !thinkingRejected && !schemaRejected &&
                    audioMime != "audio/wav" &&
                    (lower.contains("mime") || lower.contains("audio") || lower.contains("codec") ||
                        lower.contains("media type"))
                when {
                    audioRejected -> GeminiException.AudioFormatRejected(message)
                    else -> GeminiException.BadRequest(
                        message,
                        thinkingRejected = thinkingRejected,
                        schemaRejected = schemaRejected,
                    )
                }
            }
            code == 408 || code >= 500 -> GeminiException.Transient(message)
            else -> GeminiException.BadRequest(message)
        }
    }

    companion object {
        private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions"
        private const val MAX_OUTPUT_TOKENS = 32_768
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        // Placeholders that [buildPrompt] fills in with the data of every clip. Keep them in sync with the
        // description shown in the settings (pref_gemini_prompt_info).
        private const val CLIP_SECONDS = "{clip_seconds}"
        private const val CONTEXT = "{context}"
        private const val ANIME_TITLE = "{anime_title}"
        private const val EPISODE_NAME = "{episode_name}"
        private const val PREVIOUS_LINES = "{previous_lines}"

        /**
         * Version of this feature. It shows up next to the group title in Ajustes > Reproductor >
         * Subtítulos, so it is easy to check which build is really running on the device.
         */
        internal const val FEATURE_VERSION = "4.6"

        /**
         * The built-in prompt for models that transcribe and translate in one step. The user can replace
         * it from the settings; both use the placeholders above, which [buildPrompt] replaces with the
         * data of every clip.
         */
        internal val DEFAULT_PROMPT: String = buildString {
            append("You are a professional subtitler. The attached audio is a short clip (about ")
            append(CLIP_SECONDS)
            append(" seconds) from a video")
            append(CONTEXT)
            append(".\n")
            append("Listen to the dialogue and write subtitles in natural, concise SPANISH in a single step: ")
            append("transcribe and translate at once, and output ONLY the Spanish text, never the original ")
            append("language transcript.\n\n")
            append("Rules:\n")
            append("- One subtitle per sentence or phrase, at most two lines and about 80 characters in total. ")
            append("Split long sentences into several subtitles.\n")
            append("- \"start\" and \"end\" are timestamps relative to the beginning of THIS clip (which ")
            append("starts at 00:00), formatted MM:SS.s, for example 00:07.4. Start exactly when the speech ")
            append("begins and end when it ends.\n")
            append("- Ignore silence, background music, sound effects and sung lyrics. Never invent ")
            append("dialogue. If nobody speaks, return an empty list.\n")
            append("- Keep character names consistent, in their usual romanized form, and keep Japanese ")
            append("honorifics (-san, -kun, -chan, -senpai...) when they are used.\n")
            append("- Do not add speaker labels, notes or descriptions of sounds.\n")
            append(PREVIOUS_LINES)
        }

        /**
         * The built-in prompt for transcription-only models (gemini-transcribe-1): they get the same
         * rules and timestamps, but are explicitly told NOT to translate; the app does that step with
         * Google Translate afterwards.
         */
        internal val TRANSCRIPTION_PROMPT: String = buildString {
            append("You are a professional transcriber. The attached audio is a short clip (about ")
            append(CLIP_SECONDS)
            append(" seconds) from a video")
            append(CONTEXT)
            append(".\n")
            append("Transcribe ALL the spoken dialogue in the clip, in its ORIGINAL language. Do NOT ")
            append("translate it, and do not write it in any other language than the one being spoken.\n\n")
            append("Rules:\n")
            append("- One subtitle per sentence or phrase, at most two lines and about 80 characters in total. ")
            append("Split long sentences into several subtitles.\n")
            append("- \"start\" and \"end\" are timestamps relative to the beginning of THIS clip (which ")
            append("starts at 00:00), formatted MM:SS.s, for example 00:07.4. Start exactly when the speech ")
            append("begins and end when it ends.\n")
            append("- Ignore silence, background music, sound effects and sung lyrics. Never invent ")
            append("dialogue. If nobody speaks, return an empty list.\n")
            append("- Keep character names consistent, in their usual romanized form, and keep Japanese ")
            append("honorifics (-san, -kun, -chan, -senpai...) when they are used.\n")
            append("- Do not add speaker labels, notes or descriptions of sounds.\n")
            append(PREVIOUS_LINES)
        }

        /**
         * The instructions for a clip: the prompt chosen by the user (or the built-in one of the
         * pipeline) with the placeholders replaced. `{context}` expands to ` (anime: "...", episode:
         * "...")` (nothing when unknown) and `{previous_lines}` to the last subtitles before the clip
         * (nothing for the first one).
         */
        internal fun buildPrompt(request: Request): String =
            buildPrompt(request.prompt.ifBlank { DEFAULT_PROMPT }, request)

        internal fun buildTranscriptionPrompt(request: Request): String =
            buildPrompt(request.prompt.ifBlank { TRANSCRIPTION_PROMPT }, request)

        private fun buildPrompt(template: String, request: Request): String {
            val animeTitle = request.animeTitle.orEmpty()
            val episodeName = request.episodeName.orEmpty()

            val context = buildList {
                if (animeTitle.isNotBlank()) add("anime: \"$animeTitle\"")
                if (episodeName.isNotBlank()) add("episode: \"$episodeName\"")
            }.joinToString(", ").let { if (it.isEmpty()) "" else " ($it)" }

            val previousLines = request.previousLines
            val previous = if (previousLines.isEmpty()) {
                ""
            } else {
                buildString {
                    append("\nFor context only (do NOT repeat them), the last subtitles before this clip were:\n")
                    previousLines.forEach { append("- ").append(it).append('\n') }
                }
            }

            val values = mapOf(
                CLIP_SECONDS to request.clipSeconds.toString(),
                CONTEXT to context,
                ANIME_TITLE to animeTitle,
                EPISODE_NAME to episodeName,
                PREVIOUS_LINES to previous,
            )
            // One pass over the template, so text coming from the titles or the previous lines is never
            // treated as a placeholder; unknown ones are left as they are
            return replacePlaceholders(template, values)
        }

        /**
         * Replaces `{placeholder}` tokens with their values, by hand and without any Regex. A regex
         * compiled while this class loaded kept crashing the app on Android (its ICU engine rejects
         * patterns that desktop Java accepts, and a failure in a class initializer takes the whole
         * settings screen down); with this there is no pattern left that any engine could reject.
         * Only `{lowercase_underscore}` tokens are touched, unknown ones are left as they are, and
         * what a placeholder expands to is never scanned again.
         */
        private fun replacePlaceholders(template: String, values: Map<String, String>): String {
            if (!template.contains('{')) return template
            val result = StringBuilder(template.length)
            var i = 0
            while (i < template.length) {
                val open = template.indexOf('{', i)
                if (open < 0) {
                    result.append(template, i, template.length)
                    break
                }
                result.append(template, i, open)
                val close = template.indexOf('}', open + 1)
                val name = if (close > open + 1) template.substring(open + 1, close) else ""
                if (name.isNotEmpty() && name.all { it in 'a'..'z' || it == '_' }) {
                    val token = template.substring(open, close + 1)
                    result.append(values[token] ?: token)
                    i = close + 1
                } else {
                    result.append('{')
                    i = open + 1
                }
            }
            return result.toString()
        }

        internal fun responseSchema(): JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("segments") {
                    put("type", "array")
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("start") { put("type", "string") }
                            putJsonObject("end") { put("type", "string") }
                            putJsonObject("text") { put("type", "string") }
                        }
                        putJsonArray("required") {
                            add(JsonPrimitive("start"))
                            add(JsonPrimitive("end"))
                            add(JsonPrimitive("text"))
                        }
                    }
                }
            }
            putJsonArray("required") { add(JsonPrimitive("segments")) }
        }

        /** Google errors look like `{"error": {"code": 400, "message": "...", "status": "..."}}` */
        internal fun extractErrorMessage(body: String, json: Json): String? {
            return try {
                val error = (json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonObject
                (error?.get("message") as? JsonPrimitive)?.contentOrNull
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Pulls the cues out of an Interactions API response.
         *
         * The text produced by the model lives in the `model_output` steps. A few other shapes are accepted
         * (`output_text`, the pre-2026 `outputs` list and `generateContent`'s `candidates`) so a change on
         * the service side doesn't break the feature.
         *
         * Models that answer with plain text (no JSON at all) don't fail: the text is split into sentences
         * and spread over the length of the clip, so subtitles still show up.
         */
        internal fun parseCues(responseBody: String, json: Json, clipSeconds: Int): List<RawCue> {
            val root = try {
                json.parseToJsonElement(responseBody)
            } catch (e: Exception) {
                throw GeminiException.InvalidResponse("Response is not valid JSON")
            }

            val text = extractModelText(root)
                ?: throw GeminiException.InvalidResponse("The response has no text")
            val payload = stripCodeFence(text)

            val element = try {
                json.parseToJsonElement(payload)
            } catch (e: Exception) {
                // Not JSON: a plain transcript (or plain translated dialogue). Spread it over the clip.
                return plainTextCues(payload, clipSeconds)
            }

            // Expected: {"segments": [...]}. A bare array is accepted too.
            val segments = when (element) {
                is JsonArray -> element
                is JsonObject -> element["segments"] as? JsonArray
                    ?: element.values.firstNotNullOfOrNull { it as? JsonArray }
                else -> null
            }

            val cues = segments?.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val start = (obj["start"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val end = (obj["end"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val line = (obj["text"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                RawCue(start, end, line)
            }.orEmpty()

            // A JSON answer without any readable cue is treated as a plain transcript too
            return if (cues.isEmpty() && payload.isNotBlank()) plainTextCues(payload, clipSeconds) else cues
        }

        /**
         * Turns a transcript without timestamps into cues: sentences in order, each one lasting a share
         * of the clip proportional to its length. Times are `MM:SS.s`, what [SubtitleCues.parseTimestamp]
         * reads back.
         */
        internal fun plainTextCues(text: String, clipSeconds: Int): List<RawCue> {
            val sentences = splitSentences(text)
                .map { it.trim() }
                .filter { it.length >= 2 }
            if (sentences.isEmpty()) {
                throw GeminiException.InvalidResponse("The model did not return any dialogue")
            }

            val totalMillis = clipSeconds * 1000.0
            val totalChars = sentences.sumOf { it.length }.coerceAtLeast(1)
            var at = 0.0
            return sentences.map { sentence ->
                val duration = totalMillis * sentence.length / totalChars
                val cue = RawCue(plainTimestamp(at), plainTimestamp(at + duration), sentence)
                at += duration
                cue
            }
        }

        /**
         * Splits a transcript without timestamps into sentences: at every newline and at the run of
         * whitespace that follows sentence-ending punctuation; the separators between sentences are
         * swallowed. Hand-written instead of a regex so that this file keeps zero patterns that
         * Android's ICU engine could reject.
         */
        private fun splitSentences(text: String): List<String> {
            val parts = mutableListOf<String>()
            val current = StringBuilder()
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                if (ch == '\n') {
                    if (current.isNotEmpty()) {
                        parts.add(current.toString())
                        current.setLength(0)
                    }
                } else if (
                    ch.isWhitespace() &&
                    current.isNotEmpty() &&
                    isSentenceEnd(current[current.length - 1])
                ) {
                    parts.add(current.toString())
                    current.setLength(0)
                    while (i < text.length && text[i].isWhitespace()) i++
                    continue
                } else {
                    current.append(ch)
                }
                i++
            }
            if (current.isNotEmpty()) parts.add(current.toString())
            return parts
        }

        private fun isSentenceEnd(ch: Char): Boolean =
            ch == '.' || ch == '!' || ch == '?' || ch == '…' || ch == '。' || ch == '！' || ch == '？'

        /** `MM:SS.s`, the format the prompts ask for. */
        private fun plainTimestamp(millis: Double): String {
            val seconds = (millis / 1000.0).coerceAtLeast(0.0)
            return String.format(Locale.ROOT, "%02d:%04.1f", (seconds / 60).toInt(), seconds % 60)
        }

        private fun extractModelText(root: JsonElement): String? {
            val obj = root as? JsonObject ?: return null

            // 1. Interactions API: steps[type == "model_output"].content[type == "text"].text
            val fromSteps = (obj["steps"] as? JsonArray)
                ?.filterIsInstance<JsonObject>()
                ?.filter { (it["type"] as? JsonPrimitive)?.contentOrNull == "model_output" }
                ?.let(::joinTextContent)
            if (!fromSteps.isNullOrBlank()) return fromSteps

            // 2. Convenience field some responses include
            (obj["output_text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }

            // 3. Legacy schema (before May 2026): outputs[type == "text"]
            val fromOutputs = (obj["outputs"] as? JsonArray)
                ?.filterIsInstance<JsonObject>()
                ?.filter { (it["type"] as? JsonPrimitive)?.contentOrNull == "text" }
                ?.mapNotNull { (it["text"] as? JsonPrimitive)?.contentOrNull }
                ?.joinToString("")
            if (!fromOutputs.isNullOrBlank()) return fromOutputs

            // 4. generateContent shape, ignoring thought summaries
            val fromCandidates = ((obj["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject)
                ?.let { it["content"] as? JsonObject }
                ?.let { it["parts"] as? JsonArray }
                ?.filterIsInstance<JsonObject>()
                ?.filter { (it["thought"] as? JsonPrimitive)?.contentOrNull != "true" }
                ?.mapNotNull { (it["text"] as? JsonPrimitive)?.contentOrNull }
                ?.joinToString("")
            if (!fromCandidates.isNullOrBlank()) return fromCandidates

            return null
        }

        private fun joinTextContent(steps: List<JsonObject>): String {
            return steps.joinToString("") { step ->
                when (val content = step["content"]) {
                    is JsonArray -> content.filterIsInstance<JsonObject>()
                        .filter { (it["type"] as? JsonPrimitive)?.contentOrNull in setOf(null, "text") }
                        .mapNotNull { (it["text"] as? JsonPrimitive)?.contentOrNull }
                        .joinToString("")
                    is JsonPrimitive -> content.contentOrNull.orEmpty()
                    else -> (step["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                }
            }
        }

        /** Models sometimes wrap JSON in ```json fences even when a schema is requested. */
        internal fun stripCodeFence(text: String): String {
            val trimmed = text.trim()
            if (!trimmed.startsWith("```")) return trimmed
            return trimmed
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        }
    }
}
