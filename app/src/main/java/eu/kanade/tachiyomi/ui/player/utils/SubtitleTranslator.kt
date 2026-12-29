package eu.kanade.tachiyomi.ui.player.utils

import android.util.LruCache
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

/**
 * Translates subtitle lines using the same unofficial Google Translate endpoint that AnymeX uses
 * (https://github.com/RyanYuuki/AnymeX).
 *
 * Requests are strictly serialised: the endpoint rate-limits (and eventually bans) clients that
 * fire several requests at once, and serialising also guarantees that a slow answer can never be
 * applied on top of a newer subtitle line. Results are cached in memory so rewinding or replaying a
 * scene doesn't hit the network again.
 */
class SubtitleTranslator {

    private val network: NetworkHelper by injectLazy()
    private val json: Json by injectLazy()

    private val cache = LruCache<String, String>(CACHE_SIZE)

    /** Guarantees that only one translation request is in flight at any given time. */
    private val requestMutex = Mutex()

    /** Returns an already translated line, if we have one. */
    fun cached(text: String, targetLanguage: String): String? = cache.get(key(text, targetLanguage))

    /**
     * Translates [text] to [targetLanguage] (e.g. "es"), auto detecting the source language.
     * Returns null if the request failed so the caller can fall back to the original text.
     *
     * The whole [text] (which may contain several lines) travels in a single request, so a
     * subtitle with multiple lines costs exactly one request.
     */
    suspend fun translate(text: String, targetLanguage: String): String? {
        if (text.isBlank()) return text

        val cacheKey = key(text, targetLanguage)
        cache.get(cacheKey)?.let { return it }

        return requestMutex.withLock {
            // Re-check the cache: an identical request may have finished while we were waiting
            // for the lock, and we don't want to ask the network for the same line twice.
            cache.get(cacheKey)?.let { return it }

            val translated = requestTranslation(text, targetLanguage)
            if (translated != null) {
                cache.put(cacheKey, translated)
            }
            translated
        }
    }

    private suspend fun requestTranslation(text: String, targetLanguage: String): String? {
        return try {
            val url = ENDPOINT.toHttpUrl().newBuilder()
                .addQueryParameter("client", "gtx")
                .addQueryParameter("sl", "auto")
                .addQueryParameter("tl", targetLanguage)
                .addQueryParameter("dt", "t")
                .addQueryParameter("q", text)
                .build()

            val body = network.client.newCall(GET(url)).awaitSuccess().use { it.body.string() }

            // Response looks like: [[["translated chunk","original chunk",...], ...], null, "en", ...]
            val translated = json.parseToJsonElement(body).jsonArray
                .firstOrNull()
                ?.let { it as? JsonArray }
                ?.joinToString("") { chunk ->
                    (chunk as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty()
                }
                ?.trim()

            translated?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Subtitle translation failed" }
            null
        }
    }

    private fun key(text: String, targetLanguage: String) = "$targetLanguage:$text"

    companion object {
        private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"
        private const val CACHE_SIZE = 500

        /** Maximum characters per line before a long sentence is split in two more readable lines. */
        const val DEFAULT_MAX_LINE_LENGTH = 40

        private val htmlTagRegex = Regex("<[^>]*>")
        private val assTagRegex = Regex("\\{[^}]*\\}")
        private val assNewLineRegex = Regex("\\\\[nN]")

        /** Strips HTML/ASS markup that mpv may leave in `sub-text` so it isn't sent to the translator. */
        fun clean(text: String): String {
            return text
                .replace(htmlTagRegex, "")
                .replace(assTagRegex, "")
                .replace(assNewLineRegex, "\n")
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
        }

        /**
         * Splits long lines so they read like regular subtitles: the break happens at the space
         * closest to the middle of the line (and recursively if a half is still too long), giving
         * two balanced lines instead of a single strip across the screen. Short lines and lines
         * without spaces are left untouched.
         */
        fun wrapForSubtitle(text: String, maxLineLength: Int = DEFAULT_MAX_LINE_LENGTH): String {
            return text.lines().joinToString("\n") { wrapLine(it, maxLineLength) }
        }

        private fun wrapLine(line: String, maxLineLength: Int): String {
            if (line.length <= maxLineLength) return line

            val middle = line.length / 2
            var bestIndex = -1
            for ((index, char) in line.withIndex()) {
                if (char == ' ' && (bestIndex == -1 || abs(index - middle) < abs(bestIndex - middle))) {
                    bestIndex = index
                }
            }
            // A single long word can't be split; leave it to the layout
            if (bestIndex <= 0) return line

            val first = line.substring(0, bestIndex).trim()
            val second = line.substring(bestIndex + 1).trim()
            return wrapLine(first, maxLineLength) + "\n" + wrapLine(second, maxLineLength)
        }

        /** Languages offered in the settings screen. Codes are the ones accepted by Google Translate. */
        val supportedLanguages = listOf(
            "ar", "bn", "zh-CN", "zh-TW", "cs", "da", "nl", "en", "fi", "fr", "de", "el", "he", "hi", "hu",
            "id", "it", "ja", "ko", "ms", "no", "fa", "pl", "pt", "ro", "ru", "es", "sv", "th", "tr", "uk",
            "vi",
        )
    }
}
