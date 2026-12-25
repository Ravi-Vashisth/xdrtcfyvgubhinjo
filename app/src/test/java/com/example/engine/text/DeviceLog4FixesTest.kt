package com.example.engine.text

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.SessionTraceLogger
import com.example.engine.audio.KokoroOrtEngine
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceLog4FixesTest {

  private val hiInLocale: Locale = Locale.Builder().setLanguage("hi").setRegion("IN").build()

  @After
  fun tearDown() {
    SessionTraceLogger.resetForTests()
  }

  private fun glyph(
    text: String,
    x: Float,
    y: Float,
    w: Float = 5.5f,
    h: Float = 11f,
    fontSize: Float = 11f,
    widthOfSpace: Float = 3.5f,
    fontName: String = "Helvetica",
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

  private fun l2Norm(vec: FloatArray): Double =
    sqrt(vec.sumOf { it.toDouble() * it.toDouble() })

  @Test
  fun `item 1 detects all 7 Log 4 garbled Devanagari strings without flagging clean Hindi`() {
    val garbledSamples =
      listOf(
        "ड.ॉ वम ा ने कह,ा",
        "उद.ा देख ",
        "व ना और प्रश्न महत्वपूण  ह ।",
        "आज Zoom म ीट ग म ",
        "चच ा हुइ।",
        "हमराी अगली टे न  द.",
        "अतः प्रातः कला उठना च ाहए, त ाक मन म  कइो   ःख न रहे।",
      )
    val cleanSamples =
      listOf(
        "कमल घर जाकर सड़क पर चला। विज्ञान और प्रश्न महत्वपूर्ण हैं।",
        "आज Zoom मीटिंग में GST, RBI और UPI पर चर्चा हुई।",
      )

    val garbledResults =
      garbledSamples.map { sample ->
        val hits = PdfCleanExtractor.countDevanagariGarbleSignals(sample)
        val flagged = PdfCleanExtractor.isDevanagariExtractionGarbled(sample)
        Triple(sample, hits, flagged)
      }
    val cleanResults =
      cleanSamples.map { sample ->
        val hits = PdfCleanExtractor.countDevanagariGarbleSignals(sample)
        val flagged = PdfCleanExtractor.isDevanagariExtractionGarbled(sample)
        Triple(sample, hits, flagged)
      }

    println(
      "ITEM_1: garbled=${garbledResults.map { "hits=${it.second},flagged=${it.third}('${it.first}')" }} " +
        "clean=${cleanResults.map { "hits=${it.second},flagged=${it.third}" }}",
    )

    for ((sample, hits, flagged) in garbledResults) {
      assertTrue("Expected garble=true for '$sample' (hits=$hits)", flagged)
    }
    for ((sample, hits, flagged) in cleanResults) {
      assertFalse("Expected garble=false for clean Hindi '$sample' (hits=$hits)", flagged)
    }
  }

  @Test
  fun `item 2 collapses 3-column English and Hindi tables into one skip cue and preserves 2-col prose and bullets`() {
    fun buildWordGlyphs(
      word: String,
      startX: Float,
      y: Float,
      fontName: String = "Helvetica",
    ): List<PdfCleanExtractor.PdfGlyph> {
      val list = mutableListOf<PdfCleanExtractor.PdfGlyph>()
      var x = startX
      for (ch in word) {
        val isCombining = ch in '\u093E'..'\u094C' || ch in '\u0901'..'\u0903' || ch == '\u094D' || ch == '\u093C'
        val width = if (isCombining) 0f else 6f
        list.add(glyph(ch.toString(), x = x, y = y, w = width, fontName = fontName))
        x += width
      }
      return list
    }

    // 3-column English table
    val enGlyphs = mutableListOf<PdfCleanExtractor.PdfGlyph>()
    enGlyphs += buildWordGlyphs("Quarter", 40f, 80f)
    enGlyphs += buildWordGlyphs("Revenue", 190f, 80f)
    enGlyphs += buildWordGlyphs("Growth", 320f, 80f)
    enGlyphs += buildWordGlyphs("Q1", 40f, 100f)
    enGlyphs += buildWordGlyphs("100", 190f, 100f)
    enGlyphs += buildWordGlyphs("12%", 320f, 100f)
    enGlyphs += buildWordGlyphs("Q2", 40f, 120f)
    enGlyphs += buildWordGlyphs("140", 190f, 120f)
    enGlyphs += buildWordGlyphs("40%", 320f, 120f)
    val enLines = PdfCleanExtractor.extractLinesFromGlyphs(enGlyphs, pageWidth = 420f)

    // 3-column Hindi table
    val hiGlyphs = mutableListOf<PdfCleanExtractor.PdfGlyph>()
    hiGlyphs += buildWordGlyphs("विषय", 40f, 80f, "NotoSansDevanagari-Regular")
    hiGlyphs += buildWordGlyphs("अंक", 190f, 80f, "NotoSansDevanagari-Regular")
    hiGlyphs += buildWordGlyphs("स्थिति", 320f, 80f, "NotoSansDevanagari-Regular")
    hiGlyphs += buildWordGlyphs("गणित", 40f, 100f, "NotoSansDevanagari-Regular")
    hiGlyphs += buildWordGlyphs("95", 190f, 100f, "NotoSansDevanagari-Regular")
    hiGlyphs += buildWordGlyphs("उत्तीर्ण", 320f, 100f, "NotoSansDevanagari-Regular")
    hiGlyphs += buildWordGlyphs("हिंदी", 40f, 120f, "NotoSansDevanagari-Regular")
    hiGlyphs += buildWordGlyphs("92", 190f, 120f, "NotoSansDevanagari-Regular")
    hiGlyphs += buildWordGlyphs("उत्तीर्ण", 320f, 120f, "NotoSansDevanagari-Regular")
    val hiLines = PdfCleanExtractor.extractLinesFromGlyphs(hiGlyphs, pageWidth = 420f)

    // 2-column prose must NOT trigger table skip
    val twoColGlyphs = mutableListOf<PdfCleanExtractor.PdfGlyph>()
    twoColGlyphs += buildWordGlyphs("Left", 40f, 80f)
    twoColGlyphs += buildWordGlyphs("column", 72f, 80f)
    twoColGlyphs += buildWordGlyphs("prose", 116f, 80f)
    twoColGlyphs += buildWordGlyphs("Right", 240f, 80f)
    twoColGlyphs += buildWordGlyphs("column", 278f, 80f)
    twoColGlyphs += buildWordGlyphs("prose", 322f, 80f)
    twoColGlyphs += buildWordGlyphs("continues", 40f, 100f)
    twoColGlyphs += buildWordGlyphs("here.", 100f, 100f)
    twoColGlyphs += buildWordGlyphs("continues", 240f, 100f)
    twoColGlyphs += buildWordGlyphs("here.", 300f, 100f)
    twoColGlyphs += buildWordGlyphs("Third", 40f, 120f)
    twoColGlyphs += buildWordGlyphs("line.", 76f, 120f)
    twoColGlyphs += buildWordGlyphs("Third", 240f, 120f)
    twoColGlyphs += buildWordGlyphs("line.", 276f, 120f)
    val twoColLines = PdfCleanExtractor.extractLinesFromGlyphs(twoColGlyphs, pageWidth = 420f)

    // Bullet list must NOT trigger table skip
    val bulletGlyphs = mutableListOf<PdfCleanExtractor.PdfGlyph>()
    bulletGlyphs += buildWordGlyphs("•", 40f, 80f)
    bulletGlyphs += buildWordGlyphs("Alpha", 60f, 80f)
    bulletGlyphs += buildWordGlyphs("value", 180f, 80f)
    bulletGlyphs += buildWordGlyphs("one", 310f, 80f)
    bulletGlyphs += buildWordGlyphs("•", 40f, 100f)
    bulletGlyphs += buildWordGlyphs("Beta", 60f, 100f)
    bulletGlyphs += buildWordGlyphs("value", 180f, 100f)
    bulletGlyphs += buildWordGlyphs("two", 310f, 100f)
    bulletGlyphs += buildWordGlyphs("•", 40f, 120f)
    bulletGlyphs += buildWordGlyphs("Gamma", 60f, 120f)
    bulletGlyphs += buildWordGlyphs("value", 180f, 120f)
    bulletGlyphs += buildWordGlyphs("three", 310f, 120f)
    val bulletLines = PdfCleanExtractor.extractLinesFromGlyphs(bulletGlyphs, pageWidth = 420f)

    println(
      "ITEM_2: enLines=$enLines | hiLines=$hiLines | twoColHasSkip=${twoColLines.any { TextCleanupHelper.isTablePlaceholderLine(it) }} | bulletHasSkip=${bulletLines.any { TextCleanupHelper.isTablePlaceholderLine(it) }}",
    )

    assertEquals(1, enLines.count { it == TextCleanupHelper.TABLE_SPOKEN_CUE })
    assertFalse("Table cue must not become heading: $enLines", enLines.any { it.startsWith("# ") })
    assertEquals(1, hiLines.count { it == TextCleanupHelper.TABLE_SPOKEN_CUE_HI })
    assertFalse("Hindi table cue must not become heading: $hiLines", hiLines.any { it.startsWith("# ") })
    assertFalse("2-col prose must not trigger table skip: $twoColLines", twoColLines.any { TextCleanupHelper.isTablePlaceholderLine(it) })
    assertFalse("Bullet list must not trigger table skip: $bulletLines", bulletLines.any { TextCleanupHelper.isTablePlaceholderLine(it) })
  }

  @Test
  fun `item 3 blendStyleVectors matches weighted L2 norm, stays finite, and rejects mismatched shapes`() {
    val hiVec = FloatArray(KokoroOrtEngine.STYLE_DIM) { i -> ((i % 7) - 3) * 0.25f + 0.1f }
    val enVec = FloatArray(KokoroOrtEngine.STYLE_DIM) { i -> ((i % 5) - 2) * 0.40f - 0.05f }

    val blended = KokoroOrtEngine.blendStyleVectors(hiVec, enVec)
    assertNotNull(blended)
    blended!!

    val expectedNorm = 0.60 * l2Norm(hiVec) + 0.40 * l2Norm(enVec)
    val actualNorm = l2Norm(blended)
    val mismatched = KokoroOrtEngine.blendStyleVectors(hiVec, FloatArray(128))
    val hasNonFinite = blended.any { !it.isFinite() }

    println(
      "ITEM_3: dim=${blended.size} expectedNorm=${"%.5f".format(Locale.US, expectedNorm)} " +
        "actualNorm=${"%.5f".format(Locale.US, actualNorm)} nonFinite=$hasNonFinite mismatched=${mismatched}",
    )

    assertEquals(KokoroOrtEngine.STYLE_DIM, blended.size)
    assertEquals(expectedNorm, actualNorm, 1e-3)
    assertFalse(hasNonFinite)
    assertNull(mismatched)
    assertNull(KokoroOrtEngine.blendStyleVectors(FloatArray(0), FloatArray(0)))
    assertTrue(abs(expectedNorm - actualNorm) < 1e-3)
  }

  @Test
  fun `item 4 buildUnifiedMixedIpa produces tokens-safe IPA with zero crashes`() {
    val allowedCodepoints =
      setOf(
        ' ', 'a', 'b', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'r', 's',
        't', 'u', 'v', 'w', 'z', 'ɑ', 'æ', 'ə', 'ɛ', 'ɪ', 'ɔ', 'ʊ', 'ʌ', 'ʃ', 'ʒ', 'ŋ', 'ɾ', 'ʈ',
        'ɖ', 'ɲ', 'ɳ', 'ɦ', 'ˈ', 'ˌ', 'ː', '̃', '̪', 'ʰ', ',', '.', '?', '!', '—',
      ).map { it.code }.toSet()

    val runs = HindiDevanagariG2p.splitHinglishRuns("आज Zoom मीटिंग में 256 GB cloud backup पर चर्चा हुई।")
    val unifiedIpa =
      KokoroOrtEngine.buildUnifiedMixedIpa(
        runs = runs,
        supportedCodepoints = allowedCodepoints,
        normalizeRun = { run ->
          if (run.isDevanagari) {
            SpokenTextNormalizer.normalize(run.text, hiInLocale)
          } else {
            SpokenTextNormalizer.normalize(run.text, Locale.US)
          }
        },
      )

    val invalidChars = unifiedIpa.filter { it.code !in allowedCodepoints }
    println("ITEM_4: ipa=\"$unifiedIpa\" invalidCount=${invalidChars.length}")

    assertTrue("Expected non-empty unified IPA", unifiedIpa.isNotBlank())
    assertTrue("Unexpected unsupported codepoints: '$invalidChars'", invalidChars.isEmpty())
  }

  @Test
  fun `item 5 and item 6 prevent duplicate subah and baje in Hindi time normalization`() {
    val item5 = SpokenTextNormalizer.normalize("सर, कल सुबह 10:30 AM पर", hiInLocale)
    val item6 = SpokenTextNormalizer.normalize("सुबह 9:00 बजे है न?", hiInLocale)

    println("ITEM_5: \"$item5\"")
    println("ITEM_6: \"$item6\"")

    assertFalse("Must not contain 'सुबह सुबह': $item5", item5.contains("सुबह सुबह"))
    assertFalse("Must not contain 'बजे बजे': $item6", item6.contains("बजे बजे"))
  }

  @Test
  fun `item 7 formats Hindi DD-MM-YYYY date day-first`() {
    val out = SpokenTextNormalizer.normalize("25/12/2026", hiInLocale)
    println("ITEM_7: \"$out\"")
    assertEquals("पच्चीस दिसंबर दो हज़ार छब्बीस", out)
  }

  @Test
  fun `item 8 preserves numeric range across en-dash`() {
    val out = SpokenTextNormalizer.normalize("Approx. 10–15% budget marketing", Locale.US)
    println("ITEM_8: \"$out\"")
    assertEquals("approximately ten to fifteen percent budget marketing", out)
  }

  @Test
  fun `item 9 keeps 256 GB together in splitHinglishRuns and expands GB to gigabytes`() {
    val input = "और 256 GB cloud backup"
    val runs = HindiDevanagariG2p.splitHinglishRuns(input)
    val enRun = runs.firstOrNull { !it.isDevanagari }?.text.orEmpty()
    val enNorm = SpokenTextNormalizer.normalize(enRun, Locale.US)
    val summary = runs.joinToString(" | ") { "${if (it.isDevanagari) "HI" else "EN"}:'${it.text}'" }

    println("ITEM_9: runs=[$summary] enNorm=\"$enNorm\"")

    assertTrue("Expected '256 GB' kept together in one run: $runs", runs.any { !it.isDevanagari && it.text.contains("256 GB") })
    assertTrue("Expected 'gigabytes' in normalized English run: $enNorm", enNorm.contains("gigabytes"))
  }

  @Test
  fun `item 10 expands avg dot before non-digit words`() {
    val out = SpokenTextNormalizer.normalize("avg. score 99.5%", Locale.US)
    println("ITEM_10: \"$out\"")
    assertEquals("average score ninety-nine point five percent", out)
  }

  @Test
  fun `item 11 does not split inside version 2-4-1 even in long sentences`() {
    val longSentence =
      "Please carefully review the offline architecture notes, audio crossfade behavior, and table detection heuristics before upgrading the deployed client runtime to version 2.4.1."
    val chunks = LanguageAndProsodyRouter.route(longSentence).map { it.text }
    val normalizedLong = SpokenTextNormalizer.normalize(longSentence, Locale.US)
    val normalizedChunks = LanguageAndProsodyRouter.route(normalizedLong).map { it.text }

    println("ITEM_11: rawChunks=$chunks | normChunks=$normalizedChunks")

    assertTrue(
      "Expected '2.4.1' intact in a single raw chunk: $chunks",
      chunks.any { it.contains("2.4.1") },
    )
    assertFalse(
      "Must not leave 'point one' orphaned in its own chunk: $normalizedChunks",
      normalizedChunks.any { it.trim().startsWith("one") && normalizedChunks.any { c -> c.trim().endsWith("point") } },
    )
  }

  @Test
  fun `item 12 SessionTraceLogger deduplicates consecutive identical play state and is_playing events`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val tempLog = File(context.cacheDir, "device_log_4_trace_dedup.txt").apply { delete() }

    try {
      SessionTraceLogger.resetForTests()
      SessionTraceLogger.setTestLogFile(tempLog)
      SessionTraceLogger.setEnabled(true, context = context)

      SessionTraceLogger.play("state", "state" to "BUFFERING")
      SessionTraceLogger.play("state", "state" to "BUFFERING")
      SessionTraceLogger.play("state", "state" to "READY")
      SessionTraceLogger.play("state", "state" to "READY")
      SessionTraceLogger.play("state", "state" to "BUFFERING")

      SessionTraceLogger.play("is_playing", "playing" to true)
      SessionTraceLogger.play("is_playing", "playing" to true)
      SessionTraceLogger.play("is_playing", "playing" to false)
      SessionTraceLogger.play("is_playing", "playing" to false)
      SessionTraceLogger.play("is_playing", "playing" to true)

      SessionTraceLogger.flush()
      val lines = tempLog.readLines()
      val stateLines = lines.filter { it.contains("[PLAY] state") }
      val playingLines = lines.filter { it.contains("[PLAY] is_playing") }

      assertEquals("Expected 3 deduped state lines, got: $stateLines", 3, stateLines.size)
      assertEquals("Expected 3 deduped is_playing lines, got: $playingLines", 3, playingLines.size)
    } finally {
      tempLog.delete()
    }
  }
}
