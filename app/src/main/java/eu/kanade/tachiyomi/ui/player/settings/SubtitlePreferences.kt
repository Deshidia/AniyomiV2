package eu.kanade.tachiyomi.ui.player.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatAlignLeft
import androidx.compose.material.icons.automirrored.filled.FormatAlignRight
import androidx.compose.material.icons.filled.FormatAlignCenter
import androidx.compose.material.icons.filled.FormatAlignJustify
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import eu.kanade.tachiyomi.ui.player.controls.components.panels.SubtitlesBorderStyle
import eu.kanade.tachiyomi.ui.player.utils.GeminiSubtitleGenerator
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import java.util.Locale

class SubtitlePreferences(
    private val preferenceStore: PreferenceStore,
) {
    fun preferredSubLanguages() = preferenceStore.getString("pref_subtitle_lang", "")
    fun subtitleWhitelist() = preferenceStore.getString("pref_subtitle_whitelist", "")
    fun subtitleBlacklist() = preferenceStore.getString("pref_subtitle_blacklist", "")

    // Non-preferences

    fun screenshotSubtitles() = preferenceStore.getBoolean("pref_screenshot_subtitles", false)

    fun subtitleFont() = preferenceStore.getString("pref_subtitle_font", "Sans Serif")
    fun subtitleFontSize() = preferenceStore.getInt("pref_subtitles_font_size", 55)
    fun subtitleFontScale() = preferenceStore.getFloat("pref_sub_scale", 1f)
    fun subtitleBorderSize() = preferenceStore.getInt("pref_sub_border_size", 3)
    fun boldSubtitles() = preferenceStore.getBoolean("pref_bold_subtitles", false)
    fun italicSubtitles() = preferenceStore.getBoolean("pref_italic_subtitles", false)

    fun textColorSubtitles() = preferenceStore.getInt("pref_text_color_subtitles", Color.White.toArgb())

    fun borderColorSubtitles() = preferenceStore.getInt("pref_border_color_subtitles", Color.Black.toArgb())
    fun borderStyleSubtitles() = preferenceStore.getEnum(
        "pref_border_style_subtitles",
        SubtitlesBorderStyle.OutlineAndShadow,
    )
    fun shadowOffsetSubtitles() = preferenceStore.getInt("sub_shadow_offset", 0)
    fun backgroundColorSubtitles() = preferenceStore.getInt(
        "pref_background_color_subtitles",
        Color.Transparent.toArgb(),
    )

    fun subtitleJustification() = preferenceStore.getEnum("pref_sub_justify", SubtitleJustification.Auto)
    fun subtitlePos() = preferenceStore.getInt("pref_sub_pos", 100)

    fun overrideSubsASS() = preferenceStore.getBoolean("pref_override_subtitles_ass", false)

    fun subtitlesDelay() = preferenceStore.getInt("pref_subtitles_delay", 0)
    fun subtitlesSpeed() = preferenceStore.getFloat("pref_subtitles_speed", 1f)
    fun subtitlesSecondaryDelay() = preferenceStore.getInt("pref_subtitles_secondary_delay", 0)

    // Real-time translation

    fun translateSubtitles() = preferenceStore.getBoolean("pref_translate_subtitles", false)
    fun translationLanguage() = preferenceStore.getString(
        "pref_translation_language",
        Locale.getDefault().language.ifBlank { "en" },
    )
    fun translationShowOriginal() = preferenceStore.getBoolean("pref_translation_show_original", false)

    // AI subtitles generated from the audio (transcription + translation to Spanish) with Gemini

    fun geminiSubtitles() = preferenceStore.getBoolean("pref_gemini_subtitles", false)

    // Private so it is never included in backups
    fun geminiApiKey() = preferenceStore.getString(Preference.privateKey("pref_gemini_api_key"), "")

    fun geminiModel() = preferenceStore.getString("pref_gemini_model", GeminiSubtitleGenerator.DEFAULT_MODEL)

    // Key and models used when the main ones are rejected (invalid key, model not available, rate limit).
    // Both optional: the models field takes one or several IDs separated by commas; an empty value means
    // "the same model as the main key".

    // Private so it is never included in backups
    fun geminiBackupApiKey() = preferenceStore.getString(Preference.privateKey("pref_gemini_backup_api_key"), "")

    fun geminiBackupModel() = preferenceStore.getString("pref_gemini_backup_model", "")

    /**
     * Instructions sent to Gemini with every clip. Empty means the built-in default
     * (GeminiSubtitleClient.DEFAULT_PROMPT).
     */
    fun geminiPrompt() = preferenceStore.getString("pref_gemini_prompt", "")
}

enum class SubtitleJustification(
    val value: String,
    val icon: ImageVector,
) {
    Left("left", Icons.AutoMirrored.Default.FormatAlignLeft),
    Center("center", Icons.Default.FormatAlignCenter),
    Right("right", Icons.AutoMirrored.Default.FormatAlignRight),
    Auto("auto", Icons.Default.FormatAlignJustify),
}
