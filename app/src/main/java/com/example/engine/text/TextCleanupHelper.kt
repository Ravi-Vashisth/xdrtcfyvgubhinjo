package com.example.engine.text

import java.util.Locale

/**
 * Shared text-cleanup constants, regexes, and paragraph-reflow helpers reused by
 * [PdfCleanExtractor] and [SpokenTextNormalizer].
 */
object TextCleanupHelper {

  const val SCENE_BREAK_MARKER = "[[SCENE_BREAK]]"
  const val TABLE_SPOKEN_CUE = "Data table skipped. Check the original file to view it."
  const val TABLE_SPOKEN_CUE_HI = "तालिका छोड़ी गई। इसे देखने के लिए मूल फ़ाइल खोलें।"

  val hyphenBreakRegex = Regex("""([a-zA-Z]+)[-\u00AD][ \t]*\r?\n\s*([a-zA-Z]+)""")
  // Repairs PDF-flattened "extra- ordinary" without touching real hyphens ("self-control") or spaced dashes ("a - b").
  val inlineBrokenHyphenRegex =
    Regex("""(?<![\s-])([A-Za-z]{2,})-[ \t]+(?!(?:and|or|to|the|in|on|of|for|but|is|are|was|were|be|at|by|as|if|so|no|nor)\b)([a-z]{2,})""")

  fun isTablePlaceholderLine(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed == TABLE_SPOKEN_CUE || trimmed == TABLE_SPOKEN_CUE_HI
  }

  fun tableSpokenCueFor(text: String): String {
    var deva = 0
    var latin = 0
    for (ch in text) {
      when {
        ch in '\u0900'..'\u097F' && Character.isLetter(ch) -> deva++
        (ch in 'A'..'Z' || ch in 'a'..'z') -> latin++
      }
    }
    return if (deva > latin && deva > 0) TABLE_SPOKEN_CUE_HI else TABLE_SPOKEN_CUE
  }
  val standalonePageNumberRegex =
    Regex(
      """(?im)^\s*(?:page\s+\d+(?:\s+of\s+\d+)?|[-–—]\s*\d{1,4}\s*[-–—]|\d{1,4}\s*[-–—]|[-–—]\s*\d{1,4}|\d{1,3}|\d{1,4}\s*\|\s*[^|\n]{1,60}|[^|\n]{1,60}\s*\|\s*\d{1,4})\s*$""",
    )
  val tocDotLeaderRegex = Regex("""(?m)\.?\s*\.{2,}\s*\d+\s*$""")
  val sceneDividerRegex = Regex("""(?m)^\s*(?:(?:\*\s*){3,}|-{3,}|={3,}|_{3,})\s*$""")
  val bulletOrListLineRegex = Regex("""^\s*(?:[-*•]\s+|\d+[.)]\s+)""")
  private val markdownHeadingPrefixRegex = Regex("""^\s{0,3}#{1,6}\s+""")
  val clearHeadingLineRegex =
    Regex(
      """^\s*(?:#{1,6}\s+|(?:Chapter|Prologue|Epilogue|Preface|Introduction|Foreword|Conclusion|Afterword|Appendix(?:\s+(?:[A-Za-z]|\d+|[IVXLCDM]+))?|Glossary|Bibliography|Acknowledgements?|Dedication|Part\s+(?:\d+|[IVXLCDM]+|one|two|three|four|five|six|seven|eight|nine|ten)|Book\s+(?:\d+|[IVXLCDM]+)|Act\s+(?:\d+|[IVXLCDM]+)|Section\s+\d+(?:\.\d+)*|Unit\s+\d+|Volume\s+(?:\d+|[IVXLCDM]+)|Lesson\s+(?:\d+|[IVXLCDM]+)|Module\s+(?:\d+|[IVXLCDM]+)|Canto\s+(?:\d+|[IVXLCDM]+))\b|अध्याय|प्रस्तावना|उपसंहार|भाग\s+|खंड|सर्ग|कांड|परिच्छेद|प्रकरण|इकाई|पाठ|भूमिका|आमुख|परिशिष्ट)""",
      RegexOption.IGNORE_CASE,
    )
  val headingOrMarkerLineRegex =
    Regex(
      """^\s*(?:#{1,6}\s+|(?:Chapter|Prologue|Epilogue|Preface|Introduction|Foreword|Conclusion|Afterword|Appendix(?:\s+(?:[A-Za-z]|\d+|[IVXLCDM]+))?|Glossary|Bibliography|Acknowledgements?|Dedication|Part\s+(?:\d+|[IVXLCDM]+|one|two|three|four|five|six|seven|eight|nine|ten)|Book\s+(?:\d+|[IVXLCDM]+)|Act\s+(?:\d+|[IVXLCDM]+)|Section\s+\d+(?:\.\d+)*|Unit\s+\d+|Volume\s+(?:\d+|[IVXLCDM]+)|Lesson\s+(?:\d+|[IVXLCDM]+)|Module\s+(?:\d+|[IVXLCDM]+)|Canto\s+(?:\d+|[IVXLCDM]+))\b|अध्याय|प्रस्तावना|उपसंहार|भाग\s+|खंड|सर्ग|कांड|परिच्छेद|प्रकरण|इकाई|पाठ|भूमिका|आमुख|परिशिष्ट|\[\[SCENE_BREAK]]|Data table skipped\.)""",
      RegexOption.IGNORE_CASE,
    )

