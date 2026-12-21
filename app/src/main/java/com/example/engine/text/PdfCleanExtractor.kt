package com.example.engine.text

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.Writer
import java.util.IdentityHashMap
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ExtractedPdfPage(
  val pageNumber: Int,
  val text: String,
  val isScannedImage: Boolean,
)

/**
 * Memory-bounded, coordinate-aware PDF extractor built on PdfBox-Android (Apache-2.0).
 *
 * Strips running headers/footers via vertical coordinate cropping, detects 2-column academic
 * layouts for top-to-bottom column reading order, and flags image-only pages (< 10 printable
 * chars) for ML Kit OCR fallback.
 */
object PdfCleanExtractor {

  const val DEFAULT_TOP_CROP_FRACTION = 0.08f
  const val DEFAULT_BOTTOM_CROP_FRACTION = 0.08f
  const val MIN_PRINTABLE_CHARS = 10
  const val MAX_EXTRACTED_TEXT_CHARS = 15_000_000
  private const val MAX_OCR_RENDER_DIM = 2048
  private const val SCRATCH_DIR_NAME = "pdfbox_scratch"
  private const val HEADING_FONT_RATIO = 1.22f
  private const val MAX_HEADING_CHARS = 80
  private const val MIN_BODY_GLYPHS_FOR_FONT_HEADING = 40
  private const val MAX_OUTLINE_DEPTH = 4
  private const val MAX_OUTLINE_ITEMS = 500
  private val pdfChapterPatternRegex =
    Regex(
      """^\s*(?:chapter\b|prologue\b|epilogue\b|preface\b|introduction\b|foreword\b|part\s+(?:\d+|[ivxlcdm]+|one|two|three|four|five|six|seven|eight|nine|ten)\b|book\s+(?:\d+|[ivxlcdm]+)\b|act\s+(?:\d+|[ivxlcdm]+)\b|unit\s+\d+\b|section\s+\d+(?:\.\d+)*\b|अध्याय\s*[\d०-९]*|प्रस्तावना|उपसंहार|भाग\s*[\d०-९]*)""",
      RegexOption.IGNORE_CASE,
    )
  private val whitespaceRegex = Regex("""\s+""")

  private val initLock = Any()

  private val noOpWriter =
    object : Writer() {
      override fun write(cbuf: CharArray, off: Int, len: Int) = Unit
      override fun flush() = Unit
      override fun close() = Unit
    }

  fun init(context: Context) {
    if (PDFBoxResourceLoader.isReady()) return
    val appContext = context.applicationContext
    synchronized(initLock) {
      if (!PDFBoxResourceLoader.isReady()) {
        PDFBoxResourceLoader.init(appContext)
      }
    }
  }

  suspend fun extractPages(
    context: Context,
    uri: Uri,
    topCropFraction: Float = DEFAULT_TOP_CROP_FRACTION,
    bottomCropFraction: Float = DEFAULT_BOTTOM_CROP_FRACTION,
    skipTopLines: Int = 0,
    skipBottomLines: Int = 0,
  ): List<ExtractedPdfPage> =
    withContext(Dispatchers.IO) {
      validateCropBounds(topCropFraction, bottomCropFraction, skipTopLines, skipBottomLines)
      val appContext = context.applicationContext
      init(appContext)
      val memorySetting = createMemoryUsageSetting(appContext)

      val inputStream =
        appContext.contentResolver.openInputStream(uri)
          ?: throw IllegalArgumentException("Unable to open PDF input stream for URI: $uri")

      inputStream.use { stream ->
        PDDocument.load(stream, memorySetting).use { document ->
          extractFromDocument(
            document = document,
            topCropFraction = topCropFraction,
            bottomCropFraction = bottomCropFraction,
            skipTopLines = skipTopLines,
            skipBottomLines = skipBottomLines,
          )
        }
      }
    }

