package eu.kanade.presentation.more.settings.screen.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import eu.kanade.tachiyomi.ui.player.utils.GeminiSubtitleClient
import eu.kanade.tachiyomi.ui.player.utils.GeminiSubtitleGenerator
import eu.kanade.tachiyomi.ui.player.utils.SubtitleTranslator
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale
import java.util.MissingResourceException

object PlayerSettingsSubtitleScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = AYMR.strings.pref_player_subtitle

    @Composable
    override fun getPreferences(): List<Preference> {
        val subtitlePreferences = remember { Injekt.get<SubtitlePreferences>() }

        val langPref = subtitlePreferences.preferredSubLanguages()
        val whitelist = subtitlePreferences.subtitleWhitelist()
        val blacklist = subtitlePreferences.subtitleBlacklist()

        return listOf(
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = langPref,
                dialogSubtitle = stringResource(AYMR.strings.pref_player_subtitle_lang_info),
                title = stringResource(AYMR.strings.pref_player_subtitle_lang),
                validate = { pref ->
                    val langs = pref.split(",").filter(String::isNotEmpty).map(String::trim)
                    langs.forEach {
                        try {
                            val locale = Locale(it)
                            if (locale.isO3Language == locale.language &&
                                locale.language == locale.getDisplayName(Locale.ENGLISH)
                            ) {
                                throw MissingResourceException("", "", "")
                            }
                        } catch (_: MissingResourceException) {
                            return@EditTextInfoPreference false
                        }
                    }

                    true
                },
                errorMessage = { pref ->
                    val langs = pref.split(",").filter(String::isNotEmpty).map(String::trim)
                    langs.forEach {
                        try {
                            val locale = Locale(it)
                            if (locale.isO3Language == locale.language &&
                                locale.language == locale.getDisplayName(Locale.ENGLISH)
                            ) {
                                throw MissingResourceException("", "", "")
                            }
                        } catch (_: MissingResourceException) {
                            return@EditTextInfoPreference stringResource(
                                AYMR.strings.pref_player_subtitle_invalid_lang,
                                it,
                            )
                        }
                    }
                    ""
                },
            ),
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = whitelist,
                dialogSubtitle = stringResource(AYMR.strings.pref_player_subtitle_whitelist_info),
                title = stringResource(AYMR.strings.pref_player_subtitle_whitelist),
            ),
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = blacklist,
                dialogSubtitle = stringResource(AYMR.strings.pref_player_subtitle_blacklist_info),
                title = stringResource(AYMR.strings.pref_player_subtitle_blacklist),
            ),
            getTranslationGroup(subtitlePreferences),
            getGeminiGroup(subtitlePreferences),
        )
    }

    @Composable
    private fun getTranslationGroup(subtitlePreferences: SubtitlePreferences): Preference.PreferenceGroup {
        val languages = remember {
            val locale = Locale.getDefault()
            SubtitleTranslator.supportedLanguages
                .map { code ->
                    code to Locale.forLanguageTag(code).getDisplayName(locale).replaceFirstChar { it.titlecase(locale) }
                }
                .sortedBy { it.second }
                .toMap()
                .toPersistentMap()
        }

        return Preference.PreferenceGroup(
            title = stringResource(AYMR.strings.pref_category_subtitle_translation),
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.SwitchPreference(
                    preference = subtitlePreferences.translateSubtitles(),
                    title = stringResource(AYMR.strings.pref_translate_subtitles),
                    subtitle = stringResource(AYMR.strings.pref_translate_subtitles_summary),
                ),
                Preference.PreferenceItem.ListPreference(
                    preference = subtitlePreferences.translationLanguage(),
                    entries = languages,
                    title = stringResource(AYMR.strings.pref_translation_language),
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = subtitlePreferences.translationShowOriginal(),
                    title = stringResource(AYMR.strings.pref_translation_show_original),
                    subtitle = stringResource(AYMR.strings.pref_translation_show_original_summary),
                ),
            ),
        )
    }

    @Composable
    private fun getGeminiGroup(subtitlePreferences: SubtitlePreferences): Preference.PreferenceGroup {
        // Never show the key itself in the list, only whether there is one
        val apiKey by subtitlePreferences.geminiApiKey().collectAsState()
        val backupApiKey by subtitlePreferences.geminiBackupApiKey().collectAsState()
        val backupModels by subtitlePreferences.geminiBackupModel().collectAsState()
        val prompt by subtitlePreferences.geminiPrompt().collectAsState()

        val items = mutableListOf<Preference.PreferenceItem<out Any>>(
            Preference.PreferenceItem.SwitchPreference(
                preference = subtitlePreferences.geminiSubtitles(),
                title = stringResource(AYMR.strings.pref_gemini_subtitles),
                subtitle = stringResource(AYMR.strings.pref_gemini_subtitles_summary),
            ),
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = subtitlePreferences.geminiApiKey(),
                dialogSubtitle = stringResource(AYMR.strings.pref_gemini_api_key_info),
                title = stringResource(AYMR.strings.pref_gemini_api_key),
                subtitle = stringResource(
                    if (apiKey.isBlank()) {
                        AYMR.strings.pref_gemini_api_key_not_set
                    } else {
                        AYMR.strings.pref_gemini_api_key_set
                    },
                ),
            ),
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = subtitlePreferences.geminiBackupApiKey(),
                dialogSubtitle = stringResource(AYMR.strings.pref_gemini_backup_api_key_info),
                title = stringResource(AYMR.strings.pref_gemini_backup_api_key),
                subtitle = stringResource(
                    if (backupApiKey.isBlank()) {
                        AYMR.strings.pref_gemini_backup_api_key_not_set
                    } else {
                        AYMR.strings.pref_gemini_backup_api_key_set
                    },
                ),
            ),
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = subtitlePreferences.geminiModel(),
                dialogSubtitle = stringResource(AYMR.strings.pref_gemini_model_info),
                title = stringResource(AYMR.strings.pref_gemini_model),
                validate = { it.isNotBlank() },
            ),
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = subtitlePreferences.geminiBackupModel(),
                dialogSubtitle = stringResource(AYMR.strings.pref_gemini_backup_model_info),
                title = stringResource(AYMR.strings.pref_gemini_backup_model),
                subtitle = stringResource(
                    if (backupModels.isBlank()) {
                        AYMR.strings.pref_gemini_backup_api_key_not_set
                    } else {
                        AYMR.strings.pref_gemini_backup_models_set
                    },
                    GeminiSubtitleGenerator.parseBackupModels(backupModels).size,
                ),
            ),
            // While the preference is empty the dialog starts from the default prompt
            Preference.PreferenceItem.MultiLineEditTextPreference(
                preference = subtitlePreferences.geminiPrompt(),
                dialogSubtitle = stringResource(AYMR.strings.pref_gemini_prompt_info),
                title = stringResource(AYMR.strings.pref_gemini_prompt),
                subtitle = stringResource(
                    if (prompt.isBlank()) {
                        AYMR.strings.pref_gemini_prompt_default
                    } else {
                        AYMR.strings.pref_gemini_prompt_custom
                    },
                ),
                canBeBlank = true,
                defaultText = GeminiSubtitleClient.DEFAULT_PROMPT,
            ),
        )
        // Only useful while a custom prompt is in use
        if (prompt.isNotBlank()) {
            items += Preference.PreferenceItem.TextPreference(
                title = stringResource(AYMR.strings.pref_gemini_prompt_reset),
                onClick = { subtitlePreferences.geminiPrompt().set("") },
            )
        }

        return Preference.PreferenceGroup(
            // The version suffix makes it easy to check which build is really running on the device
            title = stringResource(AYMR.strings.pref_category_gemini_subtitles) +
                " (v${GeminiSubtitleClient.FEATURE_VERSION})",
            preferenceItems = items.toPersistentList(),
        )
    }
}
