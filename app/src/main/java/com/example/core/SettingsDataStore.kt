package com.example.core

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ui.theme.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.sadoDataStore: DataStore<Preferences> by preferencesDataStore(name = "sado_settings")

enum class AiVoiceProfile(
    val titleUz: String,
    val subtitleUz: String,
    val pitch: Float,
    val speechRate: Float,
    val accentHex: Long
) {
    MAYIN_AYOL("Sado Ayol", "Mayin va tiniq ohang", 1.14f, 1.00f, 0xFF06B6D4),
    VAZMIN_ERKAK("Sado Erkak", "Vazmin va chuqur ovoz", 0.76f, 0.95f, 0xFF6366F1),
    TEZKOR("Tezkor AI", "Chaqqon va jonli temp", 1.04f, 1.24f, 0xFF10B981),
    SOKIN("Sokin Ustoz", "Aniq va dona-dona nutq", 0.92f, 0.85f, 0xFFA855F7)
}

enum class TtsLocaleOption(val tag: String, val labelUz: String) {
    AUTO("auto", "Avto (O'zbek / Turk)"),
    UZBEK("uz-UZ", "O'zbek (uz-UZ)"),
    TURKISH("tr-TR", "Turk (tr-TR)"),
    RUSSIAN("ru-RU", "Rus (ru-RU)"),
    ENGLISH("en-US", "Ingliz (en-US)")
}

data class SadoPreferences(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val wakeWord: String = "sado",
    val ttsEnabled: Boolean = true,
    val wakeServiceEnabled: Boolean = false,
    val floatingOrbEnabled: Boolean = true,
    val liveSubtitlesEnabled: Boolean = true,
    val aiVoiceProfile: AiVoiceProfile = AiVoiceProfile.MAYIN_AYOL,
    val ttsLocaleTag: String = TtsLocaleOption.AUTO.tag
)

class SettingsDataStore(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val WAKE_WORD = stringPreferencesKey("wake_word")
        val TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        val WAKE_SERVICE_ENABLED = booleanPreferencesKey("wake_service_enabled")
        val FLOATING_ORB_ENABLED = booleanPreferencesKey("floating_orb_enabled")
        val LIVE_SUBTITLES_ENABLED = booleanPreferencesKey("live_subtitles_enabled")
        val AI_VOICE_PROFILE = stringPreferencesKey("ai_voice_profile")
        val TTS_LOCALE_TAG = stringPreferencesKey("tts_locale_tag")
    }

    val preferencesFlow: Flow<SadoPreferences> = context.sadoDataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            val rawTheme = prefs[Keys.THEME_MODE] ?: ThemeMode.DARK.name
            val themeMode = enumValues<ThemeMode>().firstOrNull { it.name == rawTheme } ?: ThemeMode.DARK
            val wakeWord = prefs[Keys.WAKE_WORD]?.takeIf { it.isNotBlank() } ?: "sado"
            val ttsEnabled = prefs[Keys.TTS_ENABLED] ?: true
            val wakeServiceEnabled = prefs[Keys.WAKE_SERVICE_ENABLED] ?: false
            val floatingOrbEnabled = prefs[Keys.FLOATING_ORB_ENABLED] ?: true
            val liveSubtitlesEnabled = prefs[Keys.LIVE_SUBTITLES_ENABLED] ?: true
            val rawProfile = prefs[Keys.AI_VOICE_PROFILE] ?: AiVoiceProfile.MAYIN_AYOL.name
            val voiceProfile = enumValues<AiVoiceProfile>().firstOrNull { it.name == rawProfile }
                ?: AiVoiceProfile.MAYIN_AYOL
            val localeTag = prefs[Keys.TTS_LOCALE_TAG]?.takeIf { it.isNotBlank() }
                ?: TtsLocaleOption.AUTO.tag

            SadoPreferences(
                themeMode = themeMode,
                wakeWord = wakeWord,
                ttsEnabled = ttsEnabled,
                wakeServiceEnabled = wakeServiceEnabled,
                floatingOrbEnabled = floatingOrbEnabled,
                liveSubtitlesEnabled = liveSubtitlesEnabled,
                aiVoiceProfile = voiceProfile,
                ttsLocaleTag = localeTag
            )
        }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.sadoDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setWakeWord(word: String) {
        val cleaned = word.trim().lowercase().take(24)
        if (cleaned.isNotBlank()) {
            context.sadoDataStore.edit { it[Keys.WAKE_WORD] = cleaned }
        }
    }

    suspend fun setTtsEnabled(enabled: Boolean) {
        context.sadoDataStore.edit { it[Keys.TTS_ENABLED] = enabled }
    }

    suspend fun setWakeServiceEnabled(enabled: Boolean) {
        context.sadoDataStore.edit { it[Keys.WAKE_SERVICE_ENABLED] = enabled }
    }

    suspend fun setFloatingOrbEnabled(enabled: Boolean) {
        context.sadoDataStore.edit { it[Keys.FLOATING_ORB_ENABLED] = enabled }
    }

    suspend fun setLiveSubtitlesEnabled(enabled: Boolean) {
        context.sadoDataStore.edit { it[Keys.LIVE_SUBTITLES_ENABLED] = enabled }
    }

    suspend fun setAiVoiceProfile(profile: AiVoiceProfile) {
        context.sadoDataStore.edit { it[Keys.AI_VOICE_PROFILE] = profile.name }
    }

    suspend fun setTtsLocaleTag(tag: String) {
        context.sadoDataStore.edit { it[Keys.TTS_LOCALE_TAG] = tag }
    }
}
