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
import com.example.ui.theme.AmbienceMode
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.ReaderFontFamily
import com.example.ui.theme.ReaderMargin
import com.example.ui.theme.VoiceEqPreset
import java.io.IOException
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToLong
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

enum class MixedVoiceMode(val storageKey: String) {
  SEPARATE("SEPARATE"),
  UNIFIED_HINDI("UNIFIED_HINDI"),
  BLENDED("BLENDED"),
  ;

  companion object {
    fun fromStorageKey(raw: String?): MixedVoiceMode =
      entries.firstOrNull { it.storageKey == raw } ?: SEPARATE
  }
}

data class ListenLogEntry(
  val timestampMs: Long,
  val sentenceIndex: Int,
  val snippet: String,
  val reason: String,
)

data class StreakSummary(
  val currentStreak: Int,
  val bestStreak: Int,
)

data class ReaderPrefs(
  val selectedTheme: AppThemeMode = AppThemeMode.OBSIDIAN,
  val fontScale: Float = 1.0f,
  val lineSpacing: String = DEFAULT_LINE_SPACING,
  val simpleLargeMode: Boolean = false,
  val defaultReadingStyle: String = DEFAULT_READING_STYLE,
  val hindiVoiceEngine: HindiVoiceEngine = HindiVoiceEngine.SYSTEM_HI_IN,
  val mixedVoiceMode: MixedVoiceMode = MixedVoiceMode.SEPARATE,
  val activeBlendKey: String? = null,
  val fontFamily: ReaderFontFamily = ReaderFontFamily.SANS,
  val keepScreenOn: Boolean = false,
  val readerMargin: ReaderMargin = ReaderMargin.NORMAL,
  val voiceEqPreset: VoiceEqPreset = VoiceEqPreset.NATURAL,
  val ambienceMode: AmbienceMode = AmbienceMode.OFF,
  val ambienceVolume: Float = DEFAULT_AMBIENCE_VOLUME,
  val shakeToExtendSleep: Boolean = false,
  val listenLogByBook: Map<String, List<ListenLogEntry>> = emptyMap(),
  val dailyListeningSeconds: Int = 0,
  val streakDays: Int = 0,
  val lastActiveEpochDay: Long = 0L,
  val lastActiveDocumentId: Long? = null,
  val totalListeningSeconds: Long = 0L,
  val firstLaunchEpochDay: Long = 0L,
  val hasPromptedInAppReview: Boolean = false,
  val sessionTraceEnabled: Boolean = false,
  val studioVoiceBannerDismissed: Boolean = false,
  val dailyGoalMinutes: Int = DEFAULT_DAILY_GOAL_MINUTES,
  val dailyListeningHistory: Map<String, Int> = emptyMap(),
  val bestStreakDays: Int = 0,
  val totalWordsHeard: Long = 0L,
  val speedWeightedSeconds: Float = 0f,
) {
  companion object {
    const val DEFAULT_LINE_SPACING = "NORMAL"
    const val DEFAULT_READING_STYLE = "AUTO"
    const val DEFAULT_DAILY_GOAL_MINUTES = 30
    const val DEFAULT_AMBIENCE_VOLUME = 0.10f
    const val MAX_AMBIENCE_VOLUME = 0.25f
  }
}

