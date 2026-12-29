package eu.kanade.tachiyomi.ui.reader.translation

import android.graphics.Bitmap
import android.util.Base64
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.random.Random

class TranslationException(
    message: String,
    /** Configuration or quota error: retrying will not help. */
    val fatal: Boolean = false,
    /** The service asked to back off (Retry-After). */
    val retryAfterMs: Long? = null,
    /** The service blocked the connection: do not insist, it only extends the block. */
    val blocked: Boolean = false,
) : Exception(message)

/** Snapshot of the translation settings, taken once per page so changes do not split a page. */
data class TranslatorConfig(
    val provider: MangaTranslationPreferences.Provider,
    val sourceLang: String,
    val sourceLanguageName: String,
    val targetLang: String,
    val deeplApiKey: String,
    val llmBaseUrl: String,
    val llmApiKey: String,
    val llmModel: String,
    val llmSendImage: Boolean,
    val deeplInstanceId: String,
) {
    companion object {
        fun from(prefs: MangaTranslationPreferences): TranslatorConfig {
            val source = prefs.sourceLanguage().get()
            return TranslatorConfig(
                provider = prefs.provider().get(),
                sourceLang = source.code,
                sourceLanguageName = if (source == MangaTranslationPreferences.SourceLanguage.JAPANESE) "Japanese" else "English",
                targetLang = prefs.targetLanguage().get(),
                deeplApiKey = prefs.deeplApiKey().get().trim(),
                llmBaseUrl = prefs.llmBaseUrl().get().trim(),
                llmApiKey = prefs.llmApiKey().get().trim(),
                llmModel = prefs.llmModel().get().trim().ifBlank { "local" },
                llmSendImage = prefs.llmSendImage().get(),
                deeplInstanceId = prefs.obtainDeeplInstanceId(),
            )
        }
    }
}

/**
 * Translation of the text of one page, with the same providers as the Koharu Web extension and
 * the same care with the unofficial free services: batches, pacing, retries with growing waits
 * and a 5 minute cooldown when they block the connection.
 *
 * One instance is created per page; [visualContext] and [history] come from the caller.
 */
