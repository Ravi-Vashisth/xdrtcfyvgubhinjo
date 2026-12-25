package com.example.engine.text

import java.io.File

/**
 * Pure-Kotlin rule-based Devanagari-to-IPA grapheme-to-phoneme engine tuned for
 * Kokoro-82M via ONNX Runtime Android (zero GPL dependencies).
 */
object HindiDevanagariG2p {

  const val MAX_PHONEME_CODEPOINTS = 299

  private const val VIRAMA = '\u094D'
  private const val NUKTA = '\u093C'
  private const val ANUSVARA = '\u0902'
  private const val CHANDRABINDU = '\u0901'
  private const val VISARGA = '\u0903'
  private const val DANDA = '\u0964'
  private const val DOUBLE_DANDA = '\u0965'
  private const val INHERENT_SCHWA = "ə"

  data class LanguageRun(
    val text: String,
    val isDevanagari: Boolean,
  )

  private data class G2pUnit(
    val consonantIpa: String,
    val vowelIpa: String,
    val isSchwa: Boolean,
    val isVowelOnly: Boolean,
    val isAfterConjunct: Boolean,
    val nasalRaw: Char? = null,
    val hasVisarga: Boolean = false,
  )

  private val independentVowels: Map<Char, String> =
    mapOf(
      'अ' to "ə",
      'आ' to "aː",
      'इ' to "ɪ",
      'ई' to "iː",
      'उ' to "ʊ",
      'ऊ' to "uː",
      'ऋ' to "rɪ",
      'ऎ' to "e",
      'ए' to "eː",
      'ऐ' to "ɛː",
      'ऒ' to "o",
      'ओ' to "oː",
      'औ' to "ɔː",
      'ऑ' to "ɔː",
      'ऍ' to "æ",
      '\u0972' to "æ", // Marathi Candra A (ॲ)
    )

  private val dependentMatras: Map<Char, String> =
    mapOf(
      'ा' to "aː",
      'ि' to "ɪ",
      'ी' to "iː",
      'ु' to "ʊ",
      'ू' to "uː",
      'ृ' to "rɪ",
      'ॆ' to "e",
      'े' to "eː",
      'ै' to "ɛː",
      'ॉ' to "ɔː",
      'ॅ' to "æ",
      'ॊ' to "o",
      'ो' to "oː",
      'ौ' to "ɔː",
    )

  private val baseConsonants: Map<Char, String> =
    mapOf(
      'क' to "k",
      'ख' to "kʰ",
      'ग' to "ɡ",
      'घ' to "ɡʱ",
      'ङ' to "ŋ",
      'च' to "tʃ",
      'छ' to "tʃʰ",
      'ज' to "dʒ",
      'झ' to "dʒʱ",
      'ञ' to "ɲ",
      'ट' to "ʈ",
      'ठ' to "ʈʰ",
      'ड' to "ɖ",
      'ढ' to "ɖʱ",
      'ण' to "ɳ",
      'त' to "t̪",
      'थ' to "t̪ʰ",
      'द' to "d̪",
      'ध' to "d̪ʱ",
      'न' to "n",
      'प' to "p",
      'फ' to "pʰ",
      'ब' to "b",
      'भ' to "bʱ",
      'म' to "m",
      'य' to "j",
      'र' to "r",
      'ल' to "l",
      'ळ' to "ɭ",
      'व' to "ʋ",
      'श' to "ʃ",
      'ष' to "ʂ",
      'स' to "s",
      'ह' to "ɦ",
    )

  // Both combining nukta (base + U+093C) and precomposed Unicode nukta forms (U+0958..U+095F).
  private val nuktaConsonantsByBase: Map<Char, String> =
    mapOf(
      'क' to "q",
      'ख' to "x",
      'ग' to "ɣ",
      'ज' to "z",
      'फ' to "f",
      'ड' to "ɽ",
      'ढ' to "ɽʰ",
      'य' to "j",
      'न' to "n",
      'र' to "r",
    )

