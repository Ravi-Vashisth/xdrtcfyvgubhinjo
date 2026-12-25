package com.example.engine.text

enum class VoiceRole {
  NARRATION,
  DIALOGUE,
  HEADING,
}

enum class ScriptType {
  LATIN,
  DEVANAGARI,
  OTHER,
}

data class SpeechChunk(
  val text: String,
  val speedFactor: Float,
  val prePauseMs: Long,
  val postPauseMs: Long,
  val voiceRole: VoiceRole,
  val script: ScriptType = ScriptType.LATIN,
  val isParagraphEnd: Boolean = false,
  val isHeading: Boolean = false,
  val isSceneOrChapterBreak: Boolean = false,
)

/**
 * Splits normalized document prose into low-latency (<160 char) TTS chunks with
 * prosody timings, dialogue/heading/parenthetical tagging, and Unicode script routing.
 */
object LanguageAndProsodyRouter {

  const val MAX_CHUNK_CHARS = 160
  private const val HEADING_PRE_PAUSE_MS = 700L
  private const val HEADING_POST_PAUSE_MS = 450L
  private const val HEADING_SPEED = 0.93f
  private const val PARENTHETICAL_SPEED = 1.05f
  private const val MAX_ALL_CAPS_HEADING_CHARS = 80

  private val paragraphSplitRegex = Regex("""\n\s*\n+""")
  private val markdownHeadingRegex = Regex("""^\s{0,3}#{1,6}\s+(.+?)\s*#*\s*$""")
  private val majorChapterHeadingRegex =
    Regex(
      """^\s*(?:chapter|prologue|epilogue|preface|introduction|foreword|conclusion|afterword|appendix|part\s+|act\s+|book\s+|volume\s+|lesson\s+|module\s+|canto\s+|अध्याय|प्रस्तावना|उपसंहार|भाग|खंड|सर्ग|कांड|परिच्छेद|प्रकरण|इकाई|पाठ|भूमिका|आमुख|परिशिष्ट)""",
      RegexOption.IGNORE_CASE,
    )

  internal fun isMajorChapterTitle(headingText: String): Boolean =
    majorChapterHeadingRegex.containsMatchIn(headingText)

  // Splits at real English/Hindi terminators [.!?।॥] or sentence-final ellipsis (.../…), keeping closing delimiters attached.
  private val sentenceBoundaryRegex =
    Regex("""(?:(?:\.\.\.|\u2026)|(?<=[!?।॥])|(?<=(?<!\.)\.(?!\d)))(?:["”'’\)\]]*)(?=\s|$)""")

  private val protectedAbbreviations =
    TextCleanupHelper.protectedAbbrevSet +
      setOf(
        "u.s.", "u.k.", "inc.", "ltd.", "pvt.", "co.", "corp.", "rev.", "gen.", "col.",
        "lt.", "sgt.", "capt.", "gov.", "sen.", "rep.", "pres.", "maj.", "adm.", "hon.",
        "adv.", "ed.", "est.", "govt.", "assoc.", "univ.", "intl.", "misc.", "ref.", "nos.",
        "p.a.", "w.r.t.", "a.k.a.", "viz.", "cf.", "op.", "cit.",
        "smt.", "shri.", "kum.", "pt.", "er.", "c.a.", "c.s.", "rs.", "cr.", "lk.",
        "jan.", "feb.", "mar.", "apr.", "jun.", "jul.", "aug.", "sep.", "sept.", "oct.", "nov.", "dec.",
        // Hindi / Indian abbreviations
        "श्री.", "डॉ.", "प्रो.", "ई.", "पू.", "रु.", "पृ.", "सं.", "कि.मी.", "कि.म.", "से.मी.", "मि.ली.",
        "क्र.", "उदा.", "स्व.", "ई.पू.", "पं.", "श्रीमती.", "सुश्री.", "दि.", "ता.", "मि.",
        "ग्रा.", "कि.ग्रा.", "पृ.सं.", "अनु.",
      )

  private val singleInitialRegex = Regex("""^[A-Z]\.$""")
  private val numberedListPrefixRegex = Regex("""^\s*\d+\.$""")

