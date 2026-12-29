package com.example.engine.text

import android.graphics.RectF
import com.example.engine.audio.VoiceEngineRouter
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceLog5FixesTest {

  @Test
  fun item1_pdfBoxTableRectSuppressedInOcrAndAvoids2Col() {
    val lines =
      listOf(
        // Intro spanning top
        OcrPageExtractor.OcrLayoutLine("प्रस्तावना", left = 40, top = 40, right = 960, bottom = 80),
        OcrPageExtractor.OcrLayoutLine("यह परीक्षा परिणाम का संक्षिप्त विवरण है।", left = 40, top = 95, right = 960, bottom = 135),
        // Table rows (narrow 3rd column previously triggered 2-col reorder!)
        OcrPageExtractor.OcrLayoutLine("विषय", left = 50, top = 220, right = 220, bottom = 260),
        OcrPageExtractor.OcrLayoutLine("अंक", left = 340, top = 220, right = 450, bottom = 260),
        OcrPageExtractor.OcrLayoutLine("स्थिति", left = 720, top = 220, right = 840, bottom = 260),
        OcrPageExtractor.OcrLayoutLine("हिंदी", left = 50, top = 280, right = 220, bottom = 320),
        OcrPageExtractor.OcrLayoutLine("92", left = 340, top = 280, right = 430, bottom = 320),
        OcrPageExtractor.OcrLayoutLine("उत्तीर्ण", left = 720, top = 280, right = 860, bottom = 320),
        OcrPageExtractor.OcrLayoutLine("विज्ञान", left = 50, top = 340, right = 220, bottom = 380),
        OcrPageExtractor.OcrLayoutLine("88", left = 340, top = 340, right = 430, bottom = 380),
        OcrPageExtractor.OcrLayoutLine("उत्तीर्ण", left = 720, top = 340, right = 860, bottom = 380),
        // Conclusion below table
        OcrPageExtractor.OcrLayoutLine("उपसंहार", left = 40, top = 500, right = 960, bottom = 540),
        OcrPageExtractor.OcrLayoutLine("सभी छात्र अगले सत्र में जाएंगे।", left = 40, top = 555, right = 960, bottom = 595),
      )
    val tableRect = RectF(0.03f, 0.20f, 0.90f, 0.42f)

    val (ordered, colMode) =
      OcrPageExtractor.reconstructReadingOrderWithMeta(
        rawLines = lines,
        pageWidth = 1000,
        pageHeight = 1000,
        tableRects = listOf(tableRect),
      )
    println("ITEM_1: colMode=$colMode text=${ordered.replace("\n", " | ")}")

    assertEquals("1-col", colMode)
    val cueHi = TextCleanupHelper.TABLE_SPOKEN_CUE_HI
    val cueCount = ordered.split(cueHi).size - 1
    assertEquals(1, cueCount)
    assertTrue(ordered.indexOf(cueHi) < ordered.indexOf("उपसंहार"))
    for (cell in listOf("विषय", "अंक", "हिंदी", "विज्ञान", "स्थिति", "उत्तीर्ण")) {
      assertFalse("Expected table cell '$cell' suppressed in: $ordered", ordered.contains(cell))
    }
  }

  @Test
  fun item2_tablePlaceholderStaysSingleChunk() {
    val cueEn = "Data table skipped. Check the original file to view it."
    val chunksEn = LanguageAndProsodyRouter.route(cueEn)
    val chunksHi = LanguageAndProsodyRouter.route(TextCleanupHelper.TABLE_SPOKEN_CUE_HI)
    println("ITEM_2: enChunks=${chunksEn.map { it.text }} hiChunks=${chunksHi.map { it.text }}")

    assertEquals(1, chunksEn.size)
    assertEquals(cueEn, chunksEn[0].text)
    assertEquals(1, chunksHi.size)
    assertEquals(TextCleanupHelper.TABLE_SPOKEN_CUE_HI, chunksHi[0].text)
  }

  @Test
  fun item3_hindiCurrencyWithCroreScaleSpeaksDecimalNaturally() {
    val result = SpokenTextNormalizer.normalize("₹12.5 करोड़", locale = Locale.forLanguageTag("hi-IN"))
    println("ITEM_3: $result")

    assertFalse("Should not emit paise when scale word follows: $result", result.contains("पैसे"))
    assertTrue("Should contain decimal + करोड़ + रुपये: $result", result.contains("दशमलव") && result.contains("करोड़") && result.contains("रुपये"))
  }

  @Test
  fun item4_ocrDevanagariRaBecomesRupee() {
    val result = SpokenTextNormalizer.normalize("र1,25,000", locale = Locale.forLanguageTag("hi-IN"))
    println("ITEM_4: $result")

    assertTrue("Should expand rupees: $result", result.contains("रुपये"))
    assertTrue("Should use Indian lakh grouping: $result", result.contains("लाख"))
    assertFalse("Should not leave raw 'र' prefix: $result", result.startsWith("र1") || result.contains("र 1"))
  }

  @Test
  fun item5_ocrRupeeGrBecomesCrore() {
    val hi = SpokenTextNormalizer.normalize("₹12.5 Gr", locale = Locale.forLanguageTag("hi-IN"))
    val en = SpokenTextNormalizer.normalize("₹12.5 Gr", locale = Locale.US)
    println("ITEM_5: hi=$hi || en=$en")

    assertTrue("Hindi should expand Gr as crore: $hi", hi.contains("करोड़") && hi.contains("रुपये"))
    assertFalse("Hindi should not say paise: $hi", hi.contains("पैसे"))
    assertTrue("English should expand Gr as crore rupees: $en", en.contains("crore") && en.contains("rupees"))
    assertFalse("English should not say paise: $en", en.contains("paise"))
  }

  @Test
  fun item6_ocrZoomH20AndHashPlusMinus() {
    val zoom = SpokenTextNormalizer.normalize("आज Z00m मीटिंग", locale = Locale.forLanguageTag("hi-IN"))
    val h20 = SpokenTextNormalizer.normalize("H20", locale = Locale.US)
    val hashMm = SpokenTextNormalizer.normalize("#0.2 mm", locale = Locale.US)
    val hashNum = SpokenTextNormalizer.normalize("#5", locale = Locale.US)
    println("ITEM_6: zoom=$zoom || h20=$h20 || hashMm=$hashMm || hashNum=$hashNum")

    assertFalse("Zoom should not turn 00 into शून्य: $zoom", zoom.contains("शून्य"))
    assertTrue("Zoom should keep Zoom: $zoom", zoom.contains("Zoom"))
    assertTrue("H20 should normalize as H two O: $h20", h20.contains("H") && h20.contains("two") && h20.contains("O"))
    assertTrue("#0.2 mm should expand plus or minus millimeters: $hashMm", hashMm.contains("plus or minus") && hashMm.contains("millimeters"))
    assertTrue("#5 should stay number five: $hashNum", hashNum.contains("number") && hashNum.contains("five"))
  }

  @Test
  fun item7_caseInsensitiveYoyAndBps() {
    val result = SpokenTextNormalizer.normalize("Yoy +42 bps", locale = Locale.US)
    println("ITEM_7: $result")

    assertTrue("Should expand YoY case-insensitively: $result", result.contains("year over year"))
    assertTrue("Should expand bps: $result", result.contains("basis points"))
  }

  @Test
  fun item8_parenthesizedLiterExpandsWhileCurrencyLakhProtected() {
    val liter = SpokenTextNormalizer.normalize("(0.5 L)", locale = Locale.US)
    val lakh = SpokenTextNormalizer.normalize("₹8.25 L", locale = Locale.US)
    println("ITEM_8: liter=$liter || lakh=$lakh")

    assertTrue("Should expand (0.5 L) to liters: $liter", liter.contains("zero point five liters"))
    assertTrue("Should keep ₹8.25 L as lakh: $lakh", lakh.contains("lakh") && lakh.contains("rupees"))
    assertFalse("Should not treat ₹8.25 L as liters: $lakh", lakh.contains("liter"))
  }

  @Test
  fun item9_hindiBceCeAbbreviationsUnsplitAndExpanded() {
    val raw = "ई. पू. 300 से ई. 2026"
    val chunks = LanguageAndProsodyRouter.route(raw)
    val normalized = SpokenTextNormalizer.normalize(raw, locale = Locale.forLanguageTag("hi-IN"))
    println("ITEM_9: chunks=${chunks.map { it.text }} || norm=$normalized")

    assertEquals(1, chunks.size)
    assertTrue("Should expand ई. पू.: $normalized", normalized.contains("ईसा पूर्व"))
    assertTrue("Should expand standalone ई. before year: $normalized", normalized.contains("ईस्वी"))
  }

  @Test
  fun item10_danglingPrepositionAfterUrlRemoved() {
    val result = SpokenTextNormalizer.normalize("Notes saved at https://example.com/x.", locale = Locale.US)
    println("ITEM_10: $result")

    assertEquals("Notes saved.", result)
  }

  @Test
  fun item11_noOrphanTrailingHindiAuxChunks() {
    val long1 =
      "आज की सुबह से ही सभी विद्यार्थी अपने कक्षा के कार्यों और आगामी विज्ञान प्रदर्शनी की विस्तृत तैयारियों को समय पर पूरा करने के लिए पूरे मन से निरंतर प्रयास कर रहे हैं और समय का पालन करना बेहद जरूरी है।"
    val long2 =
      "हमारे विद्यालय के अनुभवी शिक्षक सुबह के प्रथम सत्र से ही सभी नए छात्रों को गणित विज्ञान इतिहास भूगोल और हिंदी व्याकरण के महत्वपूर्ण अध्यायों को अत्यंत सरल और रोचक ढंग से विस्तारपूर्वक पढ़ा रहे हैं।"
    val chunks1 = LanguageAndProsodyRouter.route(long1)
    val chunks2 = LanguageAndProsodyRouter.route(long2)
    println("ITEM_11: chunks1(${chunks1.size})=[${chunks1.joinToString(" || ") { it.text }}] || chunks2(${chunks2.size})=[${chunks2.joinToString(" || ") { it.text }}]")

    assertFalse("Must not emit orphan 'है।': ${chunks1.map { it.text }}", chunks1.last().text.trim() == "है।" || chunks1.last().text.trim().split(Regex("\\s+")).size <= 2)
    assertFalse("Must not emit orphan 'रहे हैं।': ${chunks2.map { it.text }}", chunks2.last().text.trim() == "रहे हैं।" || chunks2.last().text.trim().split(Regex("\\s+")).size <= 2)
  }

  @Test
  fun item12_trimSubSpanSilencePreservesValidAudioAndReducesPadding() {
    val sampleRate = 24000
    val leadingSilence = 4800 // 200 ms
    val speech = 2400 // 100 ms
    val trailingSilence = 7200 // 300 ms
    val padded = ShortArray(leadingSilence + speech + trailingSilence)
    for (i in leadingSilence until (leadingSilence + speech)) {
      padded[i] = 12000
    }

    val trimmed = VoiceEngineRouter.trimSubSpanSilence(padded, sampleRate)
    assertTrue("Trimmed PCM should remain non-empty", trimmed.isNotEmpty())
    assertTrue("Trimmed PCM (${trimmed.size}) should be strictly shorter than padded (${padded.size})", trimmed.size < padded.size)
    // Expect ~50 ms margin on each side + 100 ms speech ≈ 200 ms (4800 samples)
    assertTrue("Trimmed PCM should retain ~50ms margins around speech: ${trimmed.size}", trimmed.size in 4700..4900)
    assertTrue("Speech peak must be preserved", trimmed.any { it.toInt() == 12000 })

    // All-silent array stays non-empty and unchanged
    val silent = ShortArray(1000)
    assertEquals(1000, VoiceEngineRouter.trimSubSpanSilence(silent, sampleRate).size)
  }

  @Test
  fun item13_clauseBoundedLiterDoesNotYieldToLaterRupeeLakh() {
    val rawHinglish =
      "500 ml पानी (0.5 L) — ये सब exam में आते हैं! He paid ₹120 for 2 L of milk, while ₹12 L remained in reserve."
    val hiNorm = SpokenTextNormalizer.normalize(rawHinglish, locale = Locale.forLanguageTag("hi-IN"))
    assertTrue("Hindi mode should expand 0.5 L as शून्य दशमलव पाँच लीटर: $hiNorm", hiNorm.contains("शून्य दशमलव पाँच लीटर"))
    assertTrue("Hindi mode should expand 2 L as दो लीटर: $hiNorm", hiNorm.contains("दो लीटर"))
    assertTrue("Hindi mode should keep ₹12 L as बारह लाख रुपये: $hiNorm", hiNorm.contains("बारह लाख रुपये"))
    assertFalse("Hindi mode must not expand 0.5 L as लाख: $hiNorm", hiNorm.contains("शून्य दशमलव पाँच लाख"))

    val rawEnglish =
      "500 ml water (0.5 L) — all of these come in exams! He paid ₹120 for 2 L of milk, while ₹12 L remained in reserve."
    val enNorm = SpokenTextNormalizer.normalize(rawEnglish, locale = Locale.US)
    assertTrue("English mode should expand 0.5 L as liters: $enNorm", enNorm.contains("zero point five liters"))
    assertTrue("English mode should expand 2 L as two liters: $enNorm", enNorm.contains("two liters"))
    assertTrue("English mode should keep ₹12 L as twelve lakh rupees: $enNorm", enNorm.contains("twelve lakh") && enNorm.contains("rupees"))
  }
}