  private val precomposedNukta: Map<Char, String> =
    mapOf(
      '\u0958' to "q", // क़
      '\u0959' to "x", // ख़
      '\u095A' to "ɣ", // ग़
      '\u095B' to "z", // ज़
      '\u095C' to "ɽ", // ड़
      '\u095D' to "ɽʰ", // ढ़
      '\u095E' to "f", // फ़
      '\u095F' to "j", // य़
    )

  private val ipaFallbacks: Map<Int, String> =
    mapOf(
      'ʋ'.code to "v",
      'ɦ'.code to "h",
      'ɡ'.code to "g", // U+0261 -> ASCII g
      '\u032A'.code to "", // combining dental bridge (t̪ -> t, d̪ -> d)
      '\u02B1'.code to "ʰ", // breathy-voice aspiration (ɡʱ -> ɡʰ)
      'ʂ'.code to "ʃ",
      'ɭ'.code to "l",
      'ɽ'.code to "r",
      'ɲ'.code to "n",
      'ɳ'.code to "n",
      'ʈ'.code to "t",
      'ɖ'.code to "d",
      'ɣ'.code to "g",
      'q'.code to "k",
      'x'.code to "h",
      'ː'.code to "",
      '\u0303'.code to "",
    )

  private val secondaryFallbacks: Map<Int, String> =
    mapOf(
      'ʰ'.code to "h",
      'ʃ'.code to "s",
      'ʒ'.code to "z",
      'θ'.code to "t",
      'ð'.code to "d",
      'ŋ'.code to "n",
      'ə'.code to "a",
      'ʌ'.code to "a",
      'ɪ'.code to "i",
      'ʊ'.code to "u",
      'ɛ'.code to "e",
      'æ'.code to "a",
      'ɔ'.code to "o",
      'ɒ'.code to "o",
    )

  private val punctuationPassThrough = setOf('.', ',', '!', '?', ';', ':', '-', '—', '–', '(', ')')

  fun containsDevanagari(text: String): Boolean =
    text.any { it in '\u0900'..'\u097F' }

  private val timeOnlyTokenRegex = Regex("""^\d{1,2}:\d{2}(?::\d{2})?$""")
  private val meridiemTokenRegex = Regex("""^[AaPp]\.?[Mm]\.?[,.;:!?।॥\)\]"']*$""")
  private val combinedTimeMeridiemRegex = Regex("""^\d{1,2}:\d{2}(?::\d{2})?\s+[AaPp]\.?[Mm]\.?[,.;:!?।॥\)\]"']*$""")
  private val numberOnlyTokenRegex = Regex("""^\d+(?:[.,]\d+)*$""")
  private val commonUnitTokenRegex =
    Regex("""^(?:GB|MB|TB|KB|Mbps|Gbps|kbps|GHz|MHz|kHz|Hz|mAh|kWh|kW|MW|km/h|km|cm|mm|kg|mg|ml|mL|L|hrs?|mins?|secs?|yrs?)[,.;:!?।॥\)\]"']*$""")