  // Inline prosody spans: quoted dialogue ("..." / “...” / ‘...’) or parenthetical remarks (...).
  // Opening quotes must follow start/opening punctuation; closing quotes cannot follow whitespace
  // so contractions (don’t, it’s) and unclosed quotes never swallow unrelated narration.
  private val inlineSpanRegex =
    Regex(
      """(?:^|(?<=[\s(\[—–:,;]))(?:"[^"\n]*[^\s"\n]"|\u201C[^\u201D\n]*[^\s\u201D\n]\u201D|\u2018(?:[^\u2019\n]|(?<=[A-Za-z])\u2019(?=[A-Za-z]))*[^\s\u2019\n]\u2019|\([^()\n]{3,}\))(?=$|[\s.,;:!?)\]—–])""",
    )

  private val clauseSplitDelimiters = charArrayOf(',', ';', ':', '—', '–')

  fun route(normalizedText: String): List<SpeechChunk> {
    if (normalizedText.isBlank()) return emptyList()

    val chunks = mutableListOf<SpeechChunk>()
    val paragraphs = paragraphSplitRegex.split(normalizedText.trim())

    for ((pIndex, rawParagraph) in paragraphs.withIndex()) {
      val paragraph = rawParagraph.trim()
      if (paragraph.isEmpty()) continue

      val paragraphScript = detectScript(paragraph)
      val lines = reflowParagraphLines(paragraph)

      for ((lIndex, line) in lines.withIndex()) {
        if (line == SpokenTextNormalizer.SCENE_BREAK_MARKER) {
          if (chunks.isNotEmpty()) {
            val prev = chunks.last()
            chunks[chunks.lastIndex] =
              prev.copy(
                postPauseMs = maxOf(prev.postPauseMs, 1100L),
                isParagraphEnd = true,
                isSceneOrChapterBreak = true,
              )
          }
          continue
        }

        val isParagraphStart = pIndex > 0 && lIndex == 0
        val headingText = extractHeadingText(line)
        if (headingText != null) {
          val headingScript = resolveChunkScript(headingText, paragraphScript)
          val isChapterBreak = isMajorChapterTitle(headingText)
          emitBoundedChunks(
            text = headingText,
            speedFactor = HEADING_SPEED,
            prePauseMs = HEADING_PRE_PAUSE_MS,
            postPauseMs = HEADING_POST_PAUSE_MS,
            voiceRole = VoiceRole.HEADING,
            script = headingScript,
            isParagraphEnd = true,
            isHeading = true,
            isSceneOrChapterBreak = isChapterBreak,
            out = chunks,
          )
          continue
        }

        if (TextCleanupHelper.isTablePlaceholderLine(line)) {
          val cueScript = resolveChunkScript(line, paragraphScript)
          chunks.add(
            SpeechChunk(
              text = line,
              speedFactor = 1.0f,
              prePauseMs = 180L,
              postPauseMs = 380L,
              voiceRole = VoiceRole.NARRATION,
              script = cueScript,
              isParagraphEnd = true,
              isHeading = false,
              isSceneOrChapterBreak = false,
            ),
          )
          continue
        }

        val spans = splitInlineProsodySpans(line)
        val isLastLineInPara = lIndex == lines.lastIndex
        for ((spIndex, span) in spans.withIndex()) {
          val sentences = splitIntoSentences(span.text)
          val isLastSpan = spIndex == spans.lastIndex
          for ((sIndex, sentence) in sentences.withIndex()) {
            val isFirstInPara = isParagraphStart && spIndex == 0 && sIndex == 0
            val isLastInPara = isLastLineInPara && isLastSpan && sIndex == sentences.lastIndex
            val spanPrePause =
              when {
                span.prePauseMs > 0L && sIndex == 0 -> span.prePauseMs
                isFirstInPara -> 220L
                else -> 0L
              }
            val spanPostPause =
              if (sIndex == sentences.lastIndex) span.postPauseMs else sentenceEndPause(sentence)
            val spanScript = resolveChunkScript(sentence, paragraphScript)
            emitBoundedChunks(
              text = sentence,
              speedFactor = span.speedFactor,
              prePauseMs = spanPrePause,
              postPauseMs = spanPostPause,
              voiceRole = span.voiceRole,
              script = spanScript,
              isParagraphEnd = isLastInPara,
              isHeading = false,
              isSceneOrChapterBreak = false,
              out = chunks,
            )
          }
        }
      }
    }

    return chunks
  }

