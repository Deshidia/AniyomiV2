package eu.kanade.tachiyomi.ui.reader.translation

import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import java.util.UUID

/**
 * Preferences of the manga page translation feature (a port of the Koharu Web browser extension).
 */
class MangaTranslationPreferences(
    private val preferenceStore: PreferenceStore,
) {

    /** Whether pages should be translated automatically while reading. */
    fun enabled() = preferenceStore.getBoolean("pref_manga_translation_enabled", false)

    /** Original language of the manga: decides the reading direction and the translation source. */
    fun sourceLanguage() = preferenceStore.getEnum("pref_manga_translation_source", SourceLanguage.JAPANESE)

    /** Target language code, e.g. "es", "en-US", "pt-BR". */
    fun targetLanguage() = preferenceStore.getString("pref_manga_translation_target", "es")

    /** Translation provider. */
    fun provider() = preferenceStore.getEnum("pref_manga_translation_provider", Provider.GOOGLE)

    /** DeepL API key. Free keys end with ":fx". Empty means the unofficial free service. */
    fun deeplApiKey() = preferenceStore.getString("pref_manga_translation_deepl_key", "")

    /** Base URL of an OpenAI-compatible endpoint (llama.cpp, Ollama, LM Studio, OpenAI, Gemini...). */
    fun llmBaseUrl() = preferenceStore.getString("pref_manga_translation_llm_base_url", "http://127.0.0.1:8080/v1")

    /** API key for the OpenAI-compatible endpoint (leave empty for local servers). */
    fun llmApiKey() = preferenceStore.getString("pref_manga_translation_llm_api_key", "")

    /** Model name sent to the OpenAI-compatible endpoint. */
    fun llmModel() = preferenceStore.getString("pref_manga_translation_llm_model", "local")

    /** Send the page image to the LLM as visual context (requires a vision model). */
    fun llmSendImage() = preferenceStore.getBoolean("pref_manga_translation_llm_send_image", false)

    /** Only translate text detected inside speech bubbles (ignores sound effects and captions). */
    fun bubblesOnly() = preferenceStore.getBoolean("pref_manga_translation_bubbles_only", false)

    /** Font family used to draw the translated text. */
    fun font() = preferenceStore.getEnum("pref_manga_translation_font", TranslationFont.BALSAMIQ)

    /** Stable per-installation identity used by the unofficial DeepL free service. */
    fun deeplInstanceId() = preferenceStore.getString("pref_manga_translation_deepl_instance_id", "")

    /** Reads (and creates if missing) the stable DeepL instance id. */
    fun obtainDeeplInstanceId(): String {
        val current = deeplInstanceId().get()
        if (current.isNotBlank()) return current
        val created = UUID.randomUUID().toString()
        deeplInstanceId().set(created)
        return created
    }

    enum class SourceLanguage(val code: String, val isRtl: Boolean) {
        JAPANESE("ja", isRtl = true),
        ENGLISH("en", isRtl = false),
    }

    enum class Provider {
        GOOGLE,
        DEEPL,
        LLM_OPENAI,
        LLM_ANTHROPIC,
    }

    /** Available font families for the translated text. */
    enum class TranslationFont {
        BALSAMIQ,
        COMIC_NEUE,
        SYSTEM,
    }
}