  /**
   * Splits mixed Hinglish text into ordered Devanagari and non-Devanagari (English) runs.
   *
   * Keeps clock expressions like `5:30 PM` / `11:00 a.m.` and number+unit pairs like `256 GB`
   * glued together so meridiem markers and units never split into the wrong voice/run.
   */
  fun splitHinglishRuns(
    text: String,
    minLatinRunWords: Int = 1,
  ): List<LanguageRun> {
    if (text.isBlank()) return emptyList()
    if (!containsDevanagari(text)) return listOf(LanguageRun(text.trim(), isDevanagari = false))

    val rawTokens = text.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
    val tokens = ArrayList<String>(rawTokens.size)
    var tIdx = 0
    while (tIdx < rawTokens.size) {
      val curr = rawTokens[tIdx]
      val next = rawTokens.getOrNull(tIdx + 1)
      if (next != null && timeOnlyTokenRegex.matches(curr) && meridiemTokenRegex.matches(next)) {
        tokens.add("$curr $next")
        tIdx += 2
      } else if (next != null && numberOnlyTokenRegex.matches(curr) && commonUnitTokenRegex.matches(next)) {
        tokens.add("$curr $next")
        tIdx += 2
      } else {
        tokens.add(curr)
        tIdx += 1
      }
    }

    val rawRuns = mutableListOf<LanguageRun>()
    val current = StringBuilder()
    var currentIsDeva: Boolean? = null

    fun flush() {
      if (current.isNotEmpty() && currentIsDeva != null) {
        rawRuns.add(LanguageRun(current.toString().trim(), currentIsDeva!!))
        current.clear()
      }
    }

    for (idx in tokens.indices) {
      val token = tokens[idx]
      val isTimeMeridiem = combinedTimeMeridiemRegex.matches(token)
      val hasDeva = containsDevanagari(token)
      val hasLatin = !isTimeMeridiem && token.any { it in 'a'..'z' || it in 'A'..'Z' }
      val tokenIsDeva =
        when {
          hasDeva && !hasLatin -> true
          hasLatin && !hasDeva -> false
          hasDeva -> true
          currentIsDeva != null -> currentIsDeva // attach neutral tokens to preceding run
          else -> {
            // Leading neutral tokens (e.g., "15%" or "₹500" before "छूट") follow the next scripted word.
            var lookahead = true
            for (j in idx + 1 until tokens.size) {
              val nextIsTime = combinedTimeMeridiemRegex.matches(tokens[j])
              val nextHasDeva = containsDevanagari(tokens[j])
              val nextHasLatin = !nextIsTime && tokens[j].any { it in 'a'..'z' || it in 'A'..'Z' }
              if (nextHasDeva || nextHasLatin) {
                lookahead = nextHasDeva
                break
              }
            }
            lookahead
          }
        }

      if (currentIsDeva == null) {
        currentIsDeva = tokenIsDeva
        current.append(token)
      } else if (currentIsDeva == tokenIsDeva) {
        current.append(' ').append(token)
      } else {
        flush()
        currentIsDeva = tokenIsDeva
        current.append(token)
      }
    }
    flush()

    if (minLatinRunWords <= 1 || rawRuns.size <= 1) return rawRuns

    val merged = mutableListOf<LanguageRun>()
    for (run in rawRuns) {
      val effectiveIsDeva =
        if (!run.isDevanagari && countLatinAlphaWords(run.text) < minLatinRunWords) {
          true
        } else {
          run.isDevanagari
        }
      if (merged.isNotEmpty() && merged.last().isDevanagari == effectiveIsDeva) {
        val prev = merged[merged.lastIndex]
        merged[merged.lastIndex] = LanguageRun("${prev.text} ${run.text}".trim(), effectiveIsDeva)
      } else {
        merged.add(LanguageRun(run.text, effectiveIsDeva))
      }
    }
    return merged
  }

  private fun countLatinAlphaWords(text: String): Int =
    text.split(Regex("""\s+""")).count { token ->
      token.any { it in 'a'..'z' || it in 'A'..'Z' }
    }

  /**
   * Loads valid Unicode codepoints from Kokoro's `tokens.txt` (`<token> <id>` format).
   */
  fun loadSupportedCodepoints(tokensFile: File): Set<Int> {
    if (!tokensFile.isFile) return emptySet()
    val supported = HashSet<Int>(256)
    runCatching {
      tokensFile.forEachLine(Charsets.UTF_8) { rawLine ->
        if (rawLine.isEmpty()) return@forEachLine
        val token =
          if (rawLine.startsWith("  ")) {
            " "
          } else {
            val sep = rawLine.lastIndexOf(' ')
            if (sep <= 0) return@forEachLine
            rawLine.substring(0, sep)
          }
        var i = 0
        while (i < token.length) {
          val cp = token.codePointAt(i)
          supported.add(cp)
          i += Character.charCount(cp)
        }
      }
    }
    return supported
  }

