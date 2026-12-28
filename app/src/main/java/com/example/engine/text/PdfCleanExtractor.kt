package com.example.engine.text

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.example.SessionTraceLogger
import com.example.engine.speech.FolioBooksLoader
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.IOException
import java.io.Writer
import java.util.IdentityHashMap
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ExtractedPdfPage(
  val pageNumber: Int,
  val text: String,
  val isScannedImage: Boolean,
  val ocrReason: String? = null,
  val tableRects: List<RectF> = emptyList(),
)

/**
 * Memory-bounded, coordinate-aware PDF extractor built on PdfBox-Android (Apache-2.0).
 *
 * Strips running headers/footers via vertical coordinate cropping, detects 2-column academic
 * layouts for top-to-bottom column reading order, and flags image-only pages (< 10 printable
 * chars) for ML Kit OCR fallback.
 */
object PdfCleanExtractor {

  private const val TAG = "PdfCleanExtractor"
  const val DEFAULT_TOP_CROP_FRACTION = 0.08f
  const val DEFAULT_BOTTOM_CROP_FRACTION = 0.08f
  const val MIN_PRINTABLE_CHARS = 10
  const val MAX_EXTRACTED_TEXT_CHARS = 15_000_000
  internal const val MAX_OCR_RENDER_DIM = OcrPageExtractor.MAX_IMAGE_DIM_PX
  private const val MIN_OCR_SHORT_SIDE_PX = 1200
  private const val SCRATCH_DIR_NAME = "pdfbox_scratch"
  private const val HEADING_FONT_RATIO = 1.22f
  private const val MAX_HEADING_CHARS = 80
  private const val MAX_OUTLINE_TITLE_CHARS = 160
  private const val MAX_BOLD_HEADING_CHARS = 64
  private const val MIN_BODY_GLYPHS_FOR_FONT_HEADING = 40
  private const val MAX_OUTLINE_DEPTH_SAFETY = 32
  private const val MAX_OUTLINE_ITEMS = 500
  private val legacyHindiFontRegex =
    Regex(
      """(?i)(?:krutidev|kruti[\s_\-]*dev|devlys|chanakya|shree[\s_\-]*dev|shivaji|akruti|walkman|dv[\s_\-]*tt|dvbw|aps[\s_\-]*c[\s_\-]*dv|aps[\s_\-]*dv|kundli|surekh|susha|gargi|amar[\s_\-]*hindi|bhaskar|baraha|agra|priyanka|priya)""",
    )
  private val boldFontNameRegex = Regex("""(?i)(?:bold|semibold|demi|black|heavy)""")
  private val pdfChapterPatternRegex =
    Regex(
      """^\s*(?:chapter\b|prologue\b|epilogue\b|preface\b|introduction\b|foreword\b|(?:conclusion|afterword|glossary|bibliography|acknowledgements?|dedication)(?:\s*[:\-–—]|\s*$)|appendix(?:\s+(?:[a-z]|\d+|[ivxlcdm]+))?(?:\s*[:\-–—]|\s*$)|(?:part|book|act|volume|lesson|module|canto)\s+(?:\d+|[ivxlcdm]+|one|two|three|four|five|six|seven|eight|nine|ten)\b|unit\s+\d+\b|section\s+\d+(?:\.\d+)*\b|(?:अध्याय|प्रस्तावना|उपसंहार|भाग|खंड|सर्ग|कांड|परिच्छेद|प्रकरण|इकाई|पाठ|भूमिका|आमुख|परिशिष्ट)(?:\s*[\d०-९]*\s*$|\s*[:\-–—]|\s+[\d०-९]+))""",
      RegexOption.IGNORE_CASE,
    )
  private val standaloneRomanOnlyRegex =
    Regex("""^\s*(?:[IVXL]\.|(?=[IVXL]{2,})L?X{0,3}(?:IX|IV|V?I{0,3})\.?)\s*$""")
  private val romanWithTitleRegex =
    Regex("""^\s*(?:[IVXL]|(?=[IVXL]{2,})L?X{0,3}(?:IX|IV|V?I{0,3}))(?:\.|\s*[:\-–—])\s+([\p{Lu}\u0900-\u097F][^\n]{1,70})$""")
  private val numberedHeadingRegex =
    Regex("""^\s*(\d{1,3})\.\s+([\p{Lu}\u0900-\u097F][^\n]{1,70})$""")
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
          ?: throw IOException("Unable to open PDF input stream for URI: $uri")

