package eu.kanade.tachiyomi.ui.player.utils

import android.util.LruCache
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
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

/**
 * Translates single subtitle lines using the same unofficial Google Translate endpoint
 * that AnymeX uses (https://github.com/RyanYuuki/AnymeX), keeping an in-memory cache so that
 * rewinding or replaying a scene doesn't hit the network again.
 */
class SubtitleTranslator {

    private val network: NetworkHelper by injectLazy()
    private val json: Json by injectLazy()

    private val cache = LruCache<String, String>(CACHE_SIZE)

    /** Returns an already translated line, if we have one. */
    fun cached(text: String, targetLanguage: String): String? = cache.get(key(text, targetLanguage))

    /**
     * Translates [text] to [targetLanguage] (e.g. "es"), auto detecting the source language.
     * Returns null if the request failed so the caller can fall back to the original text.
     */
    suspend fun translate(text: String, targetLanguage: String): String? {
        if (text.isBlank()) return text
        cached(text, targetLanguage)?.let { return it }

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

            if (translated.isNullOrEmpty()) {
                null
            } else {
                cache.put(key(text, targetLanguage), translated)
                translated
            }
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

        /** Languages offered in the settings screen. Codes are the ones accepted by Google Translate. */
        val supportedLanguages = listOf(
            "ar", "bn", "zh-CN", "zh-TW", "cs", "da", "nl", "en", "fi", "fr", "de", "el", "he", "hi", "hu",
            "id", "it", "ja", "ko", "ms", "no", "fa", "pl", "pt", "ro", "ru", "es", "sv", "th", "tr", "uk",
            "vi",
        )
    }
}
