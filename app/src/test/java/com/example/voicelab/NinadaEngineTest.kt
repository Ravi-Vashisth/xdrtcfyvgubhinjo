package com.example.voicelab

import com.example.voicelab.engines.NinadaEngine
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NinadaEngineTest {

  @Test
  fun embeddedVocabCountsAndSpecialIdsMatchManifest() {
    assertEquals(120, NinadaEngine.HI_NUM_CHARS)
    assertEquals(0, NinadaEngine.HI_PAD_ID)
    assertEquals(119, NinadaEngine.HI_BLANK_ID)
    assertEquals(112, NinadaEngine.HI_CHAR_TO_ID.size)
    assertEquals(1, NinadaEngine.HI_CHAR_TO_ID["!"])
    assertEquals(116, NinadaEngine.HI_CHAR_TO_ID[" "])
    assertEquals(118, NinadaEngine.HI_CHAR_TO_ID["\u093e"])

    assertEquals(102, NinadaEngine.EN_NUM_CHARS)
    assertEquals(0, NinadaEngine.EN_PAD_ID)
    assertEquals(101, NinadaEngine.EN_BLANK_ID)
    assertEquals(94, NinadaEngine.EN_CHAR_TO_ID.size)
    assertEquals(1, NinadaEngine.EN_CHAR_TO_ID["!"])
    assertEquals(85, NinadaEngine.EN_CHAR_TO_ID[" "])
    assertEquals(100, NinadaEngine.EN_CHAR_TO_ID["\u00e9"])

    assertEquals(listOf("hi_female", "hi", "en_female", "en"), NinadaEngine.ALLOWED_VOICES)
  }

  @Test
  fun computeScalesDifferentiatesHindiAndEnglishAndClampsSpeed() {
    val hiDefault = NinadaEngine.computeScales(isEn = false, speed = 1.0f)
    assertEquals(3, hiDefault.size)
    assertEquals(1.0f, hiDefault[0], 1e-5f)
    assertEquals(0.40f, hiDefault[1], 1e-5f)
    assertEquals(0.0f, hiDefault[2], 1e-5f)

    val enDefault = NinadaEngine.computeScales(isEn = true, speed = 1.0f)
    assertEquals(1.0f, enDefault[0], 1e-5f)
    assertEquals(0.56f, enDefault[1], 1e-5f)
    assertEquals(0.56f * 1.10f, enDefault[2], 1e-5f)

    val clampedSlow = NinadaEngine.computeScales(isEn = true, speed = 0.1f)
    assertEquals(1.0f / 0.45f, clampedSlow[0], 1e-4f)

    val clampedFast = NinadaEngine.computeScales(isEn = false, speed = 5.0f)
    assertEquals(1.0f / 2.5f, clampedFast[0], 1e-4f)
  }

  @Test
  fun interleaveBlankWrapsEveryTokenWithBlankId() {
    val interleaved = NinadaEngine.interleaveBlank(intArrayOf(5, 12, 7), blankId = 119)
    assertArrayEquals(longArrayOf(119L, 5L, 119L, 12L, 119L, 7L, 119L), interleaved)

    val emptyInterleaved = NinadaEngine.interleaveBlank(intArrayOf(), blankId = 101)
    assertArrayEquals(longArrayOf(101L), emptyInterleaved)
  }

  @Test
  fun encodeCleanedTextTracksDroppedCharsAndFallsBackToSpaceWhenEmpty() {
    val (ids, dropped) = NinadaEngine.encodeCleanedText(
      cleaned = "abc\u2603",
      charToId = NinadaEngine.EN_CHAR_TO_ID,
      padId = NinadaEngine.EN_PAD_ID,
    )
    assertEquals(3, ids.size)
    assertEquals(listOf("\u2603"), dropped)

    val (fallbackIds, fallbackDropped) = NinadaEngine.encodeCleanedText(
      cleaned = "\u2603",
      charToId = NinadaEngine.EN_CHAR_TO_ID,
      padId = NinadaEngine.EN_PAD_ID,
    )
    assertEquals(1, fallbackIds.size)
    assertEquals(listOf("\u2603"), fallbackDropped)
  }

  @Test
  fun cleanStudioTextHindiStripsVedicMarksNormalizesDandaQuotesAndIastSchwa() {
    val raw = "\u201Cनमस्ते\u0951\u201D — आज। कल॥"
    val cleaned = NinadaEngine.cleanStudioText(raw, "hi")
    assertFalse("Vedic svara mark must be stripped", cleaned.contains('\u0951'))
    assertFalse("Smart quotes must be stripped/normalized", cleaned.contains('\u201C') || cleaned.contains('\u201D'))
    assertFalse("Double danda should normalize", cleaned.contains('॥'))

    val iastWord = NinadaEngine.iastToDevanagari("rāma")
    assertTrue("IAST should map to Devanagari: $iastWord", iastWord.any { it in '\u0900'..'\u097F' })

    val schwaDeleted = NinadaEngine.deleteHindiSchwaWord("कमल")
    assertTrue("Schwa deletion should keep Devanagari base letters: $schwaDeleted", schwaDeleted.isNotEmpty())
  }

  @Test
  fun cleanStudioTextEnglishExpandsNumbersCurrencyOrdinalsAndUnits() {
    val cleaned = NinadaEngine.cleanStudioText("On the 1st day, Mr. Rao paid $25 for 3 kg.", "en")
    val lower = cleaned.lowercase()
    assertTrue("Expected ordinal 'first' in: $cleaned", lower.contains("first"))
    assertTrue("Expected number 'twenty' in: $cleaned", lower.contains("twenty"))
    assertTrue("Expected 'dollar' in: $cleaned", lower.contains("dollar"))
    assertFalse("Raw digits should be expanded in: $cleaned", cleaned.any { it.isDigit() })
  }

  @Test
  fun splitClausesRespectsMaxCharsAndSentenceBoundaries() {
    val longSentence = List(30) { "word$it" }.joinToString(" ") + ". Second short sentence."
    val clauses = NinadaEngine.splitClauses(longSentence, maxChars = 60)
    assertTrue("Should split into multiple clauses", clauses.size >= 3)
    assertTrue("Every clause should stay within maxChars", clauses.all { it.length <= 60 })
  }

  @Test
  fun dcBlockerRemovesConstantOffsetAndCarriesStateAcrossChunks() {
    val chunk1 = FloatArray(4000) { 0.5f }
    val (out1, state1) = NinadaEngine.applyDcBlocker1Pole(chunk1)
    assertTrue("Initial transient starts near 0.5", out1[0] > 0.4f)
    assertTrue("Steady-state DC offset decays toward 0", abs(out1.last()) < 0.01f)

    val chunk2 = FloatArray(2000) { 0.5f }
    val (out2, _) = NinadaEngine.applyDcBlocker1Pole(chunk2, xPrev = state1.first, yPrev = state1.second)
    assertTrue("Carried state avoids click on chunk boundary", abs(out2[0]) < 0.01f)
  }
}
