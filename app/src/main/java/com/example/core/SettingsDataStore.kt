package com.example.core

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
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
    val geminiVoiceName: String,
    val stylePrompt: String,
    val pitch: Float,
    val speechRate: Float,
    val accentHex: Long
) {
    MAYIN_AYOL(
        titleUz = "Sado Ayol (HD)",
        subtitleUz = "Mayin, tabiiy va tiniq ayol ovozi",
        geminiVoiceName = "Aoede",
        stylePrompt = "consistent warm female voice speaking standard Uzbek (O'zbekcha) clearly and naturally at steady pace",
        pitch = 1.04f,
        speechRate = 0.98f,
        accentHex = 0xFF06B6D4
    ),
    VAZMIN_ERKAK(
        titleUz = "Sado Erkak (HD)",
        subtitleUz = "Vazmin, ishonchli va chuqur ovoz",
        geminiVoiceName = "Charon",
        stylePrompt = "consistent calm deep male voice speaking standard Uzbek (O'zbekcha) clearly and confidently",
        pitch = 0.88f,
        speechRate = 0.95f,
        accentHex = 0xFF6366F1
    ),
    TEZKOR(
        titleUz = "Tezkor AI (HD)",
        subtitleUz = "Chaqqon, jo'shqin va jonli temp",
        geminiVoiceName = "Puck",
        stylePrompt = "consistent upbeat energetic voice speaking standard Uzbek (O'zbekcha) crisply and quickly",
        pitch = 1.0f,
        speechRate = 1.08f,
        accentHex = 0xFF10B981
    ),
    SOKIN(
        titleUz = "Sokin Ustoz (HD)",
        subtitleUz = "Aniq, dona-dona va muloyim nutq",
        geminiVoiceName = "Zephyr",
        stylePrompt = "consistent gentle articulate voice speaking standard Uzbek (O'zbekcha) calmly and clearly",
        pitch = 0.98f,
        speechRate = 0.92f,
        accentHex = 0xFFA855F7
    )
}

enum class TtsLocaleOption(val tag: String, val labelUz: String) {
    AUTO("auto", "Avto (O'zbek HD)"),
    UZBEK("uz-UZ", "O'zbek (uz-UZ)"),
    TURKISH("tr-TR", "Turk (tr-TR)"),
    RUSSIAN("ru-RU", "Rus (ru-RU)"),
    ENGLISH("en-US", "Ingliz (en-US)")
}

data class SadoPreferences(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val wakeWord: String = "sado",
    val ttsEnabled: Boolean = true,
    val geminiHdVoiceEnabled: Boolean = true,
    val wakeServiceEnabled: Boolean = false,
    val floatingOrbEnabled: Boolean = true,
    val liveSubtitlesEnabled: Boolean = true,
    val aiVoiceProfile: AiVoiceProfile = AiVoiceProfile.MAYIN_AYOL,
    val ttsLocaleTag: String = TtsLocaleOption.AUTO.tag,
    val onlyOwnerVoiceEnabled: Boolean = false,
    val ownerVoiceEmbedding: List<Float> = emptyList(),
    val ownerVoiceThreshold: Float = 0.78f
) {
    val hasEnrolledVoice: Boolean
        get() = ownerVoiceEmbedding.size >= 16
}

