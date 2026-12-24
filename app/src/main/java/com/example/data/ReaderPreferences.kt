package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ui.theme.AppThemeMode
import java.io.IOException
import java.time.LocalDate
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
  val dailyListeningSeconds: Int = 0,
  val streakDays: Int = 0,
  val lastActiveEpochDay: Long = 0L,
  val lastActiveDocumentId: Long? = null,
  val totalListeningSeconds: Long = 0L,
  val firstLaunchEpochDay: Long = 0L,
  val hasPromptedInAppReview: Boolean = false,
  val sessionTraceEnabled: Boolean = false,
) {
  companion object {
    const val DEFAULT_LINE_SPACING = "NORMAL"
    const val DEFAULT_READING_STYLE = "AUTO"
  }
}

/**
 * Persists user theme, typography, simple mode, default reading style, Hindi TTS engine, and
 * daily listening streak via Preferences DataStore.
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
          dailyListeningSeconds = (prefs[KEY_DAILY_LISTENING_SECONDS] ?: 0).coerceAtLeast(0),
          streakDays = (prefs[KEY_STREAK_DAYS] ?: 0).coerceAtLeast(0),
          lastActiveEpochDay = (prefs[KEY_LAST_ACTIVE_EPOCH_DAY] ?: 0L).coerceAtLeast(0L),
          lastActiveDocumentId = prefs[KEY_LAST_ACTIVE_DOCUMENT_ID]?.takeIf { it > 0L },
          totalListeningSeconds = (prefs[KEY_TOTAL_LISTENING_SECONDS] ?: 0L).coerceAtLeast(0L),
          firstLaunchEpochDay = (prefs[KEY_FIRST_LAUNCH_EPOCH_DAY] ?: 0L).coerceAtLeast(0L),
          hasPromptedInAppReview = prefs[KEY_HAS_PROMPTED_IN_APP_REVIEW] ?: false,
          sessionTraceEnabled = prefs[KEY_SESSION_TRACE_ENABLED] ?: false,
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

  suspend fun setLastActiveDocumentId(documentId: Long?) {
    dataStore.edit { prefs ->
      if (documentId != null && documentId > 0L) {
        prefs[KEY_LAST_ACTIVE_DOCUMENT_ID] = documentId
      } else {
        prefs.remove(KEY_LAST_ACTIVE_DOCUMENT_ID)
      }
    }
  }

  suspend fun setSessionTraceEnabled(enabled: Boolean) {
    dataStore.edit { prefs -> prefs[KEY_SESSION_TRACE_ENABLED] = enabled }
  }

  suspend fun ensureFirstLaunchEpochDay(todayEpochDay: Long = LocalDate.now().toEpochDay()) {
    dataStore.edit { prefs ->
      if ((prefs[KEY_FIRST_LAUNCH_EPOCH_DAY] ?: 0L) <= 0L) {
        prefs[KEY_FIRST_LAUNCH_EPOCH_DAY] = todayEpochDay
      }
    }
  }

  /** Atomically claims the one-time In-App Review prompt slot so it can never fire twice. */
  suspend fun tryClaimInAppReviewPrompt(): Boolean {
    var claimed = false
    dataStore.edit { prefs ->
      if (prefs[KEY_HAS_PROMPTED_IN_APP_REVIEW] != true) {
        prefs[KEY_HAS_PROMPTED_IN_APP_REVIEW] = true
        claimed = true
      }
    }
    return claimed
  }

  suspend fun recordListeningSeconds(
    deltaSeconds: Int,
    todayEpochDay: Long = LocalDate.now().toEpochDay(),
  ) {
    if (deltaSeconds <= 0) return
    dataStore.edit { prefs ->
      val lastDay = prefs[KEY_LAST_ACTIVE_EPOCH_DAY] ?: 0L
      val prevSeconds = (prefs[KEY_DAILY_LISTENING_SECONDS] ?: 0).coerceAtLeast(0)
      val prevStreak = (prefs[KEY_STREAK_DAYS] ?: 0).coerceAtLeast(0)
      val prevTotal = (prefs[KEY_TOTAL_LISTENING_SECONDS] ?: 0L).coerceAtLeast(0L)

      val (updatedSeconds, updatedStreak) =
        when {
          lastDay == todayEpochDay -> (prevSeconds + deltaSeconds) to prevStreak.coerceAtLeast(1)
          lastDay == todayEpochDay - 1L -> deltaSeconds to (prevStreak + 1)
          else -> deltaSeconds to 1
        }

      prefs[KEY_DAILY_LISTENING_SECONDS] = updatedSeconds
      prefs[KEY_STREAK_DAYS] = updatedStreak
      prefs[KEY_LAST_ACTIVE_EPOCH_DAY] = todayEpochDay
      prefs[KEY_TOTAL_LISTENING_SECONDS] = prevTotal + deltaSeconds.toLong()
      if ((prefs[KEY_FIRST_LAUNCH_EPOCH_DAY] ?: 0L) <= 0L) {
        prefs[KEY_FIRST_LAUNCH_EPOCH_DAY] = todayEpochDay
      }
    }
  }

  companion object {
    const val MIN_REVIEW_LISTENING_SECONDS = 30L * 60L

    val KEY_SELECTED_THEME = stringPreferencesKey("selected_theme")
    val KEY_FONT_SCALE = floatPreferencesKey("font_scale")
    val KEY_LINE_SPACING = stringPreferencesKey("line_spacing")
    val KEY_SIMPLE_LARGE_MODE = booleanPreferencesKey("simple_large_mode")
    val KEY_DEFAULT_READING_STYLE = stringPreferencesKey("default_reading_style")
    val KEY_HINDI_VOICE_ENGINE = stringPreferencesKey("hindi_voice_engine")
    val KEY_DAILY_LISTENING_SECONDS = intPreferencesKey("daily_listening_seconds")
    val KEY_STREAK_DAYS = intPreferencesKey("streak_days")
    val KEY_LAST_ACTIVE_EPOCH_DAY = longPreferencesKey("last_active_epoch_day")
    val KEY_LAST_ACTIVE_DOCUMENT_ID = longPreferencesKey("last_active_document_id")
    val KEY_TOTAL_LISTENING_SECONDS = longPreferencesKey("total_listening_seconds")
    val KEY_FIRST_LAUNCH_EPOCH_DAY = longPreferencesKey("first_launch_epoch_day")
    val KEY_HAS_PROMPTED_IN_APP_REVIEW = booleanPreferencesKey("has_prompted_in_app_review")
    val KEY_SESSION_TRACE_ENABLED = booleanPreferencesKey("session_trace_enabled")

    /** Returns `(todayListeningSeconds, activeStreakDays)` adjusted for calendar day rollovers. */
    fun resolveTodayStreak(
      prefs: ReaderPrefs,
      todayEpochDay: Long = LocalDate.now().toEpochDay(),
    ): Pair<Int, Int> =
      when {
        prefs.lastActiveEpochDay == todayEpochDay ->
          prefs.dailyListeningSeconds.coerceAtLeast(0) to prefs.streakDays.coerceAtLeast(0)
        prefs.lastActiveEpochDay == todayEpochDay - 1L ->
          0 to prefs.streakDays.coerceAtLeast(0)
        else -> 0 to 0
      }

    fun shouldTriggerInAppReview(
      prefs: ReaderPrefs,
      hasCompletedChapterOrBook: Boolean,
      isPlaybackActive: Boolean,
      todayEpochDay: Long = LocalDate.now().toEpochDay(),
    ): Boolean {
      if (prefs.hasPromptedInAppReview || isPlaybackActive) return false
      if (prefs.firstLaunchEpochDay <= 0L || todayEpochDay <= prefs.firstLaunchEpochDay) return false
      return prefs.totalListeningSeconds >= MIN_REVIEW_LISTENING_SECONDS || hasCompletedChapterOrBook
    }
  }
}