  /**
   * Converts Hindi Devanagari text into Kokoro/eSpeak-compatible IPA string.
   * Pass [supportedCodepoints] from `tokens.txt` to guarantee zero unknown symbols reach ONNX.
   */
  fun toIpa(
    text: String,
    supportedCodepoints: Set<Int>? = null,
    englishLexicon: Map<String, String> = emptyMap(),
  ): String {
    if (text.isBlank()) return ""
    val hasDevanagari = containsDevanagari(text)
    val out = StringBuilder(text.length * 2)
    var i = 0
    while (i < text.length) {
      val ch = text[i]
      when {
        isDevanagariLetterOrMark(ch) -> {
          val start = i
          while (i < text.length && isDevanagariLetterOrMark(text[i])) i++
          val word = text.substring(start, i)
          out.append(transcribeWord(word))
        }
        ch == DANDA || ch == DOUBLE_DANDA -> {
          out.append('.')
          i++
        }
        ch in punctuationPassThrough -> {
          out.append(ch)
          i++
        }
        ch == '/' -> {
          if (out.isNotEmpty() && out[out.length - 1] != ' ') {
            out.append(' ')
          }
          i++
        }
        ch.isWhitespace() -> {
          if (out.isNotEmpty() && out[out.length - 1] != ' ') {
            out.append(' ')
          }
          i++
        }
        hasDevanagari && (ch in 'a'..'z' || ch in 'A'..'Z') -> {
          val start = i
          while (i < text.length && (text[i] in 'a'..'z' || text[i] in 'A'..'Z')) i++
          val latinWord = text.substring(start, i)
          val ipa =
            EnglishOovG2p.toIpa(latinWord, englishLexicon)
              .ifEmpty { englishLexicon[latinWord.lowercase(java.util.Locale.ROOT)] ?: EnglishOovG2p.wordToIpa(latinWord) }
          out.append(ipa)
        }
        ch.isDigit() || ch in 'a'..'z' || ch in 'A'..'Z' -> {
          out.append(ch.lowercaseChar())
          i++
        }
        else -> {
          val nextChar = text.getOrNull(i + 1)
          val nextIsWord =
            nextChar != null && (isDevanagariLetterOrMark(nextChar) || nextChar.isLetterOrDigit())
          val lastOut = out.lastOrNull()
          val prevNeedsSpace =
            lastOut != null &&
              lastOut != ' ' &&
              (lastOut !in punctuationPassThrough || lastOut in charArrayOf('.', ',', '!', '?', ';', ':'))
          if (prevNeedsSpace && nextIsWord) {
            out.append(' ')
          }
          i++
        }
      }
    }
    val rawIpa = out.toString().trim().replace(Regex("""\s+([.,!?;:])"""), "$1").replace(Regex("""\s{2,}"""), " ")
    return sanitizeIpa(rawIpa, supportedCodepoints)
  }

  /**
   * Sanitizes an IPA string against [supportedCodepoints] loaded from `tokens.txt`.
   * If [supportedCodepoints] is null/empty, returns [ipa] unchanged.
   */
  fun sanitizeIpa(ipa: String, supportedCodepoints: Set<Int>?): String {
    if (ipa.isEmpty() || supportedCodepoints.isNullOrEmpty()) return ipa
    val sb = StringBuilder(ipa.length)
    var i = 0
    while (i < ipa.length) {
      val cp = ipa.codePointAt(i)
      i += Character.charCount(cp)
      if (cp in supportedCodepoints) {
        sb.appendCodePoint(cp)
        continue
      }
      // Preserve nasalization before ʋ/v (→ m) and sibilants/ɦ/h/j (→ n) when tokens.txt lacks U+0303.
      if (cp == '\u0303'.code) {
        val nextBase = nextSignificantIpaChar(ipa, i)
        val nasalReplacement =
          when (nextBase) {
            'ʋ', 'v', 'p', 'b', 'm', 'f' -> 'm'
            'ʃ', 'ʂ', 's', 'ɦ', 'h', 'j' -> 'n'
            else -> null
          }
        if (nasalReplacement != null && nasalReplacement.code in supportedCodepoints) {
          sb.append(nasalReplacement)
          continue
        }
      }
      val mapped = ipaFallbacks[cp] ?: secondaryFallbacks[cp]
      if (mapped != null) {
        var j = 0
        while (j < mapped.length) {
          val mcp = mapped.codePointAt(j)
          j += Character.charCount(mcp)
          if (mcp in supportedCodepoints) {
            sb.appendCodePoint(mcp)
          } else {
            val second = secondaryFallbacks[mcp]
            if (second != null) {
              second.codePoints().forEach { scp ->
                if (scp in supportedCodepoints) sb.appendCodePoint(scp)
              }
            }
          }
        }
      }
    }
    return sb.toString().trim().replace(Regex("""\s{2,}"""), " ")
  }

