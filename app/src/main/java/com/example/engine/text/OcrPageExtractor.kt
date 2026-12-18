package com.example.engine.text

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Offline ML Kit OCR extractor configured for combined Latin + Devanagari script recognition.
 */
class OcrPageExtractor : Closeable {

  private val lock = Any()
  private var recognizer: TextRecognizer? = null

  private fun getOrCreateRecognizer(): TextRecognizer {
    synchronized(lock) {
      return recognizer
        ?: TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
          .also { recognizer = it }
    }
  }

  suspend fun extractTextFromBitmap(
    bitmap: Bitmap,
    rotationDegrees: Int = 0,
  ): String {
    if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return ""

    val client = getOrCreateRecognizer()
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

  override fun close() {
    synchronized(lock) {
      recognizer?.close()
      recognizer = null
    }
  }
}