  fun detectScript(text: String): ScriptType {
    var latinCount = 0
    var devanagariCount = 0
    var otherCount = 0

    var i = 0
    while (i < text.length) {
      val cp = text.codePointAt(i)
      i += Character.charCount(cp)
      if (!Character.isLetter(cp)) continue

      when (Character.UnicodeBlock.of(cp)) {
        Character.UnicodeBlock.BASIC_LATIN,
        Character.UnicodeBlock.LATIN_1_SUPPLEMENT,
        Character.UnicodeBlock.LATIN_EXTENDED_A,
        Character.UnicodeBlock.LATIN_EXTENDED_B,
        Character.UnicodeBlock.LATIN_EXTENDED_ADDITIONAL -> latinCount++
        Character.UnicodeBlock.DEVANAGARI,
        Character.UnicodeBlock.DEVANAGARI_EXTENDED -> devanagariCount++
        null -> otherCount++
        else -> otherCount++
      }
    }

    return when {
      latinCount == 0 && devanagariCount == 0 && otherCount == 0 -> ScriptType.LATIN
      devanagariCount >= latinCount && devanagariCount >= otherCount && devanagariCount > 0 ->
        ScriptType.DEVANAGARI
      latinCount >= devanagariCount && latinCount >= otherCount && latinCount > 0 ->
        ScriptType.LATIN
      else -> ScriptType.OTHER
    }
  }

  private fun resolveChunkScript(chunkText: String, paragraphFallback: ScriptType): ScriptType {
    val hasLetters = chunkText.any { Character.isLetter(it.code) }
    return if (hasLetters) detectScript(chunkText) else paragraphFallback
  }

  private val listItemStartRegex = Regex("""^\s*(?:[-*•]\s+|\d+[.)]\s+)""")

  private fun reflowParagraphLines(paragraph: String): List<String> {
    val rawLines = paragraph.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (rawLines.size <= 1) return rawLines

    val merged = mutableListOf<String>()
    val current = StringBuilder()

    fun flush() {
      if (current.isNotEmpty()) {
        merged.add(current.toString().trim())
        current.clear()
      }
    }

    for (line in rawLines) {
      if (line == SpokenTextNormalizer.SCENE_BREAK_MARKER || extractHeadingText(line) != null) {
        flush()
        merged.add(line)
        continue
      }
      if (listItemStartRegex.containsMatchIn(line)) {
        flush()
        current.append(line)
        continue
      }
      if (current.isEmpty()) {
        current.append(line)
      } else {
        current.append(' ').append(line)
      }
    }
    flush()
    return merged
  }

  private fun extractHeadingText(line: String): String? {
    val mdMatch = markdownHeadingRegex.matchEntire(line)
    if (mdMatch != null) {
      return mdMatch.groupValues[1].trim().takeIf { it.isNotEmpty() }
    }

    if (line.length <= MAX_ALL_CAPS_HEADING_CHARS) {
      var letterCount = 0
      var allUpper = true
      var i = 0
      while (i < line.length) {
        val cp = line.codePointAt(i)
        i += Character.charCount(cp)
        if (Character.isLetter(cp)) {
          letterCount++
          if (!Character.isUpperCase(cp)) {
            allUpper = false
            break
          }
        }
      }
      if (allUpper && letterCount >= 2 && !line.endsWith(",")) {
        return line
      }
    }

    return null
  }

  private fun splitIntoSentences(text: String): List<String> {
    val result = mutableListOf<String>()
    var start = 0
    for (match in sentenceBoundaryRegex.findAll(text)) {
      val end = match.range.last + 1
      val piece = text.substring(start, end).trim()
      if (piece.isEmpty()) continue
      if (isProtectedAbbreviation(piece)) continue
      if (numberedListPrefixRegex.matches(piece)) continue

      val matchedValue = match.value
      if (matchedValue.startsWith("...") || matchedValue.startsWith('\u2026')) {
        val nextNonSpace = nextNonWhitespaceChar(text, end)
        if (nextNonSpace != null && !nextNonSpace.isUpperCase() && nextNonSpace !in '\u0900'..'\u097F') {
          continue
        }
      }

      result.add(piece)
      start = end
    }
    if (start < text.length) {
      val tail = text.substring(start).trim()
      if (tail.isNotEmpty()) {
        result.add(tail)
      }
    }
    return result
  }