  private fun nextSignificantIpaChar(ipa: String, fromIndex: Int): Char? {
    var idx = fromIndex
    while (idx < ipa.length) {
      val ch = ipa[idx]
      if (ch != 'ː' && ch != '\u032A' && ch != '\u02B1') {
        return ch
      }
      idx++
    }
    return null
  }

  /**
   * Converts Hindi text into chunked Unicode codepoint arrays strictly under [maxCodepoints]
   * (default 299), splitting cleanly at word/punctuation boundaries.
   */
  fun phonemizeToChunks(
    text: String,
    supportedCodepoints: Set<Int>? = null,
    maxCodepoints: Int = MAX_PHONEME_CODEPOINTS,
    englishLexicon: Map<String, String> = emptyMap(),
  ): List<IntArray> {
    val ipa = toIpa(text, supportedCodepoints, englishLexicon = englishLexicon)
    if (ipa.isBlank()) return emptyList()
    val limit = maxCodepoints.coerceIn(16, MAX_PHONEME_CODEPOINTS)
    val allPoints = toCodepointArray(ipa)
    if (allPoints.size <= limit) return listOf(allPoints)

    val chunks = mutableListOf<IntArray>()
    var start = 0
    while (start < allPoints.size) {
      val endMax = minOf(start + limit, allPoints.size)
      if (endMax == allPoints.size) {
        chunks.add(allPoints.copyOfRange(start, endMax))
        break
      }

      var split = -1
      // Prefer punctuation break in the upper half of the window.
      val minSplit = start + limit / 3
      for (idx in endMax - 1 downTo minSplit) {
        val cp = allPoints[idx]
        if (cp == '.'.code || cp == ','.code || cp == '!'.code || cp == '?'.code || cp == ';'.code) {
          split = idx + 1
          break
        }
      }
      // Otherwise split at whitespace boundary.
      if (split <= start) {
        for (idx in endMax - 1 downTo start + 1) {
          if (allPoints[idx] == ' '.code) {
            split = idx
            break
          }
        }
      }
      if (split <= start) {
        split = endMax
      }

      var sliceEnd = split
      while (sliceEnd > start && allPoints[sliceEnd - 1] == ' '.code) sliceEnd--
      if (sliceEnd > start) {
        chunks.add(allPoints.copyOfRange(start, sliceEnd))
      }
      start = split
      while (start < allPoints.size && allPoints[start] == ' '.code) start++
    }
    return chunks
  }

  private fun toCodepointArray(text: String): IntArray {
    val count = text.codePointCount(0, text.length)
    val arr = IntArray(count)
    var srcIdx = 0
    var dstIdx = 0
    while (srcIdx < text.length) {
      val cp = text.codePointAt(srcIdx)
      arr[dstIdx++] = cp
      srcIdx += Character.charCount(cp)
    }
    return arr
  }

