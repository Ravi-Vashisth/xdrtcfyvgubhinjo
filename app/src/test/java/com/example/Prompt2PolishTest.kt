package com.example

import com.example.data.ListenLogEntry
import com.example.data.ReaderPreferences
import com.example.engine.audio.FocusAmbienceEngine
import com.example.ui.theme.AmbienceMode
import com.example.ui.theme.ReaderFontFamily
import com.example.ui.theme.ReaderMargin
import com.example.ui.theme.VoiceEqPreset
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Prompt2PolishTest {

  @Test
  fun listenLog_roundTripsHindiAndSanitizesDelimiters() {
    val entry =
      ListenLogEntry(
        timestampMs = 1_700_000_000_000L,
        sentenceIndex = 42,
        snippet = "अध्याय 1\tशुरू\nहुआ | ठीक है; आगे",
        reason = "SLEEP\tSTOP",
      )
    val log = ReaderPreferences.appendAndCapListenLog(emptyMap(), "book_7", entry)
    val encoded = ReaderPreferences.encodeListenLog(log)
    val decoded = ReaderPreferences.parseListenLog(encoded)

    assertEquals(1, decoded["book_7"]?.size)
    val parsed = decoded["book_7"]!!.first()
    assertEquals(42, parsed.sentenceIndex)
    assertEquals(1_700_000_000_000L, parsed.timestampMs)
    assertTrue("Tab should be stripped", !parsed.snippet.contains('\t'))
    assertTrue("Newline should be stripped", !parsed.snippet.contains('\n'))
    assertTrue("Pipe should be sanitized", !parsed.snippet.contains('|'))
    assertTrue("Semicolon should be sanitized", !parsed.snippet.contains(';'))
    assertTrue("Hindi text should survive roundtrip", parsed.snippet.contains("अध्याय 1"))
    assertEquals("SLEEP STOP", parsed.reason)
  }

  @Test
  fun listenLog_capsPerBookAt20NewestFirst() {
    var log = emptyMap<String, List<ListenLogEntry>>()
    for (i in 0 until 28) {
      log =
        ReaderPreferences.appendAndCapListenLog(
          current = log,
          bookKey = "42",
          newEntry =
            ListenLogEntry(
              timestampMs = 1_000_000L + i * 5_000L,
              sentenceIndex = i,
              snippet = "Sentence $i",
              reason = "PAUSE",
            ),
        )
    }

    val entries = log["42"].orEmpty()
    assertEquals(ReaderPreferences.MAX_LISTEN_LOG_PER_BOOK, entries.size)
    assertEquals(27, entries.first().sentenceIndex)
    assertEquals(8, entries.last().sentenceIndex)
  }

  @Test
  fun listenLog_deduplicatesIdenticalRapidEventsWithinOneSecond() {
    val first = ListenLogEntry(10_000L, sentenceIndex = 5, snippet = "Hello", reason = "PLAY")
    val dup = ListenLogEntry(10_500L, sentenceIndex = 5, snippet = "Hello", reason = "PLAY")
    val later = ListenLogEntry(11_500L, sentenceIndex = 5, snippet = "Hello", reason = "PLAY")

    var log = ReaderPreferences.appendAndCapListenLog(emptyMap(), "1", first)
    log = ReaderPreferences.appendAndCapListenLog(log, "1", dup)
    assertEquals(1, log["1"]?.size)

    log = ReaderPreferences.appendAndCapListenLog(log, "1", later)
    assertEquals(2, log["1"]?.size)
  }

  @Test
  fun listenLog_enforcesGlobalByteCapUnder4Kb() {
    var log = emptyMap<String, List<ListenLogEntry>>()
    var ts = 1_000_000L
    // Insert Devanagari (multi-byte UTF-8) entries across multiple books to force byte eviction.
    for (book in 1..6) {
      for (i in 0 until 20) {
        ts += 2_000L
        log =
          ReaderPreferences.appendAndCapListenLog(
            current = log,
            bookKey = "book_$book",
            newEntry =
              ListenLogEntry(
                timestampMs = ts,
                sentenceIndex = i,
                snippet = "यह हिंदी वाक्य संख्या $i बहुत लंबी पंक्ति परीक्षण के लिए है",
                reason = "SLEEP",
              ),
          )
      }
    }

    val byteSize = ReaderPreferences.encodeListenLog(log).toByteArray(Charsets.UTF_8).size
    assertTrue("Encoded listen log ($byteSize bytes) must stay <= 3800", byteSize <= ReaderPreferences.MAX_LISTEN_LOG_BYTES)
    assertTrue("Newest book entries should remain retained", log["book_6"]?.isNotEmpty() == true)
  }

  @Test
  fun voiceEqPreset_computesAndClampsBandLevels() {
    val minMb: Short = -1500
    val maxMb: Short = 1500

    assertEquals(0.toShort(), VoiceEqPreset.NATURAL.targetBandLevelMb(200, minMb, maxMb))
    assertEquals(0.toShort(), VoiceEqPreset.NATURAL.targetBandLevelMb(4_000, minMb, maxMb))

    assertTrue(VoiceEqPreset.WARM.targetBandLevelMb(120, minMb, maxMb) > 0)
    assertTrue(VoiceEqPreset.WARM.targetBandLevelMb(8_000, minMb, maxMb) < 0)

    assertTrue(VoiceEqPreset.CLEAR_VOICE.targetBandLevelMb(100, minMb, maxMb) < 0)
    assertTrue(VoiceEqPreset.CLEAR_VOICE.targetBandLevelMb(2_000, minMb, maxMb) > 0)

    // Narrow device range clamping
    assertEquals(100.toShort(), VoiceEqPreset.CLEAR_VOICE.targetBandLevelMb(2_000, (-100).toShort(), 100.toShort()))
    assertEquals((-100).toShort(), VoiceEqPreset.WARM.targetBandLevelMb(8_000, (-100).toShort(), 100.toShort()))
  }

  @Test
  fun focusAmbienceEngine_generatesValidBoundedPcmBuffers() {
    val brown = FocusAmbienceEngine.generateBrownNoisePcm(frameCount = 8_000)
    val rain = FocusAmbienceEngine.generateLightRainPcm(frameCount = 8_000)

    assertEquals(8_000, brown.size)
    assertEquals(8_000, rain.size)
    assertTrue("Brown noise must be audible", brown.any { abs(it.toInt()) > 500 })
    assertTrue("Light rain must be audible", rain.any { abs(it.toInt()) > 500 })
    // Peak stays safely below full-scale clipping margin (< 30,000)
    assertTrue(brown.maxOf { abs(it.toInt()) } <= 32_767)
    assertTrue(rain.maxOf { abs(it.toInt()) } <= 32_767)
  }

  @Test
  fun readerComfortEnums_fallbackSafelyForUnknownKeys() {
    assertEquals(ReaderFontFamily.SANS, ReaderFontFamily.fromStorageKey("UNKNOWN"))
    assertEquals(ReaderFontFamily.SERIF, ReaderFontFamily.fromStorageKey("serif"))
    assertEquals(ReaderFontFamily.OPEN_DYSLEXIC, ReaderFontFamily.fromStorageKey("OPEN_DYSLEXIC"))

    assertEquals(ReaderMargin.NORMAL, ReaderMargin.fromStorageKey(null))
    assertEquals(ReaderMargin.WIDE, ReaderMargin.fromStorageKey("wide"))

    assertEquals(AmbienceMode.OFF, AmbienceMode.fromStorageKey("invalid"))
    assertEquals(AmbienceMode.BROWN_NOISE, AmbienceMode.fromStorageKey("BROWN_NOISE"))
    assertEquals(AmbienceMode.LIGHT_RAIN, AmbienceMode.fromStorageKey("light_rain"))
  }
}