  val sentenceTerminatorSet = charArrayOf('.', '?', '!', '।', '॥', ':')
  val trailingClosersSet = charArrayOf('"', '\u201D', '\'', '\u2019', ')', ']')
  val protectedAbbrevSet =
    setOf(
      "mr.", "mrs.", "ms.", "dr.", "prof.", "sr.", "jr.", "st.",
      "vs.", "e.g.", "i.e.", "etc.", "fig.", "figs.", "eq.", "eqs.",
      "ch.", "pp.", "p.", "no.", "nos.", "vol.", "dept.", "approx.",
      "sec.", "art.", "para.", "cl.", "pvt.", "ltd.", "ref.", "rev.",
      "ed.", "est.", "govt.", "assoc.", "univ.", "intl.", "misc.",
      "p.a.", "w.r.t.", "a.k.a.", "viz.", "cf.", "op.", "cit.",
      "adv.", "hon.", "maj.", "adm.", "smt.", "shri.", "kum.", "pt.",
      "er.", "c.a.", "c.s.", "rs.", "cr.", "lk.", "avg.", "min.", "max.",
      "क्र.", "उदा.", "स्व.", "ई.पू.", "पू.", "कि.म.", "पं.", "श्रीमती.", "सुश्री.",
      "दि.", "ता.", "मि.", "ग्रा.", "कि.ग्रा.", "पृ.सं.", "अनु.",
    )

  private fun endsWithHeadingDisqualifier(line: String): Boolean =
    line.endsWith(',') ||
      line.endsWith('.') ||
      line.endsWith(';') ||
      line.endsWith('।') ||
      line.endsWith('॥') ||
      line.endsWith('?') ||
      line.endsWith('!')