  suspend fun extractPages(
    context: Context,
    file: File,
    topCropFraction: Float = DEFAULT_TOP_CROP_FRACTION,
    bottomCropFraction: Float = DEFAULT_BOTTOM_CROP_FRACTION,
    skipTopLines: Int = 0,
    skipBottomLines: Int = 0,
  ): List<ExtractedPdfPage> =
    withContext(Dispatchers.IO) {
      validateCropBounds(topCropFraction, bottomCropFraction, skipTopLines, skipBottomLines)
      require(file.exists() && file.canRead()) { "PDF file is missing or unreadable: ${file.path}" }
      val appContext = context.applicationContext
      init(appContext)
      val memorySetting = createMemoryUsageSetting(appContext)

      PDDocument.load(file, memorySetting).use { document ->
        extractFromDocument(
          document = document,
          topCropFraction = topCropFraction,
          bottomCropFraction = bottomCropFraction,
          skipTopLines = skipTopLines,
          skipBottomLines = skipBottomLines,
        )
      }
    }

  /**
   * Extracts PDF text via PdfBox-Android and automatically runs ML Kit OCR on any pages flagged
   * with [ExtractedPdfPage.isScannedImage] using Android's native [PdfRenderer].
   * Keeps bitmap allocations bounded for 3–4 GB RAM devices and recycles every bitmap explicitly.
   */
  suspend fun extractPagesWithOcrFallback(
    context: Context,
    uri: Uri,
    topCropFraction: Float = DEFAULT_TOP_CROP_FRACTION,
    bottomCropFraction: Float = DEFAULT_BOTTOM_CROP_FRACTION,
    maxPagesToOcr: Int? = null,
    onOcrProgress: ((current: Int, total: Int) -> Unit)? = null,
  ): List<ExtractedPdfPage> =
    withContext(Dispatchers.IO) {
      val appContext = context.applicationContext
      val extracted =
        extractPages(
          context = appContext,
          uri = uri,
          topCropFraction = topCropFraction,
          bottomCropFraction = bottomCropFraction,
        )
      runOcrOnScannedPages(
        context = appContext,
        uri = uri,
        pages = extracted,
        maxPagesToOcr = maxPagesToOcr,
        onOcrProgress = onOcrProgress,
      )
    }

  /**
   * Runs cancellable ML Kit OCR over pages in [pages] flagged with [ExtractedPdfPage.isScannedImage].
   * When [maxPagesToOcr] is set, only the first [maxPagesToOcr] scanned pages are processed.
   */
  suspend fun runOcrOnScannedPages(
    context: Context,
    uri: Uri,
    pages: List<ExtractedPdfPage>,
    maxPagesToOcr: Int? = null,
    maxTotalChars: Int = MAX_EXTRACTED_TEXT_CHARS,
    onOcrProgress: ((current: Int, total: Int) -> Unit)? = null,
  ): List<ExtractedPdfPage> =
    withContext(Dispatchers.IO) {
      val appContext = context.applicationContext
      val extracted = pages.toMutableList()
      val allScannedIndices = extracted.indices.filter { extracted[it].isScannedImage }
      if (allScannedIndices.isEmpty()) return@withContext extracted

      val targetIndices =
        if (maxPagesToOcr != null && maxPagesToOcr >= 0) {
          allScannedIndices.take(maxPagesToOcr)
        } else {
          allScannedIndices
        }
      if (targetIndices.isEmpty()) return@withContext extracted

      var totalChars = extracted.sumOf { it.text.length }
      var tempCopy: File? = null
      var pfd: ParcelFileDescriptor? = null
      var renderer: PdfRenderer? = null
      val ocrExtractor = OcrPageExtractor()

      try {
        pfd =
          runCatching { appContext.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            ?: run {
              val copied = File.createTempFile("folio_ocr_", ".pdf", appContext.cacheDir)
              tempCopy = copied
              appContext.contentResolver.openInputStream(uri)?.use { input ->
                copied.outputStream().use { output -> input.copyTo(output) }
              } ?: return@withContext extracted
              ParcelFileDescriptor.open(copied, ParcelFileDescriptor.MODE_READ_ONLY)
            }

        renderer =
          runCatching { PdfRenderer(pfd) }.getOrNull()
            ?: run {
              if (tempCopy == null) {
                pfd.close()
                pfd = null
                val copied = File.createTempFile("folio_ocr_", ".pdf", appContext.cacheDir)
                tempCopy = copied
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                  copied.outputStream().use { output -> input.copyTo(output) }
                } ?: return@withContext extracted
                pfd = ParcelFileDescriptor.open(copied, ParcelFileDescriptor.MODE_READ_ONLY)
                PdfRenderer(pfd!!)
              } else {
                return@withContext extracted
              }
            }

        val pageCount = renderer.pageCount
        for ((progressIdx, listIdx) in targetIndices.withIndex()) {
          coroutineContext.ensureActive()
          onOcrProgress?.invoke(progressIdx + 1, targetIndices.size)

          val pageEntry = extracted[listIdx]
          val zeroBasedPage = pageEntry.pageNumber - 1
          if (zeroBasedPage !in 0 until pageCount) continue

          val ocrText =
            renderAndOcrPage(
              renderer = renderer,
              pageIndex = zeroBasedPage,
              ocrExtractor = ocrExtractor,
            )
          if (ocrText.isNotBlank()) {
            totalChars = totalChars - pageEntry.text.length + ocrText.length
            if (totalChars > maxTotalChars) {
              throw IllegalStateException("This PDF exceeds the 15 MB text limit.")
            }
            extracted[listIdx] = pageEntry.copy(text = ocrText, isScannedImage = false)
          }
        }
      } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
      } catch (error: IllegalStateException) {
        throw error
      } catch (_: Throwable) {
        // Keep whatever PdfBox extracted if PdfRenderer or OCR fails on a malformed PDF page.
      } finally {
        ocrExtractor.close()
        runCatching { renderer?.close() }
        runCatching { pfd?.close() }
        runCatching { tempCopy?.delete() }
      }