class PageTextTranslator(
    private val config: TranslatorConfig,
    private val history: List<Pair<String, String>>,
    /** JPEG data-URL of the page, used as visual context for the LLM when enabled. */
    val visualContext: String?,
) {

    private val network: NetworkHelper by injectLazy()
    private val json: Json by injectLazy()

    /** Translates every text, returning exactly as many translations as [texts]. */
    suspend fun translate(texts: List<String>): List<String> = when (config.provider) {
        MangaTranslationPreferences.Provider.GOOGLE -> googleTranslate(texts)
        MangaTranslationPreferences.Provider.DEEPL ->
            try {
                deeplTranslate(texts)
            } catch (e: TranslationException) {
                // Only translate with Google the errors that can change from one moment to the
                // next (network, temporary block); configuration errors would fail again there.
                if (e.fatal || e.blocked) throw e
                logcat(LogPriority.WARN) { "DeepL failed, falling back to Google Translate: ${e.message}" }
                googleTranslate(texts)
            }
        MangaTranslationPreferences.Provider.LLM_OPENAI, MangaTranslationPreferences.Provider.LLM_ANTHROPIC ->
            llmTranslate(texts)
    }

    // ------------------------------------------------------------------ language helpers

    /** "es", "EN-GB", "pt-br", "spanish"... -> DeepL target code, or null if not recognized. */
    private fun deeplLang(name: String): String? {
        val n = normalizeLang(name)
        DEEPL_LANGUAGE_NAMES[n]?.let { return it }
        if (LANG_CODE.matches(n)) {
            val code = n.uppercase()
            return when (code) {
                "EN" -> "EN-US"
                "PT" -> "PT-BR"
                else -> code
            }
        }
        return null
    }

    private fun normalizeLang(name: String): String = Normalizer.normalize(name.trim().lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")

    /** DeepL official API: free keys (":fx") use another server. */
    private fun deeplBase(key: String) = if (key.endsWith(":fx", ignoreCase = true)) {
        "https://api-free.deepl.com"
    } else {
        "https://api.deepl.com"
    }

    /** Free service spelling: "en-US", "pt-BR", "zh-Hans"... (source goes without region). */
    private fun deeplFreeLang(code: String, isTarget: Boolean): String {
        val parts = code.trim().split("-")
        val lang = parts.getOrNull(0)?.lowercase() ?: code.lowercase()
        if (lang == "zh") return "zh-Hans"
        val region = parts.getOrNull(1) ?: return lang
        if (!isTarget) return lang
        return "$lang-${if (region.length == 2) region.uppercase() else region}"
    }

    private fun googleLang(code: String): String {
        val c = code.trim().uppercase()
        return when (c) {
            "ZH", "ZH-HANS" -> "zh-CN"
            "ZH-HANT" -> "zh-TW"
            "NB" -> "no"
            "PT-PT" -> "pt-PT"
            else -> c.split("-").first().lowercase()
        }
    }

    // ------------------------------------------------------------------ shared batching

    private fun splitLong(text: String, max: Int): List<String> {
        if (text.length <= max) return listOf(text)
        val out = mutableListOf<String>()
        var rest = text
        while (rest.length > max) {
            var cut = -1
            for (k in max downTo max / 3) {
                if (SENTENCE_END.contains(rest[k - 1])) { cut = k; break }
            }
            if (cut < 0) {
                for (k in max downTo max / 3) {
                    if (rest[k - 1].isWhitespace()) { cut = k; break }
                }
            }
            if (cut < 0) {
                cut = max
                if (Character.isHighSurrogate(rest[cut - 1])) cut--
            }
            val piece = rest.substring(0, cut).trim()
            if (piece.isNotEmpty()) out.add(piece)
            rest = rest.substring(cut)
        }
        if (rest.isNotBlank()) out.add(rest.trim())
        return out
    }

    private fun <T> batches(items: List<T>, maxCount: Int, maxSize: Int, sizeOf: (T) -> Int): List<List<T>> {
        val out = mutableListOf<List<T>>()
        var current = mutableListOf<T>()
        var size = 0
        for (item in items) {
            val n = sizeOf(item)
            if (current.isNotEmpty() && (current.size >= maxCount || size + n > maxSize)) {
                out.add(current)
                current = mutableListOf()
                size = 0
            }
            current.add(item)
            size += n
        }
        if (current.isNotEmpty()) out.add(current)
        return out
    }

    private fun joinPieces(texts: List<String>, pieces: List<Pair<Int, String>>, done: List<String>): List<String> {
        val joiner = if (Regex("^(JA|ZH)").containsMatchIn(config.targetLang.trim().uppercase())) "" else " "
        val parts = LinkedHashMap<Int, MutableList<String>>()
        pieces.forEachIndexed { k, pair -> parts.getOrPut(pair.first) { mutableListOf() }.add(done[k]) }
        return texts.mapIndexed { i, original -> parts[i]?.joinToString(joiner) ?: original }
    }

    // ------------------------------------------------------------------ Google Translate

    private var googleBlockedUntil = 0L
    private var googleLastStart = 0L
    private val googleGate = Mutex()

    private suspend fun googleTranslate(texts: List<String>): List<String> {
        val code = deeplLang(config.targetLang)
            ?: throw TranslationException(
                "Google Translate: language \"${config.targetLang}\" not recognized. Use its code, e.g. ES, EN-US or PT-BR.",
                fatal = true,
            )
        val src = googleLang(deeplLang(config.sourceLang) ?: "JA")
        val tgt = googleLang(code)
        val pieces = mutableListOf<Pair<Int, String>>()
        texts.forEachIndexed { i, text ->
            if (text.isNotBlank()) splitLong(text, GOOGLE_MAX_CHARS).forEach { pieces.add(i to it) }
        }
        if (pieces.isEmpty()) return texts
        val results = arrayOfNulls<String>(pieces.size)
        val next = AtomicInteger(0)
        coroutineScope {
            val permits = Semaphore(GOOGLE_CONCURRENCY)
            repeat(minOf(GOOGLE_CONCURRENCY, pieces.size)) {
                launch {
                    permits.withPermit {
                        while (true) {
                            val k = next.getAndIncrement()
                            if (k >= pieces.size) break
                            results[k] = googleOne(pieces[k].second, src, tgt).trim()
                        }
                    }
                }
            }
        }
        return joinPieces(texts, pieces, results.map { it.orEmpty() })
    }

    private suspend fun googleOne(text: String, src: String, tgt: String): String {
        val url = GOOGLE_URL + "?client=gtx&sl=$src&tl=$tgt&dt=t&ie=UTF-8&oe=UTF-8&q=" +
            java.net.URLEncoder.encode(text, "UTF-8")
        var lastError = TranslationException("Google Translate did not respond")
        for (attempt in 1..GOOGLE_MAX_RETRIES) {
            try {
                if (System.currentTimeMillis() < googleBlockedUntil) throw blockedError("Google Translate", googleBlockedUntil)
                googleGate.withLock {
                    val wait = GOOGLE_MIN_INTERVAL_MS - (System.currentTimeMillis() - googleLastStart)
                    if (wait > 0) delay(wait)
                    googleLastStart = System.currentTimeMillis()
                }
                network.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (response.isSuccessful) return parseGoogle(response.body.string())
                    when (response.code) {
                        429, 403 -> {
                            googleBlockedUntil = System.currentTimeMillis() + GOOGLE_COOLDOWN_MS
                            throw blockedError("Google Translate", googleBlockedUntil)
                        }
                        400 -> throw TranslationException(
                            "Google Translate rejected the request (400). It may not support the language pair $src -> $tgt.",
                            fatal = true,
                        )
                        else -> throw TranslationException(
                            if (response.code >= 500) "Google Translate is not available (${response.code})." else "Google Translate error (${response.code}).",
                            fatal = response.code < 500,
                        )
                    }
                }
            } catch (e: TranslationException) {
                if (e.fatal || e.blocked) throw e
                lastError = e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = TranslationException("Google Translate: could not connect (no internet?).")
            }
            delay(GOOGLE_RETRY_BASE_MS * (1 shl attempt))
        }
        throw lastError
    }

    /** The response is [[["translated","original",...], ...], ...]: joined translated fragments. */
    private fun parseGoogle(body: String): String {
        val root = json.parseToJsonElement(body)
        val segments = (root as? JsonArray)?.firstOrNull() as? JsonArray
            ?: throw TranslationException("Google Translate returned an unexpected response.")
        return segments.joinToString("") { segment ->
            ((segment as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
    }

    // ------------------------------------------------------------------ DeepL

    private var deeplBlockedUntil = 0L
    private var deeplFreeLast = 0L
    private val deeplFreeGate = Mutex()
    private val deeplSessionId = "${Random.nextLong()}-${Random.nextLong()}"

    private suspend fun deeplTranslate(texts: List<String>): List<String> {
        val key = config.deeplApiKey
        val target = deeplLang(config.targetLang)
            ?: throw TranslationException(
                "DeepL: language \"${config.targetLang}\" not recognized. Use its code, e.g. ES, EN-US or PT-BR.",
                fatal = true,
            )
        val source = deeplLang(config.sourceLang) ?: "JA"
        val free = key.isEmpty()
        val pieces = mutableListOf<Pair<Int, String>>()
        texts.forEachIndexed { i, text ->
            if (text.isBlank()) return@forEachIndexed
            if (free) {
                splitLong(text, DEEPL_FREE_MAX_CHARS).forEach { pieces.add(i to it) }
            } else {
                pieces.add(i to text)
            }
        }
        if (pieces.isEmpty()) return texts
        val sizeOf: (Pair<Int, String>) -> Int =
            { if (free) it.second.length else it.second.toByteArray(Charsets.UTF_8).size }
        val done = mutableListOf<String>()
        for (batch in batches(pieces, DEEPL_MAX_TEXTS, if (free) DEEPL_FREE_MAX_CHARS else DEEPL_API_MAX_BYTES, sizeOf)) {
            done.addAll(deeplBatch(batch.map { it.second }, free, source, target))
        }
        return joinPieces(texts, pieces, done)
    }

    private suspend fun deeplBatch(texts: List<String>, free: Boolean, source: String, target: String): List<String> {
        var attempt = 0
        while (true) {
            attempt++
            try {
                if (free) {
                    if (System.currentTimeMillis() < deeplBlockedUntil) throw blockedError("DeepL", deeplBlockedUntil)
                    deeplFreeGate.withLock {
                        val wait = DEEPL_FREE_MIN_INTERVAL_MS - (System.currentTimeMillis() - deeplFreeLast)
                        if (wait > 0) delay(wait)
                        deeplFreeLast = System.currentTimeMillis()
                    }
                }
                network.client.newCall(deeplRequest(texts, free, source, target)).execute().use { response ->
                    if (response.isSuccessful) {
                        val out = json.parseToJsonElement(response.body.string()).jsonObject["translations"]
                            ?.jsonArray
                            ?.map { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                        if (out != null && out.size == texts.size) return out
                        if (texts.size > 1) {
                            // Count mismatch: one by one, slow but always correct.
                            val each = mutableListOf<String>()
                            for (t in texts) each.addAll(deeplBatch(listOf(t), free, source, target))
                            return each
                        }
                        throw TranslationException("DeepL returned an unexpected response.")
                    }
                    val code = response.code
                    val raw = runCatching { response.body.string() }.getOrDefault("")
                    val detail = runCatching {
                        json.parseToJsonElement(raw).jsonObject.let { o ->
                            (o["message"] ?: o["title"] ?: o["detail"])?.jsonPrimitive?.contentOrNull
                        }
                    }.getOrNull() ?: raw.take(150)
                    when (code) {
                        401, 403 -> throw TranslationException(
                            if (free) {
                                "DeepL rejected the free request ($code): $detail. DeepL may have changed its service or blocked you. Try again later or add an API key in Settings."
                            } else {
                                "The DeepL API key is not valid ($code). Check it in Settings: it must be the API key, not the account password."
                            },
                            fatal = true,
                        )
                        456 -> throw TranslationException(
                            "DeepL monthly character quota exhausted (456). The free plan includes 500,000 characters per month.",
                            fatal = true,
                        )
                        400 -> throw TranslationException(
                            "DeepL rejected the request (400): $detail. It may not support the language pair $source -> $target.",
                            fatal = true,
                        )
                        413 -> {
                            if (texts.size > 1) {
                                val mid = texts.size / 2
                                return deeplBatch(texts.subList(0, mid), free, source, target) +
                                    deeplBatch(texts.subList(mid, texts.size), free, source, target)
                            }
                            throw TranslationException("A text is too big for DeepL (413).", fatal = true)
                        }
                        429, 529 -> {
                            if (free) {
                                deeplBlockedUntil = System.currentTimeMillis() + DEEPL_COOLDOWN_MS
                                throw blockedError("DeepL", deeplBlockedUntil)
                            }
                            val retryAfter = response.header("retry-after")?.toLongOrNull()?.times(1000)
                            throw TranslationException("DeepL: too many requests in a row ($code).", retryAfterMs = retryAfter)
                        }
                        else -> throw TranslationException(
                            if (code >= 500) "DeepL is not available ($code)." else "DeepL error ($code): $detail",
                            fatal = code < 500,
                        )
                    }
                }
            } catch (e: TranslationException) {
                if (e.fatal || e.blocked || attempt >= DEEPL_MAX_RETRIES) throw e
                delay(e.retryAfterMs ?: DEEPL_RETRY_BASE_MS * (1L shl attempt))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt >= DEEPL_MAX_RETRIES) throw TranslationException("DeepL: could not connect (no internet?).")
                delay(DEEPL_RETRY_BASE_MS * (1L shl attempt))
            }
        }
    }

    private fun deeplRequest(texts: List<String>, free: Boolean, source: String, target: String): Request {
        val body = if (free) {
            buildJsonObject {
                put("text", JsonArray(texts.map { JsonPrimitive(it) }))
                put("target_lang", deeplFreeLang(target, isTarget = true))
                put("source_lang", deeplFreeLang(source, isTarget = false))
                put("usage_type", "translate")
                put(
                    "app_information",
                    buildJsonObject {
                        put("os", DEEPL_FREE_OS)
                        put("os_version", DEEPL_FREE_OS_VERSION)
                        put("app_version", DEEPL_FREE_APP_VERSION)
                        put("app_build", DEEPL_FREE_APP_BUILD)
                        put("instance_id", config.deeplInstanceId)
                    },
                )
            }.toString()
        } else {
            buildJsonObject {
                put("text", JsonArray(texts.map { JsonPrimitive(it) }))
                put("target_lang", target)
                put("source_lang", source)
                if (history.isNotEmpty()) {
                    // Previous lines as context: DeepL does not translate nor bill them.
                    put("context", history.takeLast(6).joinToString("\n") { it.first })
                }
            }.toString()
        }
        val headers: Headers = if (free) {
            Headers.Builder()
                .add("Content-Type", "application/json")
                .add("Authorization", "None")
                .add("Accept", "*/*")
                .add("Accept-Language", "en-US,en;q=0.9")
                .add("User-Agent", DEEPL_FREE_USER_AGENT)
                .add("X-App-OS-Version", DEEPL_FREE_OS_VERSION)
                .add("X-App-Instance-Id", config.deeplInstanceId)
                .add("X-App-Session-Id", deeplSessionId)
                .build()
        } else {
            Headers.Builder()
                .add("Content-Type", "application/json")
                .add("Authorization", "DeepL-Auth-Key ${config.deeplApiKey}")
                .build()
        }
        val url = if (free) DEEPL_FREE_URL else deeplBase(config.deeplApiKey) + "/v2/translate"
        return Request.Builder()
            .url(url)
            .headers(headers)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
    }

    // ------------------------------------------------------------------ LLM (OpenAI compatible / Anthropic)

    private suspend fun llmTranslate(texts: List<String>): List<String> {
        val contextPairs = history.takeLast(12)
        val context = if (contextPairs.isEmpty()) {
            ""
        } else {
            val asJson = JsonArray(contextPairs.map { JsonArray(listOf(JsonPrimitive(it.first), JsonPrimitive(it.second))) })
            "Previous lines of the same chapter (context only, do NOT include them in your answer):\n$asJson\n\n"
        }
        val thumb = visualContext
        val image = if (thumb != null) {
            "An image of the page is attached as visual context only (who is speaking, tone).\n\n"
        } else {
            ""
        }
        val user = "${context}${image}Lines to translate (${texts.size}):\n" +
            JsonArray(texts.map { JsonPrimitive(it) }).toString()
        var lastError: Exception? = null
        for (attempt in 0 until 2) {
            try {
                val reply = chat(
                    system = systemPrompt(jsonArray = true),
                    user = if (attempt == 0) {
                        user
                    } else {
                        "$user\n\nReminder: reply with ONLY a JSON array of exactly ${texts.size} strings."
                    },
                    thumb = thumb,
                )
                return parseList(reply, texts.size)
            } catch (e: TranslationException) {
                if (e.fatal) throw e
                lastError = e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        logcat(LogPriority.WARN, lastError) { "Batch LLM translation failed, translating line by line" }
        val out = mutableListOf<String>()
        for (text in texts) {
            val reply = chat(
                system = systemPrompt(jsonArray = false),
                user = "${context}Line to translate:\n$text",
                thumb = null,
            )
            out.add(
                reply.replace(THINK_TAGS, "").trim()
                    .trimStart('"', '«', '\u201C', '\u300C')
                    .trimEnd('"', '»', '\u201D', '\u300D')
                    .trim(),
            )
        }
        return out
    }

    private suspend fun chat(system: String, user: String, thumb: String?): String {
        val anthropic = config.provider == MangaTranslationPreferences.Provider.LLM_ANTHROPIC
        val base = config.llmBaseUrl.trimEnd('/')
        val url = if (anthropic) "$base/v1/messages" else "$base/chat/completions"

        val content: kotlinx.serialization.json.JsonElement = if (thumb == null) {
            JsonPrimitive(user)
        } else if (anthropic) {
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("type", "image")
                        put(
                            "source",
                            buildJsonObject {
                                put("type", "base64")
                                put("media_type", "image/jpeg")
                                put("data", thumb.substringAfter("base64,"))
                            },
                        )
                    },
                    buildJsonObject { put("type", "text"); put("text", user) },
                ),
            )
        } else {
            JsonArray(
                listOf(
                    buildJsonObject { put("type", "text"); put("text", user) },
                    buildJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject { put("url", thumb) })
                    },
                ),
            )
        }

        val body = if (anthropic) {
            buildJsonObject {
                put("model", config.llmModel)
                put("max_tokens", 2048)
                put("temperature", 0.3)
                put("system", system)
                put(
                    "messages",
                    JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", content) })),
                )
            }.toString()
        } else {
            buildJsonObject {
                put("model", config.llmModel)
                put("temperature", 0.3)
                put(
                    "messages",
                    JsonArray(
                        listOf(
                            buildJsonObject { put("role", "system"); put("content", system) },
                            buildJsonObject { put("role", "user"); put("content", content) },
                        ),
                    ),
                )
            }.toString()
        }
        val headers: Headers = if (anthropic) {
            Headers.Builder()
                .add("Content-Type", "application/json")
                .add("x-api-key", config.llmApiKey)
                .add("anthropic-version", "2023-06-01")
                .build()
        } else {
            Headers.Builder()
                .add("Content-Type", "application/json")
                .add("Authorization", "Bearer ${config.llmApiKey}")
                .build()
        }
        val request = Request.Builder()
            .url(url)
            .headers(headers)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val response = try {
            network.client.newCall(request).execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TranslationException("Translation: cannot connect to $base")
        }
        response.use {
            val text = it.body.string()
            if (!it.isSuccessful) throw TranslationException("Translation: HTTP ${it.code} ${text.take(200)}")
            val root = json.parseToJsonElement(text).jsonObject
            return if (anthropic) {
                (root["content"] as? JsonArray)
                    ?.joinToString("") { c -> c.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                    .orEmpty()
            } else {
                ((root["choices"] as? JsonArray)?.firstOrNull() as? kotlinx.serialization.json.JsonObject)
                    ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
                    .orEmpty()
            }
        }
    }

    /** Extracts a JSON array of n strings from the reply of the model (tolerates <think> and ```json). */
    private fun parseList(text: String, n: Int): List<String> {
        val cleaned = text.replace(THINK_TAGS, "").replace(CODE_FENCES, "")
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start < 0 || end < start) throw TranslationException("The model did not return a JSON array")
        val list = (json.parseToJsonElement(cleaned.substring(start, end + 1)) as? JsonArray)
            ?.map { it.jsonPrimitive.contentOrNull.orEmpty() }
        if (list == null || list.size != n) {
            throw TranslationException("Expected $n translations and got ${list?.size ?: 0}")
        }
        return list
    }

    private fun systemPrompt(jsonArray: Boolean): String {
        val target = config.targetLang
        val source = config.sourceLanguageName
        val rules = "You are a professional manga translator. Translate the dialogue and text from $source to $target.\n" +
            "Keep each character's voice and register, keep sentences short enough to fit in a speech bubble, " +
            "translate sound effects naturally, and never add notes or explanations.\n" +
            "The text was extracted by OCR and may contain small errors (missing spaces, misread letters): " +
            "infer the intended text before translating."
        return if (jsonArray) {
            "$rules\nThe input is a JSON array of strings, one per bubble, in reading order. " +
                "Reply with ONLY a JSON array of strings with exactly the same number of elements, in the same order."
        } else {
            "$rules\nReply with ONLY the translation of the given line: no quotes, no explanations."
        }
    }

    private fun blockedError(service: String, blockedUntil: Long): TranslationException = TranslationException(
        "$service temporarily blocked your connection after too many requests. Wait a few minutes " +
            "(up to ${ceil(maxOf(0L, blockedUntil - System.currentTimeMillis()) / 60000.0).toInt()} min), " +
            "change network or switch provider in Settings.",
        blocked = true,
    )

    companion object {
        private const val GOOGLE_URL = "https://translate.googleapis.com/translate_a/single"
        private const val GOOGLE_MAX_CHARS = 500
        private const val GOOGLE_CONCURRENCY = 3
        private const val GOOGLE_MIN_INTERVAL_MS = 150L
        private const val GOOGLE_MAX_RETRIES = 3
        private const val GOOGLE_RETRY_BASE_MS = 1000L
        private const val GOOGLE_COOLDOWN_MS = 300_000L

        // Unofficial free DeepL service used by their own apps. Not documented: it may change or
        // block at any moment. Kept in one place so it can be adjusted (e.g. app version bumps).
        private const val DEEPL_FREE_URL = "https://oneshot-free.www.deepl.com/v1/translate"
        private const val DEEPL_FREE_OS = "iOS"
        private const val DEEPL_FREE_OS_VERSION = "26.0"
        private const val DEEPL_FREE_APP_VERSION = "26.42"
        private const val DEEPL_FREE_APP_BUILD = "5443737"
        private const val DEEPL_FREE_USER_AGENT = "DeepL/26.42 CFNetwork/3826.600.41 Darwin/25.0.0"
        private const val DEEPL_FREE_MAX_CHARS = 1500
        private const val DEEPL_FREE_MIN_INTERVAL_MS = 1000L
        private const val DEEPL_MAX_TEXTS = 50
        private const val DEEPL_API_MAX_BYTES = 100_000
        private const val DEEPL_COOLDOWN_MS = 300_000L
        private const val DEEPL_MAX_RETRIES = 3
        private const val DEEPL_RETRY_BASE_MS = 1000L

        private val LANG_CODE = Regex("^[a-z]{2}(-[a-z]{2,4})?$")
        private val SENTENCE_END = ".!?。！？…\n"
        private val THINK_TAGS = Regex("<think>[\\s\\S]*?</think>")
        private val CODE_FENCES = Regex("```(?:json)?")

        /** Names accepted as target language ("spanish", "espanol", "british english"...). */
        private val DEEPL_LANGUAGE_NAMES = mapOf(
            "espanol" to "ES", "spanish" to "ES", "ingles" to "EN-US", "english" to "EN-US",
            "ingles britanico" to "EN-GB", "british english" to "EN-GB", "portugues" to "PT-BR",
            "portuguese" to "PT-BR", "portugues europeo" to "PT-PT", "frances" to "FR", "french" to "FR",
            "aleman" to "DE", "german" to "DE", "italiano" to "IT", "italian" to "IT", "ruso" to "RU",
            "russian" to "RU", "chino" to "ZH", "chinese" to "ZH", "coreano" to "KO", "korean" to "KO",
            "japones" to "JA", "japanese" to "JA", "polaco" to "PL", "polish" to "PL", "neerlandes" to "NL",
            "holandes" to "NL", "dutch" to "NL", "turco" to "TR", "turkish" to "TR", "indonesio" to "ID",
            "indonesian" to "ID", "ucraniano" to "UK", "ukrainian" to "UK", "sueco" to "SV", "swedish" to "SV",
            "danes" to "DA", "danish" to "DA", "finlandes" to "FI", "finnish" to "FI", "griego" to "EL",
            "greek" to "EL", "checo" to "CS", "czech" to "CS", "rumano" to "RO", "romanian" to "RO",
            "hungaro" to "HU", "hungarian" to "HU", "bulgaro" to "BG", "bulgarian" to "BG", "noruego" to "NB",
            "norwegian" to "NB", "arabe" to "AR", "arabic" to "AR",
        )

        /** Builds the JPEG data-URL thumbnail used as visual context for the LLM. */
        fun buildThumbnail(bitmap: Bitmap): String? {
            return try {
                if (bitmap.height > 2.2f * bitmap.width) return null
                val scale = minOf(1f, 1600f / maxOf(bitmap.width, bitmap.height))
                val scaled = if (scale < 1f) {
                    Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
                } else {
                    bitmap
                }
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                val bytes = out.toByteArray()
                if (scaled !== bitmap) scaled.recycle()
                "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
            } catch (e: Exception) {
                null
            }
        }
    }
}