  private fun nextNonWhitespaceChar(text: String, fromIndex: Int): Char? {
    var i = fromIndex
    while (i < text.length && text[i].isWhitespace()) i++
    return text.getOrNull(i)
  }

  private fun isProtectedAbbreviation(segment: String): Boolean {
    val rawLastToken = segment.substringAfterLast(' ')
    val cleanedToken = rawLastToken.trimStart('"', '\u201C', '\'', '\u2018', '(', '[')
    val lowerToken = cleanedToken.lowercase()
    return lowerToken in protectedAbbreviations ||
      lowerToken.endsWith("e.g.") ||
      lowerToken.endsWith("i.e.") ||
      singleInitialRegex.matches(cleanedToken)
  }

  private fun splitInlineProsodySpans(sentence: String): List<ProsodySpan> {
    val spans = mutableListOf<ProsodySpan>()
    var cursor = 0

    for (match in inlineSpanRegex.findAll(sentence)) {
      if (match.range.first > cursor) {
        val before = sentence.substring(cursor, match.range.first).trim()
        if (before.isNotEmpty()) {
          spans.add(
            ProsodySpan(
              text = before,
              speedFactor = 1.0f,
              prePauseMs = 0L,
              postPauseMs = sentenceEndPause(before),
              voiceRole = VoiceRole.NARRATION,
            ),
          )
        }
      }

      val token = match.value.trim()
      val isQuote =
        (token.startsWith('"') && token.endsWith('"')) ||
          (token.startsWith('\u201C') && token.endsWith('\u201D')) ||
          (token.startsWith('\u2018') && token.endsWith('\u2019'))
      val inner = if (token.length >= 2) token.substring(1, token.length - 1).trim() else ""

      if (inner.isNotEmpty()) {
        if (isQuote) {
          spans.add(
            ProsodySpan(
              text = token,
              speedFactor = 1.0f,
              prePauseMs = 150L,
              postPauseMs = 280L,
              voiceRole = VoiceRole.DIALOGUE,
            ),
          )
        } else {
          spans.add(
            ProsodySpan(
              text = token,
              speedFactor = PARENTHETICAL_SPEED,
              prePauseMs = 120L,
              postPauseMs = 150L,
              voiceRole = VoiceRole.NARRATION,
            ),
          )
        }
      }

      cursor = match.range.last + 1
    }

    if (cursor < sentence.length) {
      val tail = sentence.substring(cursor).trim()
      if (tail.isNotEmpty()) {
        spans.add(
          ProsodySpan(
            text = tail,
            speedFactor = 1.0f,
            prePauseMs = 0L,
            postPauseMs = sentenceEndPause(tail),
            voiceRole = VoiceRole.NARRATION,
          ),
        )
      }
    }

    return spans
  }

  private fun sentenceEndPause(text: String): Long {
    val last = text.lastOrNull() ?: return 220L
    return when (last) {
      '.', '!', '?', '।', '॥' -> 320L
      ',', ';', ':' -> 120L
      else -> 220L
    }
  }

  private fun emitBoundedChunks(
    text: String,
    speedFactor: Float,
    prePauseMs: Long,
    postPauseMs: Long,
    voiceRole: VoiceRole,
    script: ScriptType,
    isParagraphEnd: Boolean,
    isHeading: Boolean,
    isSceneOrChapterBreak: Boolean,
    out: MutableList<SpeechChunk>,
  ) {
    val segments = splitToMaxChars(text, MAX_CHUNK_CHARS)
    for ((idx, segment) in segments.withIndex()) {
      val isFirst = idx == 0
      val isLast = idx == segments.lastIndex
      out.add(
        SpeechChunk(
          text = segment,
          speedFactor = speedFactor,
          prePauseMs = if (isFirst) prePauseMs else 0L,
          postPauseMs = if (isLast) postPauseMs else 90L,
          voiceRole = voiceRole,
          script = script,
          isParagraphEnd = isLast && isParagraphEnd,
          isHeading = isHeading,
          isSceneOrChapterBreak = isLast && isSceneOrChapterBreak,
        ),
      )
    }
  }