/**
 * Persists user theme, typography, simple mode, default reading style, Hindi TTS engine, comfort/audio
 * preferences, compact per-book listen log (< 4 KB), and daily listening streak/stats via Preferences DataStore.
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
          mixedVoiceMode = MixedVoiceMode.fromStorageKey(prefs[KEY_MIXED_VOICE_MODE]),
          activeBlendKey = prefs[KEY_ACTIVE_BLEND_KEY]?.trim()?.takeIf { it.isNotEmpty() },
          fontFamily = ReaderFontFamily.fromStorageKey(prefs[KEY_FONT_FAMILY]),
          keepScreenOn = prefs[KEY_KEEP_SCREEN_ON] ?: false,
          readerMargin = ReaderMargin.fromStorageKey(prefs[KEY_READER_MARGIN]),
          voiceEqPreset = VoiceEqPreset.fromStorageKey(prefs[KEY_VOICE_EQ_PRESET]),
          ambienceMode = AmbienceMode.fromStorageKey(prefs[KEY_AMBIENCE_MODE]),
          ambienceVolume =
            (prefs[KEY_AMBIENCE_VOLUME] ?: ReaderPrefs.DEFAULT_AMBIENCE_VOLUME)
              .coerceIn(0f, ReaderPrefs.MAX_AMBIENCE_VOLUME),
          shakeToExtendSleep = prefs[KEY_SHAKE_TO_EXTEND_SLEEP] ?: false,
          listenLogByBook = parseListenLog(prefs[KEY_LISTEN_LOG]),
          dailyListeningSeconds = (prefs[KEY_DAILY_LISTENING_SECONDS] ?: 0).coerceAtLeast(0),
          streakDays = (prefs[KEY_STREAK_DAYS] ?: 0).coerceAtLeast(0),
          lastActiveEpochDay = (prefs[KEY_LAST_ACTIVE_EPOCH_DAY] ?: 0L).coerceAtLeast(0L),
          lastActiveDocumentId = prefs[KEY_LAST_ACTIVE_DOCUMENT_ID]?.takeIf { it > 0L },
          totalListeningSeconds = (prefs[KEY_TOTAL_LISTENING_SECONDS] ?: 0L).coerceAtLeast(0L),
          firstLaunchEpochDay = (prefs[KEY_FIRST_LAUNCH_EPOCH_DAY] ?: 0L).coerceAtLeast(0L),
          hasPromptedInAppReview = prefs[KEY_HAS_PROMPTED_IN_APP_REVIEW] ?: false,
          sessionTraceEnabled = prefs[KEY_SESSION_TRACE_ENABLED] ?: false,
          studioVoiceBannerDismissed = prefs[KEY_STUDIO_VOICE_BANNER_DISMISSED] ?: false,
          dailyGoalMinutes =
            (prefs[KEY_DAILY_GOAL_MINUTES] ?: ReaderPrefs.DEFAULT_DAILY_GOAL_MINUTES)
              .coerceIn(15, 60),
          dailyListeningHistory = parseDailyHistoryJson(prefs[KEY_DAILY_LISTENING_HISTORY]),
          bestStreakDays = (prefs[KEY_BEST_STREAK_DAYS] ?: 0).coerceAtLeast(0),
          totalWordsHeard = (prefs[KEY_TOTAL_WORDS_HEARD] ?: 0L).coerceAtLeast(0L),
          speedWeightedSeconds = (prefs[KEY_SPEED_WEIGHTED_SECONDS] ?: 0f).coerceAtLeast(0f),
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

  suspend fun setMixedVoiceMode(mode: MixedVoiceMode) {
    dataStore.edit { prefs -> prefs[KEY_MIXED_VOICE_MODE] = mode.storageKey }
  }

  suspend fun setActiveBlendKey(blendKey: String?) {
    val clean = blendKey?.trim()?.takeIf { it.isNotEmpty() }
    dataStore.edit { prefs ->
      if (clean == null) {
        prefs.remove(KEY_ACTIVE_BLEND_KEY)
      } else {
        prefs[KEY_ACTIVE_BLEND_KEY] = clean
      }
    }
  }

  suspend fun setFontFamily(fontFamily: ReaderFontFamily) {
    dataStore.edit { prefs -> prefs[KEY_FONT_FAMILY] = fontFamily.storageKey }
  }

  suspend fun setKeepScreenOn(enabled: Boolean) {
    dataStore.edit { prefs -> prefs[KEY_KEEP_SCREEN_ON] = enabled }
  }

  suspend fun setReaderMargin(margin: ReaderMargin) {
    dataStore.edit { prefs -> prefs[KEY_READER_MARGIN] = margin.storageKey }
  }

  suspend fun setVoiceEqPreset(preset: VoiceEqPreset) {
    dataStore.edit { prefs -> prefs[KEY_VOICE_EQ_PRESET] = preset.storageKey }
  }

  suspend fun setAmbienceMode(mode: AmbienceMode) {
    dataStore.edit { prefs -> prefs[KEY_AMBIENCE_MODE] = mode.storageKey }
  }

  suspend fun setAmbienceVolume(volume: Float) {
    dataStore.edit { prefs ->
      prefs[KEY_AMBIENCE_VOLUME] = volume.coerceIn(0f, ReaderPrefs.MAX_AMBIENCE_VOLUME)
    }
  }

  suspend fun setShakeToExtendSleep(enabled: Boolean) {
    dataStore.edit { prefs -> prefs[KEY_SHAKE_TO_EXTEND_SLEEP] = enabled }
  }

  suspend fun appendListenLog(
    bookKey: String,
    sentenceIndex: Int,
    snippet: String,
    reason: String,
    timestampMs: Long = System.currentTimeMillis(),
  ) {
    val safeBookKey = sanitizeLogToken(bookKey).ifEmpty { return }
    val cleanSnippet = sanitizeLogToken(snippet).take(MAX_LISTEN_LOG_SNIPPET_CHARS)
    val cleanReason = sanitizeLogToken(reason).ifEmpty { "PLAY" }.take(12)
    val entry =
      ListenLogEntry(
        timestampMs = timestampMs,
        sentenceIndex = sentenceIndex.coerceAtLeast(0),
        snippet = cleanSnippet,
        reason = cleanReason,
      )
    dataStore.edit { prefs ->
      val current = parseListenLog(prefs[KEY_LISTEN_LOG])
      val updated = appendAndCapListenLog(current, safeBookKey, entry)
      prefs[KEY_LISTEN_LOG] = encodeListenLog(updated)
    }
  }

  suspend fun clearListenLogForBook(bookKey: String) {
    val safeBookKey = sanitizeLogToken(bookKey).ifEmpty { return }
    dataStore.edit { prefs ->
      val current = parseListenLog(prefs[KEY_LISTEN_LOG])
      if (current.containsKey(safeBookKey)) {
        val updated = current.toMutableMap().apply { remove(safeBookKey) }
        prefs[KEY_LISTEN_LOG] = encodeListenLog(updated)
      }
    }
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

  suspend fun setStudioVoiceBannerDismissed(dismissed: Boolean) {
    dataStore.edit { prefs -> prefs[KEY_STUDIO_VOICE_BANNER_DISMISSED] = dismissed }
  }

  suspend fun setDailyGoalMinutes(minutes: Int) {
    val safeGoal = if (minutes in ALLOWED_DAILY_GOALS) minutes else minutes.coerceIn(15, 60)
    dataStore.edit { prefs -> prefs[KEY_DAILY_GOAL_MINUTES] = safeGoal }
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
    playbackSpeed: Float = 1.0f,
  ) {
    if (deltaSeconds <= 0) return
    val clampedSpeed = playbackSpeed.coerceIn(0.65f, 2.2f)
    val todayDate = LocalDate.ofEpochDay(todayEpochDay)
    val todayKey = formatDateKey(todayDate)
    val wordsDelta = (deltaSeconds.toFloat() * WORDS_PER_SECOND_AT_1X * clampedSpeed).roundToLong().coerceAtLeast(1L)

    dataStore.edit { prefs ->
      val lastDay = prefs[KEY_LAST_ACTIVE_EPOCH_DAY] ?: 0L
      val prevSeconds = (prefs[KEY_DAILY_LISTENING_SECONDS] ?: 0).coerceAtLeast(0)
      val prevStreak = (prefs[KEY_STREAK_DAYS] ?: 0).coerceAtLeast(0)
      val prevTotal = (prefs[KEY_TOTAL_LISTENING_SECONDS] ?: 0L).coerceAtLeast(0L)
      val prevBestStreak = (prefs[KEY_BEST_STREAK_DAYS] ?: 0).coerceAtLeast(0)
      val prevWords = (prefs[KEY_TOTAL_WORDS_HEARD] ?: 0L).coerceAtLeast(0L)
      val prevWeightedSpeed = (prefs[KEY_SPEED_WEIGHTED_SECONDS] ?: 0f).coerceAtLeast(0f)

      val (updatedSeconds, updatedStreak) =
        when {
          lastDay == todayEpochDay -> (prevSeconds + deltaSeconds) to prevStreak.coerceAtLeast(1)
          lastDay == todayEpochDay - 1L -> deltaSeconds to (prevStreak + 1)
          else -> deltaSeconds to 1
        }

      val historyMap = parseDailyHistoryJson(prefs[KEY_DAILY_LISTENING_HISTORY]).toMutableMap()
      val existingTodayHistory = historyMap[todayKey] ?: 0
      val mergedTodayHistory =
        if (lastDay == todayEpochDay && existingTodayHistory == 0 && prevSeconds > 0) {
          prevSeconds + deltaSeconds
        } else {
          existingTodayHistory + deltaSeconds
        }
      historyMap[todayKey] = mergedTodayHistory
      val prunedHistory = pruneHistoryToRollingWindow(historyMap, today = todayDate)
      val streakSummary =
        calculateStreaks(
          history = prunedHistory,
          today = todayDate,
          storedStreakDays = updatedStreak,
          storedLastActiveEpochDay = todayEpochDay,
          storedBestStreakDays = prevBestStreak,
        )

      prefs[KEY_DAILY_LISTENING_SECONDS] = updatedSeconds
      prefs[KEY_STREAK_DAYS] = updatedStreak
      prefs[KEY_LAST_ACTIVE_EPOCH_DAY] = todayEpochDay
      prefs[KEY_TOTAL_LISTENING_SECONDS] = prevTotal + deltaSeconds.toLong()
      prefs[KEY_DAILY_LISTENING_HISTORY] = encodeDailyHistoryJson(prunedHistory)
      prefs[KEY_BEST_STREAK_DAYS] = streakSummary.bestStreak
      prefs[KEY_TOTAL_WORDS_HEARD] = prevWords + wordsDelta
      prefs[KEY_SPEED_WEIGHTED_SECONDS] = prevWeightedSpeed + (deltaSeconds.toFloat() * clampedSpeed)
      if ((prefs[KEY_FIRST_LAUNCH_EPOCH_DAY] ?: 0L) <= 0L) {
        prefs[KEY_FIRST_LAUNCH_EPOCH_DAY] = todayEpochDay
      }
    }
  }

  companion object {
    const val MIN_REVIEW_LISTENING_SECONDS = 30L * 60L
    const val MAX_HISTORY_DAYS = 90
    const val WORDS_PER_SECOND_AT_1X = 2.5f
    const val MAX_LISTEN_LOG_PER_BOOK = 20
    const val MAX_LISTEN_LOG_SNIPPET_CHARS = 48
    const val MAX_LISTEN_LOG_BYTES = 3_800
    val ALLOWED_DAILY_GOALS = listOf(15, 30, 45, 60)
    private val historyPairRegex = Regex(""""(\d{4}-\d{2}-\d{2})"\s*:\s*(\d+)""")

    val KEY_SELECTED_THEME = stringPreferencesKey("selected_theme")
    val KEY_FONT_SCALE = floatPreferencesKey("font_scale")
    val KEY_LINE_SPACING = stringPreferencesKey("line_spacing")
    val KEY_SIMPLE_LARGE_MODE = booleanPreferencesKey("simple_large_mode")
    val KEY_DEFAULT_READING_STYLE = stringPreferencesKey("default_reading_style")
    val KEY_HINDI_VOICE_ENGINE = stringPreferencesKey("hindi_voice_engine")
    val KEY_MIXED_VOICE_MODE = stringPreferencesKey("mixed_voice_mode")
    val KEY_ACTIVE_BLEND_KEY = stringPreferencesKey("active_blend_key")
    val KEY_FONT_FAMILY = stringPreferencesKey("font_family")
    val KEY_KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
    val KEY_READER_MARGIN = stringPreferencesKey("reader_margin")
    val KEY_VOICE_EQ_PRESET = stringPreferencesKey("voice_eq_preset")
    val KEY_AMBIENCE_MODE = stringPreferencesKey("ambience_mode")
    val KEY_AMBIENCE_VOLUME = floatPreferencesKey("ambience_volume")
    val KEY_SHAKE_TO_EXTEND_SLEEP = booleanPreferencesKey("shake_to_extend_sleep")
    val KEY_LISTEN_LOG = stringPreferencesKey("listen_log")
    val KEY_DAILY_LISTENING_SECONDS = intPreferencesKey("daily_listening_seconds")
    val KEY_STREAK_DAYS = intPreferencesKey("streak_days")
    val KEY_LAST_ACTIVE_EPOCH_DAY = longPreferencesKey("last_active_epoch_day")
    val KEY_LAST_ACTIVE_DOCUMENT_ID = longPreferencesKey("last_active_document_id")
    val KEY_TOTAL_LISTENING_SECONDS = longPreferencesKey("total_listening_seconds")
    val KEY_FIRST_LAUNCH_EPOCH_DAY = longPreferencesKey("first_launch_epoch_day")
    val KEY_HAS_PROMPTED_IN_APP_REVIEW = booleanPreferencesKey("has_prompted_in_app_review")
    val KEY_SESSION_TRACE_ENABLED = booleanPreferencesKey("session_trace_enabled")
    val KEY_STUDIO_VOICE_BANNER_DISMISSED = booleanPreferencesKey("studio_voice_banner_dismissed")
    val KEY_DAILY_GOAL_MINUTES = intPreferencesKey("daily_goal_minutes")
    val KEY_DAILY_LISTENING_HISTORY = stringPreferencesKey("daily_listening_history")
    val KEY_BEST_STREAK_DAYS = intPreferencesKey("best_streak_days")
    val KEY_TOTAL_WORDS_HEARD = longPreferencesKey("total_words_heard")
    val KEY_SPEED_WEIGHTED_SECONDS = floatPreferencesKey("speed_weighted_seconds")

    fun sanitizeLogToken(raw: String): String =
      raw
        .replace('\n', ' ')
        .replace('\r', ' ')
        .replace('\t', ' ')
        .replace('|', '/')
        .replace(';', ',')
        .replace(Regex("""\s+"""), " ")
        .trim()

    fun parseListenLog(raw: String?): Map<String, List<ListenLogEntry>> {
      if (raw.isNullOrBlank()) return emptyMap()
      val result = LinkedHashMap<String, MutableList<ListenLogEntry>>()
      for (line in raw.split('\n')) {
        if (line.isBlank()) continue
        val parts = line.split('\t')
        if (parts.size < 5) continue
        val bookKey = parts[0].trim().ifEmpty { continue }
        val ts = parts[1].toLongOrNull() ?: continue
        val idx = parts[2].toIntOrNull()?.coerceAtLeast(0) ?: continue
        val reason = parts[3].trim().ifEmpty { "PLAY" }
        val snippet = parts.subList(4, parts.size).joinToString(" ").trim()
        result.getOrPut(bookKey) { mutableListOf() }
          .add(
            ListenLogEntry(
              timestampMs = ts,
              sentenceIndex = idx,
              snippet = snippet,
              reason = reason,
            ),
          )
      }
      return result.mapValues { (_, list) ->
        list.sortedByDescending { it.timestampMs }.take(MAX_LISTEN_LOG_PER_BOOK)
      }
    }

    fun encodeListenLog(logByBook: Map<String, List<ListenLogEntry>>): String {
      if (logByBook.isEmpty()) return ""
      val lines = ArrayList<String>()
      for ((rawBookKey, entries) in logByBook) {
        val bookKey = sanitizeLogToken(rawBookKey).ifEmpty { continue }
        for (entry in entries.sortedByDescending { it.timestampMs }.take(MAX_LISTEN_LOG_PER_BOOK)) {
          val reason = sanitizeLogToken(entry.reason).ifEmpty { "PLAY" }.take(12)
          val snippet = sanitizeLogToken(entry.snippet).take(MAX_LISTEN_LOG_SNIPPET_CHARS)
          lines.add("$bookKey\t${entry.timestampMs}\t${entry.sentenceIndex.coerceAtLeast(0)}\t$reason\t$snippet")
        }
      }
      return lines.joinToString("\n")
    }

    fun appendAndCapListenLog(
      current: Map<String, List<ListenLogEntry>>,
      bookKey: String,
      newEntry: ListenLogEntry,
      maxPerBook: Int = MAX_LISTEN_LOG_PER_BOOK,
      maxBytes: Int = MAX_LISTEN_LOG_BYTES,
    ): Map<String, List<ListenLogEntry>> {
      val safeKey = sanitizeLogToken(bookKey).ifEmpty { return current }
      val safeMaxPerBook = maxPerBook.coerceAtLeast(1)
      val safeMaxBytes = maxBytes.coerceAtLeast(128)
      val mutable = LinkedHashMap<String, MutableList<ListenLogEntry>>()
      current.forEach { (k, list) ->
        val cleanKey = sanitizeLogToken(k)
        if (cleanKey.isNotEmpty() && list.isNotEmpty()) {
          mutable[cleanKey] = list.toMutableList()
        }
      }
      val bookList = mutable.getOrPut(safeKey) { mutableListOf() }
      val cleanEntry =
        newEntry.copy(
          sentenceIndex = newEntry.sentenceIndex.coerceAtLeast(0),
          reason = sanitizeLogToken(newEntry.reason).ifEmpty { "PLAY" }.take(12),
          snippet = sanitizeLogToken(newEntry.snippet).take(MAX_LISTEN_LOG_SNIPPET_CHARS),
        )
      // Avoid duplicating identical consecutive events within 1 second on the same sentence.
      val head = bookList.firstOrNull()
      if (
        head != null &&
        head.sentenceIndex == cleanEntry.sentenceIndex &&
        head.reason == cleanEntry.reason &&
        kotlin.math.abs(cleanEntry.timestampMs - head.timestampMs) < 1_000L
      ) {
        return current
      }
      bookList.add(0, cleanEntry)
      bookList.sortByDescending { it.timestampMs }
      if (bookList.size > safeMaxPerBook) {
        mutable[safeKey] = bookList.take(safeMaxPerBook).toMutableList()
      }

      // Enforce strict UTF-8 byte cap (< 4 KB) by dropping the globally oldest entry until within budget.
      while (encodeListenLog(mutable).toByteArray(Charsets.UTF_8).size > safeMaxBytes) {
        var oldestKey: String? = null
        var oldestIdx = -1
        var oldestTs = Long.MAX_VALUE
        for ((k, list) in mutable) {
          for (i in list.indices) {
            val ts = list[i].timestampMs
            if (ts < oldestTs) {
              oldestTs = ts
              oldestKey = k
              oldestIdx = i
            }
          }
        }
        if (oldestKey == null || oldestIdx < 0) break
        val targetList = mutable[oldestKey] ?: break
        targetList.removeAt(oldestIdx)
        if (targetList.isEmpty()) {
          mutable.remove(oldestKey)
        }
      }
      return mutable
    }


    fun formatDateKey(date: LocalDate): String =
      String.format(Locale.ROOT, "%04d-%02d-%02d", date.year, date.monthValue, date.dayOfMonth)

    fun parseDateKey(raw: String): LocalDate? =
      runCatching { LocalDate.parse(raw) }.getOrNull()

    fun parseDailyHistoryJson(raw: String?): Map<String, Int> {
      if (raw.isNullOrBlank()) return emptyMap()
      val parsed = LinkedHashMap<String, Int>()
      for (match in historyPairRegex.findAll(raw)) {
        val date = parseDateKey(match.groupValues[1]) ?: continue
        val seconds = match.groupValues[2].toIntOrNull() ?: continue
        if (seconds > 0) {
          val canonicalKey = formatDateKey(date)
          parsed[canonicalKey] = (parsed[canonicalKey] ?: 0) + seconds
        }
      }
      return parsed
    }

    fun encodeDailyHistoryJson(history: Map<String, Int>): String {
      if (history.isEmpty()) return "{}"
      val entries =
        history.entries
          .mapNotNull { (key, seconds) ->
            val date = parseDateKey(key) ?: return@mapNotNull null
            if (seconds <= 0) return@mapNotNull null
            formatDateKey(date) to seconds
          }
          .sortedBy { it.first }
      if (entries.isEmpty()) return "{}"
      return buildString(entries.size * 20 + 2) {
        append('{')
        entries.forEachIndexed { index, (key, seconds) ->
          if (index > 0) append(',')
          append('"').append(key).append('"').append(':').append(seconds)
        }
        append('}')
      }
    }

    fun pruneHistoryToRollingWindow(
      history: Map<String, Int>,
      today: LocalDate = LocalDate.now(),
      maxDays: Int = MAX_HISTORY_DAYS,
    ): Map<String, Int> {
      if (history.isEmpty()) return emptyMap()
      val safeMaxDays = maxDays.coerceAtLeast(1)
      val cutoffDate = today.minusDays((safeMaxDays - 1).toLong())
      val result = LinkedHashMap<String, Int>()
      for ((key, seconds) in history) {
        if (seconds <= 0) continue
        val date = parseDateKey(key) ?: continue
        if (!date.isBefore(cutoffDate) && !date.isAfter(today)) {
          val canonical = formatDateKey(date)
          result[canonical] = (result[canonical] ?: 0) + seconds
        }
      }
      return result
    }

    fun calculateStreaks(
      history: Map<String, Int>,
      today: LocalDate = LocalDate.now(),
      storedStreakDays: Int = 0,
      storedLastActiveEpochDay: Long = 0L,
      storedBestStreakDays: Int = 0,
    ): StreakSummary {
      val activeDates =
        history.entries
          .mapNotNull { (key, seconds) ->
            if (seconds <= 0) return@mapNotNull null
            val date = parseDateKey(key) ?: return@mapNotNull null
            date.takeIf { !it.isAfter(today) }
          }
          .toSortedSet()

      var cursor: LocalDate? =
        when {
          activeDates.contains(today) -> today
          activeDates.contains(today.minusDays(1L)) -> today.minusDays(1L)
          else -> null
        }
      var currentFromHistory = 0
      while (cursor != null && activeDates.contains(cursor)) {
        currentFromHistory++
        cursor = cursor.minusDays(1L)
      }

      var bestFromHistory = 0
      var running = 0
      var prevDate: LocalDate? = null
      for (date in activeDates) {
        running = if (prevDate != null && date == prevDate.plusDays(1L)) running + 1 else 1
        if (running > bestFromHistory) {
          bestFromHistory = running
        }
        prevDate = date
      }

      val todayEpoch = today.toEpochDay()
      val legacyCurrent =
        if (storedLastActiveEpochDay == todayEpoch || storedLastActiveEpochDay == todayEpoch - 1L) {
          storedStreakDays.coerceAtLeast(0)
        } else {
          0
        }
      val currentStreak = maxOf(currentFromHistory, legacyCurrent)
      val bestStreak = maxOf(bestFromHistory, storedBestStreakDays.coerceAtLeast(0), currentStreak)
      return StreakSummary(currentStreak = currentStreak, bestStreak = bestStreak)
    }

    fun computeGoalProgressFraction(todaySeconds: Int, goalMinutes: Int): Float {
      if (todaySeconds <= 0 || goalMinutes <= 0) return 0f
      return (todaySeconds.toFloat() / (goalMinutes.toFloat() * 60f)).coerceIn(0f, 1f)
    }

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