  private fun transcribeWord(word: String): String {
    val units = parseWordToUnits(word)
    if (units.isEmpty()) return ""

    // Determine realized vowels for Hindi schwa-deletion rules (right-to-left syncope).
    val keepVowel = BooleanArray(units.size) { units[it].vowelIpa.isNotEmpty() }

    if (units.size >= 2) {
      val last = units.lastIndex
      val lastUnit = units[last]
      // Drop word-final inherent schwa unless preceded by a conjunct cluster, visarga, or final anusvara.
      if (
        lastUnit.isSchwa &&
        !lastUnit.isAfterConjunct &&
        !lastUnit.hasVisarga &&
        lastUnit.nasalRaw != ANUSVARA
      ) {
        keepVowel[last] = false
      }

      // Medial schwa deletion in VC_CV contexts (scan right-to-left; preserve schwa after anusvara nasal clusters like ज़िंदगी -> zɪnd̪əɡiː).
      for (i in last - 1 downTo 1) {
        val u = units[i]
        if (!u.isSchwa || u.isVowelOnly || u.isAfterConjunct || u.nasalRaw != null) continue
        val prev = units[i - 1]
        val prevHasVowel = keepVowel[i - 1]
        val next = units[i + 1]
        val nextIsConsonantWithVowel = !next.isVowelOnly && keepVowel[i + 1]
        if (prevHasVowel && prev.nasalRaw != ANUSVARA && nextIsConsonantWithVowel) {
          keepVowel[i] = false
        }
      }
    }

    val sb = StringBuilder(word.length * 2)
    for (i in units.indices) {
      val u = units[i]
      sb.append(u.consonantIpa)
      if (keepVowel[i]) {
        sb.append(u.vowelIpa)
      }
      when (u.nasalRaw) {
        CHANDRABINDU -> if (keepVowel[i]) sb.append('\u0303')
        ANUSVARA -> {
          val nextCons = units.getOrNull(i + 1)?.consonantIpa.orEmpty()
          val homorganic = homorganicNasalFor(nextCons)
          if (homorganic != null) {
            sb.append(homorganic)
          } else if (nextCons.isEmpty() && u.isSchwa) {
            sb.append('m')
          } else if (keepVowel[i]) {
            sb.append('\u0303')
          } else {
            sb.append('n')
          }
        }
        null -> Unit
      }
      if (u.hasVisarga) {
        sb.append('h')
      }
    }
    return sb.toString()
  }

