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

data class SadoPreferences(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val wakeWord: String = "sado",
    val ttsEnabled: Boolean = true,
    val wakeServiceEnabled: Boolean = false,
    val floatingOrbEnabled: Boolean = true
)

class SettingsDataStore(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val WAKE_WORD = stringPreferencesKey("wake_word")
        val TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        val WAKE_SERVICE_ENABLED = booleanPreferencesKey("wake_service_enabled")
        val FLOATING_ORB_ENABLED = booleanPreferencesKey("floating_orb_enabled")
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
        SadoPreferences(
            themeMode = themeMode,
            wakeWord = wakeWord,
            ttsEnabled = ttsEnabled,
            wakeServiceEnabled = wakeServiceEnabled,
            floatingOrbEnabled = floatingOrbEnabled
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
}