  private const val MAX_CHUNK_SOFT_OVERFLOW = 12

  private fun splitToMaxChars(text: String, maxChars: Int): List<String> {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return emptyList()
    // Allow a tiny soft overflow to avoid creating awkward 1–2 word trailing chunks like "है।" / "रहे हैं।".
    if (trimmed.length <= maxChars + MAX_CHUNK_SOFT_OVERFLOW) return listOf(trimmed)

    val chunks = mutableListOf<String>()
    var remaining = trimmed

    while (remaining.length > maxChars + MAX_CHUNK_SOFT_OVERFLOW) {
      val windowEnd = maxChars
      val minPreferredSplit = (maxChars * 0.35).toInt()

      // 1. Prefer splitting at a natural clause delimiter (, ; : — –) within bounds
      var splitIndex = -1
      for (i in windowEnd - 1 downTo minPreferredSplit) {
        if (remaining[i] in clauseSplitDelimiters) {
          splitIndex = i + 1 // keep delimiter on the left chunk
          break
        }
      }

      // 2. Otherwise split at the nearest whitespace <= maxChars, avoiding decimal/version boundaries
      if (splitIndex <= 0) {
        for (i in windowEnd downTo 1) {
          if (remaining[i].isWhitespace() && !isVersionOrDecimalSplit(remaining, i)) {
            splitIndex = i
            break
          }
        }
      }
      if (splitIndex <= 0) {
        for (i in windowEnd downTo 1) {
          if (remaining[i].isWhitespace()) {
            splitIndex = i
            break
          }
        }
      }

      // 3. Hard boundary if a single unbroken token exceeds maxChars
      if (splitIndex <= 0) {
        splitIndex = maxChars
      }

      val part = remaining.substring(0, splitIndex).trim()
      if (part.isNotEmpty()) {
        chunks.add(part)
      }
      remaining = remaining.substring(splitIndex).trimStart()
    }

    if (remaining.isNotEmpty()) {
      chunks.add(remaining)
    }

    // Rebalance an orphan 1–2 word trailing chunk (e.g. "है।", "रहे हैं।") by folding into the previous chunk
    // or shifting the final break left to the preceding clause/word boundary.
    if (chunks.size >= 2) {
      val last = chunks.last()
      val lastWords = last.split(whitespaceSplitRegex).count { it.isNotEmpty() }
      if (lastWords <= 2 && last.length <= 20) {
        val prev = chunks[chunks.size - 2]
        val merged = "$prev $last"
        if (merged.length <= maxChars + MAX_CHUNK_SOFT_OVERFLOW + 8) {
          chunks[chunks.size - 2] = merged
          chunks.removeAt(chunks.lastIndex)
        } else {
          // Shift the boundary earlier at a comma/clause or whitespace so the tail holds a balanced phrase.
          var earlierBreak = -1
          val minKeep = (prev.length * 0.45).toInt()
          for (i in prev.length - 1 downTo minKeep) {
            if (prev[i] in clauseSplitDelimiters) {
              earlierBreak = i + 1
              break
            }
          }
          if (earlierBreak <= 0) {
            var wordsSeen = 0
            for (i in prev.length - 1 downTo minKeep) {
              if (prev[i].isWhitespace()) {
                wordsSeen++
                if (wordsSeen >= 2 && !isVersionOrDecimalSplit(prev, i)) {
                  earlierBreak = i
                  break
                }
              }
            }
          }
          if (earlierBreak > 0) {
            val leftPart = prev.substring(0, earlierBreak).trim()
            val movedRight = prev.substring(earlierBreak).trim()
            if (leftPart.isNotEmpty() && movedRight.isNotEmpty()) {
              chunks[chunks.size - 2] = leftPart
              chunks[chunks.lastIndex] = "$movedRight $last"
            }
          }
        }
      }
    }

    return chunks
  }

