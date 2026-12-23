package com.example.engine.text

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Offline ML Kit OCR extractor supporting combined Devanagari+Latin and fast English-only modes,
 * plus memory-safe 2-step image decoding with EXIF orientation correction.
 */
class OcrPageExtractor : Closeable {

  enum class OcrScript {
    AUTO_HINDI_EN,
    ENGLISH_ONLY,
  }

  private val lock = Any()
  private var devanagariRecognizer: TextRecognizer? = null
  private var latinRecognizer: TextRecognizer? = null

  private fun getOrCreateRecognizer(script: OcrScript): TextRecognizer {
    synchronized(lock) {
      return when (script) {
        OcrScript.AUTO_HINDI_EN ->
          devanagariRecognizer
            ?: TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
              .also { devanagariRecognizer = it }
        OcrScript.ENGLISH_ONLY ->
          latinRecognizer
            ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
              .also { latinRecognizer = it }
      }
    }
  }

  suspend fun extractTextFromBitmap(
    bitmap: Bitmap,
    rotationDegrees: Int = 0,
    script: OcrScript = OcrScript.AUTO_HINDI_EN,
  ): String {
    if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return ""

    val client = getOrCreateRecognizer(script)
    val inputImage = InputImage.fromBitmap(bitmap, rotationDegrees)

    return suspendCancellableCoroutine { continuation ->
      client
        .process(inputImage)
        .addOnSuccessListener { visionText ->
          if (!continuation.isActive) return@addOnSuccessListener

          val orderedText =
            if (visionText.textBlocks.isNotEmpty()) {
              visionText.textBlocks
                .sortedWith(
                  compareBy<com.google.mlkit.vision.text.Text.TextBlock> {
                      it.boundingBox?.top ?: Int.MAX_VALUE
                    }
                    .thenBy { it.boundingBox?.left ?: Int.MAX_VALUE },
                )
                .mapNotNull { block -> block.text.trim().takeIf { it.isNotEmpty() } }
                .joinToString("\n\n")
            } else {
              visionText.text.trim()
            }

          continuation.resume(orderedText)
        }
        .addOnFailureListener { exception ->
          if (continuation.isActive) {
            continuation.resumeWithException(exception)
          }
        }
        .addOnCanceledListener {
          if (continuation.isActive) {
            continuation.cancel()
          }
        }
    }
  }

  /**
   * Decodes [uri] via ContentResolver using 2-step `inJustDecodeBounds` + `inSampleSize`
   * downscaling, applies EXIF orientation rotation, runs offline ML Kit OCR, cleans line flow,
   * and recycles the temporary bitmap unconditionally.
   */
  suspend fun extractTextFromImageUri(
    context: Context,
    uri: Uri,
    script: OcrScript = OcrScript.AUTO_HINDI_EN,
    maxDimPx: Int = MAX_IMAGE_DIM_PX,
  ): String {
    val bitmap = decodeDownscaledOrientedBitmap(context, uri, maxDimPx) ?: return ""
    return try {
      cleanOcrText(extractTextFromBitmap(bitmap, rotationDegrees = 0, script = script))
    } finally {
      if (!bitmap.isRecycled) {
        bitmap.recycle()
      }
    }
  }

  override fun close() {
    synchronized(lock) {
      devanagariRecognizer?.close()
      devanagariRecognizer = null
      latinRecognizer?.close()
      latinRecognizer = null
    }
  }

  companion object {
    const val MAX_IMAGE_DIM_PX = 2200

    /**
     * Computes a power-of-two [BitmapFactory.Options.inSampleSize] so decoded dimensions stay
     * memory-safe on 3–4 GB RAM phones while keeping small Hindi matras sharp.
     */
    fun calculateInSampleSize(
      rawWidth: Int,
      rawHeight: Int,
      maxDimPx: Int = MAX_IMAGE_DIM_PX,
    ): Int {
      if (rawWidth <= 0 || rawHeight <= 0 || maxDimPx <= 0) return 1
      var sampleSize = 1
      val maxRaw = maxOf(rawWidth, rawHeight)
      while ((maxRaw / sampleSize) > maxDimPx) {
        sampleSize *= 2
      }
      return sampleSize
    }

    /** Maps an [ExifInterface] orientation tag to clockwise rotation degrees. */
    fun exifOrientationToDegrees(orientation: Int): Int =
      when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
      }

    /** Stitches non-blank OCR page outputs in exact order with paragraph breaks. */
    fun stitchOcrPages(pageTexts: List<String>): String =
      pageTexts.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")

    /** Reflows OCR blocks cleanly while preserving paragraph breaks and Hindi dandas. */
    fun cleanOcrText(raw: String): String {
      if (raw.isBlank()) return ""
      return TextCleanupHelper.joinLines(
        lines = raw.lines(),
        stripClutter = true,
        splitOnShortSentence = false,
      )
    }

    fun decodeDownscaledOrientedBitmap(
      context: Context,
      uri: Uri,
      maxDimPx: Int = MAX_IMAGE_DIM_PX,
    ): Bitmap? {
      val resolver = context.contentResolver
      val exifOrientation =
        runCatching {
          resolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
              ExifInterface.TAG_ORIENTATION,
              ExifInterface.ORIENTATION_NORMAL,
            )
          }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
      val rotationDegrees = exifOrientationToDegrees(exifOrientation)

      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      resolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, bounds)
      } ?: return null
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

      val decodeOpts =
        BitmapFactory.Options().apply {
          inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDimPx)
          inPreferredConfig = Bitmap.Config.ARGB_8888
        }
      var decoded =
        resolver.openInputStream(uri)?.use { stream ->
          BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

      try {
        val currentMax = maxOf(decoded.width, decoded.height)
        if (currentMax > maxDimPx) {
          val scale = maxDimPx.toFloat() / currentMax.toFloat()
          val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
          val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
          val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
          if (scaled !== decoded) {
            decoded.recycle()
            decoded = scaled
          }
        }
        if (rotationDegrees != 0) {
          val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
          val rotated =
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
          if (rotated !== decoded) {
            decoded.recycle()
            decoded = rotated
          }
        }
        return decoded
      } catch (t: Throwable) {
        if (!decoded.isRecycled) decoded.recycle()
        throw t
      }
    }
  }
}
