package com.example.engine.text

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfCleanExtractorTest {

  private fun glyph(
    text: String,
    x: Float,
    y: Float,
    w: Float = 8f,
    h: Float = 11f,
    fontSize: Float = 11f,
    widthOfSpace: Float = 3f,
    fontName: String = "NotoSansDevanagari-Regular",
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

  @Test
  fun `merges above-shirorekha and below-baseline Hindi matras into owning base row without phantom rows or mid-word spaces`() {
    // Row 1 (baseline y=100): "कुल" + space + "पूंजी" with an above-shirorekha anusvara (y=90)
    // and below-baseline matras उ/ऊ (y=105) positioned slightly offset from their consonants,
    // plus narrow widthOfSpace=1.0f that previously split Devanagari consonants mid-word.
    val glyphs =
      listOf(
        // Above-shirorekha anusvara on Row 1 sorted BEFORE base glyphs if raw yDirAdj is used!
        glyph("\u0902", x = 148f, y = 90f, w = 2f, h = 2f, widthOfSpace = 1.0f), // ं for पूंजी
        // Base glyphs Row 1
        glyph("क", x = 100f, y = 100f, w = 8f, h = 11f, widthOfSpace = 1.0f),
        glyph("ल", x = 110f, y = 100f, w = 8f, h = 11f, widthOfSpace = 1.0f),
        glyph("प", x = 138f, y = 100f, w = 8f, h = 11f, widthOfSpace = 1.0f),
        glyph("ज", x = 152f, y = 100f, w = 8f, h = 11f, widthOfSpace = 1.0f),
        glyph("ी", x = 160f, y = 100f, w = 3f, h = 11f, widthOfSpace = 1.0f),
        // Below-baseline matras sorted AFTER base glyphs if raw yDirAdj is used!
        glyph("\u0941", x = 99.5f, y = 105f, w = 2f, h = 2.5f, widthOfSpace = 1.0f), // ु (x slightly left of क!)
        glyph("\u0942", x = 138.2f, y = 105f, w = 2f, h = 2.5f, widthOfSpace = 1.0f), // ू on प
        // Row 2 (baseline y=120): "स्नान" with virama \u094D below स
        glyph("स", x = 100f, y = 120f, w = 8f, h = 11f, widthOfSpace = 1.0f),
        glyph("\u094D", x = 101f, y = 124f, w = 1f, h = 2f, widthOfSpace = 1.0f), // ्
        glyph("न", x = 110f, y = 120f, w = 8f, h = 11f, widthOfSpace = 1.0f),
        glyph("ा", x = 118f, y = 120f, w = 3f, h = 11f, widthOfSpace = 1.0f),
        glyph("न", x = 123f, y = 120f, w = 8f, h = 11f, widthOfSpace = 1.0f),
      )

    val lines = PdfCleanExtractor.extractLinesFromGlyphs(glyphs, pageWidth = 400f)
    assertEquals("Expected exactly 2 clean Hindi lines (no phantom matra rows): $lines", 2, lines.size)
    assertEquals("कुल पूंजी", lines[0])
    assertEquals("स्नान", lines[1])
  }

  @Test
  fun `handles visually-reordered left-drawn short-i matra without corrupting logical Unicode PDFs`() {
    // Visually reordered: "किताब" with 'ि' drawn left of 'क' (after "वह "): वह (60..76) किताब (ि 84..89, क 89..97...)
    val visualReordered =
      listOf(
        glyph("व", x = 60f, y = 100f, w = 8f),
        glyph("ह", x = 69f, y = 100f, w = 8f),
        glyph("\u093F", x = 84f, y = 100f, w = 5f), // left-drawn ि before क
        glyph("क", x = 89f, y = 100f, w = 8f),
        glyph("त", x = 98f, y = 100f, w = 8f),
        glyph("ा", x = 106f, y = 100f, w = 3f),
        glyph("ब", x = 110f, y = 100f, w = 8f),
      )
    val visualLines = PdfCleanExtractor.extractLinesFromGlyphs(visualReordered, pageWidth = 400f)
    assertEquals(listOf("वह किताब"), visualLines)

    // Logical Unicode PDF: "मिक" where 'म' (80..88) is logically followed by 'ि' (88..91), then 'क' (92..100)
    val logicalStream =
      listOf(
        glyph("म", x = 80f, y = 100f, w = 8f),
        glyph("\u093F", x = 88f, y = 100f, w = 3f),
        glyph("क", x = 92f, y = 100f, w = 8f),
      )
    val logicalLines = PdfCleanExtractor.extractLinesFromGlyphs(logicalStream, pageWidth = 400f)
    assertEquals(listOf("मिक"), logicalLines)
  }

  @Test
  fun `fragmented marks never trigger false 2-column reordering and bold same-size lines become headings`() {
    val pageGlyphs =
      buildList {
        // 45 normal body glyphs at 11pt across full width (x=40..360) so bodyMedianFontSizePt = 11f
        for (lineIdx in 0..3) {
          val y = 120f + lineIdx * 20f
          var x = 40f
          for (word in listOf("यह", "सामान्य", "पाठ्य", "पंक्ति", "नंबर", "${lineIdx + 1}", "है।")) {
            for (ch in word) {
              add(glyph(ch.toString(), x = x, y = y, w = 7f, fontSize = 11f))
              x += 7.5f
            }
            x += 8f
          }
        }
        // Same-size 11pt BOLD standalone heading above body text
        var hx = 40f
        for (ch in "मुख्य निष्कर्ष") {
          add(
            glyph(
              ch.toString(),
              x = hx,
              y = 90f,
              w = if (ch == ' ') 4f else 7f,
              fontSize = 11f,
              fontName = "ABCDEF+NotoSansDevanagari-Bold",
            ),
          )
          hx += if (ch == ' ') 6f else 7.5f
        }
        // 4 tiny orphan mark fragments scattered on left & right halves that must NOT trigger 2-column split
        add(glyph("\u0902", x = 100f, y = 112f, w = 2f, h = 2f))
        add(glyph("\u0941", x = 120f, y = 135f, w = 2f, h = 2f))
        add(glyph("\u0902", x = 280f, y = 112f, w = 2f, h = 2f))
        add(glyph("\u0942", x = 300f, y = 135f, w = 2f, h = 2f))
      }

    val lines = PdfCleanExtractor.extractLinesFromGlyphs(pageGlyphs, pageWidth = 400f)
    assertEquals("# मुख्य निष्कर्ष", lines.first())
    assertEquals(5, lines.size)
  }

  @Test
  fun `TextCleanupHelper keeps short Hindi sentences joined preserves Devanagari hyphens and skips danda headings`() {
    val lines =
      listOf(
        "अध्याय में बताया गया है कि यह विषय सरल है।",
        "यह छोटा वाक्य है।",
        "दूसरा वाक्य भी यहीं जुड़ता है।",
        "उनके माता-",
        "पिता गाँव में रहते हैं।",
        "The extra-",
        "ordinary book ended here.",
      )

    val joined = TextCleanupHelper.joinLines(lines, stripClutter = true, includeMarkers = false, splitOnShortSentence = true)
    assertFalse("Hindi line ending in । must not become heading: $joined", joined.contains("# अध्याय"))
    assertFalse(
      "Short <58 char Hindi sentences must not force paragraph breaks: $joined",
      joined.contains("यह छोटा वाक्य है।\n\nदूसरा वाक्य"),
    )
    assertTrue("Expected joined Hindi paragraph: $joined", joined.contains("यह छोटा वाक्य है। दूसरा वाक्य भी यहीं जुड़ता है।"))
    assertTrue("Expected preserved Devanagari compound hyphen: $joined", joined.contains("माता-पिता"))
    assertTrue("Expected ASCII line-break de-hyphenation: $joined", joined.contains("extraordinary"))
  }

  @Test
  fun `detects Roman numbered new English and Hindi chapter headings while rejecting false positives`() {
    assertEquals("# Conclusion", PdfCleanExtractor.formatPdfHeadingLine("Conclusion", 11f, 11f))
    assertEquals("# Appendix A: Benchmarks", PdfCleanExtractor.formatPdfHeadingLine("Appendix A: Benchmarks", 11f, 11f))
    assertEquals("# Volume 2", PdfCleanExtractor.formatPdfHeadingLine("Volume 2", 11f, 11f))
    assertEquals("# Lesson 4: Rhythm", PdfCleanExtractor.formatPdfHeadingLine("Lesson 4: Rhythm", 11f, 11f))
    assertEquals("# I.", PdfCleanExtractor.formatPdfHeadingLine("I.", 11f, 11f))
    assertEquals("# IV", PdfCleanExtractor.formatPdfHeadingLine("IV", 11f, 11f))
    assertEquals("# IV. The Quiet Crossing", PdfCleanExtractor.formatPdfHeadingLine("IV. The Quiet Crossing", 11f, 11f))
    assertEquals("# 1. The Beginning", PdfCleanExtractor.formatPdfHeadingLine("1. The Beginning", 11f, 11f))
    assertEquals("# 12. Return to Harbor", PdfCleanExtractor.formatPdfHeadingLine("12. Return to Harbor", 11f, 11f))
    assertEquals("# खंड 1", PdfCleanExtractor.formatPdfHeadingLine("खंड 1", 11f, 11f))
    assertEquals("# परिशिष्ट", PdfCleanExtractor.formatPdfHeadingLine("परिशिष्ट", 11f, 11f))
    assertEquals("# भूमिका", PdfCleanExtractor.formatPdfHeadingLine("भूमिका", 11f, 11f))

    // Strict guards against false positives
    assertEquals("I", PdfCleanExtractor.formatPdfHeadingLine("I", 11f, 11f))
    assertEquals("1999. That was the year.", PdfCleanExtractor.formatPdfHeadingLine("1999. That was the year.", 11f, 11f))
    assertEquals("1. First item arrives on time.", PdfCleanExtractor.formatPdfHeadingLine("1. First item arrives on time.", 11f, 11f))
    assertEquals("Conclusion of this section appears below.", PdfCleanExtractor.formatPdfHeadingLine("Conclusion of this section appears below.", 11f, 11f))
    assertEquals("पाठ बहुत रोचक और सरल था।", PdfCleanExtractor.formatPdfHeadingLine("पाठ बहुत रोचक और सरल था।", 11f, 11f))
    assertEquals("ाु्", PdfCleanExtractor.formatPdfHeadingLine("ाु्", 18f, 11f))
  }

  @Test
  fun `extracts PDF outline items beyond depth 4 and 80 chars and merges wrapped headings`() {
    val longDeepTitle =
      "Section Five Deep Architectural Walkthrough of Low Memory Neural Synthesis Pipelines on Budget Mobile Devices Over Eighty Characters"
    assertTrue(longDeepTitle.length > 80)

    PDDocument().use { doc ->
      val page = PDPage()
      doc.addPage(page)

      val outline = PDDocumentOutline()
      doc.documentCatalog.documentOutline = outline

      // Build depth 1 -> 2 -> 3 -> 4 -> 5 -> 6 outline chain
      var parent: PDOutlineItem? = null
      for (depth in 1..6) {
        val node = PDOutlineItem().apply {
          title = if (depth == 6) longDeepTitle else "Level $depth"
          setDestination(page)
        }
        if (parent == null) {
          outline.addLast(node)
        } else {
          parent.addLast(node)
        }
        parent = node
      }

      val mapMethod =
        PdfCleanExtractor::class.java.getDeclaredMethod("extractOutlineTitlesByPage", PDDocument::class.java).apply {
          isAccessible = true
        }
      @Suppress("UNCHECKED_CAST")
      val outlineByPage = mapMethod.invoke(PdfCleanExtractor, doc) as Map<Int, Set<String>>
      val pageTitles = outlineByPage[1].orEmpty()

      assertTrue("Expected depth 6 >80 char outline title: $pageTitles", longDeepTitle.lowercase() in pageTitles)

      // Simulate wrapped two-line heading extracted from that page
      val wrappedGlyphs =
        buildList {
          var x = 40f
          val line1 = "Section Five Deep Architectural Walkthrough of Low Memory Neural"
          for (ch in line1) {
            add(glyph(ch.toString(), x = x, y = 80f, w = 5f, fontSize = 11f))
            x += 5.5f
          }
          x = 40f
          val line2 = "Synthesis Pipelines on Budget Mobile Devices Over Eighty Characters"
          for (ch in line2) {
            add(glyph(ch.toString(), x = x, y = 96f, w = 5f, fontSize = 11f))
            x += 5.5f
          }
        }

      val extractedLines =
        PdfCleanExtractor.extractLinesFromGlyphs(
          glyphs = wrappedGlyphs,
          pageWidth = 500f,
          outlineTitles = pageTitles,
        )
      assertEquals(1, extractedLines.size)
      assertEquals("# $longDeepTitle", extractedLines[0])
    }
  }

  @Test
  fun `Hindi Unicode text passes directly while legacy fonts and broken ToUnicode trigger OCR fallback`() {
    val cleanHindi = "यह एक सुंदर हिंदी पुस्तक है जिसे बिना समस्या पढ़ा जा सकता है।"
    assertEquals(
      null,
      PdfCleanExtractor.detectOcrFallbackReason(cleanHindi, setOf("NotoSansDevanagari-Regular")),
    )

    // Legacy Hindi fonts produce ASCII-looking gibberish >= 10 chars with zero Devanagari codepoints
    val krutiGibberish = "lqgklu dk lcls egRoiw.kZ Hkkx"
    assertEquals(
      "legacy_hindi_font",
      PdfCleanExtractor.detectOcrFallbackReason(krutiGibberish, setOf("ABCDEF+KrutiDev010")),
    )
    assertEquals(
      "legacy_hindi_font",
      PdfCleanExtractor.detectOcrFallbackReason(krutiGibberish, setOf("DevLys-010")),
    )
    assertEquals(
      "legacy_hindi_font",
      PdfCleanExtractor.detectOcrFallbackReason(krutiGibberish, setOf("Chanakya-Regular")),
    )
    assertEquals(
      "legacy_hindi_font",
      PdfCleanExtractor.detectOcrFallbackReason(krutiGibberish, setOf("Shree-Dev-0714")),
    )

    // Broken ToUnicode CMap emits replacement or Private Use Area codepoints
    val brokenUnicode = "\uE012\uE014\uE015\uFFFD\uFFFD\uE021\uE022\uE023\uE024\uE025\uE026\uE027"
    assertEquals(
      "broken_tounicode",
      PdfCleanExtractor.detectOcrFallbackReason(brokenUnicode, setOf("CustomFont-Regular")),
    )

    // Scanned page with < 10 printable chars still triggers OCR
    assertEquals(
      "scanned",
      PdfCleanExtractor.detectOcrFallbackReason("   12  ", emptySet()),
    )

    // Honest password & corruption error classification
    val passwordException =
      com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException::class.java
        .getDeclaredConstructor(String::class.java)
        .apply { isAccessible = true }
        .newInstance("locked")
    assertEquals(
      "This PDF is password-protected and cannot be imported.",
      PdfCleanExtractor.formatPdfError(passwordException),
    )
    assertEquals(
      "This PDF is corrupted or unreadable.",
      PdfCleanExtractor.formatPdfError(java.io.IOException("Missing root object")),
    )
  }

  @Test
  fun `decodeTextBytes handles UTF-8 BOM and UTF-16 Hindi files cleanly`() {
    val hindi = "नमस्ते भारत। यह हिंदी पाठ है।"
    val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + hindi.toByteArray(Charsets.UTF_8)
    val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + hindi.toByteArray(Charsets.UTF_16LE)
    val utf16BeBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + hindi.toByteArray(Charsets.UTF_16BE)

    assertEquals(hindi, EpubAndWebExtractor.decodeTextBytes(utf8Bom))
    assertEquals(hindi, EpubAndWebExtractor.decodeTextBytes(utf16LeBom))
    assertEquals(hindi, EpubAndWebExtractor.decodeTextBytes(utf16BeBom))
    assertEquals(hindi, EpubAndWebExtractor.decodeTextBytes(hindi.toByteArray(Charsets.UTF_8)))
  }

  @Test
  fun `computeOcrRenderDimensions upscales narrow pages to crisp DPI while capping at MAX_OCR_RENDER_DIM`() {
    val (w, h) = PdfCleanExtractor.computeOcrRenderDimensions(391, 612)
    assertTrue("Narrow PDF short side ($w) should upscale to >= 1200px", w >= 1200)
    assertTrue("Long side ($h) must respect MAX_OCR_RENDER_DIM", h <= PdfCleanExtractor.MAX_OCR_RENDER_DIM)
    assertEquals(1200, w)
    assertEquals(1878, h)

    val (largeW, largeH) = PdfCleanExtractor.computeOcrRenderDimensions(1600, 2400)
    assertEquals(PdfCleanExtractor.MAX_OCR_RENDER_DIM, largeH)
    assertEquals(1466, largeW)
  }

  @Test
  fun `detectOcrFallbackReason flags APS-C-DV and Priyanka legacy Hindi fonts`() {
    val asciiGibberish = "lqgklu dk lcls egRoiw.kZ Hkkx"
    assertEquals(
      "legacy_hindi_font",
      PdfCleanExtractor.detectOcrFallbackReason(asciiGibberish, setOf("APS-C-DV-Chanakya")),
    )
    assertEquals(
      "legacy_hindi_font",
      PdfCleanExtractor.detectOcrFallbackReason(asciiGibberish, setOf("Priyanka-Normal")),
    )
  }
}
