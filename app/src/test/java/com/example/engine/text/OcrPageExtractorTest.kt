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
}
