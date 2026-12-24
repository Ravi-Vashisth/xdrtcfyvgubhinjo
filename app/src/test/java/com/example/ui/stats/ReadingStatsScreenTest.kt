package com.example.ui.stats

import com.example.data.DocumentFileType
import com.example.data.DocumentSummary
import com.example.data.ReaderPreferences
import com.example.data.ReaderPrefs
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.FolioVoiceTheme
import com.example.ui.theme.ThemeState
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReadingStatsScreenTest {

  @get:Rule val composeRule = createComposeRule()

  @Test
  fun emptyStatsRendersCalmEmptyStatesAndGoalChipCallback() {
    var selectedGoal = 0
    val themeState = ThemeState(initialMode = AppThemeMode.OBSIDIAN)

    composeRule.setContent {
      FolioVoiceTheme(themeState = themeState) {
        ReadingStatsScreen(
          persistedPrefs = ReaderPrefs(),
          documents = emptyList(),
          onUpdateDailyGoalMinutes = { selectedGoal = it },
          onOpenDocument = {},
          onNavigateBack = {},
        )
      }
    }

    composeRule.onNodeWithText("Reading Stats").assertIsDisplayed()
    composeRule.onNodeWithText("100% offline • Zero tracking").assertIsDisplayed()
    composeRule.onNodeWithTag("stats_today_goal_text").assertIsDisplayed()

    composeRule.onNodeWithTag("goal_chip_45").performClick()
    assertEquals(45, selectedGoal)

    composeRule.onNodeWithTag("reading_stats_list").performScrollToNode(hasTestTag("stats_weekly_chart_card"))
    composeRule.onNodeWithTag("stats_chart_empty_message").assertIsDisplayed()

    composeRule.onNodeWithTag("reading_stats_list").performScrollToNode(hasTestTag("stats_most_listened_empty"))
    composeRule.onNodeWithTag("stats_most_listened_empty").assertIsDisplayed()
  }

  @Test
  fun populatedStatsRendersChartAndMostListenedBookInLightAndSimpleModes() {
    val todayKey = ReaderPreferences.formatDateKey(LocalDate.now())
    val docs =
      listOf(
        DocumentSummary(
          id = 7L,
          title = "Designing Calm Readers",
          sourceUri = "file:///calm.epub",
          fileType = DocumentFileType.EPUB,
          totalSentences = 100,
          wordCount = 9_000,
          lastReadIndex = 60,
        ),
      )
    var openedDocId: Long? = null
    val themeState = ThemeState(initialMode = AppThemeMode.WARM_PARCHMENT, initialSimpleMode = true)

    composeRule.setContent {
      FolioVoiceTheme(themeState = themeState, highContrast = true) {
        ReadingStatsScreen(
          persistedPrefs =
            ReaderPrefs(
              selectedTheme = AppThemeMode.WARM_PARCHMENT,
              simpleLargeMode = true,
              dailyGoalMinutes = 30,
              dailyListeningHistory = mapOf(todayKey to 18 * 60),
              totalListeningSeconds = 18 * 60L,
              streakDays = 3,
              bestStreakDays = 5,
              lastActiveEpochDay = LocalDate.now().toEpochDay(),
              totalWordsHeard = 2_700L,
              speedWeightedSeconds = 18 * 60 * 1.2f,
            ),
          documents = docs,
          onUpdateDailyGoalMinutes = {},
          onOpenDocument = { openedDocId = it.id },
          onNavigateBack = {},
        )
      }
    }

    composeRule.onNodeWithTag("reading_stats_list").performScrollToNode(hasTestTag("stats_weekly_chart_card"))
    composeRule.onNodeWithTag("stats_weekly_chart_canvas").assertIsDisplayed()
    composeRule.onNodeWithTag("reading_stats_list").performScrollToNode(hasTestTag("stats_most_listened_7"))
    composeRule.onNodeWithText("Designing Calm Readers").assertIsDisplayed()
    composeRule.onNodeWithTag("stats_most_listened_7").performClick()
    assertEquals(7L, openedDocId)
  }
}