class SettingsDataStore(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val WAKE_WORD = stringPreferencesKey("wake_word")
        val TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        val GEMINI_HD_VOICE_ENABLED = booleanPreferencesKey("gemini_hd_voice_enabled")
        val WAKE_SERVICE_ENABLED = booleanPreferencesKey("wake_service_enabled")
        val FLOATING_ORB_ENABLED = booleanPreferencesKey("floating_orb_enabled")
        val LIVE_SUBTITLES_ENABLED = booleanPreferencesKey("live_subtitles_enabled")
        val AI_VOICE_PROFILE = stringPreferencesKey("ai_voice_profile")
        val TTS_LOCALE_TAG = stringPreferencesKey("tts_locale_tag")
        val ONLY_OWNER_VOICE_ENABLED = booleanPreferencesKey("only_owner_voice_enabled")
        val OWNER_VOICE_EMBEDDING = stringPreferencesKey("owner_voice_embedding")
        val OWNER_VOICE_THRESHOLD = floatPreferencesKey("owner_voice_threshold")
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
            val geminiHdVoiceEnabled = prefs[Keys.GEMINI_HD_VOICE_ENABLED] ?: true
            val wakeServiceEnabled = prefs[Keys.WAKE_SERVICE_ENABLED] ?: false
            val floatingOrbEnabled = prefs[Keys.FLOATING_ORB_ENABLED] ?: true
            val liveSubtitlesEnabled = prefs[Keys.LIVE_SUBTITLES_ENABLED] ?: true
            val rawProfile = prefs[Keys.AI_VOICE_PROFILE] ?: AiVoiceProfile.MAYIN_AYOL.name
            val voiceProfile = enumValues<AiVoiceProfile>().firstOrNull { it.name == rawProfile }
                ?: AiVoiceProfile.MAYIN_AYOL
            val localeTag = prefs[Keys.TTS_LOCALE_TAG]?.takeIf { it.isNotBlank() }
                ?: TtsLocaleOption.AUTO.tag
            val onlyOwnerVoiceEnabled = prefs[Keys.ONLY_OWNER_VOICE_ENABLED] ?: false
            val rawEmbedding = prefs[Keys.OWNER_VOICE_EMBEDDING].orEmpty()
            val ownerVoiceEmbedding = if (rawEmbedding.isBlank()) {
                emptyList()
            } else {
                rawEmbedding.split(",").mapNotNull { it.toFloatOrNull() }
            }
            val ownerVoiceThreshold = (prefs[Keys.OWNER_VOICE_THRESHOLD] ?: 0.78f).coerceIn(0.62f, 0.90f)

            SadoPreferences(
                themeMode = themeMode,
                wakeWord = wakeWord,
                ttsEnabled = ttsEnabled,
                geminiHdVoiceEnabled = geminiHdVoiceEnabled,
                wakeServiceEnabled = wakeServiceEnabled,
                floatingOrbEnabled = floatingOrbEnabled,
                liveSubtitlesEnabled = liveSubtitlesEnabled,
                aiVoiceProfile = voiceProfile,
                ttsLocaleTag = localeTag,
                onlyOwnerVoiceEnabled = onlyOwnerVoiceEnabled,
                ownerVoiceEmbedding = ownerVoiceEmbedding,
                ownerVoiceThreshold = ownerVoiceThreshold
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

    suspend fun setGeminiHdVoiceEnabled(enabled: Boolean) {
        context.sadoDataStore.edit { it[Keys.GEMINI_HD_VOICE_ENABLED] = enabled }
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

    suspend fun setOnlyOwnerVoiceEnabled(enabled: Boolean) {
        context.sadoDataStore.edit { it[Keys.ONLY_OWNER_VOICE_ENABLED] = enabled }
    }

    suspend fun saveOwnerVoiceEmbedding(embedding: List<Float>, autoEnable: Boolean = true) {
        val serialized = embedding.joinToString(",") { "%.5f".format(java.util.Locale.US, it) }
        context.sadoDataStore.edit {
            it[Keys.OWNER_VOICE_EMBEDDING] = serialized
            if (autoEnable && embedding.size >= 16) {
                it[Keys.ONLY_OWNER_VOICE_ENABLED] = true
            }
        }
    }

    suspend fun clearOwnerVoiceEmbedding() {
        context.sadoDataStore.edit {
            it[Keys.OWNER_VOICE_EMBEDDING] = ""
            it[Keys.ONLY_OWNER_VOICE_ENABLED] = false
        }
    }

    suspend fun setOwnerVoiceThreshold(threshold: Float) {
        context.sadoDataStore.edit {
            it[Keys.OWNER_VOICE_THRESHOLD] = threshold.coerceIn(0.62f, 0.90f)
        }
    }
}
