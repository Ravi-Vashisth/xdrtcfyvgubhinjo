package com.example.ui.stats

import com.example.data.DocumentFileType
import com.example.data.DocumentSummary
import com.example.data.ReaderPreferences
import com.example.data.ReaderPrefs
import java.time.LocalDate
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ReadingStatsTest {

  private lateinit var originalLocale: Locale

  @Before
  fun saveLocale() {
    originalLocale = Locale.getDefault()
  }

  @After
  fun restoreLocale() {
    Locale.setDefault(originalLocale)
  }

  @Test
  fun `calculateStreaks handles empty today-only yesterday-preserved broken and multi-run histories`() {
    val today = LocalDate.of(2026, 12, 24)

    val empty = ReaderPreferences.calculateStreaks(emptyMap(), today = today)
    assertEquals(0, empty.currentStreak)
    assertEquals(0, empty.bestStreak)

    val todayOnly =
      ReaderPreferences.calculateStreaks(
        mapOf("2026-12-24" to 180),
        today = today,
      )
    assertEquals(1, todayOnly.currentStreak)
    assertEquals(1, todayOnly.bestStreak)

    // Active yesterday + 3 prior days stays alive today even with 0s today.
    val aliveFromYesterday =
      ReaderPreferences.calculateStreaks(
        mapOf(
          "2026-12-20" to 300,
          "2026-12-21" to 400,
          "2026-12-22" to 250,
          "2026-12-23" to 120,
        ),
        today = today,
      )
    assertEquals(4, aliveFromYesterday.currentStreak)
    assertEquals(4, aliveFromYesterday.bestStreak)

    // Missed yesterday breaks current streak, while preserving historical best run.
    val multiRun =
      ReaderPreferences.calculateStreaks(
        mapOf(
          "2026-12-01" to 600,
          "2026-12-02" to 600,
          "2026-12-03" to 600,
          "2026-12-04" to 600,
          "2026-12-05" to 600,
          "2026-12-21" to 120,
          "2026-12-22" to 120,
          "2026-12-23" to 0, // zero seconds must not count
        ),
        today = today,
      )
    assertEquals(0, multiRun.currentStreak)
    assertEquals(5, multiRun.bestStreak)
  }

  @Test
  fun `computeGoalProgressFraction clamps cleanly and handles boundary values`() {
    assertEquals(0f, ReaderPreferences.computeGoalProgressFraction(todaySeconds = 0, goalMinutes = 30), 0.0001f)
    assertEquals(0f, ReaderPreferences.computeGoalProgressFraction(todaySeconds = 600, goalMinutes = 0), 0.0001f)
    assertEquals(0f, ReaderPreferences.computeGoalProgressFraction(todaySeconds = -10, goalMinutes = 30), 0.0001f)

    // 18 / 30 min = 60%
    assertEquals(0.6f, ReaderPreferences.computeGoalProgressFraction(todaySeconds = 18 * 60, goalMinutes = 30), 0.0001f)

    // Exceeding daily goal clamps ring progress at 1.0f while summary records >100% and reached flag.
    assertEquals(1.0f, ReaderPreferences.computeGoalProgressFraction(todaySeconds = 45 * 60, goalMinutes = 30), 0.0001f)

    val today = LocalDate.of(2026, 12, 24)
    val summary =
      ReadingStatsCalculator.buildSummary(
        prefs =
          ReaderPrefs(
            dailyGoalMinutes = 30,
            dailyListeningHistory = mapOf("2026-12-24" to 45 * 60),
          ),
        documents = emptyList(),
        today = today,
      )
    assertEquals(1.0f, summary.goalProgressFraction, 0.0001f)
    assertEquals(150, summary.goalPercent)
    assertTrue(summary.isGoalReached)
  }

  @Test
  fun `pruneHistoryToRollingWindow keeps 90 inclusive days drops stale entries and preserves Locale ROOT JSON size under 5KB`() {
    val today = LocalDate.of(2026, 12, 24)
    val boundaryKept = today.minusDays(89)
    val staleDay = today.minusDays(90)
    val veryOldDay = today.minusDays(150)
    val futureDay = today.plusDays(1)

    val raw = linkedMapOf<String, Int>()
    for (offset in 0 until 95) {
      raw[ReaderPreferences.formatDateKey(today.minusDays(offset.toLong()))] = 1_800
    }
    raw[ReaderPreferences.formatDateKey(veryOldDay)] = 900
    raw[ReaderPreferences.formatDateKey(futureDay)] = 500
    raw["not-a-date"] = 400
    raw[ReaderPreferences.formatDateKey(today)] = 1_200

    val pruned = ReaderPreferences.pruneHistoryToRollingWindow(raw, today = today)
    assertEquals(90, pruned.size)
    assertTrue(pruned.containsKey(ReaderPreferences.formatDateKey(boundaryKept)))
    assertTrue(pruned.containsKey(ReaderPreferences.formatDateKey(today)))
    assertFalse(pruned.containsKey(ReaderPreferences.formatDateKey(staleDay)))
    assertFalse(pruned.containsKey(ReaderPreferences.formatDateKey(veryOldDay)))
    assertFalse(pruned.containsKey(ReaderPreferences.formatDateKey(futureDay)))
    assertFalse(pruned.containsKey("not-a-date"))

    // Verify JSON roundtrip and size under Arabic/Turkish locales.
    Locale.setDefault(Locale.forLanguageTag("ar-EG"))
    val encoded = ReaderPreferences.encodeDailyHistoryJson(pruned)
    assertTrue("Encoded JSON (${encoded.toByteArray().size} B) must stay < 5 KB", encoded.toByteArray().size < 5_120)
    assertFalse(encoded.any { it in '\u0660'..'\u0669' })

    Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    val decoded = ReaderPreferences.parseDailyHistoryJson(encoded)
    assertEquals(pruned, decoded)
  }

  @Test
  fun `empty state summary is safe with zero values and zero-sentence documents`() {
    val today = LocalDate.of(2026, 12, 24)
    val emptyDoc =
      DocumentSummary(
        id = 1L,
        title = "Empty Doc",
        sourceUri = "file:///empty.pdf",
        fileType = DocumentFileType.PDF,
        totalSentences = 0,
        wordCount = 0,
        lastReadIndex = 5,
      )

    val summary =
      ReadingStatsCalculator.buildSummary(
        prefs = ReaderPrefs(),
        documents = listOf(emptyDoc),
        today = today,
      )

    assertEquals(0, summary.todaySeconds)
    assertEquals(0, summary.todayMinutes)
    assertEquals(30, summary.dailyGoalMinutes)
    assertEquals(0f, summary.goalProgressFraction, 0.0001f)
    assertEquals(0, summary.goalPercent)
    assertFalse(summary.isGoalReached)
    assertEquals(0, summary.currentStreakDays)
    assertEquals(0, summary.bestStreakDays)
    assertEquals(7, summary.last7Days.size)
    assertEquals(0, summary.weeklyTotalSeconds)
    assertTrue(summary.last7Days.all { it.seconds == 0 })
    assertTrue(summary.last7Days.last().isToday)
    assertEquals(0L, summary.totalListeningSeconds)
    assertEquals(0, summary.completedBooksCount)
    assertEquals(0L, summary.wordsHeard)
    assertEquals(1.0f, summary.averageSpeed, 0.0001f)
    assertTrue(summary.mostListenedBooks.isEmpty())

    assertEquals("0m", ReadingStatsCalculator.formatTotalDuration(0L))
    assertEquals("0", ReadingStatsCalculator.formatWordsCount(0L))
    assertEquals("1.0x", ReadingStatsCalculator.formatSpeed(1.0f))
  }

  @Test
  fun `summary computes completed books at 95 percent threshold top 3 most listened and stat formatting`() {
    val today = LocalDate.of(2026, 12, 24)
    val docs =
      listOf(
        DocumentSummary(
          id = 1L,
          title = "Not Started",
          sourceUri = "file:///1.pdf",
          fileType = DocumentFileType.PDF,
          totalSentences = 100,
          wordCount = 30_000,
          lastReadIndex = 0,
        ),
        DocumentSummary(
          id = 2L,
          title = "Almost Done 94%",
          sourceUri = "file:///2.epub",
          fileType = DocumentFileType.EPUB,
          totalSentences = 100,
          wordCount = 3_000,
          lastReadIndex = 94,
        ),
        DocumentSummary(
          id = 3L,
          title = "Finished 95%",
          sourceUri = "file:///3.pdf",
          fileType = DocumentFileType.PDF,
          totalSentences = 100,
          wordCount = 15_000,
          lastReadIndex = 95,
        ),
        DocumentSummary(
          id = 4L,
          title = "Midway Epic",
          sourceUri = "file:///4.epub",
          fileType = DocumentFileType.EPUB,
          totalSentences = 200,
          wordCount = 60_000,
          lastReadIndex = 100, // 50% of 400 min = 200 min listened (highest!)
        ),
        DocumentSummary(
          id = 5L,
          title = "Finished Short Note",
          sourceUri = "note://5",
          fileType = DocumentFileType.NOTE,
          totalSentences = 20,
          wordCount = 600,
          lastReadIndex = 20,
        ),
      )

    val summary =
      ReadingStatsCalculator.buildSummary(
        prefs =
          ReaderPrefs(
            totalListeningSeconds = 4 * 3600L + 12 * 60L,
            totalWordsHeard = 12_400L,
            speedWeightedSeconds = (4 * 3600L + 12 * 60L) * 1.1f,
            dailyListeningHistory = mapOf("2026-12-24" to 1080),
          ),
        documents = docs,
        today = today,
      )

    assertEquals(2, summary.completedBooksCount)
    assertEquals(listOf(4L, 3L, 2L), summary.mostListenedBooks.map { it.document.id })
    assertEquals("4h 12m", ReadingStatsCalculator.formatTotalDuration(summary.totalListeningSeconds))
    assertEquals("12.4k", ReadingStatsCalculator.formatWordsCount(summary.wordsHeard))
    assertEquals("1.1x", ReadingStatsCalculator.formatSpeed(summary.averageSpeed))
  }

  @Test
  fun `estimateTotalAndRemainingMinutes reflects per-book playbackSpeed and clamps bounds`() {
    val baseDoc =
      DocumentSummary(
        id = 10L,
        title = "Speed Test Book",
        sourceUri = "file:///speed.pdf",
        fileType = DocumentFileType.PDF,
        totalSentences = 100,
        wordCount = 15_000, // 100 min at 150 WPM (1.0x)
        lastReadIndex = 50, // 50% remaining = 50 min at 1.0x
        playbackSpeed = 1.0f,
      )
    assertEquals(100, ReadingStatsCalculator.estimateTotalMinutes(baseDoc))
    assertEquals(50, ReadingStatsCalculator.estimateRemainingMinutes(baseDoc))

    val fastDoc = baseDoc.copy(playbackSpeed = 2.0f)
    assertEquals(50, ReadingStatsCalculator.estimateTotalMinutes(fastDoc))
    assertEquals(25, ReadingStatsCalculator.estimateRemainingMinutes(fastDoc))

    val slowDoc = baseDoc.copy(playbackSpeed = 0.65f)
    assertEquals(154, ReadingStatsCalculator.estimateTotalMinutes(slowDoc))
    assertEquals(77, ReadingStatsCalculator.estimateRemainingMinutes(slowDoc))

    // Out-of-range speeds clamp cleanly to PlaybackForegroundService.MIN_SPEED..MAX_SPEED
    val absurdlyFast = baseDoc.copy(playbackSpeed = 9.0f)
    val maxClampedDoc = baseDoc.copy(playbackSpeed = com.example.engine.audio.PlaybackForegroundService.MAX_SPEED)
    assertEquals(
      ReadingStatsCalculator.estimateRemainingMinutes(maxClampedDoc),
      ReadingStatsCalculator.estimateRemainingMinutes(absurdlyFast),
    )

    val absurdlySlow = baseDoc.copy(playbackSpeed = 0.0f)
    val minClampedDoc = baseDoc.copy(playbackSpeed = com.example.engine.audio.PlaybackForegroundService.MIN_SPEED)
    assertEquals(
      ReadingStatsCalculator.estimateRemainingMinutes(minClampedDoc),
      ReadingStatsCalculator.estimateRemainingMinutes(absurdlySlow),
    )
  }
}
