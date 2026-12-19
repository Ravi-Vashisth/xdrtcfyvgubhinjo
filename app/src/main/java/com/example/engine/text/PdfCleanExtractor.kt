package com.example.engine.text

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.Writer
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
  private const val MIN_PRINTABLE_CHARS = 10
  private const val SCRATCH_DIR_NAME = "pdfbox_scratch"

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
  ): List<ExtractedPdfPage> {
    val totalPages = document.numberOfPages
    if (totalPages <= 0) return emptyList()

    val pages = ArrayList<ExtractedPdfPage>(totalPages)
    val stripper = GlyphCollectorStripper()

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
        )

      val pageText = joinLines(orderedLines)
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
  ): List<String> {
    if (glyphs.isEmpty()) return emptyList()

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
          segments.add(TextSegment(minX = minX, maxX = maxX, y = avgY, text = text))
        }
      }
    }

    if (segments.isEmpty()) return emptyList()

    val orderedSegments = sortColumnsReadingOrder(segments, pageWidth)
    val lines = orderedSegments.map { it.text }

    val startIdx = skipTopLines.coerceAtMost(lines.size)
    val endIdx = (lines.size - skipBottomLines).coerceAtLeast(startIdx)
    return lines.subList(startIdx, endIdx)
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

  private const val SCENE_BREAK_MARKER = "[[SCENE_BREAK]]"
  private val pdfHyphenBreakRegex = Regex("""([a-zA-Z]+)-\s*\n\s*([a-zA-Z]+)""")
  private val standalonePageNumberRegex =
    Regex("""(?im)^\s*(?:page\s+\d+(?:\s+of\s+\d+)?|-\s*\d+\s*-)\s*$""")
  private val tocDotLeaderRegex = Regex("""(?m)\.?\s*\.{2,}\s*\d+\s*$""")
  private val sceneDividerRegex = Regex("""(?m)^\s*(?:(?:\*\s*){3,}|-{3,}|={3,}|_{3,})\s*$""")
  private val bulletOrListLineRegex =
    Regex("""^\s*(?:[-*•]\s+|\d+[.)]\s+)""")
  private val clearHeadingLineRegex =
    Regex("""^\s*(?:#{1,6}\s+|(?:Chapter|Part|Act|Book|Section)\b)""", RegexOption.IGNORE_CASE)
  private val sentenceTerminatorSet = charArrayOf('.', '?', '!', '।', '॥', ':')
  private val trailingClosersSet = charArrayOf('"', '\u201D', '\'', '\u2019', ')', ']')
  private val protectedAbbrevSet =
    setOf(
      "mr.", "mrs.", "ms.", "dr.", "prof.", "sr.", "jr.", "st.",
      "vs.", "e.g.", "i.e.", "etc.", "fig.", "figs.", "eq.", "eqs.",
      "ch.", "pp.", "p.", "no.", "vol.", "dept.", "approx.",
    )

  private fun joinLines(lines: List<String>): String {
    if (lines.isEmpty()) return ""
    val paragraphs = mutableListOf<String>()
    val current = StringBuilder()

    fun flushCurrent() {
      if (current.isNotEmpty()) {
        paragraphs.add(current.toString().trim())
        current.clear()
      }
    }

    for (rawLine in lines) {
      val line = rawLine.trim()
      if (line.isEmpty()) {
        flushCurrent()
        continue
      }
      if (standalonePageNumberRegex.matches(line)) continue

      val cleanedLine =
        when {
          sceneDividerRegex.matches(line) -> SCENE_BREAK_MARKER
          else -> tocDotLeaderRegex.replace(line, "").trim()
        }
      if (cleanedLine.isEmpty()) continue

      if (cleanedLine == SCENE_BREAK_MARKER) {
        flushCurrent()
        paragraphs.add(SCENE_BREAK_MARKER)
        continue
      }

      if (isClearHeading(cleanedLine)) {
        flushCurrent()
        paragraphs.add(cleanedLine)
        continue
      }

      if (bulletOrListLineRegex.containsMatchIn(cleanedLine)) {
        flushCurrent()
        current.append(cleanedLine)
        continue
      }

      if (current.isEmpty()) {
        current.append(cleanedLine)
      } else if (current.endsWith("-") && cleanedLine.firstOrNull()?.isLetter() == true) {
        // Rejoin hyphenated words split across PDF line wraps
        current.deleteCharAt(current.length - 1)
        current.append(cleanedLine)
      } else if (shouldStartNewParagraph(current.toString(), cleanedLine)) {
        flushCurrent()
        current.append(cleanedLine)
      } else {
        current.append(' ').append(cleanedLine)
      }
    }
    flushCurrent()
    return pdfHyphenBreakRegex.replace(paragraphs.joinToString("\n\n"), "$1$2").trim()
  }

  private fun isClearHeading(line: String): Boolean {
    if (clearHeadingLineRegex.containsMatchIn(line) && line.length <= 80 && !line.endsWith(",")) {
      return true
    }
    if (line.length in 2..80 && !line.endsWith(",") && !line.endsWith(";") && !line.endsWith(".")) {
      var letters = 0
      var allUpper = true
      var i = 0
      while (i < line.length) {
        val cp = line.codePointAt(i)
        i += Character.charCount(cp)
        if (Character.isLetter(cp)) {
          letters++
          if (!Character.isUpperCase(cp)) {
            allUpper = false
            break
          }
        }
      }
      if (allUpper && letters >= 2) return true
    }
    return false
  }

  private fun endsWithSentenceTerminator(line: String): Boolean {
    var idx = line.length - 1
    while (idx >= 0 && (line[idx].isWhitespace() || line[idx] in trailingClosersSet)) {
      idx--
    }
    if (idx < 0) return false
    val last = line[idx]
    if (last !in sentenceTerminatorSet) return false
    if (last == '.') {
      val token = line.substring(0, idx + 1).substringAfterLast(' ').lowercase()
      if (token in protectedAbbrevSet || token.endsWith("e.g.") || token.endsWith("i.e.")) {
        return false
      }
    }
    return true
  }

  private fun shouldStartNewParagraph(prevLineRaw: String, nextLine: String): Boolean {
    if (bulletOrListLineRegex.containsMatchIn(nextLine) || isClearHeading(nextLine)) return true
    val prevLine = prevLineRaw.trim()
    if (prevLine.isEmpty()) return false
    if (!endsWithSentenceTerminator(prevLine)) return false
    val nextFirst = nextLine.firstOrNull() ?: return false
    val nextStartsParagraph = nextFirst.isUpperCase() || nextFirst in '\u0900'..'\u097F'
    return prevLine.endsWith(':') || (nextStartsParagraph && prevLine.length < 58)
  }

  private data class TextSegment(
    val minX: Float,
    val maxX: Float,
    val y: Float,
    val text: String,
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
