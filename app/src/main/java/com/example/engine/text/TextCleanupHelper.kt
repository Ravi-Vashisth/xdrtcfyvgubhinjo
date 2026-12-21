package com.example.engine.text

import java.util.Locale

/**
 * Shared text-cleanup constants, regexes, and paragraph-reflow helpers reused by
 * [PdfCleanExtractor] and [SpokenTextNormalizer].
 */
object TextCleanupHelper {

  const val SCENE_BREAK_MARKER = "[[SCENE_BREAK]]"
  const val TABLE_SPOKEN_CUE = "There is a data table here. Tap screen to inspect."

  val hyphenBreakRegex = Regex("""([a-zA-Z]+)-\s*\n\s*([a-zA-Z]+)""")
  val standalonePageNumberRegex =
    Regex("""(?im)^\s*(?:page\s+\d+(?:\s+of\s+\d+)?|-\s*\d+\s*-)\s*$""")
  val tocDotLeaderRegex = Regex("""(?m)\.?\s*\.{2,}\s*\d+\s*$""")
  val sceneDividerRegex = Regex("""(?m)^\s*(?:(?:\*\s*){3,}|-{3,}|={3,}|_{3,})\s*$""")
  val bulletOrListLineRegex = Regex("""^\s*(?:[-*•]\s+|\d+[.)]\s+)""")
  private val markdownHeadingPrefixRegex = Regex("""^\s{0,3}#{1,6}\s+""")
  val clearHeadingLineRegex =
    Regex(
      """^\s*(?:#{1,6}\s+|(?:Chapter|Prologue|Epilogue|Preface|Introduction|Foreword|Part|Act|Book|Section|Unit)\b|अध्याय|प्रस्तावना|उपसंहार|भाग\s+)""",
      RegexOption.IGNORE_CASE,
    )
  val headingOrMarkerLineRegex =
    Regex(
      """^\s*(?:#{1,6}\s+|(?:Chapter|Prologue|Epilogue|Preface|Introduction|Foreword|Part|Act|Book|Section|Unit)\b|अध्याय|प्रस्तावना|उपसंहार|भाग\s+|\[\[SCENE_BREAK]]|There is a data table here\.)""",
      RegexOption.IGNORE_CASE,
    )

  val sentenceTerminatorSet = charArrayOf('.', '?', '!', '।', '॥', ':')
  val trailingClosersSet = charArrayOf('"', '\u201D', '\'', '\u2019', ')', ']')
  val protectedAbbrevSet =
    setOf(
      "mr.", "mrs.", "ms.", "dr.", "prof.", "sr.", "jr.", "st.",
      "vs.", "e.g.", "i.e.", "etc.", "fig.", "figs.", "eq.", "eqs.",
      "ch.", "pp.", "p.", "no.", "vol.", "dept.", "approx.",
    )

  fun isClearHeading(
    line: String,
    includeMarkers: Boolean = false,
  ): Boolean {
    if (includeMarkers && line.startsWith(TABLE_SPOKEN_CUE)) return true
    if (markdownHeadingPrefixRegex.containsMatchIn(line) && line.length <= 160) return true
    val regex = if (includeMarkers) headingOrMarkerLineRegex else clearHeadingLineRegex
    if (regex.containsMatchIn(line) && line.length <= 80 && !line.endsWith(",") && !line.endsWith(".")) {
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
      } else if (current.endsWith("-") && cleanedLine.firstOrNull()?.isLetter() == true) {
        current.deleteCharAt(current.length - 1)
        current.append(cleanedLine)
      } else if (shouldStartNewParagraph(current.toString(), cleanedLine, splitOnShortSentence, includeMarkers)) {
        flushCurrent()
        current.append(cleanedLine)
      } else {
        current.append(' ').append(cleanedLine)
      }
    }
    flushCurrent()
    val joined = paragraphs.joinToString("\n\n")
    return if (stripClutter) hyphenBreakRegex.replace(joined, "$1$2").trim() else joined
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
    val nextStartsParagraph = nextFirst.isUpperCase() || nextFirst in '\u0900'..'\u097F'
    return prevLine.endsWith(':') || (nextStartsParagraph && prevLine.length < 58)
  }
}
