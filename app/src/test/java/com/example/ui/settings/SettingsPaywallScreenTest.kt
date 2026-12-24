package com.example.ui.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.SessionTraceLogger
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.FolioVoiceTheme
import com.example.ui.theme.ThemeState
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsPaywallScreenTest {

  @get:Rule val composeRule = createComposeRule()

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    SessionTraceLogger.resetForTests()
    SessionTraceLogger.getLogFile(context)?.delete()
  }

  @After
  fun tearDown() {
    SessionTraceLogger.resetForTests()
    SessionTraceLogger.getLogFile(context)?.delete()
  }

  @Test
  fun settingsScreenShowsTestLogCardImmediatelyNearTopAndOffByDefault() {
    val themeState = ThemeState(initialMode = AppThemeMode.OBSIDIAN)
    composeRule.setContent {
      FolioVoiceTheme(themeState = themeState) {
        SettingsPaywallScreen(onNavigateBack = {})
      }
    }

    composeRule.onNodeWithTag("settings_diagnostics_card").assertIsDisplayed()
    composeRule.onNodeWithText("Test Log (Local Only)").assertIsDisplayed()
    composeRule.onNodeWithText("Local testing only", substring = true).assertIsDisplayed()
    composeRule.onNodeWithText("Record Test Log").assertIsDisplayed()
    composeRule.onNodeWithTag("settings_trace_log_switch").assertIsOff()
    composeRule.onNodeWithTag("settings_trace_log_size").assertTextContains("OFF")
    composeRule.onNodeWithTag("settings_export_log_button").assertIsNotEnabled()
    composeRule.onNodeWithTag("settings_clear_log_button").assertIsNotEnabled()
  }

  @Test
  fun diagnosticsCardStateTransitionsRecordingSavedExportAndClear() {
    var enabled by mutableStateOf(false)
    var sizeBytes by mutableLongStateOf(0L)
    var exportClicks = 0

    composeRule.setContent {
      FolioVoiceTheme {
        DiagnosticsLogCard(
          enabled = enabled,
          logSizeBytes = sizeBytes,
          onToggle = { next ->
            enabled = next
            SessionTraceLogger.setEnabled(next, context)
            SessionTraceLogger.flush()
            sizeBytes = SessionTraceLogger.getLogSizeBytes(context)
          },
          onExport = { exportClicks++ },
          onClear = {
            SessionTraceLogger.clear(context)
            SessionTraceLogger.flush()
            sizeBytes = SessionTraceLogger.getLogSizeBytes(context)
          },
        )
      }
    }

    composeRule.onNodeWithTag("settings_trace_log_switch").assertIsOff()
    composeRule.onNodeWithTag("settings_trace_log_size").assertTextContains("OFF")
    composeRule.onNodeWithTag("settings_export_log_button").assertIsNotEnabled()

    // Turn ON -> writes fresh header, shows "Recording...", enables Export & Clear.
    composeRule.onNodeWithTag("settings_trace_log_switch").performClick()
    composeRule.onNodeWithTag("settings_trace_log_switch").assertIsOn()
    composeRule.onNodeWithTag("settings_trace_log_size").assertTextContains("Recording…", substring = true)
    composeRule.onNodeWithTag("settings_export_log_button").assertIsEnabled()
    composeRule.onNodeWithTag("settings_clear_log_button").assertIsEnabled()
    assertTrue(sizeBytes > 0L)

    // Export button invokes callback.
    composeRule.onNodeWithTag("settings_export_log_button").performClick()
    assertTrue(exportClicks == 1)

    // Turn OFF -> keeps saved data, switches label to "Saved: ...", Export remains enabled.
    composeRule.onNodeWithTag("settings_trace_log_switch").performClick()
    composeRule.onNodeWithTag("settings_trace_log_switch").assertIsOff()
    composeRule.onNodeWithTag("settings_trace_log_size").assertTextContains("Saved:", substring = true)
    composeRule.onNodeWithTag("settings_export_log_button").assertIsEnabled()
    composeRule.onNodeWithTag("settings_clear_log_button").assertIsEnabled()

    // Clear when stopped -> removes file, returns to "OFF", disables Export & Clear.
    composeRule.onNodeWithTag("settings_clear_log_button").performClick()
    assertFalse(SessionTraceLogger.getLogFile(context)?.exists() == true)
    composeRule.onNodeWithTag("settings_trace_log_size").assertTextContains("OFF")
    composeRule.onNodeWithTag("settings_export_log_button").assertIsNotEnabled()
    composeRule.onNodeWithTag("settings_clear_log_button").assertIsNotEnabled()
  }
}
