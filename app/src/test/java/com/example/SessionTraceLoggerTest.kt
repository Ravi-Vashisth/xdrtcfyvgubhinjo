package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.ZoneOffset
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionTraceLoggerTest {

  private lateinit var app: Application
  private lateinit var logFile: File
  private lateinit var previousLocale: Locale

  @Before
  fun setUp() {
    previousLocale = Locale.getDefault()
    app = ApplicationProvider.getApplicationContext()
    logFile = File(app.cacheDir, "test_session_log_unit_${System.nanoTime()}.txt")
    SessionTraceLogger.resetForTests()
    SessionTraceLogger.setTestLogFile(logFile)
  }

  @After
  fun tearDown() {
    SessionTraceLogger.resetForTests()
    runCatching { logFile.delete() }
    Locale.setDefault(previousLocale)
  }

  @Test
  fun disabledByDefaultAndNoOpWhenDisabled() {
    assertFalse(SessionTraceLogger.isEnabled)
    SessionTraceLogger.ui("tap_play", "idx" to 0)
    SessionTraceLogger.importEvent("queued", "type" to "PDF", "count" to 2)
    SessionTraceLogger.ocr(
      source = "CAMERA",
      inputWidth = 4000,
      inputHeight = 3000,
      scaledWidth = 2000,
      scaledHeight = 1500,
      rotationDegrees = 90,
      recognizer = "Devanagari",
      blockCount = 2,
      lineCount = 6,
      columnMode = "1-col",
      elapsedMs = 420L,
      textPreview = "नमस्ते दुनिया",
    )
    SessionTraceLogger.tts(
      chunkIndex = 0,
      voiceId = "sid:0",
      style = "AUTO",
      speed = 1.0f,
      lang = "en",
      rawText = "50% off",
      normalizedText = "fifty percent off",
      droppedChars = "",
      tokenCount = 12,
      threads = 2,
      synthMs = 150L,
      audioMs = 1000L,
      rtf = 0.15f,
      cacheStatus = "miss",
    )
    SessionTraceLogger.play("is_playing", "playing" to true)
    SessionTraceLogger.error("Import", IllegalStateException("boom"))
    SessionTraceLogger.flush()

    assertFalse(logFile.exists())
    assertEquals(0L, SessionTraceLogger.getLogSizeBytes(app))
  }

  @Test
  fun enabledWritesHeaderAndTimestampedSingleLineEntries() {
    SessionTraceLogger.setEnabled(true, app, voicePackSummary = "ready(speakers=53)")
    SessionTraceLogger.ui("tap_play", "idx" to 3)
    SessionTraceLogger.tts(
      chunkIndex = 3,
      voiceId = "sid:31",
      style = "NARRATOR",
      speed = 1.25f,
      lang = "hi",
      rawText = "₹500\nकिताब",
      normalizedText = "पाँच सौ रुपये किताब",
      droppedChars = "",
      tokenCount = 24,
      threads = 2,
      synthMs = 310L,
      audioMs = 1200L,
      rtf = 0.26f,
      cacheStatus = "miss",
    )
    SessionTraceLogger.ocr(
      source = "CAMERA",
      inputWidth = 3072,
      inputHeight = 4080,
      scaledWidth = 1654,
      scaledHeight = 2200,
      rotationDegrees = 0,
      recognizer = "Devanagari+Latin",
      blockCount = 3,
      lineCount = 12,
      columnMode = "1-col",
      elapsedMs = 240L,
      textPreview = "The Lion and the Mouse",
      blockBoxes = "180,420,250,1380|560,105,620,1600",
    )
    SessionTraceLogger.setEnabled(false, app)
    SessionTraceLogger.flush()

    assertTrue(logFile.isFile)
    val content = logFile.readText(Charsets.UTF_8)
    assertTrue(content.contains("=== Folio Voice Test Session Log ==="))
    assertTrue(content.contains("voicePack=ready(speakers=53)"))
    assertTrue(content.contains(" [UI] tap_play idx=3"))
    assertTrue(content.contains(" [TTS] synth chunk=3 voice=sid:31"))
    assertTrue(content.contains("raw=\"₹500 किताब\""))
    assertTrue(content.contains(" [OCR] ocr_result source=CAMERA in=3072x4080 scaled=1654x2200 rot=0"))
    assertTrue(content.contains("boxes=180,420,250,1380|560,105,620,1600"))
    assertTrue(content.contains(" [UI] trace_session_stopped"))
    assertFalse(SessionTraceLogger.isEnabled)
  }

  @Test
  fun formattingUsesLocaleRootUnderTurkishAndArabicLocales() {
    val lineRegex = Regex("""^\d{2}:\d{2}:\d{2}\.\d{3} \[TTS\] synth speed=1\.25 rtf=0\.33$""")
    for (locale in listOf(Locale.forLanguageTag("tr-TR"), Locale.forLanguageTag("ar-EG"))) {
      Locale.setDefault(locale)
      val formatted =
        SessionTraceLogger.formatLogLine(
          timeMillis = 1_700_000_000_123L,
          tag = "TTS",
          event = "synth",
          "speed" to String.format(Locale.ROOT, "%.2f", 1.25f),
          "rtf" to String.format(Locale.ROOT, "%.2f", 0.33f),
          zoneId = ZoneOffset.UTC,
        )
      assertTrue("Unexpected line under $locale: $formatted", lineRegex.matches(formatted))
      assertEquals("1.5 MB", SessionTraceLogger.formatSize((1.5 * 1024 * 1024).toLong()))
    }
  }

  @Test
  fun enforcesMaxLogBytesWithRotationMarker() {
    val cap = 2_048
    val chunk = "12:00:00.000 [TTS] synth raw=\"0123456789abcdef0123456789abcdef\"\n"
    repeat(80) {
      SessionTraceLogger.writeBytesLocked(logFile, chunk, maxBytes = cap)
      assertTrue(
        "File exceeded cap: ${logFile.length()} > $cap",
        logFile.length() <= cap.toLong(),
      )
    }
    val text = logFile.readText(Charsets.UTF_8)
    assertTrue("Expected rotation marker", text.contains("[LOG_ROTATED]"))
  }

  @Test
  fun clearDeletesLogFileAndResetsSize() {
    SessionTraceLogger.setEnabled(true, app, voicePackSummary = "not_installed")
    SessionTraceLogger.ui("tap_settings")
    SessionTraceLogger.flush()
    assertTrue(SessionTraceLogger.getLogSizeBytes(app) > 0L)

    SessionTraceLogger.setEnabled(false, app)
    SessionTraceLogger.clear(app)
    SessionTraceLogger.flush()
    assertEquals(0L, SessionTraceLogger.getLogSizeBytes(app))
    assertFalse(logFile.exists())
  }

  @Test
  fun releaseBuildRefusesEnableAndWritesNoFile() {
    SessionTraceLogger.setEnabled(true, app, isDebugBuild = false)
    SessionTraceLogger.ui("tap_play", "idx" to 1)
    SessionTraceLogger.flush()

    assertFalse(SessionTraceLogger.isEnabled)
    assertFalse(logFile.exists())
    assertEquals(0L, SessionTraceLogger.getLogSizeBytes(app))
  }
}
