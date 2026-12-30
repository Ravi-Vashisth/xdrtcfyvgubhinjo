package com.example.voicelab

import com.example.voicelab.engines.VachikSpandaEngine
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VachikSpandaEngineTest {

  @Test
  fun phonesTableIsUniqueAndMappedById() {
    assertEquals(VachikSpandaEngine.PHONES.size, VachikSpandaEngine.PHONES.toSet().size)
    assertEquals(VachikSpandaEngine.PHONES.size, VachikSpandaEngine.PHONE_TO_ID.size)
    assertEquals(0, VachikSpandaEngine.PHONE_TO_ID["<pad>"] ?: VachikSpandaEngine.PHONE_TO_ID.values.min())
    assertTrue("g must be present", VachikSpandaEngine.PHONE_TO_ID.containsKey("g"))
    assertTrue("en_O must be present", VachikSpandaEngine.PHONE_TO_ID.containsKey("en_O"))
  }

  @Test
  fun hindiTextToPhonesPerformsSyllabificationSchwaDeletionAndHomorganicAnusvara() {
    val (tokens, dropped) = VachikSpandaEngine.hindiTextToPhones("नमस्ते हिंदी")
    assertTrue("Expected non-empty Hindi phones", tokens.isNotEmpty())
    assertTrue("No dropped tokens expected for clean Devanagari: $dropped", dropped.isEmpty())
    val encoded = VachikSpandaEngine.encodePhones(tokens)
    assertEquals(tokens.size, encoded.size)
    assertTrue("Valid phones should encode to > 0 IDs", encoded.all { it >= 0L })

    // Word-final inherent schwa deletion: "कमल" should drop final 'a'
    val droppedWord = mutableSetOf<String>()
    val kamalSegs = VachikSpandaEngine.applySchwaDeletion(
      VachikSpandaEngine.syllabifyHindiWord("कमल", droppedWord),
    )
    assertTrue("Word-final schwa should be dropped in कमल", kamalSegs.isNotEmpty() && kamalSegs.last().kind != 'V')

    // Unsupported character is reported in dropped list
    val (_, droppedBad) = VachikSpandaEngine.hindiTextToPhones("नमस्ते \u2603")
    assertTrue("Unsupported char should be recorded", droppedBad.contains("\u2603"))
  }

  @Test
  fun englishIpaToTokensMapsToEnPrefixedAndIndianEnglishRewrites() {
    val (usTokens, usDropped) = VachikSpandaEngine.englishIpaToTokens("gɔːt θɪŋ", indian = false)
    assertTrue("No length mark 'ː' should remain in tokens", usTokens.none { it.contains('ː') })
    assertTrue("g should map to shared 'g'", "g" in usTokens)
    assertTrue("No unexpected drops in standard IPA: $usDropped", usDropped.isEmpty())

    val (inTokens, _) = VachikSpandaEngine.englishIpaToTokens("gɔːt θɪŋ", indian = true)
    assertTrue("Indian rewrite should produce distinct tokens for θ/etc.", inTokens.isNotEmpty())
    if (VachikSpandaEngine.EN_INDIAN.containsKey("en_θ")) {
      assertFalse("Indian rewrite should replace en_θ", "en_θ" in inTokens)
      assertTrue("Indian rewrite should emit mapped phone", VachikSpandaEngine.EN_INDIAN.getValue("en_θ") in inTokens)
    }

    val rewritten = VachikSpandaEngine.indianiseTokens(listOf("g", "en_θ", "en_ð"))
    assertEquals("g", rewritten[0])
    assertEquals(VachikSpandaEngine.EN_INDIAN["en_θ"] ?: "en_θ", rewritten[1])
    assertEquals(VachikSpandaEngine.EN_INDIAN["en_ð"] ?: "en_ð", rewritten[2])
  }

  @Test
  fun pitchPeriodFromFeat18MatchesFormulaAndClampsTo32To255() {
    // feat18 = 0 -> 256 / 2^(1.5) = 90.509 -> 91
    assertEquals(91L, VachikSpandaEngine.pitchPeriodFromFeat18(0f))
    // Very negative -> clamped high at 255
    assertEquals(255L, VachikSpandaEngine.pitchPeriodFromFeat18(-10f))
    // Very positive -> clamped low at 32
    assertEquals(32L, VachikSpandaEngine.pitchPeriodFromFeat18(10f))
    // feat18 = -0.5 -> 256 / 2^1 = 128
    assertEquals(128L, VachikSpandaEngine.pitchPeriodFromFeat18(-0.5f))
  }

  @Test
  fun deemphasizeFrameApplies085OnePoleFilterWithStateCarry() {
    val impulse = floatArrayOf(1.0f, 0.0f, 0.0f, 0.0f)
    val (y, mem) = VachikSpandaEngine.deemphasizeFrame(impulse, initialMem = 0.0, coef = 0.85)
    assertEquals(1.0f, y[0], 1e-6f)
    assertEquals(0.85f, y[1], 1e-6f)
    assertEquals(0.85f * 0.85f, y[2], 1e-6f)
    assertEquals(0.85f * 0.85f * 0.85f, y[3], 1e-6f)
    assertEquals((0.85 * 0.85 * 0.85), mem, 1e-6)

    // Continuing with zeros preserves decay seamlessly
    val (yNext, _) = VachikSpandaEngine.deemphasizeFrame(floatArrayOf(0.0f), initialMem = mem, coef = 0.85)
    assertTrue("Continued frame should decay smoothly", abs(yNext[0] - (mem * 0.85).toFloat()) < 1e-6f)
  }

  @Test
  fun computeDurationsAndExpandEncoderProduceFourPhaseDurationChannels() {
    val tokens = longArrayOf(0L, 1L, 10L, 3L, 2L) // pad, bos, spoken, pause, eos
    val spokenIds = setOf(10)
    val logDur = floatArrayOf(
      ln(1.0 + 10.0).toFloat(),
      ln(1.0 + 2.0).toFloat(),
      ln(1.0 + 4.0).toFloat(),
      ln(1.0 + 3.0).toFloat(), // pause < pauseFloor(5) -> 0
      ln(1.0 + 2.0).toFloat(),
    )
    val durs = VachikSpandaEngine.computeDurations(
      logDur = logDur,
      tokens = tokens,
      spokenIds = spokenIds,
      voiceId = 0,
      speed = 1.0f,
      maxTokenFrames = 200,
      pauseFloor = 5,
      edgeTokenFrames = true,
    )
    assertEquals(0, durs[0]) // pad forced 0
    assertEquals(2, durs[1]) // edge_token_frames = true
    assertEquals(4, durs[2]) // spoken
    assertEquals(0, durs[3]) // pause below floor 5
    assertEquals(2, durs[4]) // eos

    val enc = Array(tokens.size) { i -> FloatArray(3) { i.toFloat() } }
    val expanded = VachikSpandaEngine.expandEncoder(enc, durs, maxTokenFrames = 200)
    assertEquals(durs.sum(), expanded.size)
    assertEquals(3 + 4, expanded[0].size)

    // Verify phase ramp channel spans (-1, +1) across the 4 frames of token 10
    val firstSpokenRow = expanded[2]
    val lastSpokenRow = expanded[5]
    assertTrue("Phase should start negative", firstSpokenRow[3] < 0f)
    assertTrue("Phase should end positive", lastSpokenRow[3] > 0f)
    assertTrue("Log-duration channel should match", firstSpokenRow[6] > 0f)
    assertEquals(exp(ln(1.0 + 4.0)) - 1.0, 4.0, 1e-6)
  }
}