  fun isClearHeading(
    line: String,
    includeMarkers: Boolean = false,
  ): Boolean {
    if (includeMarkers && line.startsWith(SCENE_BREAK_MARKER)) return true
    if (isTablePlaceholderLine(line)) return false
    if (markdownHeadingPrefixRegex.containsMatchIn(line) && line.length <= 160) return true
    val regex = if (includeMarkers) headingOrMarkerLineRegex else clearHeadingLineRegex
    if (regex.containsMatchIn(line) && line.length <= 80 && !endsWithHeadingDisqualifier(line)) {
      return true
    }
    if (line.length in 2..80 && !endsWithHeadingDisqualifier(line)) {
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

  fun endsWithSentenceTerminator(line: String): Boolean {
    var idx = line.length - 1
    while (idx >= 0 && (line[idx].isWhitespace() || line[idx] in trailingClosersSet)) {
      idx--
    }
    if (idx < 0) return false
    val last = line[idx]
    if (last !in sentenceTerminatorSet) return false
    if (last == '.') {
      val token = line.substring(0, idx + 1).substringAfterLast(' ').lowercase(Locale.ROOT)
      if (token in protectedAbbrevSet || token.endsWith("e.g.") || token.endsWith("i.e.")) {
        return false
      }
    }
    return true
  }

  /**
   * Reflows wrapped lines into paragraphs, preserving headings, list items, scene-break markers,
   * and de-hyphenating split words.
   *
   * When [splitOnShortSentence] is true (PDF mode), short sentence-terminated lines start a new
   * paragraph; otherwise (already-extracted prose mode) only colons under 60 chars split.
   */
  fun joinLines(
    lines: List<String>,
    stripClutter: Boolean = true,
    includeMarkers: Boolean = false,
    splitOnShortSentence: Boolean = true,
  ): String {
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
      if (stripClutter && standalonePageNumberRegex.matches(line)) continue

      val cleanedLine =
        if (stripClutter) {
          when {
            sceneDividerRegex.matches(line) -> SCENE_BREAK_MARKER
            else -> tocDotLeaderRegex.replace(line, "").trim()
          }
        } else {
          line
        }
      if (cleanedLine.isEmpty()) continue

      if (cleanedLine == SCENE_BREAK_MARKER) {
        flushCurrent()
        paragraphs.add(SCENE_BREAK_MARKER)
        continue
      }

      if (isTablePlaceholderLine(cleanedLine)) {
        flushCurrent()
        if (paragraphs.lastOrNull() != cleanedLine) {
          paragraphs.add(cleanedLine)
        }
        continue
      }

      if (isClearHeading(cleanedLine, includeMarkers = includeMarkers)) {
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
      } else if ((current.endsWith("-") || current.endsWith("\u00AD")) && cleanedLine.firstOrNull()?.isLetter() == true) {
        val prevChar = current.getOrNull(current.length - 2)
        val nextFirst = cleanedLine.first()
        val isAsciiSplit =
          prevChar != null &&
            (prevChar in 'A'..'Z' || prevChar in 'a'..'z') &&
            (nextFirst in 'A'..'Z' || nextFirst in 'a'..'z')
        val isDevanagariCompound =
          prevChar != null &&
            (prevChar in '\u0900'..'\u097F' || nextFirst in '\u0900'..'\u097F')
        when {
          isAsciiSplit -> {
            current.deleteCharAt(current.length - 1)
            current.append(cleanedLine)
          }
          isDevanagariCompound -> {
            current.append(cleanedLine)
          }
          else -> {
            current.append(' ').append(cleanedLine)
          }
        }
      } else if (shouldStartNewParagraph(current.toString(), cleanedLine, splitOnShortSentence, includeMarkers)) {
        flushCurrent()
        current.append(cleanedLine)
      } else {
        current.append(' ').append(cleanedLine)
      }
    }
    flushCurrent()
    val joined = paragraphs.joinToString("\n\n")
    return if (stripClutter) {
      inlineBrokenHyphenRegex.replace(hyphenBreakRegex.replace(joined, "$1$2"), "$1$2").trim()
    } else {
      joined
    }
  }

  private fun shouldStartNewParagraph(
    prevLineRaw: String,
    nextLine: String,
    splitOnShortSentence: Boolean,
    includeMarkers: Boolean,
  ): Boolean {
    if (bulletOrListLineRegex.containsMatchIn(nextLine) || isClearHeading(nextLine, includeMarkers)) {
      return true
    }
    val prevLine = prevLineRaw.trim()
    if (prevLine.isEmpty()) return false
    if (!endsWithSentenceTerminator(prevLine)) return false
    if (!splitOnShortSentence) {
      val trimmedEnd = prevLine.trimEnd { it in trailingClosersSet }
      return trimmedEnd.endsWith(':') && prevLine.length < 60
    }
    val nextFirst = nextLine.firstOrNull() ?: return false
    val nextStartsParagraph = nextFirst.isUpperCase()
    return prevLine.endsWith(':') || (nextStartsParagraph && prevLine.length < 58)
  }
}