  private fun parseWordToUnits(word: String): List<G2pUnit> {
    val units = mutableListOf<G2pUnit>()
    var i = 0
    var nextAfterConjunct = false

    while (i < word.length) {
      val ch = word[i]

      if (ch == '\u0950') { // ॐ
        i++
        units.add(
          G2pUnit(
            consonantIpa = "",
            vowelIpa = "oːm",
            isSchwa = false,
            isVowelOnly = true,
            isAfterConjunct = false,
          ),
        )
        nextAfterConjunct = false
        continue
      }

      if (ch == '\u093D') { // Avagraha ऽ
        i++
        if (units.isNotEmpty() && !units.last().vowelIpa.endsWith('ː')) {
          units.add(
            G2pUnit(
              consonantIpa = "",
              vowelIpa = "ː",
              isSchwa = false,
              isVowelOnly = true,
              isAfterConjunct = false,
            ),
          )
        }
        nextAfterConjunct = false
        continue
      }

      val independent = independentVowels[ch]
      if (independent != null) {
        var nasal: Char? = null
        var visarga = false
        i++
        while (i < word.length) {
          when (word[i]) {
            ANUSVARA, CHANDRABINDU -> {
              nasal = word[i]
              i++
            }
            VISARGA -> {
              visarga = true
              i++
            }
            else -> break
          }
        }
        units.add(
          G2pUnit(
            consonantIpa = "",
            vowelIpa = independent,
            isSchwa = independent == INHERENT_SCHWA,
            isVowelOnly = true,
            isAfterConjunct = false,
            nasalRaw = nasal,
            hasVisarga = visarga,
          ),
        )
        nextAfterConjunct = false
        continue
      }

      // Standard Hindi pronunciation for ज्ञ (ज + ् + ञ) is /ɡj/ rather than /dʒɲ/.
      if (ch == 'ज' && i + 2 < word.length && word[i + 1] == VIRAMA && word[i + 2] == 'ञ') {
        var consIpa = "ɡj"
        i += 3
        nextAfterConjunct = true
        if (i < word.length && word[i] == VIRAMA) {
          i++
          units.add(
            G2pUnit(
              consonantIpa = consIpa,
              vowelIpa = "",
              isSchwa = false,
              isVowelOnly = false,
              isAfterConjunct = true,
            ),
          )
          nextAfterConjunct = i < word.length && (word[i] in baseConsonants || word[i] in precomposedNukta)
          continue
        }
        var vowelIpa = INHERENT_SCHWA
        var isSchwa = true
        if (i < word.length && word[i] in dependentMatras) {
          vowelIpa = dependentMatras.getValue(word[i])
          isSchwa = false
          i++
        }
        var nasal: Char? = null
        var visarga = false
        while (i < word.length) {
          when (word[i]) {
            ANUSVARA, CHANDRABINDU -> {
              nasal = word[i]
              i++
            }
            VISARGA -> {
              visarga = true
              i++
            }
            else -> break
          }
        }
        units.add(
          G2pUnit(
            consonantIpa = consIpa,
            vowelIpa = vowelIpa,
            isSchwa = isSchwa,
            isVowelOnly = false,
            isAfterConjunct = true,
            nasalRaw = nasal,
            hasVisarga = visarga,
          ),
        )
        nextAfterConjunct = false
        continue
      }

      val preNukta = precomposedNukta[ch]
      val baseCons = preNukta ?: baseConsonants[ch]
      if (baseCons != null) {
        var consIpa = baseCons
        i++
        // Check combining nukta immediately after base consonant.
        if (i < word.length && word[i] == NUKTA) {
          consIpa = nuktaConsonantsByBase[ch] ?: consIpa
          i++
        }

        // Virama suppresses inherent vowel and forms a conjunct with the following consonant.
        if (i < word.length && word[i] == VIRAMA) {
          i++
          units.add(
            G2pUnit(
              consonantIpa = consIpa,
              vowelIpa = "",
              isSchwa = false,
              isVowelOnly = false,
              isAfterConjunct = nextAfterConjunct,
            ),
          )
          // Next consonant marks the end of a conjunct cluster (suppress final schwa deletion).
          nextAfterConjunct = i < word.length && (word[i] in baseConsonants || word[i] in precomposedNukta)
          continue
        }

        var vowelIpa = INHERENT_SCHWA
        var isSchwa = true
        if (i < word.length && word[i] in dependentMatras) {
          vowelIpa = dependentMatras.getValue(word[i])
          isSchwa = false
          i++
        }

        var nasal: Char? = null
        var visarga = false
        while (i < word.length) {
          when (word[i]) {
            ANUSVARA, CHANDRABINDU -> {
              nasal = word[i]
              i++
            }
            VISARGA -> {
              visarga = true
              i++
            }
            else -> break
          }
        }

        units.add(
          G2pUnit(
            consonantIpa = consIpa,
            vowelIpa = vowelIpa,
            isSchwa = isSchwa,
            isVowelOnly = false,
            isAfterConjunct = nextAfterConjunct,
            nasalRaw = nasal,
            hasVisarga = visarga,
          ),
        )
        nextAfterConjunct = false
        continue
      }

      // Skip stray combining marks safely.
      i++
    }

    return units
  }

  private fun homorganicNasalFor(nextConsonantIpa: String): String? =
    when {
      nextConsonantIpa.isEmpty() -> null
      nextConsonantIpa.startsWith("k") || nextConsonantIpa.startsWith("ɡ") || nextConsonantIpa.startsWith("g") || nextConsonantIpa.startsWith("q") || nextConsonantIpa.startsWith("x") -> "ŋ"
      nextConsonantIpa.startsWith("tʃ") || nextConsonantIpa.startsWith("dʒ") -> "ɲ"
      nextConsonantIpa.startsWith("ʈ") || nextConsonantIpa.startsWith("ɖ") || nextConsonantIpa.startsWith("ɽ") -> "ɳ"
      nextConsonantIpa.startsWith("t̪") || nextConsonantIpa.startsWith("d̪") || nextConsonantIpa.startsWith("n") || nextConsonantIpa.startsWith("r") || nextConsonantIpa.startsWith("l") -> "n"
      nextConsonantIpa.startsWith("p") || nextConsonantIpa.startsWith("b") || nextConsonantIpa.startsWith("m") || nextConsonantIpa.startsWith("f") -> "m"
      else -> null
    }

  private fun isDevanagariLetterOrMark(ch: Char): Boolean =
    ch in '\u0900'..'\u0963' || ch in '\u0970'..'\u097F'
}
