package com.example.engine.text

import android.media.ExifInterface
import com.example.normalizeMimeType
import org.junit.Assert.assertEquals
import org.junit.Test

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
}
