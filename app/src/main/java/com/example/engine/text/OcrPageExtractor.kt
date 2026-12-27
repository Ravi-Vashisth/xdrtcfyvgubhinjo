package com.example.engine.text

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.util.Log
import com.example.SessionTraceLogger
import com.example.engine.speech.FolioBooksLoader
import com.example.engine.speech.OcrLexiconRepair
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Offline ML Kit OCR extractor supporting combined Devanagari+Latin (reads both Hindi & English)
 * and fast English-only modes with automatic Devanagari fallback, plus memory-safe 2-step image
 * decoding via a single ContentResolver stream read and EXIF orientation correction.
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
    traceSource: String = "BITMAP",
    inputWidth: Int = bitmap.width,
    inputHeight: Int = bitmap.height,
    originalRotationDegrees: Int = rotationDegrees,
    tableRects: List<RectF> = emptyList(),
  ): String {
    if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
      throw IOException("Decoded image bitmap is empty or recycled")
    }
    return recognizeWithFallback(script) { chosenScript ->
      runSinglePassBitmapOcr(
        bitmap = bitmap,
        rotationDegrees = rotationDegrees,
        script = chosenScript,
        traceSource = traceSource,
        inputWidth = inputWidth,
        inputHeight = inputHeight,
        originalRotationDegrees = originalRotationDegrees,
        tableRects = tableRects,
      )
    }
  }

  private suspend fun runSinglePassBitmapOcr(
    bitmap: Bitmap,
    rotationDegrees: Int,
    script: OcrScript,
    traceSource: String,
    inputWidth: Int,
    inputHeight: Int,
    originalRotationDegrees: Int,
    tableRects: List<RectF> = emptyList(),
  ): String {
    val startMs = android.os.SystemClock.elapsedRealtime()
    val client = getOrCreateRecognizer(script)
    val inputImage = InputImage.fromBitmap(bitmap, rotationDegrees)

    return suspendCancellableCoroutine { continuation ->
      client
        .process(inputImage)
        .addOnSuccessListener { visionText ->
          if (!continuation.isActive) return@addOnSuccessListener

          val uprightWidth = if (rotationDegrees == 90 || rotationDegrees == 270) bitmap.height else bitmap.width
          val uprightHeight = if (rotationDegrees == 90 || rotationDegrees == 270) bitmap.width else bitmap.height
          val layoutLines = ArrayList<OcrLayoutLine>(32)
          val unboxedBlocks = ArrayList<String>()

          for (block in visionText.textBlocks) {
            if (block.lines.isNotEmpty()) {
              for (line in block.lines) {
                val text = line.text.trim()
                if (text.isEmpty()) continue
                val box = line.boundingBox
                if (box != null && box.width() > 0 && box.height() > 0) {
                  layoutLines.add(
                    OcrLayoutLine(
                      text = text,
                      left = box.left,
                      top = box.top,
                      right = box.right,
                      bottom = box.bottom,
                      angle = line.angle,
                    ),
                  )
                } else {
                  unboxedBlocks.add(text)
                }
              }
            } else {
              val text = block.text.trim()
              if (text.isEmpty()) continue
              val box = block.boundingBox
              if (box != null && box.width() > 0 && box.height() > 0) {
                layoutLines.add(
                  OcrLayoutLine(
                    text = text,
                    left = box.left,
                    top = box.top,
                    right = box.right,
                    bottom = box.bottom,
                    angle = 0f,
                  ),
                )
              } else {
                unboxedBlocks.add(text)
              }
            }
          }

          var detectedColumnMode = "1-col"
          val orderedText =
            when {
              layoutLines.isNotEmpty() -> {
                val (reconstructed, colMode) =
                  reconstructReadingOrderWithMeta(
                    rawLines = layoutLines,
                    pageWidth = uprightWidth,
                    pageHeight = uprightHeight,
                    tableRects = tableRects,
                  )
                detectedColumnMode = colMode
                if (unboxedBlocks.isEmpty()) {
                  reconstructed
                } else {
                  stitchOcrPages(listOf(reconstructed) + unboxedBlocks)
                }
              }
              unboxedBlocks.isNotEmpty() -> stitchOcrPages(unboxedBlocks)
              else -> visionText.text.trim()
            }

          if (SessionTraceLogger.isEnabled) {
            val elapsedMs = (android.os.SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
            val firstThreeBoxes =
              visionText.textBlocks
                .take(3)
                .mapNotNull { b ->
                  b.boundingBox?.let { r -> "${r.top},${r.left},${r.bottom},${r.right}" }
                }
                .joinToString("|")
                .ifEmpty { null }
            SessionTraceLogger.ocr(
              source = traceSource,
              inputWidth = inputWidth,
              inputHeight = inputHeight,
              scaledWidth = uprightWidth,
              scaledHeight = uprightHeight,
              rotationDegrees = originalRotationDegrees,
              recognizer = if (script == OcrScript.AUTO_HINDI_EN) "Devanagari" else "Latin",
              blockCount = visionText.textBlocks.size,
              lineCount = layoutLines.size,
              columnMode = detectedColumnMode,
              elapsedMs = elapsedMs,
              textPreview = orderedText,
              blockBoxes = firstThreeBoxes,
            )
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
   * Decodes [uri] via a single ContentResolver stream copy into a unique temp file, runs 2-step
   * `inJustDecodeBounds` + `inSampleSize` downscaling (`ARGB_8888`, capped at [maxDimPx]),
   * applies EXIF orientation rotation, runs offline ML Kit OCR with automatic Devanagari fallback,
   * cleans line flow, and cleans up temporary files and bitmaps unconditionally.
   *
   * Throws real [SecurityException], [IOException], [MlKitException], or [OutOfMemoryError]
   * instead of returning `""` on failure.
   */
  suspend fun extractTextFromImageUri(
    context: Context,
    uri: Uri,
    script: OcrScript = OcrScript.AUTO_HINDI_EN,
    maxDimPx: Int = MAX_IMAGE_DIM_PX,
    traceSource: String = "GALLERY",
    extraRotationDegrees: Int = 0,
    autoContrast: Boolean = false,
  ): String {
    val meta = DecodeMeta()
    var bitmap =
      decodeDownscaledOrientedBitmap(
        context = context,
        uri = uri,
        maxDimPx = maxDimPx,
        outMeta = meta,
        extraRotationDegrees = extraRotationDegrees,
      )
    return try {
      if (autoContrast) {
        val enhanced = applyAutoContrastAndShadowCleanup(bitmap)
        if (enhanced !== bitmap) {
          if (!bitmap.isRecycled) bitmap.recycle()
          bitmap = enhanced
        }
      }
      if (activeOcrRepair == null) {
        val loaded = FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(context.applicationContext)
        activeOcrRepair = loaded.ocrRepair
      }
      cleanOcrText(
        extractTextFromBitmap(
          bitmap = bitmap,
          rotationDegrees = 0,
          script = script,
          traceSource = traceSource,
          inputWidth = if (meta.rawWidth > 0) meta.rawWidth else bitmap.width,
          inputHeight = if (meta.rawHeight > 0) meta.rawHeight else bitmap.height,
          originalRotationDegrees = meta.rotationDegrees,
        ),
      )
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

  data class OcrLayoutLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val angle: Float = 0f,
  ) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerY: Float get() = (top + bottom) / 2f
  }

  companion object {
    private const val TAG = "OcrPageExtractor"
    const val MAX_IMAGE_DIM_PX = 2200
    private const val MIN_READABLE_CHARS_FOR_LATIN = 3

    @Volatile private var activeOcrRepair: OcrLexiconRepair? = null

    /** Installs the prewarmed OCR-only [OcrLexiconRepair] (confusables + shielded edit-distance-1). */
    fun installOcrRepair(repair: OcrLexiconRepair?) {
      activeOcrRepair = repair
    }

    /** Returns the currently installed OCR repair engine, if any (zero I/O). */
    fun getInstalledOcrRepair(): OcrLexiconRepair? = activeOcrRepair

    /**
     * Reconstructs natural human reading order from ML Kit line bounding boxes:
     * 1. Filters tiny noise specks and extreme top/bottom edge watermark artifacts.
     * 2. Merges horizontally-adjacent fragments on the same baseline (without crossing column gutters).
     * 3. Detects single-column vs 2-column vertical bands so spanning headers stay above both columns
     *    and left column reads top-to-bottom before right column.
     * 4. Groups lines into paragraphs using vertical gap, indentation, and sentence endings, then
     *    passes through [TextCleanupHelper.joinLines].
     */
    fun reconstructReadingOrder(
      rawLines: List<OcrLayoutLine>,
      pageWidth: Int = 0,
      pageHeight: Int = 0,
      tableRects: List<RectF> = emptyList(),
    ): String = reconstructReadingOrderWithMeta(rawLines, pageWidth, pageHeight, tableRects).first

    internal fun reconstructReadingOrderWithMeta(
      rawLines: List<OcrLayoutLine>,
      pageWidth: Int = 0,
      pageHeight: Int = 0,
      tableRects: List<RectF> = emptyList(),
    ): Pair<String, String> {
      val rawValid =
        rawLines.mapNotNull { line ->
          val trimmed = line.text.trim()
          if (trimmed.isEmpty() || line.width <= 0 || line.height <= 0) null
          else line.copy(text = trimmed)
        }
      if (rawValid.isEmpty()) return "" to "1-col"

      val effectiveWidth = if (pageWidth > 0) pageWidth else rawValid.maxOf { it.right }
      val effectiveHeight = if (pageHeight > 0) pageHeight else rawValid.maxOf { it.bottom }
      val valid = normalizeUpsideDownLinesIfNeeded(rawValid, effectiveWidth, effectiveHeight)
      val heights =
        valid
          .filter { countReadableChars(it.text) >= 2 }
          .map { it.height }
          .sorted()
          .ifEmpty { valid.map { it.height }.sorted() }
      val medianHeight = heights[heights.size / 2].coerceAtLeast(1)

      val denoised =
        valid.filterNot { line ->
          val readableCount = countReadableChars(line.text)
          val isMicroSpeck = line.height < medianHeight * 0.35f
          val isSymbolNoise = readableCount == 0 && line.height < medianHeight * 0.6f
          val isExtremeVerticalEdge =
            effectiveHeight > 0 &&
              (line.bottom <= effectiveHeight * 0.04f || line.top >= effectiveHeight * 0.96f)
          val isEdgeWatermark =
            isExtremeVerticalEdge &&
              (line.height < medianHeight * 0.65f ||
                (line.text.length <= 20 && !TextCleanupHelper.endsWithSentenceTerminator(line.text)))
          isMicroSpeck || isSymbolNoise || isEdgeWatermark
        }
      if (denoised.isEmpty()) return "" to "1-col"

      val tableFiltered =
        if (tableRects.isNotEmpty() && effectiveWidth > 0 && effectiveHeight > 0) {
          applyTableRectSuppression(denoised, effectiveWidth, effectiveHeight, tableRects, medianHeight)
        } else {
          denoised
        }
      if (tableFiltered.isEmpty()) return "" to "1-col"

      val merged = mergeAdjacentRowFragments(tableFiltered, medianHeight)
      val paragraphGroups =
        if (effectiveWidth > 0 && merged.size >= 4) {
          orderLinesWithColumnDetection(merged, effectiveWidth, medianHeight)
        } else {
          listOf(merged.sortedWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left }))
        }
      val columnMode = if (paragraphGroups.size > 1) "2-col" else "1-col"

      val outputLines = ArrayList<String>(merged.size + paragraphGroups.size * 2)
      for (group in paragraphGroups) {
        if (group.isEmpty()) continue
        if (outputLines.isNotEmpty() && outputLines.last().isNotEmpty()) {
          outputLines.add("")
        }
        val formatted = formatColumnIntoParagraphLines(group, medianHeight)
        outputLines.addAll(formatted)
      }
      val joined =
        TextCleanupHelper.joinLines(
          lines = outputLines,
          stripClutter = true,
          splitOnShortSentence = false,
        )
      return joined to columnMode
    }

    private fun normalizeUpsideDownLinesIfNeeded(
      lines: List<OcrLayoutLine>,
      pageWidth: Int,
      pageHeight: Int,
    ): List<OcrLayoutLine> {
      if (lines.isEmpty() || pageHeight <= 0 || pageWidth <= 0) return lines
      val upsideDownCount = lines.count { kotlin.math.abs(it.angle) > 135f }
      if (upsideDownCount * 2 <= lines.size) return lines
      return lines.map { line ->
        line.copy(
          left = (pageWidth - line.right).coerceAtLeast(0),
          top = (pageHeight - line.bottom).coerceAtLeast(0),
          right = (pageWidth - line.left).coerceAtLeast(0),
          bottom = (pageHeight - line.top).coerceAtLeast(0),
          angle = 0f,
        )
      }
    }

    private fun countReadableChars(text: String): Int {
      var count = 0
      for (ch in text) {
        if (Character.isLetterOrDigit(ch)) count++
      }
      return count
    }

    /**
     * Drops every OCR line whose center falls inside a PDFBox-detected normalized table [RectF]
     * (0..1 page coordinates) and inserts ONE spanning placeholder skip cue at that table's Y position.
     */
    private fun applyTableRectSuppression(
      lines: List<OcrLayoutLine>,
      pageWidth: Int,
      pageHeight: Int,
      tableRects: List<RectF>,
      medianHeight: Int,
    ): List<OcrLayoutLine> {
      val pageTextSample = lines.joinToString(" ") { it.text }
      val pixelRects =
        tableRects.map { r ->
          RectF(
            r.left.coerceIn(0f, 1f) * pageWidth,
            r.top.coerceIn(0f, 1f) * pageHeight,
            r.right.coerceIn(0f, 1f) * pageWidth,
            r.bottom.coerceIn(0f, 1f) * pageHeight,
          )
        }
      val droppedPerRect = Array(pixelRects.size) { StringBuilder() }
      val kept = ArrayList<OcrLayoutLine>(lines.size + pixelRects.size)

      for (line in lines) {
        val cx = (line.left + line.right) * 0.5f
        val cy = (line.top + line.bottom) * 0.5f
        val matchedIdx =
          pixelRects.indexOfFirst { rect ->
            cx >= rect.left && cx <= rect.right && cy >= rect.top && cy <= rect.bottom
          }
        if (matchedIdx >= 0) {
          droppedPerRect[matchedIdx].append(' ').append(line.text)
        } else {
          kept.add(line)
        }
      }

      for ((idx, rect) in pixelRects.withIndex()) {
        val droppedText = droppedPerRect[idx].toString().trim()
        val cueSource = droppedText.ifEmpty { pageTextSample }
        val cue = TextCleanupHelper.tableSpokenCueFor(cueSource)
        val topPx = rect.top.toInt().coerceIn(0, (pageHeight - 1).coerceAtLeast(0))
        val bottomPx = (topPx + medianHeight.coerceAtLeast(12)).coerceAtMost(pageHeight.coerceAtLeast(topPx + 1))
        kept.add(
          OcrLayoutLine(
            text = cue,
            left = 0,
            top = topPx,
            right = pageWidth.coerceAtLeast(1),
            bottom = bottomPx,
          ),
        )
      }
      return kept
    }

    private fun mergeAdjacentRowFragments(
      lines: List<OcrLayoutLine>,
      medianHeight: Int,
    ): List<OcrLayoutLine> {
      if (lines.size <= 1) return lines
      val sorted = lines.sortedWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left })
      val used = BooleanArray(sorted.size)
      val result = ArrayList<OcrLayoutLine>(sorted.size)
      val maxGap = (medianHeight * 1.8f).toInt().coerceAtLeast(8)

      for (i in sorted.indices) {
        if (used[i]) continue
        used[i] = true
        val row = mutableListOf(sorted[i])
        var changed = true
        while (changed) {
          changed = false
          val rowMinLeft = row.minOf { it.left }
          val rowMaxRight = row.maxOf { it.right }
          val rowTop = row.minOf { it.top }
          val rowBottom = row.maxOf { it.bottom }
          val rowHeight = (rowBottom - rowTop).coerceAtLeast(1)

          for (j in sorted.indices) {
            if (used[j]) continue
            val cand = sorted[j]
            val overlapY = minOf(rowBottom, cand.bottom) - maxOf(rowTop, cand.top)
            val minH = minOf(rowHeight, cand.height).coerceAtLeast(1)
            if (overlapY < minH * 0.5f) continue
            // Never merge vertically stacked lines whose horizontal spans significantly overlap.
            val overlapX = minOf(rowMaxRight, cand.right) - maxOf(rowMinLeft, cand.left)
            val minW = minOf((rowMaxRight - rowMinLeft).coerceAtLeast(1), cand.width.coerceAtLeast(1))
            if (overlapX > minW * 0.35f) continue
            val gapRight = cand.left - rowMaxRight
            val gapLeft = rowMinLeft - cand.right
            val horizGap = maxOf(gapRight, gapLeft)
            if (horizGap <= maxGap) {
              row.add(cand)
              used[j] = true
              changed = true
            }
          }
        }
        if (row.size == 1) {
          result.add(row[0])
        } else {
          row.sortBy { it.left }
          result.add(
            OcrLayoutLine(
              text = row.joinToString(" ") { it.text },
              left = row.minOf { it.left },
              top = row.minOf { it.top },
              right = row.maxOf { it.right },
              bottom = row.maxOf { it.bottom },
            ),
          )
        }
      }
      return result.sortedWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left })
    }

    private fun orderLinesWithColumnDetection(
      lines: List<OcrLayoutLine>,
      pageWidth: Int,
      medianHeight: Int,
    ): List<List<OcrLayoutLine>> {
      val gutterTol = (pageWidth * 0.03f).toInt().coerceAtLeast(4)
      val maxColWidth = pageWidth * 0.62f

      var bestSplitX = pageWidth / 2f
      var bestScore = Int.MIN_VALUE
      var foundTwoCol = false

      for (pct in 38..62 step 4) {
        val splitX = pageWidth * (pct / 100f)
        val left = lines.filter { it.right <= splitX + gutterTol && it.width < maxColWidth }
        val right = lines.filter { it.left >= splitX - gutterTol && it.width < maxColWidth }
        val substantialLeft = left.count { countReadableChars(it.text) >= 2 }
        val substantialRight = right.count { countReadableChars(it.text) >= 2 }
        if (substantialLeft < 3 || substantialRight < 3) continue

        // Guard against narrow short 1-word table/side columns (e.g., "स्थिति / उत्तीर्ण / उत्तीर्ण") triggering 2-col splits.
        val multiWordLeft = left.count { it.text.trim().contains(' ') }
        val multiWordRight = right.count { it.text.trim().contains(' ') }
        if (multiWordLeft < 2 || multiWordRight < 2) continue

        val leftSpan = left.maxOf { it.right } - left.minOf { it.left }
        val rightSpan = right.maxOf { it.right } - right.minOf { it.left }
        val minColSpan = pageWidth * 0.18f
        if (leftSpan < minColSpan || rightSpan < minColSpan) continue

        // Require genuinely non-overlapping columns and avoid splitting predominantly full-width single-column prose.
        val leftMaxRight = left.maxOf { it.right }
        val rightMinLeft = right.minOf { it.left }
        if (leftMaxRight > rightMinLeft + gutterTol) continue
        val columnCoverage = left.size + right.size
        if (columnCoverage * 2 < lines.size) continue

        val leftTop = left.minOf { it.top }
        val leftBottom = left.maxOf { it.bottom }
        val rightTop = right.minOf { it.top }
        val rightBottom = right.maxOf { it.bottom }
        val verticalOverlap = minOf(leftBottom, rightBottom) - maxOf(leftTop, rightTop)
        if (verticalOverlap < medianHeight * 0.8f) continue

        val crossing =
          lines.count { it !in left && it !in right && it.width < maxColWidth }
        val score = (substantialLeft + substantialRight) * 3 - crossing * 5 - kotlin.math.abs(pct - 50)
        if (score > bestScore) {
          bestScore = score
          bestSplitX = splitX
          foundTwoCol = true
        }
      }

      if (!foundTwoCol) {
        return listOf(lines.sortedWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left }))
      }

      val leftAll = ArrayList<OcrLayoutLine>()
      val rightAll = ArrayList<OcrLayoutLine>()
      val spanning = ArrayList<OcrLayoutLine>()
      for (line in lines) {
        when {
          line.right <= bestSplitX + gutterTol && line.width < maxColWidth -> leftAll.add(line)
          line.left >= bestSplitX - gutterTol && line.width < maxColWidth -> rightAll.add(line)
          else -> spanning.add(line)
        }
      }
      spanning.sortWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left })

      // Slice page into vertical bands around spanning headers/footers so titles stay above columns.
      val groups = ArrayList<List<OcrLayoutLine>>()
      var bandStartY = Float.NEGATIVE_INFINITY
      for (span in spanning) {
        val bandLeft =
          leftAll.filter { it.centerY >= bandStartY && it.centerY < span.top }
            .sortedWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left })
        val bandRight =
          rightAll.filter { it.centerY >= bandStartY && it.centerY < span.top }
            .sortedWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left })
        if (bandLeft.isNotEmpty()) groups.add(bandLeft)
        if (bandRight.isNotEmpty()) groups.add(bandRight)
        groups.add(listOf(span))
        bandStartY = span.top.toFloat()
      }
      val tailLeft =
        leftAll.filter { it.centerY >= bandStartY }
          .sortedWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left })
      val tailRight =
        rightAll.filter { it.centerY >= bandStartY }
          .sortedWith(compareBy<OcrLayoutLine> { it.top }.thenBy { it.left })
      if (tailLeft.isNotEmpty()) groups.add(tailLeft)
      if (tailRight.isNotEmpty()) groups.add(tailRight)
      return groups
    }

    private fun formatColumnIntoParagraphLines(
      lines: List<OcrLayoutLine>,
      medianHeight: Int,
    ): List<String> {
      if (lines.isEmpty()) return emptyList()
      val colLeftMargin = lines.minOf { it.left }
      val colRightEdge = lines.maxOf { it.right }
      val colWidth = (colRightEdge - colLeftMargin).coerceAtLeast(1)

      val out = ArrayList<String>(lines.size * 2)
      var prev: OcrLayoutLine? = null
      for (line in lines) {
        if (prev != null) {
          val verticalGap = line.top - prev.bottom
          val hasParagraphGap = verticalGap > medianHeight * 0.9f
          val prevEndedSentence = TextCleanupHelper.endsWithSentenceTerminator(prev.text)
          val hasIndent = (line.left - colLeftMargin) > medianHeight * 1.2f
          val prevWasShortLine = prev.right < colRightEdge - colWidth * 0.2f
          val prevWasHeading = TextCleanupHelper.isClearHeading(prev.text)
          if (hasParagraphGap || prevWasHeading || (prevEndedSentence && (hasIndent || prevWasShortLine))) {
            out.add("")
          }
        }
        out.add(line.text)
        prev = line
      }
      return out
    }

    /**
     * Runs OCR with automatic script fallback & cross-check:
     * - If [preferredScript] is [OcrScript.ENGLISH_ONLY] and returns empty or tiny/garbled text,
     *   automatically retries with [OcrScript.AUTO_HINDI_EN] (which reads both Hindi and English).
     * - If [preferredScript] is [OcrScript.AUTO_HINDI_EN] and returns predominantly English/Latin text
     *   (< 5% Devanagari letters) or mixes stray Bengali script characters, automatically re-runs
     *   with [OcrScript.ENGLISH_ONLY] and picks the cleaner result.
     * - Sanitizes leaked Bengali digits (`০-৯` -> `0-9`) when text is Devanagari/Latin.
     */
    internal suspend fun recognizeWithFallback(
      preferredScript: OcrScript,
      runRecognizer: suspend (OcrScript) -> String,
    ): String {
      return when (preferredScript) {
        OcrScript.AUTO_HINDI_EN -> {
          val primaryResult =
            try {
              runRecognizer(OcrScript.AUTO_HINDI_EN)
            } catch (ce: CancellationException) {
              throw ce
            } catch (error: Throwable) {
              Log.e(TAG, "Devanagari+Latin OCR failed", error)
              SessionTraceLogger.error("Ocr", error, detail = "devanagari_primary")
              val fallback =
                try {
                  if (error is MlKitException) {
                    runRecognizer(OcrScript.ENGLISH_ONLY)
                  } else {
                    ""
                  }
                } catch (ce: CancellationException) {
                  throw ce
                } catch (fallbackError: Throwable) {
                  Log.e(TAG, "Latin fallback OCR also failed", fallbackError)
                  SessionTraceLogger.error("Ocr", fallbackError, detail = "latin_fallback")
                  ""
                }
              if (fallback.isNotBlank()) return sanitizeBengaliLeakage(fallback)
              throw error
            }

          if (primaryResult.isNotBlank() && shouldRetryEnglishForDevanagariPass(primaryResult)) {
            val englishRetry =
              try {
                runRecognizer(OcrScript.ENGLISH_ONLY)
              } catch (ce: CancellationException) {
                throw ce
              } catch (error: Throwable) {
                Log.w(TAG, "Latin retry after AUTO_HINDI_EN failed; keeping primary result", error)
                ""
              }
            if (englishRetry.isNotBlank()) {
              val sanitizedPrimary = sanitizeBengaliLeakage(primaryResult)
              val sanitizedEnglish = sanitizeBengaliLeakage(englishRetry)
              return if (scoreOcrQuality(sanitizedEnglish) >= scoreOcrQuality(sanitizedPrimary)) {
                sanitizedEnglish
              } else {
                sanitizedPrimary
              }
            }
          }
          sanitizeBengaliLeakage(primaryResult)
        }

        OcrScript.ENGLISH_ONLY -> {
          val latinResult =
            try {
              runRecognizer(OcrScript.ENGLISH_ONLY)
            } catch (ce: CancellationException) {
              throw ce
            } catch (error: Throwable) {
              Log.w(TAG, "Latin OCR failed; retrying with Devanagari+Latin", error)
              return sanitizeBengaliLeakage(runRecognizer(OcrScript.AUTO_HINDI_EN))
            }
          if (!isWeakOrGarbledOcrText(latinResult)) {
            return sanitizeBengaliLeakage(latinResult)
          }
          val devanagariRetry =
            try {
              runRecognizer(OcrScript.AUTO_HINDI_EN)
            } catch (ce: CancellationException) {
              throw ce
            } catch (error: Throwable) {
              Log.w(TAG, "Devanagari+Latin retry failed after weak Latin result", error)
              if (latinResult.isNotBlank()) return sanitizeBengaliLeakage(latinResult)
              throw error
            }
          val chosen = if (devanagariRetry.isNotBlank()) devanagariRetry else latinResult
          sanitizeBengaliLeakage(chosen)
        }
      }
    }

    internal fun shouldRetryEnglishForDevanagariPass(text: String): Boolean {
      var devanagariLetters = 0
      var latinLetters = 0
      var bengaliChars = 0
      for (ch in text) {
        val code = ch.code
        when {
          ch == '\u0964' || ch == '\u0965' -> Unit // Exclude danda punctuation from letter ratio
          code in 0x0900..0x0963 || code in 0x0970..0x097F -> devanagariLetters++
          ch in 'A'..'Z' || ch in 'a'..'z' -> latinLetters++
          code in 0x0980..0x09FF -> bengaliChars++
        }
      }
      val totalLetters = devanagariLetters + latinLetters + bengaliChars
      if (totalLetters == 0) return false
      if (bengaliChars > 0 && latinLetters >= bengaliChars) return true
      return devanagariLetters * 100 < totalLetters * 5
    }

    internal fun sanitizeBengaliLeakage(text: String): String {
      if (text.isEmpty() || text.none { it in '\u09E6'..'\u09EF' }) return text
      var devanagariOrLatinLetters = 0
      var bengaliLetters = 0
      for (ch in text) {
        val code = ch.code
        when {
          code in 0x0900..0x0963 || ch in 'A'..'Z' || ch in 'a'..'z' -> devanagariOrLatinLetters++
          code in 0x0985..0x09DF -> bengaliLetters++
        }
      }
      if (devanagariOrLatinLetters < bengaliLetters) return text

      val sb = StringBuilder(text.length)
      var changed = false
      for (ch in text) {
        if (ch in '\u09E6'..'\u09EF') {
          sb.append(('0'.code + (ch.code - '\u09E6'.code)).toChar())
          changed = true
        } else {
          sb.append(ch)
        }
      }
      return if (changed) sb.toString() else text
    }

    internal fun scoreOcrQuality(text: String): Int {
      var validWordChars = 0
      var bengaliChars = 0
      var replacementOrPua = 0
      var weirdSymbols = 0
      for (ch in text) {
        if (ch.isWhitespace()) continue
        val code = ch.code
        when {
          ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' -> validWordChars++
          code in 0x0900..0x097F -> validWordChars++
          code in 0x0980..0x09FF -> bengaliChars++
          ch == '\uFFFD' || ch in '\uE000'..'\uF8FF' -> replacementOrPua++
          ch in ".,;:!?\"'()-–—/।॥%$₹€£@#&+*=[]{}" -> Unit
          !Character.isLetterOrDigit(ch) -> weirdSymbols++
          else -> validWordChars++
        }
      }
      return validWordChars - bengaliChars * 8 - replacementOrPua * 10 - weirdSymbols * 2
    }

    /**
     * Returns true when a Latin-only OCR pass produced empty, tiny, or garbled output
     * (such as Hindi/Devanagari pages misread as stray punctuation or replacement symbols).
     */
    internal fun isWeakOrGarbledOcrText(text: String): Boolean {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) return true
      var letters = 0
      var nonSpace = 0
      var replacementOrPua = 0
      for (ch in trimmed) {
        if (ch.isWhitespace()) continue
        nonSpace++
        if (ch == '\uFFFD' || ch in '\uE000'..'\uF8FF') {
          replacementOrPua++
        } else if (Character.isLetterOrDigit(ch)) {
          letters++
        }
      }
      if (letters < MIN_READABLE_CHARS_FOR_LATIN) return true
      if (nonSpace == 0) return true
      if (replacementOrPua > 0 && replacementOrPua * 5 >= nonSpace) return true
      return letters.toFloat() / nonSpace.toFloat() < 0.35f
    }

    /** Safely attempts to persist read permission for SAF URIs without failing on transient URIs. */
    fun tryTakePersistableReadPermission(context: Context, uri: Uri) {
      if (uri.scheme != "content") return
      try {
        context.contentResolver.takePersistableUriPermission(
          uri,
          Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
      } catch (_: SecurityException) {
        // Expected for Photo Picker and one-shot ACTION_SEND content URIs.
      } catch (_: IllegalArgumentException) {
        // Some providers reject persistable flags.
      }
    }

    /** Returns a concise, honest user-facing message for OCR and image-loading failures. */
    fun formatOcrError(error: Throwable): String =
      when (error) {
        is SecurityException -> "Permission denied reading image."
        is OutOfMemoryError -> "Image is too large for available memory."
        is MlKitException -> "OCR engine failed (code ${error.errorCode}): ${error.localizedMessage ?: "model error"}"
        is IOException -> {
          val detail = error.localizedMessage?.takeIf { it.isNotBlank() } ?: "unreadable image"
          "Unable to read image: $detail"
        }
        else -> error.localizedMessage?.takeIf { it.isNotBlank() }
          ?: "OCR failed (${error.javaClass.simpleName})."
      }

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

    /**
     * Normalizes Devanagari danda (`।`, U+0964) to Latin `'I'` ONLY inside clear Latin/English
     * context (e.g. `"3.। read"`, `"now। will"`, `"। think"`). Never alters `॥` or any `।`
     * attached to / terminating Devanagari text.
     */
    internal fun normalizeLatinDanda(text: String): String {
      if (text.indexOf('\u0964') < 0) return text
      val chars = text.toCharArray()
      val sb = StringBuilder(text.length + 8)
      var changed = false

      fun isLatinLetter(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z'
      fun isDevanagari(c: Char): Boolean = c in '\u0900'..'\u097F' && c != '\u0964' && c != '\u0965'
      fun isSentenceBoundary(c: Char): Boolean = c == '\n' || c == '\r' || c == '\u0964' || c == '\u0965'

      fun nearestPrevNonSpaceBefore(idx: Int): Char? {
        var j = idx - 1
        while (j >= 0 && chars[j] != '\n' && chars[j] != '\r' && chars[j].isWhitespace()) j--
        return if (j >= 0 && !isSentenceBoundary(chars[j])) chars[j] else null
      }

      fun prevWordIsDevanagari(idx: Int): Boolean {
        var j = idx - 1
        while (j >= 0 && !isSentenceBoundary(chars[j]) && !chars[j].isLetter()) j--
        return j >= 0 && !isSentenceBoundary(chars[j]) && isDevanagari(chars[j])
      }

      fun hasLatinFollowing(idx: Int): Boolean {
        var j = idx + 1
        while (j < chars.size && chars[j] != '\n' && chars[j] != '\r' && chars[j].isWhitespace()) j++
        if (j >= chars.size || chars[j] == '\n' || chars[j] == '\r') return false
        val next = chars[j]
        if (isLatinLetter(next)) return true
        // English contractions/punctuation immediately following "I" (e.g. "।'m", "।'ll", "।, ")
        if ((next == '\'' || next == '\u2019') && j + 1 < chars.size && isLatinLetter(chars[j + 1])) {
          return true
        }
        return false
      }

      fun hasPrecedingLatinContext(idx: Int): Boolean {
        val prev = nearestPrevNonSpaceBefore(idx) ?: return true // start of line/sentence
        if (isDevanagari(prev)) return false
        if (isLatinLetter(prev)) return true
        // Digit/punctuation before danda (e.g. "3.। read", "Yes,। am", "\"। think") is Latin
        // only when the preceding word isn't Devanagari (protects "पाठ 1। यह" and "भारत 2024।").
        return !prevWordIsDevanagari(idx)
      }

      for (i in chars.indices) {
        val ch = chars[i]
        if (ch != '\u0964') {
          sb.append(ch)
          continue
        }
        // Never touch double danda or adjacent danda sequences.
        val adjacentDanda =
          (i > 0 && (chars[i - 1] == '\u0964' || chars[i - 1] == '\u0965')) ||
            (i + 1 < chars.size && (chars[i + 1] == '\u0964' || chars[i + 1] == '\u0965'))
        val attachedToDevanagari = i > 0 && isDevanagari(chars[i - 1])
        if (!adjacentDanda && !attachedToDevanagari && hasPrecedingLatinContext(i) && hasLatinFollowing(i)) {
          if (sb.isNotEmpty() && !sb.last().isWhitespace()) {
            sb.append(' ')
          }
          sb.append('I')
          if (i + 1 < chars.size && Character.isLetterOrDigit(chars[i + 1])) {
            sb.append(' ')
          }
          changed = true
        } else {
          sb.append(ch)
        }
      }
      return if (changed) sb.toString() else text
    }

    /**
     * Reflows OCR blocks cleanly while preserving paragraph breaks, ASCII digits, and Hindi dandas,
     * and applies [OcrLexiconRepair] strictly to OCR-extracted text (never clean EPUB/TXT/digital PDF).
     */
    fun cleanOcrText(
      raw: String,
      ocrRepair: OcrLexiconRepair? = activeOcrRepair,
    ): String {
      if (raw.isBlank()) return ""
      val sanitized = normalizeLatinDanda(sanitizeBengaliLeakage(raw))
      val reflowed =
        TextCleanupHelper.joinLines(
          lines = sanitized.lines(),
          stripClutter = true,
          splitOnShortSentence = false,
        )
      return if (ocrRepair != null) ocrRepair.repairOcrText(reflowed) else reflowed
    }

    /**
     * Reads [uri] exactly ONCE into a unique temp file in `cacheDir` (avoiding failures on
     * single-use `content://` providers and expired permissions), inspects EXIF orientation,
     * performs 2-pass `ARGB_8888` decode bounded to [maxDimPx], rotates, and deletes the temp file.
     */
    data class DecodeMeta(
      var rawWidth: Int = 0,
      var rawHeight: Int = 0,
      var rotationDegrees: Int = 0,
    )

    /**
     * Pure Android 0 KB contrast boost & soft shadow lift tuned so thin Hindi matras remain intact
     * while gray/yellowed page backgrounds lighten toward clean white.
     */
    fun buildAutoContrastColorMatrix(): ColorMatrix {
      // Gentle desaturation first to flatten yellow paper cast / uneven color shadows.
      val saturation = ColorMatrix().apply { setSaturation(0.22f) }
      // Moderate contrast + slight brightness lift (keeps dark ink crisp, lifts pale gray shadows).
      val contrast = 1.32f
      val brightness = 16f
      val translate = (1f - contrast) * 128f + brightness
      val scaleMatrix =
        ColorMatrix(
          floatArrayOf(
            contrast, 0f, 0f, 0f, translate,
            0f, contrast, 0f, 0f, translate,
            0f, 0f, contrast, 0f, translate,
            0f, 0f, 0f, 1f, 0f,
          ),
        )
      scaleMatrix.preConcat(saturation)
      return scaleMatrix
    }

    fun applyAutoContrastAndShadowCleanup(source: Bitmap): Bitmap {
      if (source.isRecycled || source.width <= 0 || source.height <= 0) return source
      val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
      val canvas = Canvas(out)
      val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(buildAutoContrastColorMatrix())
      }
      canvas.drawBitmap(source, 0f, 0f, paint)
      return out
    }

    fun decodeDownscaledOrientedBitmap(
      context: Context,
      uri: Uri,
      maxDimPx: Int = MAX_IMAGE_DIM_PX,
      outMeta: DecodeMeta? = null,
      extraRotationDegrees: Int = 0,
    ): Bitmap {
      tryTakePersistableReadPermission(context, uri)
      val resolver = context.contentResolver
      val tempFile = File.createTempFile("folio_img_", ".tmp", context.cacheDir)
      var decoded: Bitmap? = null
      try {
        val stream =
          resolver.openInputStream(uri)
            ?: throw IOException("content provider returned null stream")
        val copiedBytes =
          stream.use { input ->
            FileOutputStream(tempFile).use { output ->
              input.copyTo(output)
            }
          }
        if (copiedBytes <= 0L || tempFile.length() <= 0L) {
          throw IOException("image file is empty")
        }

        val exifOrientation =
          try {
            ExifInterface(tempFile.absolutePath).getAttributeInt(
              ExifInterface.TAG_ORIENTATION,
              ExifInterface.ORIENTATION_NORMAL,
            )
          } catch (exifErr: IOException) {
            Log.w(TAG, "Unable to read EXIF orientation; defaulting to normal", exifErr)
            ExifInterface.ORIENTATION_NORMAL
          }
        val baseRotation = exifOrientationToDegrees(exifOrientation)
        val rotationDegrees = ((baseRotation + extraRotationDegrees) % 360 + 360) % 360

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(tempFile.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
          throw IOException("unsupported or corrupt image format")
        }
        outMeta?.rawWidth = bounds.outWidth
        outMeta?.rawHeight = bounds.outHeight
        outMeta?.rotationDegrees = rotationDegrees

        val decodeOpts =
          BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDimPx)
            inPreferredConfig = Bitmap.Config.ARGB_8888
          }
        var working =
          BitmapFactory.decodeFile(tempFile.absolutePath, decodeOpts)
            ?: throw IOException("failed to decode image pixels")
        decoded = working

        val currentMax = maxOf(working.width, working.height)
        if (currentMax > maxDimPx) {
          val scale = maxDimPx.toFloat() / currentMax.toFloat()
          val targetW = (working.width * scale).toInt().coerceAtLeast(1)
          val targetH = (working.height * scale).toInt().coerceAtLeast(1)
          val scaled = Bitmap.createScaledBitmap(working, targetW, targetH, true)
          if (scaled !== working) {
            working.recycle()
            working = scaled
            decoded = scaled
          }
        }
        if (rotationDegrees != 0) {
          val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
          val rotated =
            Bitmap.createBitmap(working, 0, 0, working.width, working.height, matrix, true)
          if (rotated !== working) {
            working.recycle()
            working = rotated
            decoded = rotated
          }
        }
        if (working.width <= 0 || working.height <= 0) {
          throw IOException("decoded image dimensions are invalid")
        }
        return working
      } catch (t: Throwable) {
        decoded?.takeIf { !it.isRecycled }?.recycle()
        throw t
      } finally {
        runCatching { tempFile.delete() }
      }
    }
  }
}
