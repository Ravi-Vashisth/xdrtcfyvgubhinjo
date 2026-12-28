package com.example.engine.text

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HindiDevanagariG2pTest {

  @Test
  fun preservesFinalSchwaAfterConjuncts() {
    val satya = HindiDevanagariG2p.toIpa("सत्य")
    assertEquals("sət̪jə", satya)

    val mitra = HindiDevanagariG2p.toIpa("मित्र")
    assertEquals("mɪt̪rə", mitra)

    val namaste = HindiDevanagariG2p.toIpa("नमस्ते")
    assertEquals("nəməst̪eː", namaste)
  }

  @Test
  fun mapsPrecomposedAndCombiningNuktaConsonants() {
    assertEquals("qələm", HindiDevanagariG2p.toIpa("क़लम"))
    assertEquals("qələm", HindiDevanagariG2p.toIpa("क\u093Cलम"))
    assertEquals("xəbər", HindiDevanagariG2p.toIpa("ख़बर"))
    assertEquals("ɣəm", HindiDevanagariG2p.toIpa("ग़म"))
    assertEquals("zɪnd̪əɡiː", HindiDevanagariG2p.toIpa("ज़िंदगी"))
    assertEquals("fɔːrən", HindiDevanagariG2p.toIpa("फ़ौरन"))
    assertEquals("ləɽkaː", HindiDevanagariG2p.toIpa("लड़का"))
    assertEquals("pəɽʰnaː", HindiDevanagariG2p.toIpa("पढ़ना"))
  }

  @Test
  fun appliesHindiWordFinalAndMedialSchwaDeletion() {
    assertEquals("kəməl", HindiDevanagariG2p.toIpa("कमल"))
    assertEquals("kərt̪aː", HindiDevanagariG2p.toIpa("करता"))
    assertEquals("səmədʒʱnaː", HindiDevanagariG2p.toIpa("समझना"))
    assertEquals("ləɽkaː", HindiDevanagariG2p.toIpa("लड़का"))
  }

  @Test
  fun normalizesDevanagariDigitsAndRupeeAmountsToHindiWords() {
    val normalized = SpokenTextNormalizer.normalize("कीमत ₹५०० है।")
    assertFalse("Should not contain digits: $normalized", normalized.any { it.isDigit() })
    assertFalse("Should not contain rupee symbol: $normalized", normalized.contains('₹'))
    assertTrue("Expected रुपये in: $normalized", normalized.contains("रुपये"))

    val decimalAmount = SpokenTextNormalizer.normalize("कुल राशि ₹1,250.50 थी।")
    assertFalse("Should not contain digits: $decimalAmount", decimalAmount.any { it.isDigit() })
    assertFalse("Should not contain rupee symbol: $decimalAmount", decimalAmount.contains('₹'))
    assertTrue("Expected रुपये and पैसे in: $decimalAmount", decimalAmount.contains("रुपये") && decimalAmount.contains("पैसे"))
  }

  @Test
  fun chunksLongPhonemeSequencesStrictlyUnder300Codepoints() {
    val longHindi = List(25) { "नमस्ते भारत, आज का दिन बहुत सुंदर और शांत है।" }.joinToString(" ")
    val chunks = HindiDevanagariG2p.phonemizeToChunks(longHindi)
    assertTrue("Expected multiple chunks for long input", chunks.size > 1)
    assertTrue(
      "Every chunk must be non-empty and <= ${HindiDevanagariG2p.MAX_PHONEME_CODEPOINTS} codepoints",
      chunks.all { it.isNotEmpty() && it.size <= HindiDevanagariG2p.MAX_PHONEME_CODEPOINTS },
    )
    assertTrue("Every chunk must be strictly under 300 codepoints", chunks.all { it.size < 300 })
  }

  @Test
  fun sanitizesIpaAgainstTokensTxtCodepoints() {
    val tempTokens = File.createTempFile("kokoro_tokens", ".txt")
    try {
      tempTokens.writeText(
        """
          $ 0
          ; 1
            2
        a 3
        e 4
        i 5
        o 6
        u 7
        g 8
        h 9
        k 10
        l 11
        m 12
        n 13
        r 14
        s 15
        t 16
        v 17
        d 18
        . 19
        """.trimIndent(),
      )
      val supported = HindiDevanagariG2p.loadSupportedCodepoints(tempTokens)
      assertTrue(' '.code in supported)
      assertTrue('g'.code in supported)
      assertFalse('ʋ'.code in supported)

      // Input containing ʋ, ɦ, ɡ, and dental bridge t̪ should map safely to v, h, g, t.
      val sanitized = HindiDevanagariG2p.sanitizeIpa("ʋəɦ ɡət̪i", supported)
      assertTrue(sanitized.isNotEmpty())
      var idx = 0
      while (idx < sanitized.length) {
        val cp = sanitized.codePointAt(idx)
        assertTrue("Unexpected unsupported codepoint U+${cp.toString(16)} in '$sanitized'", cp in supported)
        idx += Character.charCount(cp)
      }
      assertTrue("Expected v, h, g, t in '$sanitized'", sanitized.contains('v') && sanitized.contains('h') && sanitized.contains('g') && sanitized.contains('t'))
    } finally {
      tempTokens.delete()
    }
  }

  @Test
  fun splitsMixedHinglishIntoOrderedLanguageRuns() {
    val runs = HindiDevanagariG2p.splitHinglishRuns("आज मैंने AI audio reader इस्तेमाल किया।")
    assertEquals(3, runs.size)
    assertEquals(HindiDevanagariG2p.LanguageRun("आज मैंने", isDevanagari = true), runs[0])
    assertEquals(HindiDevanagariG2p.LanguageRun("AI audio reader", isDevanagari = false), runs[1])
    assertEquals(HindiDevanagariG2p.LanguageRun("इस्तेमाल किया।", isDevanagari = true), runs[2])
  }

  @Test
  fun keepsShortLatinPhrasesInsideSingleHindiRunForSystemTts() {
    val shortHinglish = "आज मैंने AI audio reader 2026 इस्तेमाल किया।"
    val merged = HindiDevanagariG2p.splitHinglishRuns(shortHinglish, minLatinRunWords = 5)
    assertEquals(1, merged.size)
    assertTrue(merged[0].isDevanagari)
    assertEquals(shortHinglish, merged[0].text)

    val longEnglishEmbed = "आज मैंने read this very long English phrase इस्तेमाल किया।"
    val split = HindiDevanagariG2p.splitHinglishRuns(longEnglishEmbed, minLatinRunWords = 5)
    assertEquals(3, split.size)
    assertEquals(true, split[0].isDevanagari)
    assertEquals(false, split[1].isDevanagari)
    assertEquals("read this very long English phrase", split[1].text)
    assertEquals(true, split[2].isDevanagari)

    val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    val router = com.example.engine.audio.VoiceEngineRouter(context, com.example.engine.audio.KokoroOrtEngine(context))
    try {
      assertEquals("AI reader", router.prepareForSynthesis("AI reader", padShortStandalone = false))
      assertEquals("आज मैंने", router.prepareForSynthesis("आज मैंने", padShortStandalone = false))
      assertEquals("Chapter one.", router.prepareForSynthesis("Chapter one", padShortStandalone = true))
    } finally {
      router.close()
    }
  }

  @Test
  fun doesNotFuseWordsSeparatedBySlashOrQuotes() {
    assertEquals("day night", HindiDevanagariG2p.toIpa("day/night"))
    assertEquals("foo bar", HindiDevanagariG2p.toIpa("foo\"bar"))
    assertEquals("important note", HindiDevanagariG2p.toIpa("'important' note"))
    assertEquals("raːm ʃjaːm", HindiDevanagariG2p.toIpa("राम/श्याम"))
    assertEquals("nəməst̪eː", HindiDevanagariG2p.toIpa("\"नमस्ते\""))
    assertEquals("raːm, ʃjaːm", HindiDevanagariG2p.toIpa("\"राम\",\"श्याम\""))
  }

  @Test
  fun handlesVisargaFinalAnusvaraGyaConjunctSpecialCharsAndInlineEnglish() {
    assertEquals("ət̪əh", HindiDevanagariG2p.toIpa("अतः"))
    assertEquals("eːʋəm", HindiDevanagariG2p.toIpa("एवं"))
    assertEquals("ɡjaːn", HindiDevanagariG2p.toIpa("ज्ञान"))
    assertEquals("ʋɪɡjaːn", HindiDevanagariG2p.toIpa("विज्ञान"))
    assertEquals("oːm", HindiDevanagariG2p.toIpa("ॐ"))
    assertEquals("koːɦəm", HindiDevanagariG2p.toIpa("कोऽहम्"))
    assertEquals("æp", HindiDevanagariG2p.toIpa("ॲप"))
    assertEquals("o e", HindiDevanagariG2p.toIpa("ऒ ऎ"))

    val mixed = HindiDevanagariG2p.toIpa("मैंने Doctor को देखा")
    assertFalse("Inline English should not emit raw ASCII 'c': $mixed", mixed.contains('c'))
    assertEquals("mɛːnneː dɒktɒr koː d̪eːkʰaː", mixed)
  }

  @Test
  fun keepsTimeMeridiemAndSingleEnglishTokensInHindiRunAtKokoroThresholdTwo() {
    val withTime = HindiDevanagariG2p.splitHinglishRuns("शाम 5:30 PM को मिलते हैं।", minLatinRunWords = 1)
    assertEquals(1, withTime.size)
    assertTrue(withTime[0].isDevanagari)
    assertEquals("शाम 5:30 PM को मिलते हैं।", withTime[0].text)

    val withAmDot = HindiDevanagariG2p.splitHinglishRuns("सुबह 11:00 a.m. तक आएं।", minLatinRunWords = 1)
    assertEquals(1, withAmDot.size)
    assertTrue(withAmDot[0].isDevanagari)

    val singleStrayWords = HindiDevanagariG2p.splitHinglishRuns("आज Zoom मीटिंग OK है।", minLatinRunWords = 2)
    assertEquals(1, singleStrayWords.size)
    assertTrue(singleStrayWords[0].isDevanagari)

    val multiWordEnglish = HindiDevanagariG2p.splitHinglishRuns("आज मैंने AI audio reader इस्तेमाल किया।", minLatinRunWords = 2)
    assertEquals(3, multiWordEnglish.size)
    assertEquals("AI audio reader", multiWordEnglish[1].text)
    assertFalse(multiWordEnglish[1].isDevanagari)
  }

  @Test
  fun phonemizeToChunksForwardsUnifiedEnglishResolver() {
    val resolvedWords = mutableListOf<String>()
    val chunks =
      HindiDevanagariG2p.phonemizeToChunks(
        text = "मैं Bengaluru जा रहा हूँ।",
        englishWordToIpa = { word ->
          resolvedWords += word
          if (word.equals("Bengaluru", ignoreCase = true)) "ˈbɛŋɡəluːruː" else ""
        },
      )
    assertTrue("Expected Bengaluru passed to englishWordToIpa", resolvedWords.any { it == "Bengaluru" })
    val combined = chunks.joinToString(" ") { String(it, 0, it.size) }
    assertTrue("Expected resolved Bengaluru IPA in '$combined'", combined.contains("bɛŋɡəluːruː"))
  }
}