      try {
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
      } catch (ce: CancellationException) {
        throw ce
      } catch (error: InvalidPasswordException) {
        SessionTraceLogger.error("Pdf", error, detail = "password_protected")
        throw IllegalStateException("This PDF is password-protected and cannot be imported.", error)
      } catch (error: IllegalStateException) {
        SessionTraceLogger.error("Pdf", error)
        throw error
      } catch (error: Throwable) {
        Log.e(TAG, "Failed to extract PDF from URI $uri", error)
        SessionTraceLogger.error("Pdf", error)
        throw IllegalStateException(formatPdfError(error), error)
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
      var firstOcrError: Throwable? = null
      var ocrSuccessCount = 0
      var ocrAttemptCount = 0
      val ocrExtractor = OcrPageExtractor()
      if (OcrPageExtractor.getInstalledOcrRepair() == null) {
        val loaded =
          FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(appContext)
        OcrPageExtractor.installOcrRepair(loaded.ocrRepair)
      }

      try {
        pfd =
          runCatching { appContext.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            ?: run {
              val copied = File.createTempFile("folio_ocr_", ".pdf", appContext.cacheDir)
              tempCopy = copied
              val input =
                appContext.contentResolver.openInputStream(uri)
                  ?: throw IOException("Unable to open PDF stream for offline OCR.")
              input.use { stream ->
                copied.outputStream().use { output -> stream.copyTo(output) }
              }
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
                val input =
                  appContext.contentResolver.openInputStream(uri)
                    ?: throw IOException("Unable to open PDF stream for offline OCR.")
                input.use { stream ->
                  copied.outputStream().use { output -> stream.copyTo(output) }
                }
                pfd = ParcelFileDescriptor.open(copied, ParcelFileDescriptor.MODE_READ_ONLY)
                PdfRenderer(pfd!!)
              } else {
                throw IOException("PDF renderer could not open this file for OCR.")
              }
            }

        val pageCount = renderer.pageCount
        for ((progressIdx, listIdx) in targetIndices.withIndex()) {
          coroutineContext.ensureActive()
          onOcrProgress?.invoke(progressIdx + 1, targetIndices.size)

          val pageEntry = extracted[listIdx]
          val zeroBasedPage = pageEntry.pageNumber - 1
          if (zeroBasedPage !in 0 until pageCount) continue

          ocrAttemptCount++
          val ocrText =
            try {
              renderAndOcrPage(
                renderer = renderer,
                pageIndex = zeroBasedPage,
                ocrExtractor = ocrExtractor,
                tableRects = pageEntry.tableRects,
              )
            } catch (ce: CancellationException) {
              throw ce
            } catch (error: Throwable) {
              Log.e(TAG, "Offline OCR failed on PDF page ${pageEntry.pageNumber}", error)
              SessionTraceLogger.error("Pdf", error, detail = "ocr_page=${pageEntry.pageNumber}")
              if (firstOcrError == null) firstOcrError = error
              ""
            }
          if (ocrText.isNotBlank()) {
            ocrSuccessCount++
            totalChars = totalChars - pageEntry.text.length + ocrText.length
            if (totalChars > maxTotalChars) {
              throw IllegalStateException("This PDF exceeds the 15 MB text limit.")
            }
            extracted[listIdx] =
              pageEntry.copy(
                text = OcrPageExtractor.cleanOcrText(ocrText),
                isScannedImage = false,
                ocrReason = null,
              )
          } else if (pageEntry.ocrReason != null) {
            // Never keep legacy-font or broken-ToUnicode gibberish when OCR returned empty.
            totalChars -= pageEntry.text.length
            extracted[listIdx] = pageEntry.copy(text = "")
          }
        }
        val err = firstOcrError
        if (err != null && ocrAttemptCount > 0 && ocrSuccessCount == 0 && extracted.all { it.text.isBlank() }) {
          throw IllegalStateException(OcrPageExtractor.formatOcrError(err), err)
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (error: IllegalStateException) {
        throw error
      } catch (error: Throwable) {
        Log.e(TAG, "PDF OCR pipeline failed for $uri", error)
        SessionTraceLogger.error("Pdf", error, detail = "ocr_pipeline")
        if (extracted.all { it.text.isBlank() || it.ocrReason != null }) {
          throw IllegalStateException(formatPdfError(error), error)
        }
      } finally {
        ocrExtractor.close()
        runCatching { renderer?.close() }
        runCatching { pfd?.close() }
        runCatching { tempCopy?.delete() }
      }

      extracted
    }

  internal fun computeOcrRenderDimensions(baseWidth: Int, baseHeight: Int): Pair<Int, Int> {
    val safeW = baseWidth.coerceAtLeast(1)
    val safeH = baseHeight.coerceAtLeast(1)
    val shortSide = minOf(safeW, safeH).toFloat()
    val longSide = maxOf(safeW, safeH).toFloat()
    val desiredScale = maxOf(2.0f, MIN_OCR_SHORT_SIDE_PX.toFloat() / shortSide)
    val maxAllowedScale = MAX_OCR_RENDER_DIM.toFloat() / longSide
    val scale = minOf(desiredScale, maxAllowedScale)
    return (safeW * scale).toInt().coerceAtLeast(1) to (safeH * scale).toInt().coerceAtLeast(1)
  }

  private suspend fun renderAndOcrPage(
    renderer: PdfRenderer,
    pageIndex: Int,
    ocrExtractor: OcrPageExtractor,
    tableRects: List<RectF> = emptyList(),
  ): String {
    val pdfPage = renderer.openPage(pageIndex)
    var bitmap: Bitmap? = null
    return try {
      val baseW = pdfPage.width.coerceAtLeast(1)
      val baseH = pdfPage.height.coerceAtLeast(1)
      val (targetW, targetH) = computeOcrRenderDimensions(baseW, baseH)

      bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
      bitmap.eraseColor(Color.WHITE)
      pdfPage.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

      ocrExtractor.extractTextFromBitmap(
        bitmap = bitmap,
        rotationDegrees = 0,
        script = OcrPageExtractor.OcrScript.AUTO_HINDI_EN,
        traceSource = "PDF_PAGE",
        inputWidth = baseW,
        inputHeight = baseH,
        originalRotationDegrees = 0,
        tableRects = tableRects,
      )
    } finally {
      bitmap?.takeIf { !it.isRecycled }?.recycle()
      runCatching { pdfPage.close() }
    }
  }

  /** Classifies PDF extraction/rendering exceptions into concise, honest user-facing copy. */
  fun formatPdfError(error: Throwable): String =
    when (error) {
      is InvalidPasswordException -> "This PDF is password-protected and cannot be imported."
      is SecurityException -> "Permission denied while opening this PDF."
      is OutOfMemoryError -> "Out of memory while reading this PDF."
      is IOException -> {
        val msg = error.localizedMessage.orEmpty()
        if (msg.contains("password", ignoreCase = true) || msg.contains("encrypt", ignoreCase = true)) {
          "This PDF is password-protected and cannot be imported."
        } else {
          "This PDF is corrupted or unreadable."
        }
      }
      else -> error.localizedMessage?.takeIf { it.isNotBlank() } ?: "Unable to read this PDF."
    }

  /**
   * Detects whether a PDF page uses a legacy non-Unicode Hindi font (e.g., KrutiDev, DevLys,
   * Chanakya, Shree-Dev) or exhibits broken ToUnicode/PUA replacement encoding so offline ML Kit
   * Devanagari OCR can recover clean Unicode Hindi text.
   */
  internal fun detectOcrFallbackReason(
    pageText: String,
    fontNames: Set<String>,
  ): String? {
    val printableCount = pageText.count { !it.isWhitespace() && !it.isISOControl() }
    if (printableCount < MIN_PRINTABLE_CHARS) return "scanned"

    val hasDevanagari = pageText.any { it.code in 0x0900..0x097F }
    if (!hasDevanagari && fontNames.any { legacyHindiFontRegex.containsMatchIn(it) }) {
      return "legacy_hindi_font"
    }
    if (hasBrokenToUnicodeEncoding(pageText)) {
      return "broken_tounicode"
    }
    if (isDevanagariExtractionGarbled(pageText)) {
      return "devanagari_garble"
    }
    return null
  }

  /**
   * Pure-Kotlin detector for visual-order / broken-ToUnicode Devanagari PDF extraction artifacts
   * (e.g. "ड.ॉ वम ा ने कह,ा", "उद.ा देख ", " ःख", double spaces breaking short Hindi runs).
   * Returns `(strongHits, isGarbled)`. Never triggers on pages without Devanagari codepoints.
   */
  internal fun countDevanagariGarbleSignals(text: String): Pair<Int, Boolean> {
    if (text.isEmpty() || text.none { it in '\u0900'..'\u097F' }) return 0 to false

    var hits = 0
    // (a) Devanagari combining marks right after whitespace or ASCII/Devanagari punctuation,
    //     or (b) detached/orphaned visarga or vowel mark at start of text/token.
    for (i in text.indices) {
      val ch = text[i]
      if (!isDevanagariGarbleMark(ch)) continue
      if (i == 0) {
        hits++
        continue
      }
      val prev = text[i - 1]
      if (prev.isWhitespace() || prev in garblePunctuationBeforeMark) {
        hits++
      }
    }

    // (c) Double+ spaces breaking short Devanagari runs (e.g., "महत्वपूण  ह ।", "टे न  द.")
    val doubleSpaceBreaks = brokenDevanagariDoubleSpaceRegex.findAll(text).count()
    hits += doubleSpaceBreaks

    // (d) Illegal consecutive Devanagari dependent vowel signs (e.g., "ाी" in "हमराी")
    for (i in 1 until text.length) {
      if (isDevanagariVowelMatra(text[i]) && isDevanagariVowelMatra(text[i - 1])) {
        hits++
      }
    }

    // Malformed Devanagari token ratio
    val tokens = text.split(whitespaceRegex)
    var devaTokens = 0
    var malformedTokens = doubleSpaceBreaks
    for (token in tokens) {
      if (token.isEmpty() || token.none { it in '\u0900'..'\u097F' }) continue
      devaTokens++
      val startsWithMark = isDevanagariGarbleMark(token[0])
      var hasPunctBeforeMark = false
      var hasStackedMatra = false
      for (j in 1 until token.length) {
        if (isDevanagariGarbleMark(token[j]) && token[j - 1] in garblePunctuationBeforeMark) {
          hasPunctBeforeMark = true
          break
        }
        if (isDevanagariVowelMatra(token[j]) && isDevanagariVowelMatra(token[j - 1])) {
          hasStackedMatra = true
          break
        }
      }
      if (startsWithMark || hasPunctBeforeMark || hasStackedMatra) {
        malformedTokens++
      }
    }

    val isGarbled =
      hits >= 2 || (devaTokens >= 2 && malformedTokens * 100 >= devaTokens * 5)
    return hits to isGarbled
  }

  fun isDevanagariExtractionGarbled(text: String): Boolean =
    countDevanagariGarbleSignals(text).second

  private fun isDevanagariGarbleMark(ch: Char): Boolean {
    val c = ch.code
    return c in 0x093E..0x094C ||
      c in 0x0962..0x0963 ||
      c in 0x0901..0x0903 ||
      c == 0x093C ||
      c == 0x094D
  }

  private fun isDevanagariVowelMatra(ch: Char): Boolean =
    ch.code in 0x093E..0x094C || ch.code in 0x0962..0x0963

  private val garblePunctuationBeforeMark =
    charArrayOf('.', ',', ';', ':', '!', '?', '।', '॥', '-', '–', '—', '\'', '"', '(', '[', ')')
  // Matches double+ spaces followed by a bare 1-char Devanagari consonant fragment (never matches "है।", "में", etc.)
  private val brokenDevanagariDoubleSpaceRegex =
    Regex("""[\u0900-\u097F][ \t]{2,}[\u0915-\u0939](?:[ \t।.,!?]|$)""")

  internal fun hasBrokenToUnicodeEncoding(text: String): Boolean {
    var nonSpace = 0
    var replacementOrPua = 0
    var letters = 0
    var weirdControl = 0
    for (ch in text) {
      if (ch.isWhitespace()) continue
      nonSpace++
      val code = ch.code
      when {
        ch == '\uFFFD' || code in 0xE000..0xF8FF -> replacementOrPua++
        ch.isISOControl() -> weirdControl++
        Character.isLetter(ch) -> letters++
      }
    }
    if (nonSpace < MIN_PRINTABLE_CHARS) return false
    if (replacementOrPua >= 5 || replacementOrPua * 100 >= nonSpace * 15) return true
    if (weirdControl * 100 >= nonSpace * 15) return true
    // Purely numeric pages/tables aren't broken ToUnicode; require very low letter+digit share.
    val digits = text.count { it.isDigit() }
    val validAlnum = letters + digits
    return validAlnum * 100 < nonSpace * 25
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

      val pageFontNames = HashSet<String>()
      val croppedGlyphs =
        glyphs.mapNotNull { glyph ->
          if (glyph.unicode.isNotEmpty() && glyph.yDirAdj >= minY && glyph.yDirAdj <= maxY) {
            val fName = runCatching { glyph.font?.name }.getOrNull().orEmpty()
            if (fName.isNotEmpty()) pageFontNames.add(fName)
            val desc = runCatching { glyph.font?.fontDescriptor }.getOrNull()
            val bold =
              isBoldFontName(fName) ||
                desc?.isForceBold == true ||
                (desc?.fontWeight ?: 0f) >= 600f
            PdfGlyph(
              unicode = glyph.unicode,
              xDirAdj = glyph.xDirAdj,
              yDirAdj = glyph.yDirAdj,
              widthDirAdj = glyph.widthDirAdj,
              heightDir = glyph.heightDir,
              fontSizeInPt = glyph.fontSizeInPt,
              widthOfSpace = glyph.widthOfSpace,
              fontName = fName,
              isBold = bold,
            )
          } else {
            null
          }
        }

      val detectedTableRects = ArrayList<RectF>()
      val orderedLines =
        extractLinesFromGlyphs(
          glyphs = croppedGlyphs,
          pageWidth = pageWidth,
          skipTopLines = skipTopLines,
          skipBottomLines = skipBottomLines,
          outlineTitles = outlineTitlesByPage[pageNumber].orEmpty(),
          pageNumber = pageNumber,
          pageHeight = pageHeight,
          outTableRects = detectedTableRects,
        )

      val pageText = TextCleanupHelper.joinLines(orderedLines)
      totalChars += pageText.length
      if (totalChars > maxTotalChars) {
        throw IllegalStateException("This PDF exceeds the 15 MB text limit.")
      }
      val ocrReason = detectOcrFallbackReason(pageText, pageFontNames)
      if (ocrReason != null && SessionTraceLogger.isEnabled) {
        if (ocrReason == "devanagari_garble") {
          val (hits, _) = countDevanagariGarbleSignals(pageText)
          SessionTraceLogger.importEvent(
            "pdf_ocr_fallback",
            "page" to pageNumber,
            "reason" to ocrReason,
            "hits" to hits,
          )
        } else {
          val matchedFonts =
            pageFontNames
              .filter { legacyHindiFontRegex.containsMatchIn(it) }
              .take(3)
              .joinToString(",")
              .ifEmpty { null }
          SessionTraceLogger.importEvent(
            "pdf_page_ocr_trigger",
            "page" to pageNumber,
            "reason" to ocrReason,
            "fonts" to matchedFonts,
          )
        }
      }

      pages.add(
        ExtractedPdfPage(
          pageNumber = pageNumber,
          text = pageText,
          isScannedImage = ocrReason != null,
          ocrReason = ocrReason,
          tableRects = detectedTableRects,
        ),
      )
    }
    return pages
  }

  internal data class PdfGlyph(
    val unicode: String,
    val xDirAdj: Float,
    val yDirAdj: Float,
    val widthDirAdj: Float,
    val heightDir: Float,
    val fontSizeInPt: Float = 10f,
    val widthOfSpace: Float = 0f,
    val fontName: String = "",
    val isBold: Boolean = isBoldFontName(fontName),
  )

  private data class IndexedGlyph(
    val glyph: PdfGlyph,
    val streamOrder: Int,
  )

  private class BaseRow(first: IndexedGlyph) {
    val baseGlyphs = mutableListOf(first)
    val attachedMarks = mutableListOf<IndexedGlyph>()
    val spaceGlyphs = mutableListOf<PdfGlyph>()
    private val sortedYs = mutableListOf(first.glyph.yDirAdj)
    private val heights = mutableListOf<Float>().apply {
      if (first.glyph.heightDir > 0f) add(first.glyph.heightDir)
    }

    fun addBase(item: IndexedGlyph) {
      baseGlyphs.add(item)
      sortedYs.add(item.glyph.yDirAdj)
      if (item.glyph.heightDir > 0f) {
        heights.add(item.glyph.heightDir)
      }
    }

    // sortedByYThenX inserts yDirAdj monotonically, so the middle element is the running median.
    fun anchorY(): Float = sortedYs[sortedYs.size / 2]

    fun medianHeight(fallback: Float): Float {
      if (heights.isEmpty()) return fallback
      val sorted = heights.sorted()
      return sorted[sorted.size / 2]
    }
  }

  private data class GlyphCluster(
    val base: IndexedGlyph,
    val marks: MutableList<IndexedGlyph>,
    val text: String,
    val minX: Float,
    val maxX: Float,
    val widthOfSpace: Float,
    val fontSizeInPt: Float,
    val isBold: Boolean,
  )

  internal fun extractLinesFromGlyphs(
    glyphs: List<PdfGlyph>,
    pageWidth: Float,
    skipTopLines: Int = 0,
    skipBottomLines: Int = 0,
    outlineTitles: Set<String> = emptySet(),
    pageNumber: Int = 1,
    pageHeight: Float = 0f,
    outTableRects: MutableList<RectF>? = null,
  ): List<String> {
    if (glyphs.isEmpty()) return emptyList()

    val baseHeights =
      glyphs.mapNotNull { g ->
        if (g.unicode.any { !it.isWhitespace() } && !isCombiningMarkGlyph(g.unicode) && g.heightDir > 0f) {
          g.heightDir
        } else {
          null
        }
      }.sorted()
    val medianBaseHeight = if (baseHeights.isNotEmpty()) baseHeights[baseHeights.size / 2] else 0f

    val bodyFontSizes =
      glyphs.mapNotNull { g ->
        if (g.unicode.any { !it.isWhitespace() } && !isCombiningMarkGlyph(g.unicode) && g.fontSizeInPt > 0f) {
          g.fontSizeInPt
        } else {
          null
        }
      }.sorted()
    val bodyMedianFontSizePt =
      if (bodyFontSizes.size >= MIN_BODY_GLYPHS_FOR_FONT_HEADING) {
        bodyFontSizes[bodyFontSizes.size / 2]
      } else {
        0f
      }

    val normalizedGlyphs =
      glyphs.map { g ->
        val clean = normalizeLigatures(g.unicode)
        if (clean === g.unicode) g else g.copy(unicode = clean)
      }
    val indexed = mutableListOf<IndexedGlyph>()
    val spaceGlyphs = mutableListOf<PdfGlyph>()
    for ((idx, g) in normalizedGlyphs.withIndex()) {
      if (g.unicode.isBlank()) {
        if (g.widthDirAdj >= 0.5f || g.unicode.any { it == ' ' || it == '\u00A0' || it == '\u2002' || it == '\u2003' }) {
          spaceGlyphs.add(g)
        }
      } else {
        indexed.add(IndexedGlyph(g, idx))
      }
    }
    if (indexed.isEmpty()) return emptyList()

    val baseGlyphs = mutableListOf<IndexedGlyph>()
    val markGlyphs = mutableListOf<IndexedGlyph>()
    for (item in indexed) {
      if (isMarkOrTinyOrphan(item.glyph, medianBaseHeight)) {
        markGlyphs.add(item)
      } else {
        baseGlyphs.add(item)
      }
    }
    // Never emit phantom rows for marks alone when a page has zero real base glyphs.
    if (baseGlyphs.isEmpty()) return emptyList()

    val sortedBase =
      baseGlyphs.sortedWith(
        compareBy<IndexedGlyph> { it.glyph.yDirAdj }
          .thenBy { it.glyph.xDirAdj }
          .thenBy { it.streamOrder },
      )

    val rows = mutableListOf<BaseRow>()
    for (item in sortedBase) {
      val currentRow = rows.lastOrNull()
      if (currentRow == null) {
        rows.add(BaseRow(item))
      } else {
        val rowY = currentRow.anchorY()
        val refH = maxOf(item.glyph.heightDir, currentRow.medianHeight(medianBaseHeight), medianBaseHeight)
        val tolerance = maxOf(refH * 0.55f, 3.5f)
        if (abs(item.glyph.yDirAdj - rowY) <= tolerance) {
          currentRow.addBase(item)
        } else {
          rows.add(BaseRow(item))
        }
      }
    }

    for (mark in markGlyphs) {
      val targetRow = findBestRowForMark(mark.glyph, rows, medianBaseHeight)
      targetRow?.attachedMarks?.add(mark)
    }
    for (space in spaceGlyphs) {
      val targetRow =
        rows.minByOrNull { abs(it.anchorY() - space.yDirAdj) }
          ?.takeIf { row ->
            val refH = maxOf(row.medianHeight(medianBaseHeight), medianBaseHeight, space.fontSizeInPt, 8f)
            abs(row.anchorY() - space.yDirAdj) <= maxOf(refH * 0.65f, 4f)
          }
      targetRow?.spaceGlyphs?.add(space)
    }

    val segments = mutableListOf<TextSegment>()
    for (row in rows) {
      val orderedBases =
        row.baseGlyphs.sortedWith(
          compareBy<IndexedGlyph> { it.glyph.xDirAdj }.thenBy { it.streamOrder },
        )
      val avgFontSize =
        orderedBases.map { it.glyph.fontSizeInPt }
          .filter { it > 0f }
          .average()
          .takeIf { !it.isNaN() }
          ?.toFloat() ?: 10f
      val lineH = maxOf(row.medianHeight(medianBaseHeight), medianBaseHeight, avgFontSize, 8f)
      val clusters = buildRowClusters(orderedBases, row.attachedMarks, lineH)
      if (clusters.isEmpty()) continue

      val columnGapThreshold = maxOf(avgFontSize * 2.2f, pageWidth * 0.04f)
      val rowSegments = mutableListOf<MutableList<GlyphCluster>>()
      for (cluster in clusters) {
        val active = rowSegments.lastOrNull()
        if (active == null) {
          rowSegments.add(mutableListOf(cluster))
        } else {
          val prev = active.last()
          val gap = cluster.minX - prev.maxX
          if (gap > columnGapThreshold) {
            rowSegments.add(mutableListOf(cluster))
          } else {
            active.add(cluster)
          }
        }
      }

      for (segClusters in rowSegments) {
        val text = buildClusterSegmentText(segClusters, avgFontSize, row.spaceGlyphs).trim()
        if (text.isEmpty() || text.none { !isMarkChar(it) && Character.isLetterOrDigit(it) || it in "-–—*•" }) {
          continue
        }
        val minX = segClusters.first().minX
        val maxX = segClusters.last().maxX
        val avgY = segClusters.map { it.base.glyph.yDirAdj }.average().toFloat()
        val segFontSize =
          segClusters.mapNotNull { c ->
            if (c.fontSizeInPt > 0f) c.fontSizeInPt else null
          }.average().takeIf { !it.isNaN() }?.toFloat() ?: avgFontSize
        val boldCount = segClusters.count { it.isBold }
        val isBoldSeg = segClusters.isNotEmpty() && boldCount * 5 >= segClusters.size * 4
        val baseAlnumCount = text.count { !isMarkChar(it) && Character.isLetterOrDigit(it) }
        segments.add(
          TextSegment(
            minX = minX,
            maxX = maxX,
            y = avgY,
            text = text,
            fontSizeInPt = segFontSize,
            isBold = isBoldSeg,
            baseLetterOrDigitCount = baseAlnumCount,
          ),
        )
      }
    }

    if (segments.isEmpty()) return emptyList()

    val orderedSegments =
      sortColumnsReadingOrder(
        segments = segments,
        pageWidth = pageWidth,
        pageNumber = pageNumber,
        pageHeight = pageHeight,
        outTableRects = outTableRects,
      )
    val lines = ArrayList<String>(orderedSegments.size)
    var i = 0
    while (i < orderedSegments.size) {
      val seg = orderedSegments[i]
      val mergedOutline =
        if (outlineTitles.isNotEmpty()) {
          tryMergeWrappedOutlineHeading(orderedSegments, i, outlineTitles)
        } else {
          null
        }
      if (mergedOutline != null) {
        val (mergedText, consumedCount) = mergedOutline
        lines.add("# $mergedText")
        i += consumedCount
      } else {
        lines.add(
          formatPdfHeadingLine(
            line = seg.text,
            lineFontSizePt = seg.fontSizeInPt,
            bodyMedianFontSizePt = bodyMedianFontSizePt,
            outlineTitles = outlineTitles,
            isBoldLine = seg.isBold,
          ),
        )
        i++
      }
    }

    val startIdx = skipTopLines.coerceAtMost(lines.size)
    val endIdx = (lines.size - skipBottomLines).coerceAtLeast(startIdx)
    return lines.subList(startIdx, endIdx)
  }

  private fun tryMergeWrappedOutlineHeading(
    orderedSegments: List<TextSegment>,
    startIndex: Int,
    outlineTitles: Set<String>,
  ): Pair<String, Int>? {
    val first = orderedSegments[startIndex]
    val firstTrimmed = first.text.trim()
    val firstKey = normalizeHeadingKey(firstTrimmed)
    if (firstKey.isEmpty() || firstKey in outlineTitles) return null
    if (firstKey.length < 6 || !firstKey.contains(' ')) return null
    if (outlineTitles.none { it.startsWith("$firstKey ") }) return null

    var combined = firstTrimmed
    for (extra in 1..2) {
      val next = orderedSegments.getOrNull(startIndex + extra) ?: break
      val nextText = next.text.trim()
      if (nextText.isEmpty()) break
      combined = "$combined $nextText"
      val combinedKey = normalizeHeadingKey(combined)
      if (combinedKey in outlineTitles && combined.length <= MAX_OUTLINE_TITLE_CHARS) {
        return combined to (extra + 1)
      }
      if (outlineTitles.none { it.startsWith("$combinedKey ") }) break
    }
    return null
  }

  private fun findBestRowForMark(
    mark: PdfGlyph,
    rows: List<BaseRow>,
    medianBaseHeight: Float,
  ): BaseRow? {
    var bestRow: BaseRow? = null
    var bestScore = Float.MAX_VALUE
    val mLeft = mark.xDirAdj
    val mRight = mark.xDirAdj + mark.widthDirAdj
    val isAbove = isAboveBaselineMark(mark.unicode)
    val isBelow = isBelowBaselineMark(mark.unicode)

    for (row in rows) {
      val rowY = row.anchorY()
      val lineH = maxOf(row.medianHeight(medianBaseHeight), medianBaseHeight, mark.fontSizeInPt, 8f)
      if (mark.yDirAdj < rowY - lineH * 1.15f || mark.yDirAdj > rowY + lineH * 0.65f) {
        continue
      }

      var minHorizDist = Float.MAX_VALUE
      for (item in row.baseGlyphs) {
        val bLeft = item.glyph.xDirAdj
        val bRight = item.glyph.xDirAdj + item.glyph.widthDirAdj
        val d =
          when {
            mRight < bLeft -> bLeft - mRight
            mLeft > bRight -> mLeft - bRight
            else -> 0f
          }
        if (d < minHorizDist) {
          minHorizDist = d
          if (d == 0f) break
        }
      }
      if (minHorizDist > lineH * 3.0f) continue

      val bodyTop = rowY - lineH * 0.65f
      val bodyBottom = rowY + lineH * 0.15f
      val vDist =
        when {
          mark.yDirAdj < bodyTop -> bodyTop - mark.yDirAdj
          mark.yDirAdj > bodyBottom -> mark.yDirAdj - bodyBottom
          else -> 0f
        }
      val sidePenalty =
        when {
          isAbove && mark.yDirAdj > rowY + lineH * 0.05f -> lineH * 0.55f
          isBelow && mark.yDirAdj < rowY - lineH * 0.25f -> lineH * 0.55f
          else -> 0f
        }
      val score = vDist + sidePenalty + minHorizDist * 2.0f
      if (score < bestScore) {
        bestScore = score
        bestRow = row
      }
    }
    return bestRow
  }

  private fun buildRowClusters(
    orderedBases: List<IndexedGlyph>,
    attachedMarks: List<IndexedGlyph>,
    lineH: Float,
  ): List<GlyphCluster> {
    if (orderedBases.isEmpty()) return emptyList()
    val marksByBaseIdx = Array(orderedBases.size) { mutableListOf<IndexedGlyph>() }
    val tol = maxOf(lineH * 0.18f, 1.5f)

    for (markItem in attachedMarks) {
      val mark = markItem.glyph
      val markCenter = mark.xDirAdj + mark.widthDirAdj * 0.5f

      // Handle visually-reordered left-drawn 'ि' (\u093F) cleanly without stealing logical '\u093F' from a preceding consonant.
      if (mark.unicode == "\u093F") {
        val rightIdx = orderedBases.indexOfFirst { it.glyph.xDirAdj >= mark.xDirAdj - mark.widthDirAdj * 0.25f }
        if (rightIdx >= 0) {
          val rightBase = orderedBases[rightIdx]
          val gapToRight = rightBase.glyph.xDirAdj - (mark.xDirAdj + mark.widthDirAdj)
          val leftBase = orderedBases.getOrNull(rightIdx - 1)
          val leftEnd = leftBase?.let { it.glyph.xDirAdj + it.glyph.widthDirAdj } ?: Float.NEGATIVE_INFINITY
          val gapFromLeft = mark.xDirAdj - leftEnd
          val rightIsDevConsonant = startsWithDevanagariConsonant(rightBase.glyph.unicode)
          val leftIsDev = leftBase != null && containsDevanagariChar(leftBase.glyph.unicode)
          val visuallyReorderedBeforeRight =
            rightIsDevConsonant &&
              gapToRight <= lineH * 0.28f &&
              (leftBase == null || !leftIsDev || gapFromLeft > lineH * 0.08f)
          if (visuallyReorderedBeforeRight) {
            marksByBaseIdx[rightIdx].add(markItem)
            continue
          }
        }
      }

      var chosenIdx = -1
      var bestOverlapDist = Float.MAX_VALUE
      for (i in orderedBases.indices) {
        val b = orderedBases[i].glyph
        if (mark.widthDirAdj <= 0.5f && b.xDirAdj < markCenter && markCenter <= b.xDirAdj + b.widthDirAdj + 0.1f) {
          chosenIdx = i
          break
        }
        val bStart = b.xDirAdj - tol
        val bEnd = b.xDirAdj + b.widthDirAdj + tol
        if (markCenter in bStart..bEnd) {
          val bCenter = b.xDirAdj + b.widthDirAdj * 0.5f
          val d = abs(markCenter - bCenter)
          if (d < bestOverlapDist) {
            bestOverlapDist = d
            chosenIdx = i
          }
        }
      }
      if (chosenIdx < 0) {
        // Prefer nearest preceding base glyph on the row, otherwise first base glyph.
        var precedingIdx = -1
        for (i in orderedBases.indices) {
          if (orderedBases[i].glyph.xDirAdj <= mark.xDirAdj) {
            precedingIdx = i
          } else {
            break
          }
        }
        chosenIdx = if (precedingIdx >= 0) precedingIdx else 0
      }
      marksByBaseIdx[chosenIdx].add(markItem)
    }

    return orderedBases.mapIndexed { idx, baseItem ->
      val marks = marksByBaseIdx[idx]
      marks.sortWith(compareBy<IndexedGlyph> { devanagariMarkRank(it.glyph.unicode) }.thenBy { it.streamOrder })
      val b = baseItem.glyph
      val combinedText =
        if (marks.isEmpty()) b.unicode
        else buildString {
          append(b.unicode)
          for (m in marks) append(m.glyph.unicode)
        }
      var minX = b.xDirAdj
      var maxX = b.xDirAdj + b.widthDirAdj
      for (m in marks) {
        if (m.glyph.xDirAdj < minX) minX = m.glyph.xDirAdj
        val mEnd = m.glyph.xDirAdj + m.glyph.widthDirAdj
        if (mEnd > maxX) maxX = mEnd
      }
      GlyphCluster(
        base = baseItem,
        marks = marks,
        text = combinedText,
        minX = minX,
        maxX = maxX,
        widthOfSpace = b.widthOfSpace,
        fontSizeInPt = b.fontSizeInPt,
        isBold = b.isBold,
      )
    }
  }

  private fun buildClusterSegmentText(
    clusters: List<GlyphCluster>,
    fallbackFontSize: Float,
    rowSpaces: List<PdfGlyph> = emptyList(),
  ): String {
    val sb = StringBuilder(clusters.size * 2 + 8)
    var prev: GlyphCluster? = null
    for (cluster in clusters) {
      val text = cluster.text
      if (text.isEmpty()) continue
      if (prev != null) {
        val gap = cluster.minX - prev.maxX
        val hasExplicitSpace =
          rowSpaces.isNotEmpty() &&
            !prev.text.endsWith('\u094D') &&
            gap >= -0.5f &&
            rowSpaces.any { space ->
              val sMid = space.xDirAdj + space.widthDirAdj * 0.5f
              sMid >= prev.maxX - 1.0f && sMid <= cluster.minX + 1.0f
            }
        val bothDevanagari =
          endsWithDevanagariChar(prev.text) && startsWithDevanagariChar(text)
        if (hasExplicitSpace) {
          if (!sb.endsWith(" ") && !text.startsWith(" ")) sb.append(' ')
        } else if (bothDevanagari && prev.text.endsWith('\u094D')) {
          // Keep virama conjuncts joined without inserting mid-word spaces.
        } else if (bothDevanagari) {
          // Real Devanagari PDFs often use narrow word gaps (0.15–0.22 em) and wide/missing widthOfSpace.
          val devSpaceThreshold =
            if (prev.widthOfSpace >= fallbackFontSize * 0.18f) {
              minOf(prev.widthOfSpace * 0.45f, fallbackFontSize * 0.20f)
                .coerceAtLeast(fallbackFontSize * 0.14f)
            } else {
              fallbackFontSize * 0.22f
            }
          if (gap > devSpaceThreshold && !sb.endsWith(" ") && !text.startsWith(" ")) {
            sb.append(' ')
          }
        } else {
          val spaceThreshold =
            if (prev.widthOfSpace > 0f) {
              minOf(prev.widthOfSpace * 0.45f, fallbackFontSize * 0.3f)
            } else {
              fallbackFontSize * 0.18f
            }
          if (gap > spaceThreshold && !sb.endsWith(" ") && !text.startsWith(" ")) {
            sb.append(' ')
          }
        }
      }
      sb.append(text)
      prev = cluster
    }
    return sb.toString()
  }

  internal fun normalizeLigatures(text: String): String {
    var hasLigature = false
    for (ch in text) {
      if (ch in '\uFB00'..'\uFB06') {
        hasLigature = true
        break
      }
    }
    if (!hasLigature) return text
    val sb = StringBuilder(text.length + 4)
    for (ch in text) {
      when (ch) {
        '\uFB00' -> sb.append("ff")
        '\uFB01' -> sb.append("fi")
        '\uFB02' -> sb.append("fl")
        '\uFB03' -> sb.append("ffi")
        '\uFB04' -> sb.append("ffl")
        '\uFB05', '\uFB06' -> sb.append("st")
        else -> sb.append(ch)
      }
    }
    return sb.toString()
  }

  private fun extractOutlineTitlesByPage(document: PDDocument): Map<Int, Set<String>> {
    val root = runCatching { document.documentCatalog?.documentOutline }.getOrNull() ?: return emptyMap()
    val result = HashMap<Int, MutableSet<String>>()
    val visited = IdentityHashMap<PDOutlineItem, Boolean>()
    var seenCount = 0

    fun walk(startItem: PDOutlineItem?, depth: Int) {
      var item = startItem
      while (item != null && depth <= MAX_OUTLINE_DEPTH_SAFETY && seenCount < MAX_OUTLINE_ITEMS) {
        if (visited.put(item, true) != null) break
        seenCount++
        val rawTitle = runCatching { item.title?.trim() }.getOrNull()
        if (!rawTitle.isNullOrEmpty()) {
          val cappedTitle =
            if (rawTitle.length > MAX_OUTLINE_TITLE_CHARS) {
              rawTitle.take(MAX_OUTLINE_TITLE_CHARS).trim()
            } else {
              rawTitle
            }
          val page = runCatching { item.findDestinationPage(document) }.getOrNull()
          val pageIdx = if (page != null) document.pages.indexOf(page) else -1
          if (pageIdx >= 0 && cappedTitle.isNotEmpty()) {
            result.getOrPut(pageIdx + 1) { HashSet() }.add(normalizeHeadingKey(cappedTitle))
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
    isBoldLine: Boolean = false,
  ): String {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return ""
    if (TextCleanupHelper.isTablePlaceholderLine(trimmed)) return trimmed
    if (trimmed.startsWith("#")) return trimmed
    if (trimmed.length > MAX_OUTLINE_TITLE_CHARS) return trimmed
    if (TextCleanupHelper.standalonePageNumberRegex.matches(trimmed)) return trimmed
    if (TextCleanupHelper.sceneDividerRegex.matches(trimmed)) return trimmed
    // Skip mark-only / non-alphanumeric phantom lines containing no real base letter or digit.
    if (trimmed.none { !isMarkChar(it) && it.isLetter() }) return trimmed
    if (trimmed.endsWith(',') || trimmed.endsWith(';')) return trimmed

    val normalizedLine = normalizeHeadingKey(trimmed)
    val matchesOutline =
      outlineTitles.isNotEmpty() &&
        outlineTitles.any { key ->
          key == normalizedLine ||
            (normalizedLine.length >= 10 && normalizedLine.contains(' ') && key.startsWith("$normalizedLine "))
        }
    if (matchesOutline) {
      return "# $trimmed"
    }

    if (trimmed.length > MAX_HEADING_CHARS) return trimmed

    val wordCount = trimmed.split(whitespaceRegex).count { it.isNotEmpty() }
    val hasSentenceTerminator = endsWithSentenceOrDanda(trimmed)

    val matchesRomanHeading =
      standaloneRomanOnlyRegex.matches(trimmed) ||
        (!hasSentenceTerminator && wordCount <= 9 && romanWithTitleRegex.matches(trimmed))

    val matchesNumberedHeading =
      !hasSentenceTerminator &&
        wordCount in 2..9 &&
        isValidNumberedHeading(trimmed)

    val matchesChapterPattern =
      !hasSentenceTerminator &&
        pdfChapterPatternRegex.containsMatchIn(trimmed)

    val isLargerFontHeading =
      bodyMedianFontSizePt > 0f &&
        lineFontSizePt >= bodyMedianFontSizePt * HEADING_FONT_RATIO &&
        trimmed.length >= 2 &&
        wordCount <= 12 &&
        !hasSentenceTerminator

    val isSameSizeBoldHeading =
      isBoldLine &&
        bodyMedianFontSizePt > 0f &&
        lineFontSizePt >= bodyMedianFontSizePt * 0.95f &&
        trimmed.length in 3..MAX_BOLD_HEADING_CHARS &&
        wordCount in 1..8 &&
        !hasSentenceTerminator &&
        !trimmed.endsWith(':') &&
        !trimmed.first().isLowerCase() &&
        !looksLikeTableOrFragment(trimmed)

    return if (matchesChapterPattern ||
      matchesRomanHeading ||
      matchesNumberedHeading ||
      isLargerFontHeading ||
      isSameSizeBoldHeading
    ) {
      "# $trimmed"
    } else {
      trimmed
    }
  }

  private fun isValidNumberedHeading(trimmed: String): Boolean {
    val match = numberedHeadingRegex.matchEntire(trimmed) ?: return false
    val num = match.groupValues[1].toIntOrNull() ?: return false
    if (num !in 1..199) return false
    val title = match.groupValues[2].trim()
    if (title.none { !isMarkChar(it) && it.isLetter() }) return false
    if (title.startsWith("page ", ignoreCase = true) || title.startsWith("pp.", ignoreCase = true)) {
      return false
    }
    return !looksLikeTableOrFragment(title)
  }

  private fun looksLikeTableOrFragment(text: String): Boolean {
    if (text.contains('\t') || text.contains('|') || text.contains('=')) return true
    if (text.contains("  ")) return true
    val letters = text.count { !isMarkChar(it) && it.isLetter() }
    val digits = text.count { it.isDigit() }
    return letters == 0 || digits > letters
  }

  private fun endsWithSentenceOrDanda(trimmed: String): Boolean =
    trimmed.endsWith('.') ||
      trimmed.endsWith('?') ||
      trimmed.endsWith('!') ||
      trimmed.endsWith(',') ||
      trimmed.endsWith(';') ||
      trimmed.endsWith('।') ||
      trimmed.endsWith('॥')

  private fun sortColumnsReadingOrder(
    segments: List<TextSegment>,
    pageWidth: Float,
    pageNumber: Int = 1,
    pageHeight: Float = 0f,
    outTableRects: MutableList<RectF>? = null,
  ): List<TextSegment> {
    if (pageWidth <= 0f) return segments.sortedWith(compareBy<TextSegment> { it.y }.thenBy { it.minX })

    // Detect and collapse borderless 3+ column visual tables (header + stacked short-cell rows)
    // into ONE single placeholder skip cue, while strictly rejecting 2-column prose and lists.
    val rowBands = mutableListOf<MutableList<TextSegment>>()
    for (seg in segments.sortedWith(compareBy<TextSegment> { it.y }.thenBy { it.minX })) {
      val band = rowBands.lastOrNull()
      if (band != null && abs(band.first().y - seg.y) <= 4.5f) {
        band.add(seg)
      } else {
        rowBands.add(mutableListOf(seg))
      }
    }
    rowBands.forEach { it.sortBy { seg -> seg.minX } }

    fun isShortTableCandidateBand(band: List<TextSegment>): Boolean {
      if (band.size < 3) return false
      if (band.any { it.text.trim().length > 42 }) return false
      val avgLen = band.sumOf { it.text.trim().length } / band.size
      if (avgLen > 28) return false
      val firstTrim = band.first().text.trim()
      if (TextCleanupHelper.bulletOrListLineRegex.containsMatchIn(firstTrim)) return false
      return true
    }

    fun hasAlignedColumns(tableBands: List<List<TextSegment>>): Boolean {
      if (tableBands.size < 2) return false
      val anchorXs = tableBands.first().map { it.minX }
      var alignedRows = 0
      for (rowIdx in 1 until tableBands.size) {
        val row = tableBands[rowIdx]
        var matches = 0
        for (cell in row) {
          if (anchorXs.any { ax -> abs(ax - cell.minX) <= 22f }) matches++
        }
        if (matches >= 2) alignedRows++
      }
      return alignedRows >= 1
    }

    val collapsedSegments = ArrayList<TextSegment>(segments.size)
    var hasVisualTable = false
    var bandIdx = 0
    while (bandIdx < rowBands.size) {
      val band = rowBands[bandIdx]
      if (isShortTableCandidateBand(band)) {
        var endIdx = bandIdx + 1
        while (endIdx < rowBands.size && isShortTableCandidateBand(rowBands[endIdx])) {
          val prevY = rowBands[endIdx - 1].first().y
          val currY = rowBands[endIdx].first().y
          if (currY - prevY > 45f) break
          endIdx++
        }
        val region = rowBands.subList(bandIdx, endIdx)
        if (region.size >= 2 && hasAlignedColumns(region)) {
          hasVisualTable = true
          val maxCols = region.maxOf { it.size }
          val combinedText = region.flatten().joinToString(" ") { it.text }
          val cue = TextCleanupHelper.tableSpokenCueFor(combinedText)
          if (outTableRects != null && pageWidth > 0f && pageHeight > 0f) {
            val tableLeft = region.flatten().minOf { it.minX }
            val tableRight = region.flatten().maxOf { it.maxX }
            val tableTop = region.first().minOf { it.y - it.fontSizeInPt }
            val tableBottom = region.last().maxOf { it.y + it.fontSizeInPt * 0.35f }
            outTableRects.add(
              RectF(
                ((tableLeft / pageWidth) - 0.02f).coerceIn(0f, 1f),
                ((tableTop / pageHeight) - 0.015f).coerceIn(0f, 1f),
                ((tableRight / pageWidth) + 0.02f).coerceIn(0f, 1f),
                ((tableBottom / pageHeight) + 0.015f).coerceIn(0f, 1f),
              ),
            )
          }
          // Never emit two consecutive skip cues for adjacent table rows.
          if (collapsedSegments.lastOrNull()?.text != cue) {
            collapsedSegments.add(
              TextSegment(
                minX = region.first().first().minX,
                maxX = region.first().last().maxX,
                y = region.first().first().y,
                text = cue,
                fontSizeInPt = region.first().first().fontSizeInPt,
                isBold = false,
                baseLetterOrDigitCount = 0,
              ),
            )
            if (SessionTraceLogger.isEnabled) {
              SessionTraceLogger.importEvent(
                "table_skipped",
                "page" to pageNumber,
                "rows" to region.size,
                "cols" to maxCols,
              )
            }
          }
          bandIdx = endIdx
          continue
        }
      }
      collapsedSegments.addAll(band)
      bandIdx++
    }

    if (hasVisualTable) {
      return collapsedSegments.sortedWith(compareBy<TextSegment> { it.y }.thenBy { it.minX })
    }

    val midX = pageWidth * 0.5f
    val gutterHalf = pageWidth * 0.03f

    val left = mutableListOf<TextSegment>()
    val right = mutableListOf<TextSegment>()
    val fullWidth = mutableListOf<TextSegment>()

    for (seg in collapsedSegments) {
      when {
        seg.maxX <= midX + gutterHalf -> left.add(seg)
        seg.minX >= midX - gutterHalf -> right.add(seg)
        else -> fullWidth.add(seg)
      }
    }

    val substantialLeftCount = left.count { isSubstantialColumnSegment(it) }
    val substantialRightCount = right.count { isSubstantialColumnSegment(it) }
    val isTwoColumn = substantialLeftCount >= 3 && substantialRightCount >= 3
    if (!isTwoColumn) {
      return collapsedSegments.sortedWith(compareBy<TextSegment> { it.y }.thenBy { it.minX })
    }

    val firstColumnY = minOf(left.minOf { it.y }, right.minOf { it.y })
    val comparator = compareBy<TextSegment> { it.y }.thenBy { it.minX }

    val topFullWidth = fullWidth.filter { it.y < firstColumnY }.sortedWith(comparator)
    val bottomFullWidth = fullWidth.filter { it.y >= firstColumnY }.sortedWith(comparator)

    return buildList(collapsedSegments.size) {
      addAll(topFullWidth)
      addAll(left.sortedWith(comparator))
      addAll(right.sortedWith(comparator))
      addAll(bottomFullWidth)
    }
  }

  private fun isSubstantialColumnSegment(seg: TextSegment): Boolean =
    seg.baseLetterOrDigitCount >= 2 && seg.text.length >= 3

  private fun isBoldFontName(fontName: String): Boolean =
    fontName.isNotEmpty() && boldFontNameRegex.containsMatchIn(fontName)

  private fun isMarkChar(ch: Char): Boolean {
    val c = ch.code
    if (c in 0x0900..0x0903 || c in 0x093A..0x094F || c in 0x0951..0x0957 || c in 0x0962..0x0963) {
      return true
    }
    val type = Character.getType(ch)
    return type == Character.NON_SPACING_MARK.toInt() ||
      type == Character.COMBINING_SPACING_MARK.toInt() ||
      type == Character.ENCLOSING_MARK.toInt()
  }

  private fun isCombiningMarkGlyph(unicode: String): Boolean {
    var hasNonSpace = false
    for (ch in unicode) {
      if (ch.isWhitespace()) continue
      hasNonSpace = true
      if (!isMarkChar(ch)) return false
    }
    return hasNonSpace
  }

  private fun isMarkOrTinyOrphan(glyph: PdfGlyph, medianBaseHeight: Float): Boolean {
    if (isCombiningMarkGlyph(glyph.unicode)) return true
    if (medianBaseHeight <= 0f || glyph.heightDir <= 0f || glyph.heightDir >= medianBaseHeight * 0.42f) {
      return false
    }
    return glyph.unicode.none {
      !isMarkChar(it) && (Character.isLetterOrDigit(it) || it in ".,;:!?।॥-–—\"'()[]/")
    }
  }

  private fun isAboveBaselineMark(unicode: String): Boolean =
    unicode.any { ch ->
      val c = ch.code
      c in 0x0900..0x0902 || c == 0x093A || c in 0x0945..0x094C || c in 0x0951..0x0954
    }

  private fun isBelowBaselineMark(unicode: String): Boolean =
    unicode.any { ch ->
      val c = ch.code
      c == 0x093C || c in 0x0941..0x0944 || c == 0x094D || c in 0x0956..0x0957 || c in 0x0962..0x0963
    }

  private fun devanagariMarkRank(unicode: String): Int {
    val ch = unicode.firstOrNull { !it.isWhitespace() } ?: return 4
    val c = ch.code
    return when {
      c == 0x093C -> 0
      c == 0x094D -> 1
      c in 0x093A..0x093B ||
        c in 0x093E..0x094C ||
        c in 0x094E..0x094F ||
        c in 0x0955..0x0957 ||
        c in 0x0962..0x0963 -> 2
      c in 0x0900..0x0903 || c in 0x0951..0x0954 -> 3
      else -> 4
    }
  }

  private fun startsWithDevanagariConsonant(unicode: String): Boolean {
    val first = unicode.firstOrNull { !it.isWhitespace() } ?: return false
    val c = first.code
    return c in 0x0915..0x0939 || c in 0x0958..0x095F
  }

  private fun containsDevanagariChar(unicode: String): Boolean =
    unicode.any { it.code in 0x0900..0x097F }

  private fun startsWithDevanagariChar(unicode: String): Boolean =
    unicode.firstOrNull()?.code?.let { it in 0x0900..0x097F } == true

  private fun endsWithDevanagariChar(unicode: String): Boolean =
    unicode.lastOrNull()?.code?.let { it in 0x0900..0x097F } == true

  private data class TextSegment(
    val minX: Float,
    val maxX: Float,
    val y: Float,
    val text: String,
    val fontSizeInPt: Float = 0f,
    val isBold: Boolean = false,
    val baseLetterOrDigitCount: Int = 0,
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