  private val whitespaceSplitRegex = Regex("""\s+""")

  private val spokenPointNumberRegex =
    Regex("""^(?:\.\d+|point\s+(?:\d+|zero|oh|one|two|three|four|five|six|seven|eight|nine|ten)\b)""", RegexOption.IGNORE_CASE)

  private fun isVersionOrDecimalSplit(text: String, splitIndex: Int): Boolean {
    val left = text.substring(0, splitIndex).trimEnd()
    val right = text.substring(splitIndex).trimStart()
    if (left.endsWith(" point", ignoreCase = true) || left.equals("point", ignoreCase = true)) {
      return true
    }
    return spokenPointNumberRegex.containsMatchIn(right)
  }

  private data class ProsodySpan(
    val text: String,
    val speedFactor: Float,
    val prePauseMs: Long,
    val postPauseMs: Long,
    val voiceRole: VoiceRole,
  )
}

/**
 * Zero-dependency, lossless TSV serializer for persisting cleaned [SpeechChunk] lists in Room
 * so re-opening an imported book skips PDF extraction and full-book regex normalization.
 */
object SpeechChunkCodec {
  private const val FIELD_COUNT = 9

  fun encode(chunks: List<SpeechChunk>): String {
    if (chunks.isEmpty()) return ""
    val sb = StringBuilder(chunks.size * 96)
    for ((idx, chunk) in chunks.withIndex()) {
      if (idx > 0) sb.append('\n')
      sb.append(chunk.speedFactor).append('\t')
        .append(chunk.prePauseMs).append('\t')
        .append(chunk.postPauseMs).append('\t')
        .append(chunk.voiceRole.name).append('\t')
        .append(chunk.script.name).append('\t')
        .append(if (chunk.isParagraphEnd) '1' else '0').append('\t')
        .append(if (chunk.isHeading) '1' else '0').append('\t')
        .append(if (chunk.isSceneOrChapterBreak) '1' else '0').append('\t')
        .append(escapeField(chunk.text))
    }
    return sb.toString()
  }

  fun decode(encoded: String): List<SpeechChunk> {
    if (encoded.isBlank()) return emptyList()
    val lines = encoded.split('\n')
    val result = ArrayList<SpeechChunk>(lines.size)
    for (line in lines) {
      if (line.isEmpty()) continue
      val parts = line.split('\t', limit = FIELD_COUNT)
      if (parts.size < FIELD_COUNT) continue
      val text = unescapeField(parts[8])
      if (text.isEmpty()) continue
      result.add(
        SpeechChunk(
          text = text,
          speedFactor = parts[0].toFloatOrNull() ?: 1.0f,
          prePauseMs = parts[1].toLongOrNull() ?: 0L,
          postPauseMs = parts[2].toLongOrNull() ?: 220L,
          voiceRole = runCatching { VoiceRole.valueOf(parts[3]) }.getOrDefault(VoiceRole.NARRATION),
          script = runCatching { ScriptType.valueOf(parts[4]) }.getOrDefault(ScriptType.LATIN),
          isParagraphEnd = parts[5] == "1",
          isHeading = parts[6] == "1",
          isSceneOrChapterBreak = parts[7] == "1",
        ),
      )
    }
    return result
  }

  private fun escapeField(value: String): String {
    val sb = StringBuilder(value.length)
    for (ch in value) {
      when (ch) {
        '\\' -> sb.append("\\\\")
        '\n' -> sb.append("\\n")
        '\r' -> sb.append("\\r")
        '\t' -> sb.append("\\t")
        else -> sb.append(ch)
      }
    }
    return sb.toString()
  }

  private fun unescapeField(value: String): String {
    if (!value.contains('\\')) return value
    val sb = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
      val ch = value[i]
      if (ch == '\\' && i + 1 < value.length) {
        when (value[i + 1]) {
          'n' -> sb.append('\n')
          'r' -> sb.append('\r')
          't' -> sb.append('\t')
          '\\' -> sb.append('\\')
          else -> sb.append(value[i + 1])
        }
        i += 2
      } else {
        sb.append(ch)
        i++
      }
    }
    return sb.toString()
  }
}