      extracted
    }

  private suspend fun renderAndOcrPage(
    renderer: PdfRenderer,
    pageIndex: Int,
    ocrExtractor: OcrPageExtractor,
  ): String {
    val pdfPage = renderer.openPage(pageIndex)
    var bitmap: Bitmap? = null
    return try {
      val baseW = pdfPage.width.coerceAtLeast(1)
      val baseH = pdfPage.height.coerceAtLeast(1)
      val desiredScale = 2.0f
      val maxDim = maxOf(baseW, baseH) * desiredScale
      val scale =
        if (maxDim > MAX_OCR_RENDER_DIM) {
          MAX_OCR_RENDER_DIM.toFloat() / maxOf(baseW, baseH).toFloat()
        } else {
          desiredScale
        }
      val targetW = (baseW * scale).toInt().coerceAtLeast(1)
      val targetH = (baseH * scale).toInt().coerceAtLeast(1)

      bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
      bitmap.eraseColor(Color.WHITE)
      pdfPage.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

      runCatching { ocrExtractor.extractTextFromBitmap(bitmap, rotationDegrees = 0) }
        .getOrDefault("")
    } finally {
      bitmap?.takeIf { !it.isRecycled }?.recycle()
      runCatching { pdfPage.close() }
    }
  }

  private fun validateCropBounds(
    topCropFraction: Float,
    bottomCropFraction: Float,
    skipTopLines: Int,
    skipBottomLines: Int,
  ) {
    require(topCropFraction in 0f..<1f) { "topCropFraction must be in [0, 1): $topCropFraction" }
    require(bottomCropFraction in 0f..<1f) {
      "bottomCropFraction must be in [0, 1): $bottomCropFraction"
    }
    require(topCropFraction + bottomCropFraction < 1f) {
      "Combined crop fractions must be < 1.0"
    }
    require(skipTopLines >= 0 && skipBottomLines >= 0) {
      "Line crop overrides must be non-negative"
    }
  }

  private fun createMemoryUsageSetting(appContext: Context): MemoryUsageSetting {
    val scratchDir = File(appContext.cacheDir, SCRATCH_DIR_NAME).apply { mkdirs() }
    return MemoryUsageSetting.setupTempFileOnly().setTempDir(scratchDir)
  }

  private suspend fun extractFromDocument(
    document: PDDocument,
    topCropFraction: Float,
    bottomCropFraction: Float,
    skipTopLines: Int,
    skipBottomLines: Int,
    maxTotalChars: Int = MAX_EXTRACTED_TEXT_CHARS,
  ): List<ExtractedPdfPage> {
    val totalPages = document.numberOfPages
    if (totalPages <= 0) return emptyList()

    val outlineTitlesByPage = extractOutlineTitlesByPage(document)
    val pages = ArrayList<ExtractedPdfPage>(totalPages)
    val stripper = GlyphCollectorStripper()
    var totalChars = 0

    for (pageNumber in 1..totalPages) {
      coroutineContext.ensureActive()

      stripper.clear()
      stripper.startPage = pageNumber
      stripper.endPage = pageNumber
      stripper.writeText(document, noOpWriter)

      val pdPage = document.getPage(pageNumber - 1)
      val box = pdPage.cropBox ?: pdPage.mediaBox
      val rotated = pdPage.rotation == 90 || pdPage.rotation == 270
      val fallbackWidth = if (rotated) box.height else box.width
      val fallbackHeight = if (rotated) box.width else box.height

      val glyphs = stripper.glyphs
      val pageWidth = glyphs.firstOrNull { it.pageWidth > 0f }?.pageWidth ?: fallbackWidth
      val pageHeight = glyphs.firstOrNull { it.pageHeight > 0f }?.pageHeight ?: fallbackHeight

      val minY = pageHeight * topCropFraction
      val maxY = pageHeight * (1f - bottomCropFraction)

      val croppedGlyphs =
        glyphs.filter { glyph ->
          glyph.unicode.isNotEmpty() && glyph.yDirAdj >= minY && glyph.yDirAdj <= maxY
        }

      val orderedLines =
        extractReadingOrderLines(
          glyphs = croppedGlyphs,
          pageWidth = pageWidth,
          skipTopLines = skipTopLines,
          skipBottomLines = skipBottomLines,
          outlineTitles = outlineTitlesByPage[pageNumber].orEmpty(),
        )

      val pageText = TextCleanupHelper.joinLines(orderedLines)
      totalChars += pageText.length
      if (totalChars > maxTotalChars) {
        throw IllegalStateException("This PDF exceeds the 15 MB text limit.")
      }
      val printableCount = pageText.count { !it.isWhitespace() && !it.isISOControl() }

      pages.add(
        ExtractedPdfPage(
          pageNumber = pageNumber,
          text = pageText,
          isScannedImage = printableCount < MIN_PRINTABLE_CHARS,
        ),
      )
    }
    return pages
  }

  private fun extractReadingOrderLines(
    glyphs: List<TextPosition>,
    pageWidth: Float,
    skipTopLines: Int,
    skipBottomLines: Int,
    outlineTitles: Set<String> = emptySet(),
  ): List<String> {
    if (glyphs.isEmpty()) return emptyList()

    val bodyFontSizes =
      glyphs.mapNotNull { g ->
        if (g.unicode.any { !it.isWhitespace() } && g.fontSizeInPt > 0f) g.fontSizeInPt else null
      }.sorted()
    val bodyMedianFontSizePt =
      if (bodyFontSizes.size >= MIN_BODY_GLYPHS_FOR_FONT_HEADING) {
        bodyFontSizes[bodyFontSizes.size / 2]
      } else {
        0f
      }

    val sortedByYThenX =
      glyphs.sortedWith(compareBy<TextPosition> { it.yDirAdj }.thenBy { it.xDirAdj })

    val rows = mutableListOf<MutableList<TextPosition>>()
    for (glyph in sortedByYThenX) {
      val currentRow = rows.lastOrNull()
      if (currentRow == null) {
        rows.add(mutableListOf(glyph))
      } else {
        val rowY = currentRow.first().yDirAdj
        val tolerance = maxOf(glyph.heightDir * 0.55f, currentRow.first().heightDir * 0.55f, 3.5f)
        if (abs(glyph.yDirAdj - rowY) <= tolerance) {
          currentRow.add(glyph)
        } else {
          rows.add(mutableListOf(glyph))
        }
      }
    }

    val segments = mutableListOf<TextSegment>()
    for (row in rows) {
      row.sortBy { it.xDirAdj }
      val avgFontSize =
        row.map { it.fontSizeInPt }.filter { it > 0f }.average().takeIf { !it.isNaN() }?.toFloat()
          ?: 10f
      val columnGapThreshold = maxOf(avgFontSize * 2.2f, pageWidth * 0.04f)

      val rowSegments = mutableListOf<MutableList<TextPosition>>()
      for (glyph in row) {
        val active = rowSegments.lastOrNull()
        if (active == null) {
          rowSegments.add(mutableListOf(glyph))
        } else {
          val prev = active.last()
          val gap = glyph.xDirAdj - (prev.xDirAdj + prev.widthDirAdj)
          if (gap > columnGapThreshold) {
            rowSegments.add(mutableListOf(glyph))
          } else {
            active.add(glyph)
          }
        }
      }

      for (segGlyphs in rowSegments) {
        val text = buildSegmentText(segGlyphs, avgFontSize).trim()
        if (text.isNotEmpty()) {
          val minX = segGlyphs.first().xDirAdj
          val lastGlyph = segGlyphs.last()
          val maxX = lastGlyph.xDirAdj + lastGlyph.widthDirAdj
          val avgY = segGlyphs.map { it.yDirAdj }.average().toFloat()
          val segFontSize =
            segGlyphs.mapNotNull { g ->
              if (g.unicode.any { !it.isWhitespace() } && g.fontSizeInPt > 0f) g.fontSizeInPt else null
            }.average().takeIf { !it.isNaN() }?.toFloat() ?: avgFontSize
          segments.add(
            TextSegment(
              minX = minX,
              maxX = maxX,
              y = avgY,
              text = text,
              fontSizeInPt = segFontSize,
            ),
          )
        }
      }
    }

    if (segments.isEmpty()) return emptyList()

    val orderedSegments = sortColumnsReadingOrder(segments, pageWidth)
    val lines =
      orderedSegments.map { seg ->
        formatPdfHeadingLine(
          line = seg.text,
          lineFontSizePt = seg.fontSizeInPt,
          bodyMedianFontSizePt = bodyMedianFontSizePt,
          outlineTitles = outlineTitles,
        )
      }

    val startIdx = skipTopLines.coerceAtMost(lines.size)
    val endIdx = (lines.size - skipBottomLines).coerceAtLeast(startIdx)
    return lines.subList(startIdx, endIdx)
  }

  private fun extractOutlineTitlesByPage(document: PDDocument): Map<Int, Set<String>> {
    val root = runCatching { document.documentCatalog?.documentOutline }.getOrNull() ?: return emptyMap()
    val result = HashMap<Int, MutableSet<String>>()
    val visited = IdentityHashMap<PDOutlineItem, Boolean>()
    var seenCount = 0

    fun walk(startItem: PDOutlineItem?, depth: Int) {
      var item = startItem
      while (item != null && depth <= MAX_OUTLINE_DEPTH && seenCount < MAX_OUTLINE_ITEMS) {
        if (visited.put(item, true) != null) break
        seenCount++
        val title = runCatching { item.title?.trim() }.getOrNull()
        if (!title.isNullOrEmpty() && title.length <= MAX_HEADING_CHARS) {
          val page = runCatching { item.findDestinationPage(document) }.getOrNull()
          val pageIdx = if (page != null) document.pages.indexOf(page) else -1
          if (pageIdx >= 0) {
            result.getOrPut(pageIdx + 1) { HashSet() }.add(normalizeHeadingKey(title))
          }
        }
        walk(runCatching { item.firstChild }.getOrNull(), depth + 1)
        item = runCatching { item.nextSibling }.getOrNull()
      }
    }

    walk(runCatching { root.firstChild }.getOrNull(), depth = 1)
    return result
  }

  internal fun normalizeHeadingKey(raw: String): String =
    raw.trim()
      .replace(whitespaceRegex, " ")
      .trimEnd('.', ':', ';', ',')
      .lowercase(Locale.ROOT)

  internal fun formatPdfHeadingLine(
    line: String,
    lineFontSizePt: Float,
    bodyMedianFontSizePt: Float,
    outlineTitles: Set<String> = emptySet(),
  ): String {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.startsWith("#")) return trimmed
    if (trimmed.length > MAX_HEADING_CHARS) return trimmed
    if (TextCleanupHelper.standalonePageNumberRegex.matches(trimmed)) return trimmed
    if (TextCleanupHelper.sceneDividerRegex.matches(trimmed)) return trimmed
    if (trimmed.none { it.isLetter() }) return trimmed
    if (trimmed.endsWith(',') || trimmed.endsWith(';')) return trimmed

    val matchesOutline =
      outlineTitles.isNotEmpty() && normalizeHeadingKey(trimmed) in outlineTitles
    val matchesChapterPattern =
      !trimmed.endsWith('.') && pdfChapterPatternRegex.containsMatchIn(trimmed)
    val wordCount = trimmed.split(whitespaceRegex).count { it.isNotEmpty() }
    val isLargerFontHeading =
      bodyMedianFontSizePt > 0f &&
        lineFontSizePt >= bodyMedianFontSizePt * HEADING_FONT_RATIO &&
        trimmed.length >= 2 &&
        wordCount <= 12 &&
        !trimmed.endsWith('.')

    return if (matchesOutline || matchesChapterPattern || isLargerFontHeading) {
      "# $trimmed"
    } else {
      trimmed
    }
  }

  private fun sortColumnsReadingOrder(
    segments: List<TextSegment>,
    pageWidth: Float,
  ): List<TextSegment> {
    if (pageWidth <= 0f) return segments.sortedWith(compareBy<TextSegment> { it.y }.thenBy { it.minX })

    val midX = pageWidth * 0.5f
    val gutterHalf = pageWidth * 0.03f

    val left = mutableListOf<TextSegment>()
    val right = mutableListOf<TextSegment>()
    val fullWidth = mutableListOf<TextSegment>()

    for (seg in segments) {
      when {
        seg.maxX <= midX + gutterHalf -> left.add(seg)
        seg.minX >= midX - gutterHalf -> right.add(seg)
        else -> fullWidth.add(seg)
      }
    }

    val isTwoColumn = left.size >= 3 && right.size >= 3
    if (!isTwoColumn) {
      return segments.sortedWith(compareBy<TextSegment> { it.y }.thenBy { it.minX })
    }

    val firstColumnY = minOf(left.minOf { it.y }, right.minOf { it.y })
    val comparator = compareBy<TextSegment> { it.y }.thenBy { it.minX }

    val topFullWidth = fullWidth.filter { it.y < firstColumnY }.sortedWith(comparator)
    val bottomFullWidth = fullWidth.filter { it.y >= firstColumnY }.sortedWith(comparator)

    return buildList(segments.size) {
      addAll(topFullWidth)
      addAll(left.sortedWith(comparator))
      addAll(right.sortedWith(comparator))
      addAll(bottomFullWidth)
    }
  }

  private fun buildSegmentText(glyphs: List<TextPosition>, fallbackFontSize: Float): String {
    val sb = StringBuilder(glyphs.size + 8)
    var prev: TextPosition? = null
    for (glyph in glyphs) {
      val unicode = glyph.unicode
      if (unicode.isEmpty()) continue
      if (prev != null) {
        val gap = glyph.xDirAdj - (prev.xDirAdj + prev.widthDirAdj)
        val spaceThreshold =
          if (prev.widthOfSpace > 0f) {
            minOf(prev.widthOfSpace * 0.45f, fallbackFontSize * 0.3f)
          } else {
            fallbackFontSize * 0.18f
          }
        if (gap > spaceThreshold && !sb.endsWith(" ") && !unicode.startsWith(" ")) {
          sb.append(' ')
        }
      }
      sb.append(unicode)
      prev = glyph
    }
    return sb.toString()
  }

  private data class TextSegment(
    val minX: Float,
    val maxX: Float,
    val y: Float,
    val text: String,
    val fontSizeInPt: Float = 0f,
  )

  private class GlyphCollectorStripper : PDFTextStripper() {
    val glyphs = mutableListOf<TextPosition>()

    init {
      sortByPosition = false
    }

    fun clear() {
      glyphs.clear()
    }

    override fun processTextPosition(text: TextPosition?) {
      if (text != null) {
        glyphs.add(text)
      }
    }
  }
}
