package com.example.engine.text

import android.media.ExifInterface
import com.example.normalizeMimeType
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OcrPageExtractorTest {

  @Test
  fun calculateInSampleSize_downscales50MpImageUnderMaxDim() {
    assertEquals(4, OcrPageExtractor.calculateInSampleSize(8192, 6144, 2200))
    assertEquals(4, OcrPageExtractor.calculateInSampleSize(6000, 8000, 2200))
  }

  @Test
  fun calculateInSampleSize_handlesMediumSmallAndInvalidDimensions() {
    assertEquals(2, OcrPageExtractor.calculateInSampleSize(4000, 3000, 2200))
    assertEquals(1, OcrPageExtractor.calculateInSampleSize(1000, 800, 2200))
    assertEquals(1, OcrPageExtractor.calculateInSampleSize(0, 800, 2200))
    assertEquals(1, OcrPageExtractor.calculateInSampleSize(1000, 800, 0))
  }

  @Test
  fun exifOrientationToDegrees_mapsStandardRotations() {
    assertEquals(90, OcrPageExtractor.exifOrientationToDegrees(ExifInterface.ORIENTATION_ROTATE_90))
    assertEquals(180, OcrPageExtractor.exifOrientationToDegrees(ExifInterface.ORIENTATION_ROTATE_180))
    assertEquals(270, OcrPageExtractor.exifOrientationToDegrees(ExifInterface.ORIENTATION_ROTATE_270))
    assertEquals(0, OcrPageExtractor.exifOrientationToDegrees(ExifInterface.ORIENTATION_NORMAL))
    assertEquals(0, OcrPageExtractor.exifOrientationToDegrees(ExifInterface.ORIENTATION_UNDEFINED))
  }

  @Test
  fun stitchOcrPages_preservesOrderAndSkipsBlankPages() {
    val stitched =
      OcrPageExtractor.stitchOcrPages(
        listOf("  First page text.  ", "", "   \n\t ", "Second page.", "Third page."),
      )
    assertEquals("First page text.\n\nSecond page.\n\nThird page.", stitched)
    assertEquals("", OcrPageExtractor.stitchOcrPages(listOf("", "   ")))
  }

  @Test
  fun normalizeMimeType_stripsParametersAndLowercases() {
    assertEquals("text/plain", normalizeMimeType("text/plain; charset=utf-8"))
    assertEquals("image/jpeg", normalizeMimeType(" IMAGE/JPEG ; foo=bar "))
    assertEquals("application/pdf", normalizeMimeType("Application/PDF"))
    assertEquals("", normalizeMimeType(null))
    assertEquals("", normalizeMimeType("   "))
  }

  @Test
  fun recognizeWithFallback_retriesDevanagariWhenLatinReturnsEmptyOrGarbled() = kotlinx.coroutines.runBlocking {
    val calledEmpty = mutableListOf<OcrPageExtractor.OcrScript>()
    val resultFromEmpty =
      OcrPageExtractor.recognizeWithFallback(OcrPageExtractor.OcrScript.ENGLISH_ONLY) { script ->
        calledEmpty.add(script)
        if (script == OcrPageExtractor.OcrScript.ENGLISH_ONLY) "" else "नमस्ते दुनिया"
      }
    assertEquals(
      listOf(OcrPageExtractor.OcrScript.ENGLISH_ONLY, OcrPageExtractor.OcrScript.AUTO_HINDI_EN),
      calledEmpty,
    )
    assertEquals("नमस्ते दुनिया", resultFromEmpty)

    val calledGarbled = mutableListOf<OcrPageExtractor.OcrScript>()
    val resultFromGarbled =
      OcrPageExtractor.recognizeWithFallback(OcrPageExtractor.OcrScript.ENGLISH_ONLY) { script ->
        calledGarbled.add(script)
        if (script == OcrPageExtractor.OcrScript.ENGLISH_ONLY) "\uFFFD\uFFFD ?!" else "भारत एक महान देश है"
      }
    assertEquals(
      listOf(OcrPageExtractor.OcrScript.ENGLISH_ONLY, OcrPageExtractor.OcrScript.AUTO_HINDI_EN),
      calledGarbled,
    )
    assertEquals("भारत एक महान देश है", resultFromGarbled)
  }

  @Test
  fun recognizeWithFallback_keepsStrongLatinAndPropagatesRealExceptions() = kotlinx.coroutines.runBlocking {
    val calledStrong = mutableListOf<OcrPageExtractor.OcrScript>()
    val strong =
      OcrPageExtractor.recognizeWithFallback(OcrPageExtractor.OcrScript.ENGLISH_ONLY) { script ->
        calledStrong.add(script)
        "Readable English paragraph."
      }
    assertEquals(listOf(OcrPageExtractor.OcrScript.ENGLISH_ONLY), calledStrong)
    assertEquals("Readable English paragraph.", strong)

    val thrown =
      runCatching {
        OcrPageExtractor.recognizeWithFallback(OcrPageExtractor.OcrScript.AUTO_HINDI_EN) {
          throw SecurityException("uri revoked")
        }
      }.exceptionOrNull()
    assertEquals(SecurityException::class.java, thrown?.javaClass)
    assertEquals("Permission denied reading image.", OcrPageExtractor.formatOcrError(thrown!!))
    assertEquals(
      "Unable to read image: unsupported or corrupt image format",
      OcrPageExtractor.formatOcrError(java.io.IOException("unsupported or corrupt image format")),
    )
  }

  @Test
  fun reconstructReadingOrder_spanningTitleTwoColumnsParagraphsAndNoiseFilter() {
    val lines =
      listOf(
        // Extreme top edge watermark (y=10..35 on 2000px page) -> must be dropped
        OcrPageExtractor.OcrLayoutLine("SCANNER WATERMARK", left = 400, top = 10, right = 650, bottom = 35),
        // Micro dust speck (height 6 vs ~34 median) -> must be dropped
        OcrPageExtractor.OcrLayoutLine("...", left = 120, top = 260, right = 135, bottom = 266),
        // Spanning title across top of page
        OcrPageExtractor.OcrLayoutLine("ANNUAL SCIENCE REVIEW", left = 120, top = 100, right = 1480, bottom = 150),
        // Interleaved right & left column lines (out of reading order!)
        OcrPageExtractor.OcrLayoutLine("Right column starts here and", left = 860, top = 220, right = 1480, bottom = 254),
        OcrPageExtractor.OcrLayoutLine("Left", left = 100, top = 220, right = 180, bottom = 254),
        OcrPageExtractor.OcrLayoutLine("column begins cleanly.", left = 195, top = 220, right = 720, bottom = 254),
        OcrPageExtractor.OcrLayoutLine("continues with its flow.", left = 860, top = 268, right = 1420, bottom = 302),
        OcrPageExtractor.OcrLayoutLine("It wraps onto the next", left = 100, top = 268, right = 720, bottom = 302),
        OcrPageExtractor.OcrLayoutLine("line smoothly.", left = 100, top = 316, right = 350, bottom = 350),
        // Left column paragraph 2 (clear vertical gap after short terminator line)
        OcrPageExtractor.OcrLayoutLine("Second left paragraph", left = 100, top = 410, right = 700, bottom = 444),
        OcrPageExtractor.OcrLayoutLine("stays grouped together.", left = 100, top = 458, right = 680, bottom = 492),
        // Right column line 3
        OcrPageExtractor.OcrLayoutLine("Right column ends well.", left = 860, top = 316, right = 1450, bottom = 350),
        // Bottom edge page number watermark (y=1940..1975 on 2000px page) -> must be dropped
        OcrPageExtractor.OcrLayoutLine("Page 4", left = 740, top = 1940, right = 860, bottom = 1975),
      )

    val ordered = OcrPageExtractor.reconstructReadingOrder(lines, pageWidth = 1600, pageHeight = 2000)
    val paragraphs = ordered.split("\n\n")
    assertEquals("Expected title + 2 left paragraphs + 1 right paragraph:\n$ordered", 4, paragraphs.size)
    assertEquals("ANNUAL SCIENCE REVIEW", paragraphs[0])
    assertEquals("Left column begins cleanly. It wraps onto the next line smoothly.", paragraphs[1])
    assertEquals("Second left paragraph stays grouped together.", paragraphs[2])
    assertEquals("Right column starts here and continues with its flow. Right column ends well.", paragraphs[3])
  }

  @Test
  fun reconstructReadingOrder_mixedHindiEnglishSingleColumnNeverReversesOrSplits() {
    // Regression test mirroring "The Lion and the Mouse" capture (1821x2200) where Moral previously jumped first
    val lines =
      listOf(
        OcrPageExtractor.OcrLayoutLine("सीख (Moral): छोटे जीव भी बड़े काम आ सकते हैं।", left = 110, top = 1650, right = 1620, bottom = 1715),
        OcrPageExtractor.OcrLayoutLine("चूहे ने अपने तेज दांतों से जाल काट दिया।", left = 105, top = 1280, right = 1580, bottom = 1340),
        OcrPageExtractor.OcrLayoutLine("कुछ दिनों बाद शेर शिकारी के जाल में फंस गया।", left = 105, top = 980, right = 1610, bottom = 1040),
        OcrPageExtractor.OcrLayoutLine("एक दिन एक छोटा चूहा सोते हुए शेर पर चढ़ गया।", left = 105, top = 560, right = 1600, bottom = 620),
        OcrPageExtractor.OcrLayoutLine("The Lion and the Mouse", left = 420, top = 180, right = 1380, bottom = 250),
      )

    val ordered = OcrPageExtractor.reconstructReadingOrder(lines, pageWidth = 1821, pageHeight = 2200)
    val titleIdx = ordered.indexOf("The Lion and the Mouse")
    val p1Idx = ordered.indexOf("एक दिन एक छोटा चूहा")
    val p2Idx = ordered.indexOf("कुछ दिनों बाद शेर")
    val p3Idx = ordered.indexOf("चूहे ने अपने तेज")
    val moralIdx = ordered.indexOf("सीख (Moral):")
    org.junit.Assert.assertTrue("Title must precede body: $ordered", titleIdx in 0 until p1Idx)
    org.junit.Assert.assertTrue("Body paragraph order reversed: $ordered", p1Idx < p2Idx && p2Idx < p3Idx)
    org.junit.Assert.assertTrue("Moral must come last: $ordered", p3Idx < moralIdx)

    // Upside-down image (line angles near 180 degrees) flips strictly back to top-to-bottom order
    val upsideDown =
      listOf(
        OcrPageExtractor.OcrLayoutLine("Bottom moral upside down.", left = 200, top = 150, right = 1400, bottom = 220, angle = 179.4f),
        OcrPageExtractor.OcrLayoutLine("Top title upside down.", left = 300, top = 1750, right = 1300, bottom = 1820, angle = -178.9f),
      )
    val corrected = OcrPageExtractor.reconstructReadingOrder(upsideDown, pageWidth = 1800, pageHeight = 2200)
    org.junit.Assert.assertTrue(
      "Expected rotated title first, got:\n$corrected",
      corrected.indexOf("Top title upside down.") < corrected.indexOf("Bottom moral upside down."),
    )
  }

  @Test
  fun recognizeWithFallback_retriesEnglishWhenDevanagariIsMinimalOrLeaksBengali() = kotlinx.coroutines.runBlocking {
    val called = mutableListOf<OcrPageExtractor.OcrScript>()
    val result =
      OcrPageExtractor.recognizeWithFallback(OcrPageExtractor.OcrScript.AUTO_HINDI_EN) { script ->
        called.add(script)
        when (script) {
          OcrPageExtractor.OcrScript.AUTO_HINDI_EN -> "Secure Phone Guide Section ১: Use encryption and ২FA."
          OcrPageExtractor.OcrScript.ENGLISH_ONLY -> "Secure Phone Guide Section 1: Use encryption and 2FA."
        }
      }
    assertEquals(
      listOf(OcrPageExtractor.OcrScript.AUTO_HINDI_EN, OcrPageExtractor.OcrScript.ENGLISH_ONLY),
      called,
    )
    assertEquals("Secure Phone Guide Section 1: Use encryption and 2FA.", result)

    // Genuine Hindi prose must NOT trigger English-only replacement, and stray Bengali digits normalize to ASCII digits
    assertEquals(
      "अध्याय 12: यह कहानी 2026 की है।",
      OcrPageExtractor.sanitizeBengaliLeakage("अध्याय १२: यह कहानी २०२६ की है।".replace('१', '\u09E7').replace('२', '\u09E8').replace('०', '\u09E6').replace('६', '\u09EC')),
    )
    // Pure Bengali prose preserves Bengali digits
    val genuineBengali = "অধ্যায় ১২: বাংলা ভাষা।"
    assertEquals(genuineBengali, OcrPageExtractor.sanitizeBengaliLeakage(genuineBengali))
  }

  @Test
  fun normalizeLatinDanda_fixesEnglishDandaAndPreservesDevanagari() {
    // Clear Latin/English OCR danda misreads normalize to 'I' with clean single spacing
    assertEquals("3. I read", OcrPageExtractor.normalizeLatinDanda("3.। read"))
    assertEquals("now I will", OcrPageExtractor.normalizeLatinDanda("now। will"))
    assertEquals("now I will", OcrPageExtractor.normalizeLatinDanda("now।will"))
    assertEquals("I think", OcrPageExtractor.normalizeLatinDanda("। think"))
    assertEquals("I'm sure", OcrPageExtractor.normalizeLatinDanda("।'m sure"))

    // Devanagari sentences, double dandas, and Devanagari+digit lines stay untouched
    assertEquals("नमस्ते।", OcrPageExtractor.normalizeLatinDanda("नमस्ते।"))
    assertEquals("यह किताब है। Read more", OcrPageExtractor.normalizeLatinDanda("यह किताब है। Read more"))
    assertEquals("यह वाक्य है॥", OcrPageExtractor.normalizeLatinDanda("यह वाक्य है॥"))
    assertEquals("पाठ 1। यह शुरू है", OcrPageExtractor.normalizeLatinDanda("पाठ 1। यह शुरू है"))
    assertEquals("भारत 2024।", OcrPageExtractor.normalizeLatinDanda("भारत 2024।"))
    assertEquals("भारत 1947। Read", OcrPageExtractor.normalizeLatinDanda("भारत 1947। Read"))
  }
}
