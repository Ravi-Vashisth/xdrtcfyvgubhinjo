package com.example.engine.text

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.SessionTraceLogger
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.audio.VoiceEngineRouter
import java.io.File
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceLogFixesTest {

  @After
  fun tearDown() {
    SessionTraceLogger.resetForTests()
  }

  private fun glyph(
    text: String,
    x: Float,
    y: Float,
    w: Float = 7f,
    h: Float = 11f,
    fontSize: Float = 12f,
    widthOfSpace: Float = 4.0f,
    fontName: String = "NotoSansDevanagari-Regular",
  ) =
    PdfCleanExtractor.PdfGlyph(
      unicode = text,
      xDirAdj = x,
      yDirAdj = y,
      widthDirAdj = w,
      heightDir = h,
      fontSizeInPt = fontSize,
      widthOfSpace = widthOfSpace,
      fontName = fontName,
    )

  @Test
  fun `Hindi PDF spacing preserves words with explicit space glyphs and narrow Devanagari gaps without splitting matras`() {
    // Case 1: Explicit ' ' glyphs emitted by Chrome/Word PDFs with tight inter-word gap (2.0pt at 12pt font)
    val explicitSpaceGlyphs =
      listOf(
        glyph("ब", x = 40f, y = 100f, w = 7f),
        glyph("स", x = 47f, y = 100f, w = 7f),
        glyph(" ", x = 54f, y = 100f, w = 2.0f),
        glyph("इ", x = 56f, y = 100f, w = 6f),
        glyph("त", x = 62f, y = 100f, w = 6f),
        glyph("न", x = 68f, y = 100f, w = 6f),
        glyph("ा", x = 74f, y = 100f, w = 3f),
        glyph(" ", x = 77f, y = 100f, w = 2.0f),
        glyph("ह", x = 79f, y = 100f, w = 6f),
        glyph("ी", x = 85f, y = 100f, w = 3f),
      )
    val linesExplicit = PdfCleanExtractor.extractLinesFromGlyphs(explicitSpaceGlyphs, pageWidth = 400f)
    assertEquals(listOf("बस इतना ही"), linesExplicit)

    // Case 2: No literal ' ' glyph, narrow ~2.4pt gap at 12pt font with widthOfSpace = 4.0f
    // Previously maxOf(12*0.22=2.64, 4.0*0.55=2.2) swallowed 2.4pt and glued "बसइतनाही"!
    val narrowGapGlyphs =
      listOf(
        glyph("ब", x = 40f, y = 100f, w = 7f),
        glyph("स", x = 47f, y = 100f, w = 7f),
        // gap = 56.4 - 54.0 = 2.4f
        glyph("इ", x = 56.4f, y = 100f, w = 6f),
        glyph("त", x = 62.4f, y = 100f, w = 6f),
        glyph("न", x = 68.4f, y = 100f, w = 6f),
        glyph("ा", x = 74.4f, y = 100f, w = 3f),
        // gap = 79.8 - 77.4 = 2.4f
        glyph("ह", x = 79.8f, y = 100f, w = 6f),
        glyph("ी", x = 85.8f, y = 100f, w = 3f),
      )
    val linesNarrow = PdfCleanExtractor.extractLinesFromGlyphs(narrowGapGlyphs, pageWidth = 400f)
    assertEquals(listOf("बस इतना ही"), linesNarrow)

    // Case 3: Matras and virama conjuncts ("विज्ञान", "प्रश्न") stay attached inside the word
    val conjunctGlyphs =
      listOf(
        glyph("\u093F", x = 40f, y = 100f, w = 3f), // ि
        glyph("व", x = 43f, y = 100f, w = 6f),
        glyph("ज", x = 49.5f, y = 100f, w = 6f),
        glyph("\u094D", x = 55.5f, y = 100f, w = 0f), // ्
        glyph("ञ", x = 55.5f, y = 100f, w = 6f),
        glyph("ा", x = 61.5f, y = 100f, w = 3f),
        glyph("न", x = 64.5f, y = 100f, w = 6f),
        // word gap = 2.5f
        glyph("प", x = 73.0f, y = 100f, w = 6f),
        glyph("\u094D", x = 79.0f, y = 100f, w = 0f),
        glyph("र", x = 79.0f, y = 100f, w = 5f),
        glyph("श", x = 84.0f, y = 100f, w = 6f),
        glyph("\u094D", x = 90.0f, y = 100f, w = 0f),
        glyph("न", x = 90.0f, y = 100f, w = 6f),
      )
    val conjunctLines = PdfCleanExtractor.extractLinesFromGlyphs(conjunctGlyphs, pageWidth = 400f)
    assertEquals(listOf("विज्ञान प्रश्न"), conjunctLines)
  }

  @Test
  fun `normalizes PDF Unicode ligatures without distorting math superscripts`() {
    assertEquals("Office", PdfCleanExtractor.normalizeLigatures("O\uFB03ce"))
    assertEquals("file flow ff ffl st", PdfCleanExtractor.normalizeLigatures("\uFB01le \uFB02ow \uFB00 \uFB04 \uFB06"))
    assertEquals("x² ½", PdfCleanExtractor.normalizeLigatures("x² ½"))

    val ligatureGlyphs =
      listOf(
        glyph("O", x = 40f, y = 100f, w = 8f, fontName = "Times-Roman"),
        glyph("\uFB03", x = 48f, y = 100f, w = 10f, fontName = "Times-Roman"),
        glyph("c", x = 58f, y = 100f, w = 6f, fontName = "Times-Roman"),
        glyph("e", x = 64f, y = 100f, w = 6f, fontName = "Times-Roman"),
      )
    assertEquals(listOf("Office"), PdfCleanExtractor.extractLinesFromGlyphs(ligatureGlyphs, pageWidth = 400f))
  }

  @Test
  fun `3-column visual table does not trigger false 2-column splitting`() {
    val glyphs = mutableListOf<PdfCleanExtractor.PdfGlyph>()
    fun addWord(word: String, startX: Float, y: Float) {
      var x = startX
      for (ch in word) {
        glyphs.add(glyph(ch.toString(), x = x, y = y, w = 5.5f, fontSize = 11f, fontName = "Helvetica"))
        x += 6f
      }
    }

    // 3-column table across 3 rows (x=40, x=190, x=320 on pageWidth=420)
    addWord("Quarter", 40f, 80f)
    addWord("Revenue", 190f, 80f)
    addWord("Growth", 320f, 80f)

    addWord("Q1", 40f, 100f)
    addWord("100", 190f, 100f)
    addWord("12%", 320f, 100f)

    addWord("Q2", 40f, 120f)
    addWord("140", 190f, 120f)
    addWord("40%", 320f, 120f)

    // Prose below the table split horizontally like an epilogue block
    addWord("Epilogue", 40f, 160f)
    addWord("And", 40f, 180f)
    addWord("then", 62f, 180f)
    addWord("it", 90f, 180f)
    addWord("ended.", 104f, 180f)

    val lines = PdfCleanExtractor.extractLinesFromGlyphs(glyphs, pageWidth = 420f)
    val epilogueIdx = lines.indexOfFirst { it.contains("Epilogue") }
    val andThenIdx = lines.indexOfFirst { it.contains("And then it ended.") }
    assertTrue("Expected Epilogue in: $lines", epilogueIdx >= 0)
    assertTrue("Expected 'And then it ended.' right after Epilogue in: $lines", andThenIdx == epilogueIdx + 1)
  }

  @Test
  fun `TextCleanupHelper handles hyphenated line breaks and standalone dashed page numbers`() {
    val lines =
      listOf(
        "- 12 -",
        "– 14 –",
        "12 -",
        "— 5 —",
        "This is extra-",
        "ordinary work.",
        "Also soft\u00AD",
        "hyphenated.",
        "Chapter 3",
        "1. Item",
      )
    val joined = TextCleanupHelper.joinLines(lines, stripClutter = true, includeMarkers = false, splitOnShortSentence = false)
    assertTrue("Expected extraordinary in: $joined", joined.contains("extraordinary"))
    assertFalse("Must not leave 'extra- ordinary': $joined", joined.contains("extra- ordinary"))
    assertTrue("Expected softhyphenated in: $joined", joined.contains("softhyphenated"))

    for (pn in listOf("- 12 -", "– 12 –", "12 -", "— 5 —", "Page 3 of 10")) {
      assertTrue("Expected page number match for '$pn'", TextCleanupHelper.standalonePageNumberRegex.matches(pn))
    }
    for (prose in listOf("Chapter 3", "2026", "1. Item")) {
      assertFalse("Must NOT match prose '$prose'", TextCleanupHelper.standalonePageNumberRegex.matches(prose))
    }

    // Direct hyphenBreakRegex with trailing space after hyphen
    assertEquals(
      "extraordinary",
      "extra- \n ordinary".replace(TextCleanupHelper.hyphenBreakRegex, "$1$2"),
    )
  }

  @Test
  fun `VoiceEngineRouter prepareForSynthesis fully normalizes English chunks inside mixed docs and stays idempotent`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val router = VoiceEngineRouter(context, KokoroOrtEngine(context))
    try {
      val raw = "e.g., Figs. 1, Ref. 2, 10% p.a., 15 mins, 2 hr."
      val first = router.prepareForSynthesis(raw, padShortStandalone = false)
      assertTrue("Expected 'for example' in: $first", first.contains("for example"))
      assertTrue("Expected 'Figures' in: $first", first.contains("Figures"))
      assertTrue("Expected 'reference' in: $first", first.contains("reference"))
      assertTrue("Expected 'per annum' in: $first", first.contains("per annum"))
      assertTrue("Expected 'fifteen minutes' in: $first", first.contains("fifteen minutes"))
      assertTrue("Expected 'two hours' in: $first", first.contains("two hours"))

      val second = router.prepareForSynthesis(first, padShortStandalone = false)
      assertEquals("prepareForSynthesis must be idempotent", first, second)
    } finally {
      router.close()
    }
  }

  @Test
  fun `Euro Dollar and Pound use western thousands even under en-IN while Rupee and Indian grouping keep lakh`() {
    val enInLocale = Locale.Builder().setLanguage("en").setRegion("IN").build()
    val mixed = "Budget: €250,000, $250,000, £250,000, ₹1,25,000, ₹250,000, and $1,25,000."
    val result = SpokenTextNormalizer.normalize(mixed, enInLocale)

    assertTrue("Expected two hundred fifty thousand euros in: $result", result.contains("two hundred fifty thousand euros"))
    assertTrue("Expected two hundred fifty thousand dollars in: $result", result.contains("two hundred fifty thousand dollars"))
    assertTrue("Expected two hundred fifty thousand pounds in: $result", result.contains("two hundred fifty thousand pounds"))
    assertTrue("Expected one lakh twenty-five thousand rupees in: $result", result.contains("one lakh twenty-five thousand rupees"))
    assertTrue("Expected two lakh fifty thousand rupees in: $result", result.contains("two lakh fifty thousand rupees"))
    assertTrue("Expected one lakh twenty-five thousand dollars for explicit Indian grouping in: $result", result.contains("one lakh twenty-five thousand dollars"))
    assertFalse("Must never say lakh euros in: $result", result.contains("lakh euros"))
    assertFalse("Must never say lakh pounds in: $result", result.contains("lakh pounds"))
  }

  @Test
  fun `comparisons arrows markdown bold spacing dangling URL preposition and protected stats abbreviations work`() {
    val compInput = "5 < 10, 20 > 5, A -> B => C"
    val compOut = SpokenTextNormalizer.normalize(compInput, Locale.US)
    assertEquals("five less than ten, twenty greater than five, A to B gives C", compOut)

    val currencyComp = "Price > ₹500 and fee < $10."
    val currencyCompOut = SpokenTextNormalizer.normalize(currencyComp, Locale.US)
    assertTrue(currencyCompOut, currencyCompOut.contains("greater than five hundred rupees"))
    assertTrue(currencyCompOut, currencyCompOut.contains("less than ten dollars"))

    val sanitizedComp = SpokenTextNormalizer.sanitizeForKokoro(compInput, Locale.US)
    assertEquals("five less than ten, twenty greater than five, A to B gives C", sanitizedComp)

    // Bold markdown spacing preserved
    val boldOut = SpokenTextNormalizer.normalize("Read **bold notes** carefully and word**bold**word.", Locale.US)
    assertTrue("Expected space around bold span in: $boldOut", boldOut.contains("Read bold notes carefully"))
    assertTrue("Expected space separating word bold word in: $boldOut", boldOut.contains("word bold word"))
    assertFalse("No raw ** allowed in: $boldOut", boldOut.contains("**"))

    // Dangling URL preposition cleanup
    assertEquals("Notes saved.", SpokenTextNormalizer.normalize("Notes saved at https://example.com.", Locale.US))
    assertEquals("Wait at.", SpokenTextNormalizer.normalize("Wait at.", Locale.US))

    // Protected abbreviations keep single chunk
    val chunks = LanguageAndProsodyRouter.route("Check items, avg. score 99.5%, min. 10, max. 100, approx. 50.")
    assertEquals("Expected 1 chunk for avg./min./max./approx., got: $chunks", 1, chunks.size)
  }

  @Test
  fun `SessionTraceLogger emits synth_sys event and verifies Kokoro pack on disk for header`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val tempLog = File(context.cacheDir, "device_log_fixes_trace.txt").apply { delete() }
    val kokoroDir = File(context.filesDir, "kokoro").apply { mkdirs() }
    val modelFile = File(kokoroDir, "model.onnx")
    val voicesFile = File(kokoroDir, "voices.bin")
    val tokensFile = File(kokoroDir, "tokens.txt")

    try {
      modelFile.writeBytes(ByteArray(128))
      voicesFile.writeBytes(ByteArray(128))
      tokensFile.writeText("$ 0\n  1\n")

      SessionTraceLogger.resetForTests()
      SessionTraceLogger.setTestLogFile(tempLog)
      SessionTraceLogger.setActiveVoicePackInfo(com.example.data.VoicePackState.NotInstalled, null)
      SessionTraceLogger.setEnabled(true, context = context)
      SessionTraceLogger.tts(
        chunkIndex = 3,
        voiceId = "hi-in-x-hia-local",
        style = null,
        speed = null,
        lang = "hi-IN",
        rawText = "बस इतना ही",
        normalizedText = "बस इतना ही",
        droppedChars = "",
        tokenCount = 0,
        threads = null,
        synthMs = 42L,
        audioMs = 950L,
        rtf = null,
        cacheStatus = "sys",
        event = "synth_sys",
      )
      SessionTraceLogger.flush()

      val text = tempLog.readText()
      assertTrue("Expected disk-verified header in:\n$text", text.contains("voicePack=ready(disk_verified)"))
      assertTrue("Expected synth_sys hi-IN event in:\n$text", text.contains("[TTS] synth_sys chunk=3"))
      assertTrue("Expected lang=hi-IN in:\n$text", text.contains("lang=hi-IN"))
      assertTrue("Expected raw and norm Hindi text in:\n$text", text.contains("raw=\"बस इतना ही\"") && text.contains("norm=\"बस इतना ही\""))
    } finally {
      modelFile.delete()
      voicesFile.delete()
      tokensFile.delete()
      kokoroDir.delete()
      tempLog.delete()
    }
  }
}
