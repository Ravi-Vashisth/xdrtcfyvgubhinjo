package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ui.theme.AppThemeMode
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

// Single top-level DataStore delegate for all reader appearance and style preferences.
val Context.readerPrefsDataStore: DataStore<Preferences> by preferencesDataStore(name = "reader_prefs")

enum class HindiVoiceEngine(val storageKey: String) {
  SYSTEM_HI_IN("SYSTEM_HI_IN"),
  KOKORO_BETA("KOKORO_BETA"),
  ;

  companion object {
    fun fromStorageKey(raw: String?): HindiVoiceEngine =
      entries.firstOrNull { it.storageKey == raw } ?: SYSTEM_HI_IN
  }
}

data class ReaderPrefs(
  val selectedTheme: AppThemeMode = AppThemeMode.OBSIDIAN,
  val fontScale: Float = 1.0f,
  val lineSpacing: String = DEFAULT_LINE_SPACING,
  val simpleLargeMode: Boolean = false,
  val defaultReadingStyle: String = DEFAULT_READING_STYLE,
  val hindiVoiceEngine: HindiVoiceEngine = HindiVoiceEngine.SYSTEM_HI_IN,
) {
  companion object {
    const val DEFAULT_LINE_SPACING = "NORMAL"
    const val DEFAULT_READING_STYLE = "AUTO"
  }
}

/**
 * Persists user theme, typography, simple mode, default reading style, and Hindi TTS engine via Preferences DataStore.
 */
class ReaderPreferences(context: Context) {

  private val dataStore = context.applicationContext.readerPrefsDataStore

  val prefsFlow: Flow<ReaderPrefs> =
    dataStore.data
      .catch { error ->
        if (error is IOException) {
          emit(emptyPreferences())
        } else {
          throw error
        }
      }
      .map { prefs ->
        val themeName = prefs[KEY_SELECTED_THEME]
        val resolvedTheme =
          AppThemeMode.entries.firstOrNull { it.name == themeName } ?: AppThemeMode.OBSIDIAN
        ReaderPrefs(
          selectedTheme = resolvedTheme,
          fontScale = (prefs[KEY_FONT_SCALE] ?: 1.0f).coerceIn(0.85f, 1.35f),
          lineSpacing = prefs[KEY_LINE_SPACING] ?: ReaderPrefs.DEFAULT_LINE_SPACING,
          simpleLargeMode = prefs[KEY_SIMPLE_LARGE_MODE] ?: false,
          defaultReadingStyle = prefs[KEY_DEFAULT_READING_STYLE] ?: ReaderPrefs.DEFAULT_READING_STYLE,
          hindiVoiceEngine = HindiVoiceEngine.fromStorageKey(prefs[KEY_HINDI_VOICE_ENGINE]),
        )
      }

  suspend fun setThemeMode(mode: AppThemeMode) {
    dataStore.edit { prefs -> prefs[KEY_SELECTED_THEME] = mode.name }
  }

  suspend fun setFontScale(scale: Float) {
    dataStore.edit { prefs -> prefs[KEY_FONT_SCALE] = scale.coerceIn(0.85f, 1.35f) }
  }

  suspend fun setLineSpacing(lineSpacing: String) {
    dataStore.edit { prefs -> prefs[KEY_LINE_SPACING] = lineSpacing }
  }

  suspend fun setSimpleLargeMode(enabled: Boolean) {
    dataStore.edit { prefs -> prefs[KEY_SIMPLE_LARGE_MODE] = enabled }
  }

  suspend fun setDefaultReadingStyle(styleName: String) {
    dataStore.edit { prefs -> prefs[KEY_DEFAULT_READING_STYLE] = styleName }
  }

  suspend fun setHindiVoiceEngine(engine: HindiVoiceEngine) {
    dataStore.edit { prefs -> prefs[KEY_HINDI_VOICE_ENGINE] = engine.storageKey }
  }

  companion object {
    val KEY_SELECTED_THEME = stringPreferencesKey("selected_theme")
    val KEY_FONT_SCALE = floatPreferencesKey("font_scale")
    val KEY_LINE_SPACING = stringPreferencesKey("line_spacing")
    val KEY_SIMPLE_LARGE_MODE = booleanPreferencesKey("simple_large_mode")
    val KEY_DEFAULT_READING_STYLE = stringPreferencesKey("default_reading_style")
    val KEY_HINDI_VOICE_ENGINE = stringPreferencesKey("hindi_voice_engine")
  }
}
