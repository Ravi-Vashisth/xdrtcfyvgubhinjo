package com.example.engine.text

import android.icu.text.MessageFormat
import com.example.engine.speech.AbbrevBook
import com.example.engine.speech.AcronymsBook
import com.example.engine.speech.HinglishCoreBook
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

/**
 * Normalizes raw document text (PDF/Web) into speakable prose for offline TTS models
 * (Kokoro-82M via ONNX Runtime Android, zero GPL dependencies).
 *
 * Thread-safe and stateless across calls; caches ICU formatters per Locale.
 */
object SpokenTextNormalizer {

  /** User-defined pronunciation override supporting both literal word boundaries and regex patterns. */
  data class PronunciationRule(
    val pattern: String,
    val replacement: String,
    val isRegex: Boolean = false,
  )

  const val SCENE_BREAK_MARKER = TextCleanupHelper.SCENE_BREAK_MARKER
  private const val TABLE_SPOKEN_CUE = TextCleanupHelper.TABLE_SPOKEN_CUE

  private val spelloutCache = ConcurrentHashMap<String, MessageFormat>()
  private val hindiIndiaLocale: Locale = Locale.Builder().setLanguage("hi").setRegion("IN").build()
  private val englishIndiaLocale: Locale = Locale.Builder().setLanguage("en").setRegion("IN").build()
  private const val MAX_USER_REGEX_LENGTH = 200

  @Volatile private var abbrevEnBook: AbbrevBook? = null
  @Volatile private var abbrevHiBook: AbbrevBook? = null
  @Volatile private var acronymsBook: AcronymsBook? = null
  @Volatile private var hinglishBook: HinglishCoreBook? = null
  @Volatile private var extraAbbrevEnRules: List<Pair<Regex, String>> = emptyList()
  @Volatile private var extraAbbrevHiRules: List<Pair<Regex, String>> = emptyList()

  private val hinglishWordRegex by lazy { Regex("""[\p{L}\p{M}]+""") }

  // Keys already handled by specialized/context-guarded rules or currency/fiscal logic.
  private val hardcodedOrContextEnAbbrevs =
    setOf(
      "mr.", "mrs.", "ms.", "dr.", "prof.", "sr.", "jr.", "st.", "hon.", "adv.", "er.",
      "smt.", "kum.", "pt.", "maj.", "adm.", "sec.", "art.", "para.", "cl.", "fig.", "figs.",
      "eq.", "eqs.", "ref.", "vol.", "ch.", "p.", "pp.", "no.", "nos.", "vs.", "viz.", "i.e.",
      "e.g.", "etc.", "w.r.t.", "a.k.a.", "p.a.", "approx.", "avg.", "min.", "max.", "dept.",
      "govt.", "univ.", "assoc.", "intl.", "pvt.", "ltd.", "rs.", "cr.", "lk.", "fy", "rev.",
    )
  private val hardcodedOrContextHiAbbrevs =
    setOf(
      "डॉ.", "प्रो.", "पं.", "उदा.", "क्र.", "सं.", "पृ.", "दि.", "ई.पू.", "ई.",
      "कि.मी.", "कि.म.", "से.मी.", "मि.ली.", "कि.ग्रा.", "रु.",
    )

  /**
   * Installs lazily loaded Phase 2B rule books without breaking existing hardcoded/contextual
   * normalization rules. Safe to call with nulls (reverts cleanly to built-in rules).
   */
  fun installRuleBooks(
    abbrevEn: AbbrevBook? = null,
    abbrevHi: AbbrevBook? = null,
    acronyms: AcronymsBook? = null,
    hinglish: HinglishCoreBook? = null,
  ) {
    abbrevEnBook = abbrevEn
    abbrevHiBook = abbrevHi
    acronymsBook = acronyms
    hinglishBook = hinglish

    extraAbbrevEnRules =
      if (abbrevEn == null || abbrevEn.size == 0) {
        emptyList()
      } else {
        val unique = LinkedHashMap<String, String>()
        for ((k, v) in abbrevEn.expansions) {
          val lower = k.lowercase(Locale.ROOT)
          if (lower.isEmpty() || v.isEmpty() || lower in hardcodedOrContextEnAbbrevs) continue
          unique.putIfAbsent(lower, v)
        }
        unique.entries
          .sortedByDescending { it.key.length }
          .map { (key, exp) ->
            Regex("""(?i)(?<!\w)${Regex.escape(key)}(?!\w)""") to exp
          }
      }

    extraAbbrevHiRules =
      if (abbrevHi == null || abbrevHi.size == 0) {
        emptyList()
      } else {
        val unique = LinkedHashMap<String, String>()
        for ((k, v) in abbrevHi.expansions) {
          val trimmed = k.trim()
          if (trimmed.isEmpty() || v.isEmpty() || trimmed in hardcodedOrContextHiAbbrevs) continue
          unique.putIfAbsent(trimmed, v)
        }
        unique.entries
          .sortedByDescending { it.key.length }
          .map { (key, exp) ->
            Regex("""(?<![\p{L}\p{M}\p{N}_])${Regex.escape(key)}(?![\p{L}\p{M}])""") to exp
          }
      }
  }

  internal fun resetRuleBooksForTest() {
    installRuleBooks(abbrevEn = null, abbrevHi = null, acronyms = null, hinglish = null)
  }

  /**
   * Returns true only when [text] contains Devanagari or at least two unambiguous non-ALL-CAPS
   * Roman-Hindi tokens from the installed [HinglishCoreBook], guarding ordinary English prose.
   */
  internal fun hasStrongHinglishContext(text: String): Boolean {
    val book = hinglishBook ?: return false
    if (book.size == 0 || text.isBlank()) return false
    if (text.any { it in '\u0900'..'\u097F' }) return true
    var unambiguous = 0
    for (m in hinglishWordRegex.findAll(text)) {
      val token = m.value
      if (isProtectedAllCapsOrAcronym(token)) continue
      val entry = book.lookup(token)
      if (entry != null && !entry.collisionSensitive) {
        unambiguous++
        if (unambiguous >= 2) return true
      }
    }
    return false
  }

  private fun isProtectedAllCapsOrAcronym(token: String): Boolean {
    if (token.length >= 2 && token.all { it.isUpperCase() }) return true
    val acr = acronymsBook
    if (acr != null && acr.classify(token) != AcronymsBook.AcronymKind.NONE) return true
    return false
  }

  private val hinglishSentenceSeparatorRegex by lazy { Regex("""[.!?।\n]+""") }

  private fun transliterateHinglishTokens(input: String): String {
    val book = hinglishBook ?: return input
    if (book.size == 0 || input.isEmpty()) return input

    val separators = hinglishSentenceSeparatorRegex.findAll(input).toList()
    if (separators.isEmpty()) {
      return transliterateHinglishSegment(input, book)
    }

    var sb: StringBuilder? = null
    var segStart = 0
    for (sep in separators) {
      val segment = input.substring(segStart, sep.range.first)
      val transformed = transliterateHinglishSegment(segment, book)
      if (transformed !== segment) {
        val out = sb ?: StringBuilder(input.length + 16).also {
          it.append(input, 0, segStart)
          sb = it
        }
        out.append(transformed)
        out.append(input, sep.range.first, sep.range.last + 1)
      } else {
        sb?.append(segment)?.append(input, sep.range.first, sep.range.last + 1)
      }
      segStart = sep.range.last + 1
    }
    if (segStart < input.length) {
      val segment = input.substring(segStart)
      val transformed = transliterateHinglishSegment(segment, book)
      if (transformed !== segment) {
        val out = sb ?: StringBuilder(input.length + 16).also {
          it.append(input, 0, segStart)
          sb = it
        }
        out.append(transformed)
      } else {
        sb?.append(segment)
      }
    }
    return sb?.toString() ?: input
  }

  private fun transliterateHinglishSegment(segment: String, book: HinglishCoreBook): String {
    if (!hasStrongHinglishContext(segment)) return segment
    val matches = hinglishWordRegex.findAll(segment).toList()
    if (matches.isEmpty()) return segment

    val isAnchor = BooleanArray(matches.size)
    for (i in matches.indices) {
      val token = matches[i].value
      if (token.any { it in '\u0900'..'\u097F' }) {
        isAnchor[i] = true
      } else if (!isProtectedAllCapsOrAcronym(token)) {
        val entry = book.lookup(token)
        if (entry != null && !entry.collisionSensitive) {
          isAnchor[i] = true
        }
      }
    }

    var sb: StringBuilder? = null
    var cursor = 0
    for (i in matches.indices) {
      val m = matches[i]
      val token = m.value
      if (isProtectedAllCapsOrAcronym(token)) continue
      val entry = book.lookup(token) ?: continue
      val shouldReplace =
        if (!entry.collisionSensitive) {
          true
        } else {
          val leftAdjacentAnchor = i > 0 && isAnchor[i - 1] &&
            segment.substring(matches[i - 1].range.last + 1, m.range.first).all { it.isWhitespace() }
          val rightAdjacentAnchor = i + 1 < matches.size && isAnchor[i + 1] &&
            segment.substring(m.range.last + 1, matches[i + 1].range.first).all { it.isWhitespace() }
          leftAdjacentAnchor || rightAdjacentAnchor
        }
      if (!shouldReplace) continue
      val out = sb ?: StringBuilder(segment.length + 16).also { sb = it }
      out.append(segment, cursor, m.range.first)
      out.append(entry.devanagari)
      cursor = m.range.last + 1
    }
    val out = sb ?: return segment
    if (cursor < segment.length) out.append(segment, cursor, segment.length)
    return out.toString()
  }

  private val markdownLinkRegex by lazy { Regex("""\[([^\]]+)\]\((?:https?://|www\.)[^)\s]+\)""") }
  private val markdownBoldAsteriskRegex by lazy { Regex("""\*\*([^\s*](?:[^*\n]*?[^\s*])?)\*\*""") }
  private val markdownBoldUnderscoreRegex by lazy { Regex("""(?<!\w)__([^\s_](?:[^_\n]*?[^\s_])?)__(?!\w)""") }
  private val urlRegex by lazy { Regex("""(?i)\b(?:https?://|www\.)[^\s<>()\[\]"']+""") }
  private val emailRegex by lazy { Regex("""\b([A-Za-z0-9._%+\-]+)@([A-Za-z0-9.\-]+\.[A-Za-z]{2,})\b""") }
  private val emptyParensRegex by lazy { Regex("""\(\s*\)""") }
  private val emptyLabeledUrlParensRegex by lazy {
    Regex(
      """\(\s*(?:(?:PDF|URL|link|source|see|at|via|from|ref|web|website|download|full\s+text|available\s+at|read\s+more|more\s+info|details|report|document|file|page|here)\s*)+:\s*\)""",
      RegexOption.IGNORE_CASE,
    )
  }
  private val wordHyphenDigitRegex by lazy { Regex("""([A-Za-z])-?(\d)""") }
  private val digitHyphenWordRegex by lazy { Regex("""(\d)-?([A-Za-z])""") }
  private val citationRegex by lazy { Regex("""\s*\[\s*\d+(?:\s*[-–—,]\s*\d+)*\s*]""") }

  private val markdownSeparatorLineRegex by lazy { Regex("""^\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)+\|?$""") }
  private val multiSpaceGapRegex by lazy { Regex("""\s{2,}""") }

  private val indianCommaGroupingRegex by lazy { Regex("""\b\d{1,2}(?:,\d{2})+,\d{3}\b""") }
  private val westernMillionGroupingRegex by lazy { Regex("""^\d{1,3}(?:,\d{3})+$""") }
  private val indianRsCueRegex by lazy { Regex("""(?i)(?:\bRs\.(?!\w)|\bRs(?=\s+\d))""") }

  private val isoDateRegex by lazy { Regex("""\b(1\d{3}|20\d{2})-(0?[1-9]|1[0-2])-(0?[1-9]|[12]\d|3[01])\b""") }
  private val yearRangeRegex by lazy {
    Regex("""\b(1\d{3}|20\d{2})\s*[-–—]\s*(\d{2,4})(?!\s*[-–—]\s*\d)\b""")
  }
  private val numericRangeRegex by lazy {
    Regex("""\b(\d+(?:,\d+)*(?:\.\d+)?)\s*[-–—]\s*(\d+(?:,\d+)*(?:\.\d+)?)(?:\s*(%))?(?!\d)""")
  }
  private val versionNumberRegex by lazy { Regex("""\b(?:v\.?\s*)?(\d+(?:\.\d+){2,})\b""", RegexOption.IGNORE_CASE) }
  private val ordinalRegex by lazy { Regex("""\b(\d+)(?:st|nd|rd|th)\b""", RegexOption.IGNORE_CASE) }
  private val ocrCurrencyDotThousandsRegex by lazy {
    Regex("""([₹$€£¥]\s*\d{1,3}(?:,\d{2,3})+)\.(\d{3})(?!\d)""")
  }

  // Currency: optional negative sign, symbol (₹, $, €, £, ¥), number with optional commas & decimals, optional K/M/B/T suffix
  private val currencyRegex by lazy {
    Regex("""(?<![A-Za-z0-9.])(-)?([₹$€£¥])\s*(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?((?i:[KMBT]))?(?![A-Za-z0-9])""")
  }
  private val currencyFollowingScaleRegex by lazy {
    Regex("""^\s*(करोड़|लाख|अरब|हज़ार|हजार|(?i:cr\.?|crores?|lakhs?|lac\.?|lk\.?|million|billion|k|m|b)(?![A-Za-z])|L(?![A-Za-z]))""")
  }
  private val ocrZoomRegex by lazy { Regex("""\bZ00m\b""") }
  private val ocrH20Regex by lazy { Regex("""(?<![A-Za-z0-9])H20(?![A-Za-z0-9])""") }
  private val ocrRupeeGrRegex by lazy {
    Regex("""((?:₹|(?i:(?<![A-Za-z])Rs\.?))\s*(?:\d{1,3}(?:,\d{2,3})+|\d+)(?:\.\d{1,3})?)\s+Gr\b""")
  }
  private val ocrDevaRaRupeeRegex by lazy { Regex("""(?<![\u0900-\u097F])र(?=\s*\d)""") }
  private val ocrHashPlusMinusUnitRegex by lazy {
    Regex("""#(?=\d+(?:\.\d+)?\s*(?:mm|cm|m|km|kg|mg|g|ml|mL|L|%|°))""")
  }
  private val gluedAmpersandLetterRegex by lazy { Regex("""&(?=[A-Za-z])""") }
  private val gluedKramankDigitRegex by lazy { Regex("""क्रमांक(\d)""") }

  // Percentage: optional negative sign, digits with optional commas/decimals, followed by %
  private val percentRegex by lazy {
    Regex("""(?<![A-Za-z0-9.])(-)?(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?\s*%""")
  }

  // Year cue context (e.g., "in 2026", "since 1995", "year 2000")
  private val cuedYearRegex by lazy {
    Regex("""(?i)\b(in|since|until|before|after|from|by|year|circa|c\.|copyright|©|born|died)\s+(1\d{3}|20\d{2})\b""")
  }

  // Standalone numbers: optional leading negative sign after start/whitespace/delimiter/opening quote/dash
  private val numberRegex by lazy {
    Regex("""(^|[\s(\[=:,;>/"\u201C\u2018\u2014\u2013])(-)?(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?(?!\d)(?!\.\d)""")
  }

  // Slash (/) rules run before numberRegex so dates, units, fractions, year pairs, and alternatives expand cleanly.
  private val slashDateRegex by lazy {
    Regex("""\b(\d{1,2})/(\d{1,2})/(1\d{3}|20\d{2})\b""")
  }
  private val twentyFourSevenRegex by lazy { Regex("""(?<!\d)24/7(?!\d)""") }
  private val kmPerHourRegex by lazy { Regex("""(?i)\bkm/hr?\b""") }
  private val mPerSecRegex by lazy { Regex("""(?i)\bm/s\b""") }
  private val kmPerLiterRegex by lazy { Regex("""(?i)\bkm/l\b""") }
  private val rupeesPerKgRegex by lazy { Regex("""(?i)(?:₹|(?<!\w)rs\.?|\brupees?)\s*/\s*kg\b""") }
  private val yearPairSlashRegex by lazy { Regex("""\b(1\d{3}|20\d{2})/(\d{2,4})\b""") }
  private val fractionSlashRegex by lazy { Regex("""(?<!\d)(\d{1,3})/(\d{1,3})(?!\d)""") }
  private val andOrRegex by lazy { Regex("""(?i)\band/or\b""") }
  private val urlOrDomainPathRegex by lazy {
    Regex("""(?i)(?:\bhttps?://|\bwww\.|\b[a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z]{2,10}(?=/))[^\s<>()\[\]"']*""")
  }
  private val wordPairSlashRegex by lazy { Regex("""([A-Za-z]+)/([A-Za-z]+)""") }
  private val remainingSlashRegex by lazy { Regex("""(\S)/(\S)""") }

  // Common spoken symbols
  private val degreeCelsiusRegex by lazy { Regex("""°\s*C(?![A-Za-z])""") }
  private val degreeFahrenheitRegex by lazy { Regex("""°\s*F(?![A-Za-z])""") }
  private val degreeSymbolRegex by lazy { Regex("""°""") }
  private val fatArrowRegex by lazy { Regex("""\s*(?:=>|⇒)\s*""") }
  private val rightArrowRegex by lazy { Regex("""(?<=\S)\s*->\s*(?=\S)|\s*→\s*""") }
  private val ampersandRegex by lazy { Regex("""\s*&\s*""") }
  private val multiplySymbolRegex by lazy { Regex("""\s*×\s*""") }
  private val infixAsteriskRegex by lazy { Regex("""(?<=[A-Za-z0-9)\]])\s*\*\s*(?=[A-Za-z0-9(\[])""") }
  private val divideSymbolRegex by lazy { Regex("""\s*÷\s*""") }
  private val plusMinusSymbolRegex by lazy { Regex("""\s*±\s*""") }
  private val lessEqSymbolRegex by lazy { Regex("""\s*≤\s*""") }
  private val greaterEqSymbolRegex by lazy { Regex("""\s*≥\s*""") }
  private val notEqSymbolRegex by lazy { Regex("""\s*≠\s*""") }
  private val approxSymbolRegex by lazy { Regex("""\s*[≈~]\s*""") }
  private val caretSymbolRegex by lazy { Regex("""\s*\^\s*""") }
  private val microSymbolRegex by lazy { Regex("""[µμ]\s*""") }
  private val squaredRegex by lazy {
    Regex("""(?<![¹²³⁴⁵⁶⁷⁸⁹⁰])(?<=[A-Za-z0-9)\]])²(?![¹²³⁴⁵⁶⁷⁸⁹⁰])""")
  }
  private val cubedRegex by lazy {
    Regex("""(?<![¹²³⁴⁵⁶⁷⁸⁹⁰])(?<=[A-Za-z0-9)\]])³(?![¹²³⁴⁵⁶⁷⁸⁹⁰])""")
  }
  private val leadingMarkdownHeadingRegex by lazy { Regex("""^(\s*#{1,6}\s+)(.*)$""") }
  private val atSymbolRegex by lazy { Regex("""\s*@\s*""") }
  private val plusSymbolRegex by lazy { Regex("""\s*\+\s*""") }
  private val equalsSymbolRegex by lazy { Regex("""\s*=\s*""") }
  private val percentSymbolFallbackRegex by lazy { Regex("""\s*%\s*""") }
  private val standaloneCurrencyRegex by lazy { Regex("""\s*([₹$€£¥])\s*""") }

  // Spoken punctuation unwrapping (used for Kokoro so attached quotes/brackets never trigger OOV drops)
  private val doubleQuoteBetweenWordsRegex by lazy { Regex("""(?<=\w)["\u201C\u201D](?=\w)""") }
  private val doubleQuoteRegex by lazy { Regex("""["\u201C\u201D]""") }
  private val curlySingleQuoteBetweenWordsRegex by lazy { Regex("""(?<=\w)\u2019(?=\w)""") }
  private val strayCurlySingleQuoteRegex by lazy { Regex("""[\u2018\u2019]""") }
  // Keep ASCII apostrophes inside contractions/possessives (don't, children's) and decades ('90s).
  private val strayAsciiApostropheRegex by lazy { Regex("""(?<![A-Za-z])'(?!\d0s\b)|(?<=[A-Za-z])'(?![A-Za-z])""") }
  private val parenOrBracketRegex by lazy { Regex("""[()\[\]]""") }
  private val leadingCommaLineRegex by lazy { Regex("""(?m)^\s*,\s*""") }
  private val trailingCommaBeforeEndRegex by lazy { Regex("""(?m),\s*$""") }

  // Quick guard for sanitizeForKokoro() so already-clean text returns in O(n) with zero allocations.
  private val kokoroDirtyCharRegex by lazy {
    Regex("""["'\u201C\u201D\u2018\u2019/()\[\]&+=°×÷≤≥≠≈±~^%#@₹$€£¥→⇒µμ<>√∞πΔ™®½¼¾⅓⅔>\d\u0966-\u096F\u2014\u2013\-¹²³⁴⁵⁶⁷⁸⁹⁰*†‡§]""")
  }
  private val tokenizerSymbolDirtyRegex by lazy {
    Regex("""[&+=°×÷≤≥≠≈±~^%#@₹$€£¥→⇒µμ²³*<>√∞πΔ™®½¼¾⅓⅔]|->|=>""")
  }

  private val footnoteSuperscriptRegex by lazy { Regex("""[¹²³⁴⁵⁶⁷⁸⁹⁰]+""") }
  private val footnoteSymbolRegex by lazy { Regex("""(?<=\S)[*†‡§]+|(?<!\S)[*†‡§]+(?!\S)""") }
  private val shortDecadeRegex by lazy { Regex("""(?<![A-Za-z0-9])['\u2018\u2019]([0-9]0)s\b""") }
  private val emDashRegex by lazy { Regex("""[ \t]*\u2014[ \t]*""") }
  private val enDashWordRegex by lazy { Regex("""(?<!\d)[ \t]*\u2013[ \t]*|[ \t]*\u2013[ \t]*(?!\d)""") }
  private val leadingListHyphenRegex by lazy { Regex("""(?m)^\s*-\s+(?=\S)""") }
  private val leadingGluedHyphenRegex by lazy { Regex("""(?m)^\s*-(?=[A-Za-z\u0900-\u097F])""") }
  private val spacedInlineHyphenRegex by lazy { Regex("""(?<=\S)[ \t]+-[ \t]+(?=\S)""") }
  private val ellipsisEndRegex by lazy { Regex("""(?:\.\.\.|\u2026)(?=[ \t]*(?:\n|$))""") }
  private val ellipsisMidRegex by lazy { Regex("""(?:\.\.\.|\u2026)[ \t]*""") }
  private val romanChapterRegex by lazy {
    Regex(
      """\b(?i:(World\s+War|Chapter|Part|Act|Book|Section|Volume|Vol\.?|Ch\.?|Article|Rule|Phase|Tier|Stage|Grade|Class|Type|Level|Clause|Amendment|Schedule|Century))\s+([IVXLCDM]+)\b""",
    )
  }
  private val monarchRomanRegex by lazy {
    Regex(
      """\b(Pope\s+John\s+Paul|Pope\s+Paul|Pope\s+Benedict|Pope\s+Pius|Pope\s+Leo|Pope\s+Francis|King\s+George|King\s+Henry|King\s+Charles|Queen\s+Elizabeth|John\s+Paul|Henry|Elizabeth|Charles|George|Edward|Richard|Philip|James|William|Louis)\s+([IVXLC]+)\b""",
    )
  }
  private val lowercaseRomanListRegex by lazy {
    Regex("""\((i{1,3}|iv|vi{0,3}|ix|x)\)(?=\s)""")
  }
  private val timeRegex by lazy {
    Regex("""(?i)\b(0?\d|1\d|2[0-3]):([0-5]\d)(?:\s*(a\.?\s*m\.?|p\.?\s*m\.?|hrs\.?))?\b""")
  }
  private val hourMeridiemRegex by lazy {
    Regex("""(?i)\b(0?[1-9]|1[0-2])\s*(a\.?\s*m\.?|p\.?\s*m\.?)(?![A-Za-z0-9])""")
  }
  private val monthMap: Map<String, Int> =
    mapOf(
      "jan" to 1, "january" to 1,
      "feb" to 2, "february" to 2,
      "mar" to 3, "march" to 3,
      "apr" to 4, "april" to 4,
      "may" to 5,
      "jun" to 6, "june" to 6,
      "jul" to 7, "july" to 7,
      "aug" to 8, "august" to 8,
      "sep" to 9, "sept" to 9, "september" to 9,
      "oct" to 10, "october" to 10,
      "nov" to 11, "november" to 11,
      "dec" to 12, "december" to 12,
    )
  private val monthTokenAlt = "Jan(?:uary)?\\.?|Feb(?:ruary)?\\.?|Mar(?:ch)?\\.?|Apr(?:il)?\\.?|May|Jun(?:e)?\\.?|Jul(?:y)?\\.?|Aug(?:ust)?\\.?|Sept?\\.?|September|Oct(?:ober)?\\.?|Nov(?:ember)?\\.?|Dec(?:ember)?\\.?"
  private val dayMonthYearRegex by lazy {
    Regex("""\b(0?[1-9]|[12]\d|3[01])\s+($monthTokenAlt)(?:\s+(1\d{3}|20\d{2}))?(?![A-Za-z0-9])""")
  }
  private val monthDayYearRegex by lazy {
    Regex("""\b($monthTokenAlt)\s+(0?[1-9]|[12]\d|3[01])(?:,\s*(1\d{3}|20\d{2}))?(?![A-Za-z0-9])""")
  }
  private val weekdayAbbrevRegex by lazy {
    Regex("""\b(Mon|Tue|Tues|Wed|Thu|Thur|Thurs|Fri|Sat|Sun)\.(?=\s*,|\s+\d|\s+(?:$monthTokenAlt))""")
  }
  private val weekdayFullMap: Map<String, String> =
    mapOf(
      "Mon" to "Monday", "Tue" to "Tuesday", "Tues" to "Tuesday",
      "Wed" to "Wednesday", "Thu" to "Thursday", "Thur" to "Thursday",
      "Thurs" to "Thursday", "Fri" to "Friday", "Sat" to "Saturday", "Sun" to "Sunday",
    )
  private val fyBeforeYearRegex by lazy {
    Regex("""(?<![A-Za-z0-9])FY\s*(?=(?:\d{2}|\d{4})(?:[-–—/]\d{2,4})?\b)""")
  }
  private val rsCurrencyPrefixRegex by lazy {
    Regex("""(?i)(?<![A-Za-z])Rs\.?(?=\s*\d)""")
  }
  private val bpsAfterNumberRegex by lazy {
    Regex("""(?i)(?<=\d\s{0,2})bps(?!\w)""")
  }
  private val numericUnitRegex by lazy {
    Regex(
      """(?<![A-Za-z0-9.₹$€£¥])(\d+(?:,\d{2,3})*(?:\.\d+)?)\s*(sq\.?\s*ft\.?|sqft|sq\.?\s*km|sqkm|km|cm|mm|kg|mg|mL|ml|ft|lbs?|oz|mph|psi|rpm|kcal|cal|kbps|Mbps|Gbps|KB|MB|GB|TB|GHz|MHz|kHz|Hz|kWh|kW|MW|mAh|hrs?|mins?|secs?|yrs?|mos|g|m|L)(?![A-Za-z0-9])""",
    )
  }
  private val unicodeFractionRegex by lazy { Regex("""[½¼¾⅓⅔]""") }
  private val lessThanSymbolRegex by lazy { Regex("""(?<=[\w\s)])\s*<\s*(?=[\w(\-+±₹$€£¥])""") }
  private val greaterThanSymbolRegex by lazy { Regex("""(?<=[\w\s)])\s*>\s*(?=[\w(\-+±₹$€£¥])""") }
  private val sqrtSymbolRegex by lazy { Regex("""√\s*""") }
  private val infinitySymbolRegex by lazy { Regex("""∞""") }
  private val piSymbolRegex by lazy { Regex("""π""") }
  private val deltaMathSymbolRegex by lazy { Regex("""Δ(?=\s*[A-Za-z0-9=+\-±])""") }
  private val trademarkSymbolRegex by lazy { Regex("""[™®]""") }
  private val decadeRegex by lazy { Regex("""\b(1[89]\d0|20\d0)s\b""") }
  private val indianUnitCurrencyRegex by lazy {
    Regex("""(?<![A-Za-z0-9.])(-)?([₹$€£])\s*(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?\s*(Cr\.?|Crores?|Lakhs?|Lac\.?|Lk\.?|L)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
  }
  private val standaloneIndianUnitRegex by lazy {
    Regex("""(?<![A-Za-z0-9.])(-)?(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?\s*((?i:Cr\.?|Crores?|Lakhs?|Lac\.?|Lk\.?)|L)(?![A-Za-z0-9])""")
  }
  private val standaloneNumericSuffixRegex by lazy {
    Regex("""(?<![A-Za-z0-9.₹$€£¥])(-)?(\d{1,3}(?:,\d{3})*|\d+)(?:\.(\d+))?([kKMB])(?![A-Za-z0-9])""")
  }
  private val financeCueRegex by lazy {
    Regex(
      """(?i)(?:₹|\bRs\.?\b|\brupees?\b|\bcrores?\b|\bcr\.?\b|\blakhs?\b|\blac\.?\b|\blk\.?\b|\bbudget\b|\bsalary\b|\bpackage\b|\bctc\b|\bbonus\b|\bfund(?:s|ing)?\b|\bgrant\b|\bloan\b|\bprofit\b|\brevenue\b|\bcost\b|\bprice\b|\bpaid\b|\braised\b|\bworth\b|\bmarket\s+cap\b|\binvestment\b|\bvaluation\b|\bturnover\b|\bincome\b|\btax\b|रुपये|लाख|करोड़|बजट|वेतन|बोनस|राशि|कीमत|मूल्य)""",
    )
  }
  private val liquidCueRegex by lazy {
    Regex(
      """(?i)(?:\bwater\b|\bmilk\b|\boil\b|\bpetrol\b|\bdiesel\b|\bfuel\b|\bjuice\b|\btank\b|\bbottle\b|\bcapacity\b|\bengine\b|\bvolume\b|\bdrink\b|\bliquid\b|\bliters?\b|\blitres?\b|\bpaint\b|\bsolution\b|\bml\b|\bm\.l\.\b|\bml\.\b|पानी|दूध|तेल|पेट्रोल|डीज़ल|ईंधन|बोतल|टैंक|लीटर)""",
    )
  }
  private val protectedCodeRegex by lazy {
    Regex("""(?<![A-Za-z0-9])(CO2|H2O|MP3|MP4|B12|3D|4G|5G|A4|N95|COVID-19)(?![A-Za-z0-9])""")
  }
  private val protectedCodeSpokenMap =
    mapOf(
      "CO2" to "C O two",
      "H2O" to "H two O",
      "MP3" to "M P three",
      "MP4" to "M P four",
      "B12" to "B twelve",
      "3D" to "three D",
      "4G" to "four G",
      "5G" to "five G",
      "A4" to "A four",
      "N95" to "N ninety-five",
      "COVID-19" to "COVID nineteen",
    )
  private val unicodeWordCharRegex = Regex("""[\p{L}\p{M}\p{N}_]""")
  private const val MAX_USER_REGEX_STEPS = 250_000
  private const val MAX_USER_REGEX_NANOS = 50_000_000L
  private val saintAbbrevRegex by lazy { Regex("""(?<!\w)St\.(?=\s+[A-Z])""") }
  private val trailingUrlPunctuationRegex by lazy { Regex("""[.,;:!?]+$""") }
  private val multiHorizontalSpaceRegex by lazy { Regex("""[ \t]{2,}""") }
  private val spaceBeforePunctRegex by lazy { Regex("""\s+([.,;:!?])""") }
  private val duplicateCommaRegex by lazy { Regex(""",\s*,+""") }
  private val commaBeforePeriodRegex by lazy { Regex(""",\s*([.!?])""") }
  private val multiNewlineRegex by lazy { Regex("""\n{3,}""") }

  private val abbreviationRules: List<Pair<Regex, String>> by lazy {
    listOf(
      Regex("""(?i)(?<!\w)e\.g\.(?!\w)""") to "for example",
      Regex("""(?i)(?<!\w)i\.e\.(?!\w)""") to "that is",
      Regex("""(?i)(?<!\w)p\.a\.(?!\w)""") to "per annum",
      Regex("""(?i)(?<!\w)w\.r\.t\.(?!\w)""") to "with respect to",
      Regex("""(?i)(?<!\w)a\.k\.a\.(?!\w)""") to "also known as",
      Regex("""(?i)(?<!\w)et\s+al\.(?!\w)""") to "and others",
      Regex("""(?i)(?<!\w)etc\.(?!\w)""") to "et cetera",
      Regex("""(?i)(?<!\w)viz\.(?!\w)""") to "namely",
      Regex("""(?i)(?<!\w)esp\.(?!\w)""") to "especially",
      Regex("""(?i)(?<!\w)misc\.(?!\w)""") to "miscellaneous",
      Regex("""(?i)(?<!\w)vs\.?(?!\w)""") to "versus",
      Regex("""(?i)(?<!\w)pvt\.\s+ltd\.(?!\w)""") to "private limited",
      Regex("""(?i)(?<!\w)pvt\.(?!\w)""") to "private",
      Regex("""(?i)(?<!\w)ltd\.(?!\w)""") to "limited",
      Regex("""(?i)(?<!\w)inc\.(?!\w)""") to "incorporated",
      Regex("""(?i)(?<!\w)corp\.(?!\w)""") to "corporation",
      Regex("""(?<!\w)Co\.(?!\w)""") to "company",
      Regex("""(?i)(?<!\w)govt\.(?!\w)""") to "government",
      Regex("""(?i)(?<!\w)est\.(?!\w)""") to "established",
      Regex("""(?i)(?<!\w)assoc\.(?!\w)""") to "association",
      Regex("""(?i)(?<!\w)univ\.(?!\w)""") to "university",
      Regex("""(?i)(?<!\w)intl\.(?!\w)""") to "international",
      Regex("""(?i)(?<!\w)ref\.(?!\w)""") to "reference",
      Regex("""(?i)(?<!\w)rev\.(?=\s*(?:\d|v\.?\s*\d))""") to "revised",
      Regex("""(?i)(?<!\w)min\.(?=\s*[-+±₹$€£¥]?\d)""") to "minimum",
      Regex("""(?i)(?<!\w)max\.(?=\s*[-+±₹$€£¥]?\d)""") to "maximum",
      Regex("""(?i)(?<!\w)avg\.(?!\w)""") to "average",
      Regex("""(?i)(?<!\w)YoY(?!\w)""") to "year over year",
      Regex("""(?i)(?<!\w)QoQ(?!\w)""") to "quarter over quarter",
      Regex("""(?<!\w)(?:MoM(?!\w)|(?i:mom)(?!\w)(?=\s*(?:[+\-−±]\s*\d|\b(?:growth|change|up|down|decline|increase|drop|bps|%|percent)\b)))""") to "month over month",
      Regex("""(?<!\w)Dr\.(?!\w)""") to "Doctor",
      Regex("""(?<!\w)Mr\.(?!\w)""") to "Mister",
      Regex("""(?<!\w)Mrs\.(?!\w)""") to "Missus",
      Regex("""(?<!\w)Ms\.(?!\w)""") to "Miss",
      Regex("""(?<!\w)Prof\.(?!\w)""") to "Professor",
      Regex("""(?<!\w)Sr\.(?!\w)""") to "Senior",
      Regex("""(?<!\w)Jr\.(?!\w)""") to "Junior",
      Regex("""(?<!\w)Rev\.(?=\s+[A-Z])""") to "Reverend",
      Regex("""(?<!\w)Hon\.(?=\s+[A-Z])""") to "Honourable",
      Regex("""(?<!\w)Fr\.(?=\s+[A-Z])""") to "Father",
      Regex("""(?<!\w)Gen\.(?=\s+[A-Z])""") to "General",
      Regex("""(?<!\w)Col\.(?=\s+[A-Z])""") to "Colonel",
      Regex("""(?<!\w)Lt\.(?=\s+[A-Z])""") to "Lieutenant",
      Regex("""(?<!\w)Sgt\.(?=\s+[A-Z])""") to "Sergeant",
      Regex("""(?<!\w)Capt\.(?=\s+[A-Z])""") to "Captain",
      Regex("""(?<!\w)Maj\.(?=\s+[A-Z])""") to "Major",
      Regex("""(?<!\w)Adm\.(?=\s+[A-Z])""") to "Admiral",
      Regex("""(?<!\w)Gov\.(?=\s+[A-Z])""") to "Governor",
      Regex("""(?<!\w)Sen\.(?=\s+[A-Z])""") to "Senator",
      Regex("""(?<!\w)Rep\.(?=\s+[A-Z])""") to "Representative",
      Regex("""(?<!\w)Pres\.(?=\s+[A-Z])""") to "President",
      Regex("""(?<!\w)Adv\.(?=\s+[A-Z])""") to "Advocate",
      Regex("""(?<!\w)Er\.(?=\s+[A-Z])""") to "Engineer",
      Regex("""(?<!\w)Smt\.(?=\s+[A-Z])""") to "Shrimati",
      Regex("""(?<!\w)Pt\.(?=\s+[A-Z])""") to "Pandit",
      Regex("""(?<!\w)Kum\.(?=\s+[A-Z])""") to "Kumari",
      Regex("""(?i)(?<!\w)figs\.(?!\w)""") to "Figures",
      Regex("""(?i)(?<!\w)fig\.(?!\w)""") to "Figure",
      Regex("""(?i)(?<!\w)eqs\.(?!\w)""") to "Equations",
      Regex("""(?i)(?<!\w)eq\.(?!\w)""") to "Equation",
      Regex("""(?i)(?<!\w)vol\.(?!\w)""") to "Volume",
      Regex("""(?i)(?<!\w)approx\.(?!\w)""") to "approximately",
      Regex("""(?i)(?<!\w)dept\.(?!\w)""") to "Department",
      Regex("""(?i)(?<!\w)ch\.(?=\s*(?:\d|[ivxlcdm]+\b))""") to "Chapter",
      Regex("""(?i)(?<!\w)sec\.(?=\s*(?:\d|[ivxlcdm]+\b))""") to "Section",
      Regex("""(?i)(?<!\w)art\.(?=\s*(?:\d|[ivxlcdm]+\b))""") to "Article",
      Regex("""(?i)(?<!\w)para\.(?=\s*(?:\d|[ivxlcdm]+\b))""") to "Paragraph",
      Regex("""(?i)(?<!\w)cl\.(?=\s*(?:\d|[ivxlcdm]+\b))""") to "Clause",
      Regex("""(?i)(?<!\w)nos\.(?=\s*\d)""") to "Numbers",
      Regex("""(?i)(?<!\w)no\.(?=\s*\d)""") to "Number",
      Regex("""(?i)(?<!\w)pp\.(?=\s*\d)""") to "pages",
      Regex("""(?i)(?<!\w)p\.(?=\s*\d)""") to "page",
    )
  }

  private val hindiAbbreviationRules: List<Pair<Regex, String>> by lazy {
    listOf(
      Regex("""(?<![\p{L}\p{M}\p{N}_])कि\.ग्रा\.(?![\p{L}\p{M}])""") to "किलोग्राम",
      Regex("""(?<![\p{L}\p{M}\p{N}_])कि\.मी\.(?![\p{L}\p{M}])""") to "किलोमीटर",
      Regex("""(?<![\p{L}\p{M}\p{N}_])कि\.म\.(?![\p{L}\p{M}])""") to "किलोमीटर",
      Regex("""(?<![\p{L}\p{M}\p{N}_])से\.मी\.(?![\p{L}\p{M}])""") to "सेंटीमीटर",
      Regex("""(?<![\p{L}\p{M}\p{N}_])मि\.ली\.(?![\p{L}\p{M}])""") to "मिलीलीटर",
      Regex("""(?<![\p{L}\p{M}\p{N}_])ई\.\s*पू\.(?![\p{L}\p{M}])""") to "ईसा पूर्व",
      Regex("""(?<![\p{L}\p{M}\p{N}_])डॉ\.(?![\p{L}\p{M}])""") to "डॉक्टर",
      Regex("""(?<![\p{L}\p{M}\p{N}_])प्रो\.(?![\p{L}\p{M}])""") to "प्रोफेसर",
      Regex("""(?<![\p{L}\p{M}\p{N}_])पं\.(?![\p{L}\p{M}])""") to "पंडित",
      Regex("""(?<![\p{L}\p{M}\p{N}_])उदा\.(?![\p{L}\p{M}])""") to "उदाहरण",
      Regex("""(?<![\p{L}\p{M}\p{N}_])क्र\.(?![\p{L}\p{M}])""") to "क्रमांक",
      Regex("""(?<![\p{L}\p{M}\p{N}_])सं\.(?![\p{L}\p{M}])""") to "संख्या",
      Regex("""(?<![\p{L}\p{M}\p{N}_])पृ\.(?![\p{L}\p{M}])""") to "पृष्ठ",
      Regex("""(?<![\p{L}\p{M}\p{N}_])दि\.(?![\p{L}\p{M}])""") to "दिनांक",
      Regex("""(?<![\p{L}\p{M}\p{N}_])ई\.(?=\s*[\d\u0966-\u096F])""") to "ईस्वी",
      Regex("""(?<=[\d\u0966-\u096F]\s{0,2})ई\.(?![\p{L}\p{M}])""") to "ईस्वी",
    )
  }
  private val hindiRupeePrefixRegex by lazy {
    Regex("""(?<![\p{L}\p{M}\p{N}_])रु\.\s*([\d\u0966-\u096F]+(?:[.,][\d\u0966-\u096F]+)*)""")
  }
  private val hindiRupeeSuffixRegex by lazy {
    Regex("""(?<=[\d\u0966-\u096F]\s{0,2})रु\.(?![\p{L}\p{M}])""")
  }

  private val unitWordsAfterYear =
    setOf(
      "meters", "meter", "km", "kilometers", "miles", "feet", "kg", "grams",
      "pounds", "bytes", "kb", "mb", "gb", "px", "words", "pages", "items",
      "users", "people", "percent", "dollars", "euros", "rupees", "times",
    )

  /**
   * Expands tables, citations, URLs, custom dictionary entries, abbreviations,
   * currencies, percentages, dates, and numbers into spoken words for the target [locale].
   */
  fun normalize(
    rawText: String,
    locale: Locale = Locale.US,
    customPronunciations: Map<String, String> = emptyMap(),
    customRules: List<PronunciationRule> = emptyList(),
    preserveQuotes: Boolean = false,
  ): String {
    if (rawText.isBlank()) return ""

    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(rawText)
    val effectiveLocale = resolveEffectiveLocale(rawText, locale, hasDevanagari)

    var text = if (hasDevanagari) convertDevanagariDigitsToAscii(rawText) else rawText
    text = fixOcrArtifacts(text)
    text = replaceTableBlocks(text)
    text = dehyphenateAndStripClutter(text)
    text = unwrapSoftNewlines(text)
    text = stripMarkdownEmphasis(text)
    text = stripUrlsAndCitations(text)
    text = applyCustomPronunciations(text, customPronunciations)
    text = applyPronunciationRules(text, customRules)
    if (hasDevanagari) {
      text = expandHindiAbbreviations(text)
    }
    text = expandRomanChapters(text, effectiveLocale)
    text = expandAbbreviations(text)
    if (hinglishBook != null) {
      text = transliterateHinglishTokens(text)
    }
    text = saintAbbrevRegex.replace(text, "Saint")
    text = expandFiscalYearCue(text, effectiveLocale)
    text = fixOcrCurrencyDotThousands(text)
    text = rsCurrencyPrefixRegex.replace(text, "₹")
    text = expandIndianShorthand(text, effectiveLocale)
    text = expandCurrencies(text, effectiveLocale)
    text = expandIsoDates(text, effectiveLocale)
    text = expandTextDates(text, effectiveLocale)
    text = expandYearRanges(text, effectiveLocale)
    text = expandNumericRanges(text, effectiveLocale)
    text = expandPercentages(text, effectiveLocale)
    text = expandBps(text)
    text = expandTimes(text, effectiveLocale)
    text = expandDecades(text, effectiveLocale)
    text = expandShortDecades(text, effectiveLocale)
    text = expandSlashes(text, effectiveLocale)
    text = expandUnits(text, effectiveLocale)
    text = expandEmails(text, effectiveLocale)
    text = expandSymbols(text, effectiveLocale)
    text = stripFootnoteMarkers(text)
    text = expandVersionNumbers(text, effectiveLocale)
    text = expandOrdinals(text, effectiveLocale)
    text = separateAlphanumericTokens(text, effectiveLocale)
    text = expandCuedYears(text, effectiveLocale)
    text = expandNumbers(text, effectiveLocale)
    if (!preserveQuotes) {
      text = expandLowercaseRomanListMarkers(text, effectiveLocale)
      text = unwrapSpokenPunctuation(text)
    }
    text = normalizeDialoguePauses(text)
    return cleanWhitespace(text)
  }

  /**
   * Lightweight spoken-punctuation/slash/symbol/number sanitizer for chunks sent directly to
   * Kokoro without mutating displayed [SpeechChunk.text] in the Reader UI.
   */
  fun sanitizeForKokoro(
    rawText: String,
    locale: Locale = Locale.US,
  ): String {
    if (rawText.isBlank()) return ""
    if (!kokoroDirtyCharRegex.containsMatchIn(rawText) && !rawText.contains("__")) {
      return rawText.trim()
    }
    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(rawText)
    val effectiveLocale = resolveEffectiveLocale(rawText, locale, hasDevanagari)
    var text = if (hasDevanagari) convertDevanagariDigitsToAscii(rawText) else rawText
    text = fixOcrArtifacts(text)
    text = stripMarkdownEmphasis(text)
    text = fixOcrCurrencyDotThousands(text)
    text = expandIndianShorthand(text, effectiveLocale)
    text = expandCurrencies(text, effectiveLocale)
    text = expandYearRanges(text, effectiveLocale)
    text = expandNumericRanges(text, effectiveLocale)
    text = expandPercentages(text, effectiveLocale)
    text = expandDecades(text, effectiveLocale)
    text = expandShortDecades(text, effectiveLocale)
    text = expandSlashes(text, effectiveLocale)
    text = expandUnits(text, effectiveLocale)
    text = expandEmails(text, effectiveLocale)
    text = expandSymbols(text, effectiveLocale)
    text = stripFootnoteMarkers(text)
    text = expandOrdinals(text, effectiveLocale)
    text = separateAlphanumericTokens(text, effectiveLocale)
    text = expandNumbers(text, effectiveLocale)
    text = unwrapSpokenPunctuation(text)
    text = stripLeadingListHyphens(text)
    text = normalizeDialoguePauses(text)
    return cleanWhitespace(text)
  }

  internal fun stripLeadingListHyphens(input: String): String =
    leadingListHyphenRegex.replace(input, "")

  /**
   * Pure-Kotlin (no `android.icu` dependency) symbol expansion fallback called by [KokoroTokenizer]
   * so unnormalized symbols are spoken cleanly even when a caller bypasses [normalize] / [sanitizeForKokoro].
   */
  internal fun expandUnexpandedSymbols(
    rawText: String,
    isHindi: Boolean = false,
  ): String {
    if (rawText.isEmpty() || !tokenizerSymbolDirtyRegex.containsMatchIn(rawText)) {
      return rawText
    }
    val locale = if (isHindi) hindiIndiaLocale else Locale.US
    var text = expandEmails(rawText, locale)
    text = expandSymbols(text, locale)
    return multiHorizontalSpaceRegex.replace(text, " ").trim()
  }

  /**
   * Lightweight cleanup for Android system TTS (`hi-IN`), preserving native numbers, currencies
   * (`₹`), dates, and Devanagari punctuation so Google TTS pronounces them naturally without
   * running Kokoro's `MessageFormat` spellout rules.
   */
  fun cleanForSystemTts(
    rawText: String,
    customRules: List<PronunciationRule> = emptyList(),
  ): String {
    if (rawText.isBlank()) return ""
    var text = replaceTableBlocks(rawText)
    text = dehyphenateAndStripClutter(text)
    text = unwrapSoftNewlines(text)
    text = stripMarkdownEmphasis(text)
    text = stripUrlsAndCitations(text)
    if (HindiDevanagariG2p.containsDevanagari(text)) {
      text = expandHindiAbbreviations(text)
    }
    text = applyPronunciationRules(text, customRules)
    text = normalizeDialoguePauses(text)
    return cleanWhitespace(text)
  }

  private fun resolveEffectiveLocale(
    rawText: String,
    locale: Locale,
    hasDevanagari: Boolean,
  ): Locale {
    if (hasDevanagari) return hindiIndiaLocale
    val isIndianSignal =
      locale.country.equals("IN", ignoreCase = true) ||
        rawText.contains('₹') ||
        indianRsCueRegex.containsMatchIn(rawText) ||
        indianCommaGroupingRegex.containsMatchIn(rawText)
    return if (isIndianSignal && locale.language == "en") englishIndiaLocale else locale
  }

  private fun stripMarkdownEmphasis(input: String): String {
    var text =
      if (input.contains("**")) {
        markdownBoldAsteriskRegex.replace(input) { match ->
          val before = input.getOrNull(match.range.first - 1)
          val after = input.getOrNull(match.range.last + 1)
          val lead = if (before != null && before.isLetterOrDigit()) " " else ""
          val trail = if (after != null && after.isLetterOrDigit()) " " else ""
          "$lead${match.groupValues[1]}$trail"
        }
      } else {
        input
      }
    if (text.contains("__")) {
      text = markdownBoldUnderscoreRegex.replace(text, "$1")
    }
    return text
  }

  private fun separateAlphanumericTokens(input: String, locale: Locale): String {
    // Expand safe standalone numeric suffixes (10k, 5M, 2B) before splitting letter/digit boundaries.
    val withSuffixes =
      standaloneNumericSuffixRegex.replace(input) { match ->
        val isNegative = match.groupValues[1].isNotEmpty()
        val wholeRaw = match.groupValues[2].replace(",", "")
        val fracRaw = match.groupValues[3]
        val suffix = match.groupValues[4]
        val wholeValue = wholeRaw.toLongOrNull() ?: return@replace match.value
        val negativePrefix = if (isNegative) "${minusWord(locale)} " else ""
        val numericText =
          if (fracRaw.isNotEmpty()) formatDecimalDigits(wholeValue, fracRaw, locale)
          else spellCardinal(wholeValue, locale)
        "$negativePrefix$numericText ${scaleSuffixWord(suffix, locale)}"
      }
    // Protect chemical/format codes (CO2, H2O, MP3, 4G, N95, COVID-19) from awkward regex splitting.
    val placeholders = ArrayList<String>()
    val protected =
      protectedCodeRegex.replace(withSuffixes) { match ->
        val spoken = protectedCodeSpokenMap[match.value] ?: return@replace match.value
        val token = "\u0000CODE_${placeholders.size}\u0000"
        placeholders.add(spoken)
        token
      }
    val splitRight = wordHyphenDigitRegex.replace(protected, "$1 $2")
    var result = digitHyphenWordRegex.replace(splitRight, "$1 $2")
    for (i in placeholders.indices) {
      result = result.replace("\u0000CODE_$i\u0000", placeholders[i])
    }
    return result
  }

  /**
   * Converts Devanagari digits (`०`-`९`, U+0966..U+096F) into ASCII digits (`0`-`9`).
   */
  fun convertDevanagariDigitsToAscii(input: String): String {
    var changed = false
    val sb = StringBuilder(input.length)
    for (ch in input) {
      if (ch in '\u0966'..'\u096F') {
        sb.append(('0'.code + (ch.code - '\u0966'.code)).toChar())
        changed = true
      } else {
        sb.append(ch)
      }
    }
    return if (changed) sb.toString() else input
  }

  private fun dehyphenateAndStripClutter(input: String): String {
    val lineUnwrapped = TextCleanupHelper.hyphenBreakRegex.replace(input, "$1$2")
    val text = TextCleanupHelper.inlineBrokenHyphenRegex.replace(lineUnwrapped, "$1$2")
    return text.lines()
      .mapNotNull { rawLine ->
        val trimmed = rawLine.trim()
        when {
          TextCleanupHelper.standalonePageNumberRegex.matches(trimmed) -> null
          TextCleanupHelper.sceneDividerRegex.matches(trimmed) -> SCENE_BREAK_MARKER
          else -> TextCleanupHelper.tocDotLeaderRegex.replace(rawLine, "")
        }
      }
      .joinToString("\n")
  }

  private fun unwrapSoftNewlines(input: String): String {
    val lines = input.lines()
    if (lines.size <= 1) return input
    return TextCleanupHelper.joinLines(
      lines = lines,
      stripClutter = false,
      includeMarkers = true,
      splitOnShortSentence = false,
    )
  }

  private fun stripFootnoteMarkers(input: String): String {
    var text = footnoteSuperscriptRegex.replace(input, "")
    text = footnoteSymbolRegex.replace(text, "")
    return text
  }

  private fun normalizeDialoguePauses(input: String): String {
    var text = emDashRegex.replace(input, ", ")
    text = enDashWordRegex.replace(text, ", ")
    text = leadingGluedHyphenRegex.replace(text, "")
    text = spacedInlineHyphenRegex.replace(text, ", ")
    text = ellipsisEndRegex.replace(text, ".")
    text = ellipsisMidRegex.replace(text, ", ")
    text = duplicateCommaRegex.replace(text, ",")
    text = commaBeforePeriodRegex.replace(text, "$1")
    text = leadingCommaLineRegex.replace(text, "")
    text = trailingCommaBeforeEndRegex.replace(text, "")
    return text
  }

  private fun expandSlashes(input: String, locale: Locale): String {
    if (!input.contains('/')) return input
    val isHindi = locale.language == "hi"
    // Space out slashes inside URLs and bare domain paths first so wordPairSlashRegex never turns them into "or".
    val urlSpaced =
      urlOrDomainPathRegex.replace(input) { match ->
        multiHorizontalSpaceRegex.replace(match.value.replace('/', ' '), " ").trim()
      }
    var text =
      slashDateRegex.replace(urlSpaced) { match ->
        val p1 = match.groupValues[1].toIntOrNull() ?: return@replace match.value
        val p2 = match.groupValues[2].toIntOrNull() ?: return@replace match.value
        val year = match.groupValues[3].toLongOrNull() ?: return@replace match.value
        val (day, month) =
          when {
            p1 > 12 && p2 in 1..12 -> p1 to p2
            p2 > 12 && p1 in 1..12 -> p2 to p1
            isHindi || locale.country.equals("IN", ignoreCase = true) -> p1 to p2
            else -> p2 to p1
          }
        if (month !in 1..12 || day !in 1..31) return@replace match.value
        val monthName =
          java.time.Month.of(month)
            .getDisplayName(java.time.format.TextStyle.FULL, locale)
        val dayText =
          if (isHindi) spellCardinal(day.toLong(), locale)
          else spellOrdinalOrCardinal(day.toLong(), locale)
        val yearText = spellYear(year, locale)
        if (isHindi) "$dayText $monthName $yearText" else "$monthName $dayText, $yearText"
      }

    text = twentyFourSevenRegex.replace(text, if (isHindi) "चौबीस सात" else "twenty-four seven")
    text = kmPerHourRegex.replace(text, if (isHindi) "किलोमीटर प्रति घंटा" else "kilometers per hour")
    text = mPerSecRegex.replace(text, if (isHindi) "मीटर प्रति सेकंड" else "meters per second")
    text = kmPerLiterRegex.replace(text, if (isHindi) "किलोमीटर प्रति लीटर" else "kilometers per liter")
    text = rupeesPerKgRegex.replace(text, if (isHindi) "रुपये प्रति किलोग्राम" else "rupees per kilogram")
    text = yearPairSlashRegex.replace(text, "$1, $2")
    text =
      fractionSlashRegex.replace(text) { match ->
        val num = match.groupValues[1].toLongOrNull() ?: return@replace match.value
        val den = match.groupValues[2].toLongOrNull() ?: return@replace match.value
        if (den == 0L) return@replace match.value
        val special =
          when ("$num/$den") {
            "1/2" -> if (isHindi) "आधा" else "one half"
            "1/3" -> if (isHindi) "एक तिहाई" else "one third"
            "2/3" -> if (isHindi) "दो तिहाई" else "two thirds"
            "1/4" -> if (isHindi) "एक चौथाई" else "one quarter"
            "3/4" -> if (isHindi) "तीन चौथाई" else "three quarters"
            else -> null
          }
        if (special != null) {
          special
        } else {
          val overWord = if (isHindi) "बटा" else "over"
          "${spellCardinal(num, locale)} $overWord ${spellCardinal(den, locale)}"
        }
      }
    text = andOrRegex.replace(text, if (isHindi) "और या" else "and or")
    text =
      wordPairSlashRegex.replace(text) { match ->
        val orWord = if (isHindi) "या" else "or"
        "${match.groupValues[1]} $orWord ${match.groupValues[2]}"
      }
    // Space out any remaining slash between tokens so adjacent words never glue together.
    var prev = text
    while (true) {
      val next = remainingSlashRegex.replace(prev, "$1 $2")
      if (next == prev) break
      prev = next
    }
    return prev.replace('/', ' ')
  }

  private fun expandEmails(input: String, locale: Locale): String {
    if (!input.contains('@')) return input
    val atWord = if (locale.language == "hi") "एट" else "at"
    val dotWord = if (locale.language == "hi") "डॉट" else "dot"
    return emailRegex.replace(input) { match ->
      val local = match.groupValues[1].replace(".", " $dotWord ")
      val domain = match.groupValues[2].replace(".", " $dotWord ")
      "$local $atWord $domain"
    }
  }

  private fun expandSymbols(input: String, locale: Locale): String {
    val isHindi = locale.language == "hi"
    var text = input
    if (text.contains("=>") || text.contains('⇒')) {
      text = fatArrowRegex.replace(text, if (isHindi) " देता है " else " gives ")
    }
    if (text.contains("->") || text.contains('→')) {
      text = rightArrowRegex.replace(text, if (isHindi) " से " else " to ")
    }
    if (text.contains('°')) {
      text = degreeCelsiusRegex.replace(text, if (isHindi) " डिग्री सेल्सियस" else " degrees Celsius")
      text = degreeFahrenheitRegex.replace(text, if (isHindi) " डिग्री फ़ारेनहाइट" else " degrees Fahrenheit")
      text = degreeSymbolRegex.replace(text, if (isHindi) " डिग्री" else " degrees")
    }
    if (text.contains('&')) {
      text = ampersandRegex.replace(text, if (isHindi) " और " else " and ")
    }
    if (text.contains('×')) {
      text = multiplySymbolRegex.replace(text, if (isHindi) " गुणा " else " times ")
    }
    if (text.contains('*')) {
      text = infixAsteriskRegex.replace(text, if (isHindi) " गुणा " else " times ")
    }
    if (text.contains('÷')) {
      text = divideSymbolRegex.replace(text, if (isHindi) " भाग " else " divided by ")
    }
    if (text.contains('±')) {
      text = plusMinusSymbolRegex.replace(text, if (isHindi) " प्लस या माइनस " else " plus or minus ")
    }
    if (text.contains('≤')) {
      text = lessEqSymbolRegex.replace(text, if (isHindi) " से कम या बराबर " else " less than or equal to ")
    }
    if (text.contains('≥')) {
      text = greaterEqSymbolRegex.replace(text, if (isHindi) " से अधिक या बराबर " else " greater than or equal to ")
    }
    if (text.contains('≠')) {
      text = notEqSymbolRegex.replace(text, if (isHindi) " के बराबर नहीं " else " not equal to ")
    }
    if (text.contains('≈') || text.contains('~')) {
      text = approxSymbolRegex.replace(text, if (isHindi) " लगभग " else " approximately ")
    }
    if (text.contains('^')) {
      text = caretSymbolRegex.replace(text, if (isHindi) " की घात " else " to the power of ")
    }
    if (text.contains('µ') || text.contains('μ')) {
      text = microSymbolRegex.replace(text, if (isHindi) " माइक्रो " else " micro ")
    }
    if (text.contains('²')) {
      text = squaredRegex.replace(text, if (isHindi) " वर्ग" else " squared")
    }
    if (text.contains('³')) {
      text = cubedRegex.replace(text, if (isHindi) " घन" else " cubed")
    }
    if (text.contains('@')) {
      text = atSymbolRegex.replace(text, if (isHindi) " एट " else " at ")
    }
    if (text.contains('#')) {
      text = expandHashSymbols(text, isHindi)
    }
    if (text.contains('+')) {
      text = plusSymbolRegex.replace(text, if (isHindi) " प्लस " else " plus ")
    }
    if (text.contains('=')) {
      text = equalsSymbolRegex.replace(text, if (isHindi) " बराबर " else " equals ")
    }
    if (text.contains('%')) {
      text = percentSymbolFallbackRegex.replace(text, if (isHindi) " प्रतिशत " else " percent ")
    }
    if (text.contains('½') || text.contains('¼') || text.contains('¾') || text.contains('⅓') || text.contains('⅔')) {
      text =
        unicodeFractionRegex.replace(text) { match ->
          when (match.value) {
            "½" -> if (isHindi) " आधा " else " one half "
            "¼" -> if (isHindi) " एक चौथाई " else " one quarter "
            "¾" -> if (isHindi) " तीन चौथाई " else " three quarters "
            "⅓" -> if (isHindi) " एक तिहाई " else " one third "
            "⅔" -> if (isHindi) " दो तिहाई " else " two thirds "
            else -> match.value
          }
        }
    }
    if (text.contains('™') || text.contains('®')) {
      text = trademarkSymbolRegex.replace(text, "")
    }
    if (text.contains('√')) {
      text = sqrtSymbolRegex.replace(text, if (isHindi) " का वर्गमूल " else " square root of ")
    }
    if (text.contains('∞')) {
      text = infinitySymbolRegex.replace(text, if (isHindi) " अनंत " else " infinity ")
    }
    if (text.contains('π')) {
      text = piSymbolRegex.replace(text, if (isHindi) " पाई " else " pi ")
    }
    if (text.contains('Δ')) {
      text = deltaMathSymbolRegex.replace(text, if (isHindi) " डेल्टा " else " delta ")
    }
    if (text.contains('<')) {
      text = lessThanSymbolRegex.replace(text, if (isHindi) " से कम " else " less than ")
    }
    if (text.contains('>')) {
      text = greaterThanSymbolRegex.replace(text, if (isHindi) " से अधिक " else " greater than ")
    }
    if (
      text.contains('₹') || text.contains('$') || text.contains('€') ||
      text.contains('£') || text.contains('¥')
    ) {
      text =
        standaloneCurrencyRegex.replace(text) { match ->
          " ${currencyUnit(match.groupValues[1], count = 2, locale = locale)} "
        }
    }
    return text
  }

  private fun expandHashSymbols(input: String, isHindi: Boolean): String {
    val numWord = if (isHindi) "नंबर" else "number"
    val hashWord = if (isHindi) "हैश" else "hash"
    return input.lines().joinToString("\n") { line ->
      val headingMatch = leadingMarkdownHeadingRegex.matchEntire(line)
      val prefix = headingMatch?.groupValues?.get(1).orEmpty()
      val body = headingMatch?.groupValues?.get(2) ?: line
      if (!body.contains('#')) return@joinToString line
      val sb = StringBuilder(body.length + 12)
      for (i in body.indices) {
        val ch = body[i]
        if (ch == '#') {
          val next = body.getOrNull(i + 1)
          if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
          if (next != null && (next.isDigit() || next in '\u0966'..'\u096F')) {
            sb.append(numWord).append(' ')
          } else {
            sb.append(hashWord)
            if (next != null && next != ' ') sb.append(' ')
          }
        } else {
          sb.append(ch)
        }
      }
      prefix + sb.toString()
    }
  }

  private fun unwrapSpokenPunctuation(input: String): String {
    val hasSceneBreak = input.contains(SCENE_BREAK_MARKER)
    var text = if (hasSceneBreak) input.replace(SCENE_BREAK_MARKER, "\u0000SCENE_BREAK\u0000") else input
    text = doubleQuoteBetweenWordsRegex.replace(text, " ")
    text = doubleQuoteRegex.replace(text, "")
    text = curlySingleQuoteBetweenWordsRegex.replace(text, "'")
    text = strayCurlySingleQuoteRegex.replace(text, "")
    text = strayAsciiApostropheRegex.replace(text, "")
    text = parenOrBracketRegex.replace(text, ", ")
    return if (hasSceneBreak) text.replace("\u0000SCENE_BREAK\u0000", SCENE_BREAK_MARKER) else text
  }

  private fun expandIndianShorthand(input: String, locale: Locale): String {
    var text =
      indianUnitCurrencyRegex.replace(input) { match ->
        val isNegative = match.groupValues[1].isNotEmpty()
        val symbol = match.groupValues[2]
        val wholeRaw = match.groupValues[3].replace(",", "")
        val fracRaw = match.groupValues[4]
        val unitToken = match.groupValues[5].lowercase(Locale.ROOT).trimEnd('.')
        val wholeValue = wholeRaw.toLongOrNull() ?: return@replace match.value
        val negativePrefix = if (isNegative) "${minusWord(locale)} " else ""
        val numericText =
          if (fracRaw.isNotEmpty()) formatDecimalDigits(wholeValue, fracRaw, locale)
          else spellCardinal(wholeValue, locale)
        val scaleWord = indianScaleWord(unitToken, locale)
        val currencyPlural = currencyUnit(symbol, count = 2, locale = locale)
        "$negativePrefix$numericText $scaleWord $currencyPlural"
      }

    text =
      standaloneIndianUnitRegex.replace(text) { match ->
        val isNegative = match.groupValues[1].isNotEmpty()
        val wholeRaw = match.groupValues[2].replace(",", "")
        val fracRaw = match.groupValues[3]
        val rawUnit = match.groupValues[4]
        val unitToken = rawUnit.lowercase(Locale.ROOT).trimEnd('.')
        if (unitToken == "l") {
          // Guard bare "L" so liquid/volume measures like "2 L" or "0.5 L" never speak "lakh",
          // while staying scoped to the enclosing clause so adjacent sentences do not interfere.
          val (window, relStart, relEnd) = clauseBoundedWindow(text, match.range.first, match.range.last)
          val liquidDist = nearestCueDistance(liquidCueRegex, window, relStart, relEnd)
          val financeDist = nearestCueDistance(financeCueRegex, window, relStart, relEnd)
          if (financeDist == null || (liquidDist != null && liquidDist <= financeDist)) {
            return@replace match.value
          }
        }
        val wholeValue = wholeRaw.toLongOrNull() ?: return@replace match.value
        val negativePrefix = if (isNegative) "${minusWord(locale)} " else ""
        val numericText =
          if (fracRaw.isNotEmpty()) formatDecimalDigits(wholeValue, fracRaw, locale)
          else spellCardinal(wholeValue, locale)
        val scaleWord = indianScaleWord(unitToken, locale)
        "$negativePrefix$numericText $scaleWord"
      }
    return text
  }

  private data class ClauseWindow(val text: String, val relStart: Int, val relEnd: Int)

  private fun clauseBoundedWindow(
    text: String,
    matchStart: Int,
    matchEnd: Int,
    maxRadius: Int = 60,
  ): ClauseWindow {
    val minStart = (matchStart - maxRadius).coerceAtLeast(0)
    var left = matchStart
    while (left > minStart) {
      val prevIdx = left - 1
      val ch = text[prevIdx]
      if (ch == '!' || ch == '?' || ch == ';' || ch == '\n' || ch == '।' || ch == '॥' || ch == '\u2014') {
        break
      }
      if (ch == '.' && (prevIdx + 1 >= text.length || text[prevIdx + 1].isWhitespace() || text[prevIdx + 1] == '"' || text[prevIdx + 1] == '\'' || text[prevIdx + 1] == ')' || text[prevIdx + 1] == '\u201D' || text[prevIdx + 1] == '\u2019')) {
        break
      }
      left = prevIdx
    }
    val maxEnd = (matchEnd + 1 + maxRadius).coerceAtMost(text.length)
    var right = (matchEnd + 1).coerceAtMost(text.length)
    while (right < maxEnd) {
      val ch = text[right]
      if (ch == '!' || ch == '?' || ch == ';' || ch == '\n' || ch == '।' || ch == '॥' || ch == '\u2014') {
        break
      }
      if (ch == '.' && (right + 1 >= text.length || text[right + 1].isWhitespace() || text[right + 1] == '"' || text[right + 1] == '\'' || text[right + 1] == ')' || text[right + 1] == '\u201D' || text[right + 1] == '\u2019')) {
        right++
        break
      }
      right++
    }
    return ClauseWindow(
      text = text.substring(left, right),
      relStart = matchStart - left,
      relEnd = matchEnd - left,
    )
  }

  private fun nearestCueDistance(regex: Regex, window: String, relStart: Int, relEnd: Int): Int? {
    var best: Int? = null
    for (m in regex.findAll(window)) {
      val dist =
        when {
          m.range.last < relStart -> relStart - m.range.last
          m.range.first > relEnd -> m.range.first - relEnd
          else -> 0
        }
      if (best == null || dist < best) best = dist
    }
    return best
  }

  private fun indianScaleWord(unitToken: String, locale: Locale): String {
    val isCrore = unitToken.startsWith("cr")
    return if (locale.language == "hi") {
      if (isCrore) "करोड़" else "लाख"
    } else {
      if (isCrore) "crore" else "lakh"
    }
  }

  private fun expandHindiAbbreviations(input: String): String {
    var text = hindiRupeePrefixRegex.replace(input, "$1 रुपये")
    text = hindiRupeeSuffixRegex.replace(text, " रुपये")
    for ((regex, replacement) in extraAbbrevHiRules) {
      text = regex.replace(text, replacement)
    }
    for ((regex, replacement) in hindiAbbreviationRules) {
      text = regex.replace(text, replacement)
    }
    return text
  }

  private fun expandFiscalYearCue(input: String, locale: Locale): String {
    val label =
      if (locale.language == "hi") "वित्त वर्ष "
      else if (locale.country.equals("IN", ignoreCase = true)) "financial year "
      else "fiscal year "
    return fyBeforeYearRegex.replace(input, label)
  }

  private fun expandBps(input: String): String =
    bpsAfterNumberRegex.replace(input, "basis points")

  private fun expandTextDates(input: String, locale: Locale): String {
    var text = weekdayAbbrevRegex.replace(input) { match ->
      weekdayFullMap[match.groupValues[1]] ?: match.value
    }
    text =
      dayMonthYearRegex.replace(text) { match ->
        val day = match.groupValues[1].toLongOrNull() ?: return@replace match.value
        val monthKey = match.groupValues[2].trimEnd('.').lowercase(Locale.ROOT)
        val monthNum = monthMap[monthKey] ?: return@replace match.value
        val yearRaw = match.groupValues[3]
        val monthName =
          java.time.Month.of(monthNum).getDisplayName(java.time.format.TextStyle.FULL, locale)
        val dayText = spellOrdinalOrCardinal(day, locale)
        if (yearRaw.isNotEmpty()) {
          val year = yearRaw.toLongOrNull() ?: return@replace match.value
          "$monthName $dayText, ${spellYear(year, locale)}"
        } else {
          "$monthName $dayText"
        }
      }
    text =
      monthDayYearRegex.replace(text) { match ->
        val monthKey = match.groupValues[1].trimEnd('.').lowercase(Locale.ROOT)
        val monthNum = monthMap[monthKey] ?: return@replace match.value
        val day = match.groupValues[2].toLongOrNull() ?: return@replace match.value
        val yearRaw = match.groupValues[3]
        val monthName =
          java.time.Month.of(monthNum).getDisplayName(java.time.format.TextStyle.FULL, locale)
        val dayText = spellOrdinalOrCardinal(day, locale)
        if (yearRaw.isNotEmpty()) {
          val year = yearRaw.toLongOrNull() ?: return@replace match.value
          "$monthName $dayText, ${spellYear(year, locale)}"
        } else {
          "$monthName $dayText"
        }
      }
    return text
  }

  private fun expandUnits(input: String, locale: Locale): String {
    val isHindi = locale.language == "hi"
    return numericUnitRegex.replace(input) { match ->
      val numRaw = match.groupValues[1]
      val unitRaw = match.groupValues[2]
      val normalizedUnit = unitRaw.lowercase(Locale.ROOT).replace(".", "").replace(" ", "")
      val numericVal = numRaw.replace(",", "").toDoubleOrNull() ?: return@replace match.value
      val isSingular = numericVal == 1.0 && !numRaw.contains('.')
      val spokenUnit =
        when (unitRaw) {
          "L" -> {
            val beforeStart = (match.range.first - 10).coerceAtLeast(0)
            val beforeImmediate = input.substring(beforeStart, match.range.first)
            if (currencyBeforeLRegex.containsMatchIn(beforeImmediate)) {
              return@replace match.value
            }
            val afterStart = (match.range.last + 1).coerceAtMost(input.length)
            val after = input.substring(afterStart)
            val afterImmediate = input.substring(afterStart, (afterStart + 30).coerceAtMost(input.length))
            if (immediateLiquidAfterRegex.containsMatchIn(afterImmediate)) {
              if (isHindi) "लीटर" else if (isSingular) "liter" else "liters"
            } else {
              val (window, relStart, relEnd) = clauseBoundedWindow(input, match.range.first, match.range.last)
              val isPunctBound = literPunctBoundaryRegex.containsMatchIn(after)
              val liquidDist = nearestCueDistance(liquidCueRegex, window, relStart, relEnd)
              val financeDist = nearestCueDistance(financeCueRegex, window, relStart, relEnd)
              if (financeDist != null && (liquidDist == null || financeDist < liquidDist)) {
                return@replace match.value
              }
              if (liquidDist != null || isPunctBound) {
                if (isHindi) "लीटर" else if (isSingular) "liter" else "liters"
              } else {
                return@replace match.value
              }
            }
          }
          "KB" -> if (isSingular) "kilobyte" else "kilobytes"
          "MB" -> if (isSingular) "megabyte" else "megabytes"
          "GB" -> if (isSingular) "gigabyte" else "gigabytes"
          "TB" -> if (isSingular) "terabyte" else "terabytes"
          "kW" -> if (isSingular) "kilowatt" else "kilowatts"
          "MW" -> if (isSingular) "megawatt" else "megawatts"
          "kWh" -> if (isSingular) "kilowatt hour" else "kilowatt hours"
          "mAh" -> if (isSingular) "milliamp hour" else "milliamp hours"
          "Hz" -> "hertz"
          "kHz" -> "kilohertz"
          "MHz" -> "megahertz"
          "GHz" -> "gigahertz"
          "kbps" -> if (isSingular) "kilobit per second" else "kilobits per second"
          "Mbps" -> if (isSingular) "megabit per second" else "megabits per second"
          "Gbps" -> if (isSingular) "gigabit per second" else "gigabits per second"
          "g" -> if (isHindi) "ग्राम" else if (isSingular) "gram" else "grams"
          "m" -> if (isHindi) "मीटर" else if (isSingular) "meter" else "meters"
          else ->
            when (normalizedUnit) {
              "sqft" -> if (isSingular) "square foot" else "square feet"
              "sqkm" -> if (isSingular) "square kilometer" else "square kilometers"
              "km" -> if (isHindi) "किलोमीटर" else if (isSingular) "kilometer" else "kilometers"
              "cm" -> if (isHindi) "सेंटीमीटर" else if (isSingular) "centimeter" else "centimeters"
              "mm" -> if (isHindi) "मिलीमीटर" else if (isSingular) "millimeter" else "millimeters"
              "kg" -> if (isHindi) "किलोग्राम" else if (isSingular) "kilogram" else "kilograms"
              "mg" -> if (isHindi) "मिलीग्राम" else if (isSingular) "milligram" else "milligrams"
              "ml" -> if (isHindi) "मिलीलीटर" else if (isSingular) "milliliter" else "milliliters"
              "ft" -> if (isHindi) "फ़ीट" else if (isSingular) "foot" else "feet"
              "lb", "lbs" -> if (isSingular) "pound" else "pounds"
              "oz" -> if (isSingular) "ounce" else "ounces"
              "mph" -> if (isSingular) "mile per hour" else "miles per hour"
              "psi" -> "P S I"
              "rpm" -> "R P M"
              "kcal" -> if (isSingular) "kilocalorie" else "kilocalories"
              "cal" -> if (isSingular) "calorie" else "calories"
              "hr", "hrs" -> if (isHindi) "घंटे" else if (isSingular) "hour" else "hours"
              "min", "mins" -> if (isHindi) "मिनट" else if (isSingular) "minute" else "minutes"
              "sec", "secs" -> if (isHindi) "सेकंड" else if (isSingular) "second" else "seconds"
              "yr", "yrs" -> if (isHindi) "साल" else if (isSingular) "year" else "years"
              "mos" -> if (isHindi) "महीने" else "months"
              else -> return@replace match.value
            }
        }
      "$numRaw $spokenUnit"
    }
  }

  private fun expandRomanChapters(input: String, locale: Locale): String {
    var text =
      romanChapterRegex.replace(input) { match ->
        val labelRaw = match.groupValues[1]
        val roman = match.groupValues[2]
        if (roman == "I" && labelRaw.none { it.isUpperCase() }) return@replace match.value
        val label =
          when {
            labelRaw.equals("Ch.", true) || labelRaw.equals("Ch", true) -> "Chapter"
            labelRaw.equals("Vol.", true) || labelRaw.equals("Vol", true) -> "Volume"
            else -> labelRaw
          }
        val number = parseRomanNumeral(roman) ?: return@replace match.value
        "$label ${spellCardinal(number.toLong(), locale)}"
      }
    text =
      monarchRomanRegex.replace(text) { match ->
        val name = match.groupValues[1]
        val roman = match.groupValues[2]
        val number = parseRomanNumeral(roman) ?: return@replace match.value
        "$name ${spellCardinal(number.toLong(), locale)}"
      }
    return text
  }

  private fun expandLowercaseRomanListMarkers(input: String, locale: Locale): String {
    return lowercaseRomanListRegex.replace(input) { match ->
      val roman = match.groupValues[1].uppercase(Locale.ROOT)
      val number = parseRomanNumeral(roman) ?: return@replace match.value
      "${spellCardinal(number.toLong(), locale)},"
    }
  }

  private fun parseRomanNumeral(roman: String): Int? {
    if (roman.isEmpty()) return null
    val values =
      mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100, 'D' to 500, 'M' to 1000)
    var total = 0
    var prev = 0
    for (i in roman.length - 1 downTo 0) {
      val v = values[roman[i]] ?: return null
      total = if (v < prev) total - v else total + v
      prev = v
    }
    return total.takeIf { it in 1..2000 }
  }

  private val hindiPeriodCueWords = setOf("सुबह", "दोपहर", "शाम", "रात", "प्रातः", "प्रात:", "सवेरे")

  private fun hasPrecedingHindiPeriodCue(text: String, matchStart: Int): Boolean {
    if (matchStart <= 0) return false
    val before = text.substring(0, matchStart).trimEnd { it.isWhitespace() || it in ",;:–—-\"'(" }
    val prevWord = before.substringAfterLast(' ').substringAfterLast('\n')
    return prevWord in hindiPeriodCueWords
  }

  private fun hasFollowingHindiBaje(text: String, matchEndExclusive: Int): Boolean {
    if (matchEndExclusive >= text.length) return false
    val after = text.substring(matchEndExclusive).trimStart()
    return after.startsWith("बजे")
  }

  private fun expandTimes(input: String, locale: Locale): String {
    var text =
      timeRegex.replace(input) { match ->
        val hour = match.groupValues[1].toLongOrNull() ?: return@replace match.value
        val minuteRaw = match.groupValues[2]
        val minute = minuteRaw.toLongOrNull() ?: return@replace match.value
        val meridiemRaw = match.groupValues[3]
        val hasMeridiem = meridiemRaw.isNotBlank()
        if (!hasMeridiem && hour !in 0..23) return@replace match.value

        val hourSpoken = spellCardinal(hour, locale)
        val isHrs = meridiemRaw.contains("hr", ignoreCase = true)
        if (locale.language == "hi") {
          val skipPeriod = hasPrecedingHindiPeriodCue(input, match.range.first)
          val period =
            if (skipPeriod) ""
            else when {
              meridiemRaw.contains('a', ignoreCase = true) ->
                if (hour == 12L || hour in 0L..3L) "रात " else "सुबह "
              meridiemRaw.contains('p', ignoreCase = true) ->
                when (hour) {
                  12L, 1L, 2L, 3L -> "दोपहर "
                  4L, 5L, 6L, 7L -> "शाम "
                  else -> "रात "
                }
              else -> ""
            }
          val bajeSuffix = if (hasFollowingHindiBaje(input, match.range.last + 1)) "" else " बजे"
          if (minute == 0L) {
            return@replace "$period$hourSpoken$bajeSuffix"
          }
          val minuteSpokenHi = spellCardinal(minute, locale)
          return@replace "$period$hourSpoken बजकर $minuteSpokenHi मिनट"
        }
        if (isHrs) {
          val leadingOh = if (hour < 10L) "oh " else ""
          return@replace if (minute == 0L) {
            "$leadingOh$hourSpoken hundred hours"
          } else {
            val minText = if (minute < 10L) "oh ${spellCardinal(minute, locale)}" else spellCardinal(minute, locale)
            "$leadingOh$hourSpoken $minText hours"
          }
        }
        val minuteSpoken =
          when {
            minute == 0L -> ""
            minute < 10L -> " oh ${spellCardinal(minute, locale)}"
            else -> " ${spellCardinal(minute, locale)}"
          }
        val meridiemSpoken =
          when {
            meridiemRaw.contains('a', ignoreCase = true) -> " A M"
            meridiemRaw.contains('p', ignoreCase = true) -> " P M"
            else -> if (minute == 0L) " o'clock" else ""
          }
        "$hourSpoken$minuteSpoken$meridiemSpoken"
      }
    val snapshotAfterTime = text
    text =
      hourMeridiemRegex.replace(snapshotAfterTime) { match ->
        val hour = match.groupValues[1].toLongOrNull() ?: return@replace match.value
        val meridiemRaw = match.groupValues[2]
        val hourSpoken = spellCardinal(hour, locale)
        if (locale.language == "hi") {
          val skipPeriod = hasPrecedingHindiPeriodCue(snapshotAfterTime, match.range.first)
          val period =
            if (skipPeriod) ""
            else when {
              meridiemRaw.contains('a', ignoreCase = true) -> if (hour == 12L) "रात " else "सुबह "
              hour in listOf(12L, 1L, 2L, 3L) -> "दोपहर "
              hour in listOf(4L, 5L, 6L, 7L) -> "शाम "
              else -> "रात "
            }
          val bajeSuffix =
            if (hasFollowingHindiBaje(snapshotAfterTime, match.range.last + 1)) "" else " बजे"
          return@replace "$period$hourSpoken$bajeSuffix"
        }
        val meridiemSpoken = if (meridiemRaw.contains('a', ignoreCase = true)) " A M" else " P M"
        "$hourSpoken$meridiemSpoken"
      }
    return text
  }

  private fun expandDecades(input: String, locale: Locale): String {
    return decadeRegex.replace(input) { match ->
      val yearStart = match.groupValues[1].toIntOrNull() ?: return@replace match.value
      if (locale.language != "en") {
        return@replace spellCardinal(yearStart.toLong(), locale)
      }
      val century = yearStart / 100
      val rem = yearStart % 100
      val centurySpoken =
        when (century) {
          18 -> "eighteen"
          19 -> "nineteen"
          20 -> if (rem == 0) "two" else "twenty"
          else -> spellCardinal(century.toLong(), locale)
        }
      val decadeSpoken =
        when (rem) {
          0 -> if (century == 20) "thousands" else "hundreds"
          10 -> "tens"
          20 -> "twenties"
          30 -> "thirties"
          40 -> "forties"
          50 -> "fifties"
          60 -> "sixties"
          70 -> "seventies"
          80 -> "eighties"
          90 -> "nineties"
          else -> return@replace match.value
        }
      "$centurySpoken $decadeSpoken"
    }
  }

  private fun expandShortDecades(input: String, locale: Locale): String {
    return shortDecadeRegex.replace(input) { match ->
      val tens = match.groupValues[1].toIntOrNull() ?: return@replace match.value
      if (locale.language != "en") {
        return@replace spellCardinal(tens.toLong(), locale)
      }
      when (tens) {
        0 -> "two thousands"
        10 -> "tens"
        20 -> "twenties"
        30 -> "thirties"
        40 -> "forties"
        50 -> "fifties"
        60 -> "sixties"
        70 -> "seventies"
        80 -> "eighties"
        90 -> "nineties"
        else -> match.value
      }
    }
  }

  private fun replaceTableBlocks(input: String): String {
    val lines = input.lines()
    if (lines.size <= 2) return input

    val output = ArrayList<String>(lines.size)
    var index = 0
    while (index < lines.size) {
      if (isPotentialTableLine(lines[index])) {
        var end = index + 1
        while (end < lines.size && isPotentialTableLine(lines[end])) {
          end++
        }
        val block = lines.subList(index, end)
        if (block.size > 2 && isConfirmedTableBlock(block)) {
          output.add(TABLE_SPOKEN_CUE)
          index = end
          continue
        }
      }
      output.add(lines[index])
      index++
    }
    return output.joinToString("\n")
  }

  private fun isPotentialTableLine(line: String): Boolean {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.count { it == '|' } >= 2 || markdownSeparatorLineRegex.matches(trimmed)) return true
    if (trimmed.count { it == '\t' } >= 2) return true
    val hasDigits = trimmed.any { it.isDigit() }
    if (hasDigits && (trimmed.count { it == ';' } >= 2 || multiSpaceGapRegex.findAll(trimmed).count() >= 2)) {
      return true
    }
    // Header line directly above multi-space numeric rows often uses 2+ multi-space column gaps
    return multiSpaceGapRegex.findAll(trimmed).count() >= 2 && trimmed.length <= 120
  }

  private fun isConfirmedTableBlock(block: List<String>): Boolean {
    val hasMarkdownTable =
      block.any { markdownSeparatorLineRegex.matches(it.trim()) } ||
        block.count { it.trim().count { ch -> ch == '|' } >= 2 } > 2
    if (hasMarkdownTable) return true

    val hasTabTable = block.count { it.count { ch -> ch == '\t' } >= 2 } > 2
    if (hasTabTable) return true

    val hasSemicolonTable =
      block.count { line -> line.count { it == ';' } >= 2 && line.any { it.isDigit() } } >= 2
    if (hasSemicolonTable) return true

    val multiSpaceNumericLines =
      block.count { line ->
        val trimmed = line.trim()
        multiSpaceGapRegex.findAll(trimmed).count() >= 2 && trimmed.any { it.isDigit() }
      }
    return multiSpaceNumericLines >= 2
  }

  private val literPunctBoundaryRegex by lazy { Regex("""^\s*(?:[),.;:!?]|$)""") }
  private val currencyBeforeLRegex by lazy { Regex("""(?i)(?:₹|\bRs\.?|\brupees?)\s*$""") }
  private val immediateLiquidAfterRegex by lazy {
    Regex(
      """(?i)^\s*(?:of\s+)?(?:water|milk|oil|petrol|diesel|fuel|juice|paint|solution|liquid|drink|दूध|पानी|तेल|पेट्रोल|डीज़ल|ईंधन)\b""",
    )
  }

  private val danglingUrlPrepositionRegex by lazy {
    Regex("""(?i)\s+\b(?:at|on|in|via|from|to)\s*([.!?])""")
  }

  private fun stripUrlsAndCitations(input: String): String {
    var text = markdownLinkRegex.replace(input) { match -> match.groupValues[1] }
    var removedUrl = false
    text =
      urlRegex.replace(text) { match ->
        removedUrl = true
        val value = match.value
        val trailing = trailingUrlPunctuationRegex.find(value)?.value.orEmpty()
        if (trailing == "." || trailing == "?" || trailing == "!") trailing else ""
      }
    if (removedUrl) {
      text = danglingUrlPrepositionRegex.replace(text, "$1")
    }
    text = emptyLabeledUrlParensRegex.replace(text, "")
    text = emptyParensRegex.replace(text, "")
    text = citationRegex.replace(text, "")
    return text
  }

  private fun applyCustomPronunciations(
    input: String,
    customPronunciations: Map<String, String>,
  ): String {
    if (customPronunciations.isEmpty()) return input
    val rules =
      customPronunciations.entries
        .filter { it.key.isNotBlank() }
        .map { PronunciationRule(pattern = it.key, replacement = it.value, isRegex = false) }
    return applyPronunciationRules(input, rules)
  }

  /**
   * Applies user-defined literal and regex pronunciation overrides safely.
   * Literal rules are sorted longest-first with Unicode-aware word boundaries (including Devanagari
   * combining marks); invalid or runaway user regexes are safely skipped without spawning threads.
   */
  fun applyPronunciationRules(
    input: String,
    rules: List<PronunciationRule>,
  ): String {
    if (input.isEmpty() || rules.isEmpty()) return input
    var text = input

    val literalRules =
      rules.filter { !it.isRegex && it.pattern.isNotBlank() }
        .sortedByDescending { it.pattern.length }
    for (rule in literalRules) {
      val term = rule.pattern
      val startBoundary =
        if (unicodeWordCharRegex.matches(term.first().toString())) {
          """(?<![\p{L}\p{M}\p{N}_])"""
        } else {
          """(?<!\S)"""
        }
      val endBoundary =
        if (unicodeWordCharRegex.matches(term.last().toString())) {
          """(?![\p{L}\p{M}\p{N}_])"""
        } else {
          """(?!\S)"""
        }
      val pattern = Regex(startBoundary + Regex.escape(term) + endBoundary)
      text = pattern.replace(text) { Regex.escapeReplacement(rule.replacement) }
    }

    for (rule in rules) {
      if (!rule.isRegex || rule.pattern.isBlank() || rule.pattern.length > MAX_USER_REGEX_LENGTH) continue
      val compiled = runCatching { Regex(rule.pattern) }.getOrNull() ?: continue
      val budget = RegexBudget(MAX_USER_REGEX_STEPS, MAX_USER_REGEX_NANOS)
      text =
        try {
          compiled.replace(BudgetCharSequence(text, budget)) { match ->
            expandSafeRegexReplacement(rule.replacement, match)
          }
        } catch (_: RegexBudgetExceededException) {
          text
        } catch (_: RuntimeException) {
          text
        }
    }

    return text
  }

  private class RegexBudgetExceededException : RuntimeException()

  private class RegexBudget(
    private val maxSteps: Int,
    private val maxNanos: Long,
  ) {
    private val startNanos = System.nanoTime()
    private var steps = 0

    fun tick() {
      steps++
      if (steps > maxSteps) throw RegexBudgetExceededException()
      if ((steps and 0xFFF) == 0 && System.nanoTime() - startNanos > maxNanos) {
        throw RegexBudgetExceededException()
      }
    }
  }

  private class BudgetCharSequence(
    private val delegate: CharSequence,
    private val budget: RegexBudget,
  ) : CharSequence {
    override val length: Int
      get() = delegate.length

    override fun get(index: Int): Char {
      budget.tick()
      return delegate[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
      BudgetCharSequence(delegate.subSequence(startIndex, endIndex), budget)

    override fun toString(): String = delegate.toString()
  }

  private fun expandSafeRegexReplacement(
    replacement: String,
    match: MatchResult,
  ): String {
    if (!replacement.contains('$') && !replacement.contains('\\')) return replacement
    val maxGroup = match.groupValues.lastIndex
    val sb = StringBuilder(replacement.length + 16)
    var i = 0
    while (i < replacement.length) {
      val ch = replacement[i]
      if (ch == '\\' && i + 1 < replacement.length) {
        sb.append(replacement[i + 1])
        i += 2
        continue
      }
      if (ch == '$' && i + 1 < replacement.length && replacement[i + 1].isDigit()) {
        var groupIdx = 0
        var digitCount = 0
        var j = i + 1
        while (j < replacement.length && replacement[j].isDigit()) {
          val candidate = groupIdx * 10 + (replacement[j] - '0')
          if (candidate > maxGroup) break
          groupIdx = candidate
          digitCount++
          j++
        }
        if (digitCount > 0) {
          sb.append(match.groupValues[groupIdx])
          i = j
          continue
        }
      }
      sb.append(ch)
      i++
    }
    return sb.toString()
  }

  private fun expandAbbreviations(input: String): String {
    var text = input
    for ((regex, replacement) in abbreviationRules) {
      text = regex.replace(text, replacement)
    }
    for ((regex, replacement) in extraAbbrevEnRules) {
      text = regex.replace(text, replacement)
    }
    return text
  }

  private fun fixOcrArtifacts(input: String): String {
    var text = input
    if (text.contains("Z00m")) text = ocrZoomRegex.replace(text, "Zoom")
    if (text.contains("H20")) text = ocrH20Regex.replace(text, "H2O")
    if (text.contains("Gr") && (text.contains('₹') || text.contains("Rs", ignoreCase = true))) {
      text = ocrRupeeGrRegex.replace(text, "$1 Cr")
    }
    if (text.contains('र')) text = ocrDevaRaRupeeRegex.replace(text, "₹")
    if (text.contains('#')) text = ocrHashPlusMinusUnitRegex.replace(text, "±")
    if (text.contains('&')) text = gluedAmpersandLetterRegex.replace(text, "& ")
    if (text.contains("क्रमांक")) text = gluedKramankDigitRegex.replace(text, "क्रमांक $1")
    return text
  }

  private fun expandCurrencies(input: String, locale: Locale): String {
    val sb = StringBuilder(input.length + 16)
    var cursor = 0
    for (match in currencyRegex.findAll(input)) {
      if (match.range.first < cursor) continue
      sb.append(input, cursor, match.range.first)

      val isNegative = match.groupValues[1].isNotEmpty()
      val symbol = match.groupValues[2]
      val rawWhole = match.groupValues[3]
      val wholeRaw = rawWhole.replace(",", "")
      val fracRaw = match.groupValues[4]
      val scaleSuffix = match.groupValues[5]

      val wholeValue = wholeRaw.toLongOrNull()
      if (wholeValue == null) {
        sb.append(match.value)
        cursor = match.range.last + 1
        continue
      }
      val negativePrefix = if (isNegative) "${minusWord(locale)} " else ""
      val useIndianGrouping =
        if (symbol == "₹") {
          shouldUseIndianEnglishNumbering(locale, rawWhole, preferIndian = true)
        } else {
          locale.language == "en" && indianCommaGroupingRegex.matches(rawWhole)
        }

      if (scaleSuffix.isNotEmpty()) {
        val scaleWord = scaleSuffixWord(scaleSuffix, locale)
        val numericText =
          if (fracRaw.isNotEmpty()) {
            formatDecimalDigits(wholeValue, fracRaw, locale)
          } else {
            spellCardinal(wholeValue, locale)
          }
        val unitPlural = currencyUnit(symbol, count = 2, locale = locale)
        sb.append("$negativePrefix$numericText $scaleWord $unitPlural")
        cursor = match.range.last + 1
        continue
      }

      // Check for a trailing Hindi or English scale word (e.g., "₹12.5 करोड़" / "₹12.5 Cr")
      // so decimal rupees speak "बारह दशमलव पाँच करोड़ रुपये" instead of "बारह रुपये और पचास पैसे करोड़".
      val afterMatch = input.substring((match.range.last + 1).coerceAtMost(input.length))
      val trailingScaleMatch = if (fracRaw.isNotEmpty()) currencyFollowingScaleRegex.find(afterMatch) else null
      if (trailingScaleMatch != null) {
        val rawScale = trailingScaleMatch.groupValues[1]
        val spokenScale =
          when {
            rawScale.startsWith("करोड़") || rawScale.startsWith("Cr", ignoreCase = true) || rawScale.startsWith("crore", ignoreCase = true) ->
              if (locale.language == "hi") "करोड़" else "crore"
            rawScale.startsWith("लाख") || rawScale.startsWith("lakh", ignoreCase = true) || rawScale.startsWith("lac", ignoreCase = true) || rawScale.startsWith("lk", ignoreCase = true) || rawScale == "L" || rawScale == "l" ->
              if (locale.language == "hi") "लाख" else "lakh"
            rawScale.startsWith("अरब") -> if (locale.language == "hi") "अरब" else "billion"
            rawScale.startsWith("हज़ार") || rawScale.startsWith("हजार") || rawScale.equals("K", ignoreCase = true) ->
              if (locale.language == "hi") "हज़ार" else "thousand"
            rawScale.equals("M", ignoreCase = true) || rawScale.equals("million", ignoreCase = true) ->
              if (locale.language == "hi") "मिलियन" else "million"
            rawScale.equals("B", ignoreCase = true) || rawScale.equals("billion", ignoreCase = true) ->
              if (locale.language == "hi") "बिलियन" else "billion"
            else -> rawScale
          }
        val decimalText = formatDecimalDigits(wholeValue, fracRaw, locale)
        val unitPlural = currencyUnit(symbol, count = 2, locale = locale)
        sb.append("$negativePrefix$decimalText $spokenScale $unitPlural")
        cursor = match.range.last + 1 + trailingScaleMatch.range.last + 1
        continue
      }

      val majorUnit = currencyUnit(symbol, wholeValue, locale)
      val westernLocale = if (locale.language == "en") Locale.US else locale
      val majorSpoken =
        if (useIndianGrouping) spellIndianEnglishCardinal(wholeValue, locale)
        else spellCardinal(wholeValue, westernLocale)
      val majorText = "$majorSpoken $majorUnit"

      if (fracRaw.isEmpty()) {
        sb.append("$negativePrefix$majorText")
        cursor = match.range.last + 1
        continue
      }

      val minorValue = normalizeMinorCurrencyDigits(fracRaw)
      if (minorValue == 0L) {
        sb.append("$negativePrefix$majorText")
        cursor = match.range.last + 1
        continue
      }

      val minorUnit = currencyMinorUnit(symbol, minorValue, locale)
      val minorText = "${spellCardinal(minorValue, locale)} $minorUnit"
      val conjunction = andWord(locale)
      sb.append("$negativePrefix$majorText $conjunction $minorText")
      cursor = match.range.last + 1
    }
    if (cursor < input.length) {
      sb.append(input, cursor, input.length)
    }
    return sb.toString()
  }

  private fun normalizeMinorCurrencyDigits(fracRaw: String): Long {
    return when (fracRaw.length) {
      1 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
      2 -> fracRaw.toLongOrNull() ?: 0L
      else -> {
        val scaled = ("0.$fracRaw".toDoubleOrNull() ?: 0.0) * 100.0
        scaled.roundToLong()
      }
    }
  }

  private fun expandPercentages(input: String, locale: Locale): String {
    return percentRegex.replace(input) { match ->
      val isNegative = match.groupValues[1].isNotEmpty()
      val wholeRaw = match.groupValues[2].replace(",", "")
      val fracRaw = match.groupValues[3]
      val wholeValue = wholeRaw.toLongOrNull() ?: return@replace match.value
      val negativePrefix = if (isNegative) "${minusWord(locale)} " else ""
      val numberText =
        if (fracRaw.isNotEmpty()) {
          formatDecimalDigits(wholeValue, fracRaw, locale)
        } else {
          spellCardinal(wholeValue, locale)
        }
      "$negativePrefix$numberText ${percentWord(locale)}"
    }
  }

  private fun expandIsoDates(input: String, locale: Locale): String {
    return isoDateRegex.replace(input) { match ->
      val year = match.groupValues[1].toLongOrNull() ?: return@replace match.value
      val month = match.groupValues[2].toIntOrNull() ?: return@replace match.value
      val day = match.groupValues[3].toIntOrNull() ?: return@replace match.value

      val monthName =
        java.time.Month.of(month)
          .getDisplayName(java.time.format.TextStyle.FULL, locale)
      val dayText = spellOrdinalOrCardinal(day.toLong(), locale)
      val yearText = spellYear(year, locale)
      "$monthName $dayText, $yearText"
    }
  }

  private fun expandVersionNumbers(input: String, locale: Locale): String {
    return versionNumberRegex.replace(input) { match ->
      val hasVersionPrefix = match.value.startsWith("v", ignoreCase = true)
      val parts = match.groupValues[1].split('.')
      val spokenParts =
        parts.joinToString(" ${pointWord(locale)} ") { segment ->
          segment.toLongOrNull()?.let { spellCardinal(it, locale) } ?: segment
        }
      if (hasVersionPrefix) "version $spokenParts" else spokenParts
    }
  }

  private fun expandOrdinals(input: String, locale: Locale): String {
    return ordinalRegex.replace(input) { match ->
      val number = match.groupValues[1].toLongOrNull() ?: return@replace match.value
      spellOrdinalOrCardinal(number, locale)
    }
  }

  private fun fixOcrCurrencyDotThousands(input: String): String {
    if (!input.contains('.')) return input
    return ocrCurrencyDotThousandsRegex.replace(input, "$1,$2")
  }

  private fun expandYearRanges(input: String, locale: Locale): String {
    return yearRangeRegex.replace(input) { match ->
      val startYear = match.groupValues[1].toLongOrNull() ?: return@replace match.value
      val endRaw = match.groupValues[2]
      val endNum = endRaw.toLongOrNull() ?: return@replace match.value
      val leftSpoken = spellYear(startYear, locale)
      val rightSpoken =
        if (endRaw.length == 4) {
          spellYear(endNum, locale)
        } else if (endRaw.length == 2 && endNum < 10L) {
          if (locale.language == "en") "oh ${spellCardinal(endNum, locale)}" else spellCardinal(endNum, locale)
        } else {
          spellCardinal(endNum, locale)
        }
      "$leftSpoken ${toRangeWord(locale)} $rightSpoken"
    }
  }

  private fun expandNumericRanges(input: String, locale: Locale): String {
    return numericRangeRegex.replace(input) { match ->
      val left = expandPlainNumberToken(match.groupValues[1], locale)
      val right = expandPlainNumberToken(match.groupValues[2], locale)
      val percentSuffix = if (match.groupValues[3].isNotEmpty()) " ${percentWord(locale)}" else ""
      "$left ${toRangeWord(locale)} $right$percentSuffix"
    }
  }

  private fun expandCuedYears(input: String, locale: Locale): String {
    return cuedYearRegex.replace(input) { match ->
      val cue = match.groupValues[1]
      val year = match.groupValues[2].toLongOrNull() ?: return@replace match.value
      val spokenCue = if (cue == "©") "copyright" else cue
      "$spokenCue ${spellYear(year, locale)}"
    }
  }

  private fun expandNumbers(input: String, locale: Locale): String {
    return numberRegex.replace(input) { match ->
      val leading = match.groupValues[1]
      val isNegative = match.groupValues[2].isNotEmpty()
      val rawWhole = match.groupValues[3]
      val hasCommas = rawWhole.contains(',')
      val wholeRaw = rawWhole.replace(",", "")
      val fracRaw = match.groupValues[4]
      val wholeValue = wholeRaw.toLongOrNull() ?: return@replace match.value

      val negativePrefix = if (isNegative) "${minusWord(locale)} " else ""
      if (fracRaw.isNotEmpty()) {
        return@replace "$leading$negativePrefix${formatDecimalDigits(wholeValue, fracRaw, locale)}"
      }

      val isStandaloneYear =
        !isNegative &&
          !hasCommas &&
          wholeValue in 1900L..2099L &&
          !isFollowedByUnitWord(input, match.range.last + 1)

      val spoken =
        if (isStandaloneYear) {
          spellYear(wholeValue, locale)
        } else if (shouldUseIndianEnglishNumbering(locale, rawWhole)) {
          spellIndianEnglishCardinal(wholeValue, locale)
        } else {
          val westernLocale = if (locale.language == "en") Locale.US else locale
          spellCardinal(wholeValue, westernLocale)
        }
      "$leading$negativePrefix$spoken"
    }
  }

  private fun shouldUseIndianEnglishNumbering(
    locale: Locale,
    rawWhole: String,
    preferIndian: Boolean = false,
  ): Boolean {
    if (locale.language != "en") return false
    if (indianCommaGroupingRegex.matches(rawWhole)) return true
    if (westernMillionGroupingRegex.matches(rawWhole) && !preferIndian) return false
    return preferIndian || locale.country.equals("IN", ignoreCase = true)
  }

  private fun spellIndianEnglishCardinal(value: Long, locale: Locale): String {
    if (value < 100_000L) return spellCardinal(value, locale)
    val parts = mutableListOf<String>()
    val crores = value / 10_000_000L
    if (crores > 0L) {
      val crorePrefix =
        if (crores >= 100_000L) spellIndianEnglishCardinal(crores, locale)
        else spellCardinal(crores, locale)
      parts.add("$crorePrefix crore")
    }
    val afterCrores = value % 10_000_000L
    val lakhs = afterCrores / 100_000L
    if (lakhs > 0L) {
      parts.add("${spellCardinal(lakhs, locale)} lakh")
    }
    val remainder = afterCrores % 100_000L
    if (remainder > 0L) {
      parts.add(spellCardinal(remainder, locale))
    }
    return parts.joinToString(" ")
  }

  private fun isFollowedByUnitWord(text: String, afterIndex: Int): Boolean {
    if (afterIndex >= text.length) return false
    val nextWord =
      text.substring(afterIndex)
        .trimStart()
        .takeWhile { it.isLetter() }
        .lowercase(Locale.ROOT)
    return nextWord in unitWordsAfterYear
  }

  private fun expandPlainNumberToken(token: String, locale: Locale): String {
    val parts = token.split('.')
    val whole = parts[0].replace(",", "").toLongOrNull() ?: return token
    return if (parts.size == 2 && parts[1].isNotEmpty()) {
      formatDecimalDigits(whole, parts[1], locale)
    } else if (whole in 1900L..2099L && !token.contains(',')) {
      spellYear(whole, locale)
    } else {
      spellCardinal(whole, locale)
    }
  }

  private fun formatDecimalDigits(whole: Long, fracDigits: String, locale: Locale): String {
    val wholeSpoken = spellCardinal(whole, locale)
    val fracSpoken =
      fracDigits.map { ch ->
        spellCardinal(ch.digitToInt().toLong(), locale)
      }.joinToString(" ")
    return "$wholeSpoken ${pointWord(locale)} $fracSpoken"
  }

  private fun spellCardinal(value: Long, locale: Locale): String {
    val formatter = messageFormatFor(locale, "{0,spellout}")
    return synchronized(formatter) { formatter.format(arrayOf(value)) }
  }

  private fun spellOrdinalOrCardinal(value: Long, locale: Locale): String {
    val formatter = messageFormatFor(locale, "{0,spellout,%spellout-ordinal}")
    return try {
      synchronized(formatter) { formatter.format(arrayOf(value)) }
    } catch (_: IllegalArgumentException) {
      spellCardinal(value, locale)
    }
  }

  private fun spellYear(year: Long, locale: Locale): String {
    if (locale.language == "en" && year in 1100L..2099L) {
      return try {
        val formatter = messageFormatFor(locale, "{0,spellout,%spellout-numbering-year}")
        synchronized(formatter) { formatter.format(arrayOf(year)) }
      } catch (_: IllegalArgumentException) {
        spellCardinal(year, locale)
      }
    }
    return spellCardinal(year, locale)
  }

  private fun messageFormatFor(locale: Locale, pattern: String): MessageFormat {
    val key = "${locale.toLanguageTag()}|$pattern"
    return spelloutCache.getOrPut(key) {
      try {
        MessageFormat(pattern, locale)
      } catch (_: IllegalArgumentException) {
        MessageFormat("{0,spellout}", locale)
      }
    }
  }

  private fun currencyUnit(symbol: String, count: Long, locale: Locale): String {
    val singular = count == 1L
    return when (locale.language) {
      "hi" ->
        when (symbol) {
          "₹" -> if (singular) "रुपया" else "रुपये"
          "$" -> "डॉलर"
          "€" -> "यूरो"
          "£" -> "पाउंड"
          "¥" -> "येन"
          else -> ""
        }
      "es" ->
        when (symbol) {
          "₹" -> if (singular) "rupia" else "rupias"
          "$" -> if (singular) "dólar" else "dólares"
          "€" -> if (singular) "euro" else "euros"
          "£" -> if (singular) "libra" else "libras"
          "¥" -> if (singular) "yen" else "yenes"
          else -> ""
        }
      "fr" ->
        when (symbol) {
          "₹" -> if (singular) "roupie" else "roupies"
          "$" -> if (singular) "dollar" else "dollars"
          "€" -> if (singular) "euro" else "euros"
          "£" -> if (singular) "livre" else "livres"
          "¥" -> "yen"
          else -> ""
        }
      "de" ->
        when (symbol) {
          "₹" -> if (singular) "Rupie" else "Rupien"
          "$" -> "Dollar"
          "€" -> "Euro"
          "£" -> "Pfund"
          "¥" -> "Yen"
          else -> ""
        }
      else ->
        when (symbol) {
          "₹" -> if (singular) "rupee" else "rupees"
          "$" -> if (singular) "dollar" else "dollars"
          "€" -> if (singular) "euro" else "euros"
          "£" -> if (singular) "pound" else "pounds"
          "¥" -> "yen"
          else -> ""
        }
    }
  }

  private fun currencyMinorUnit(symbol: String, count: Long, locale: Locale): String {
    val singular = count == 1L
    return when (locale.language) {
      "hi" ->
        when (symbol) {
          "₹" -> if (singular) "पैसा" else "पैसे"
          "$" , "€" -> "सेंट"
          "£" -> "पेंस"
          else -> ""
        }
      "es" ->
        when (symbol) {
          "₹" -> if (singular) "paisa" else "paise"
          "$", "€" -> if (singular) "centavo" else "centavos"
          "£" -> if (singular) "penique" else "peniques"
          else -> ""
        }
      "fr" ->
        when (symbol) {
          "₹" -> if (singular) "paisa" else "paise"
          "$", "€" -> if (singular) "centime" else "centimes"
          "£" -> "pence"
          else -> ""
        }
      "de" ->
        when (symbol) {
          "₹" -> if (singular) "Paisa" else "Paise"
          "$", "€" -> "Cent"
          "£" -> "Pence"
          else -> ""
        }
      else ->
        when (symbol) {
          "₹" -> if (singular) "paisa" else "paise"
          "$", "€" -> if (singular) "cent" else "cents"
          "£" -> if (singular) "penny" else "pence"
          else -> ""
        }
    }
  }

  private fun scaleSuffixWord(suffix: String, locale: Locale): String {
    val upper = suffix.uppercase(Locale.ROOT)
    return when (locale.language) {
      "hi" ->
        when (upper) {
          "K" -> "हज़ार"
          "M" -> "मिलियन"
          "B" -> "बिलियन"
          "T" -> "ट्रिलियन"
          else -> ""
        }
      else ->
        when (upper) {
          "K" -> "thousand"
          "M" -> "million"
          "B" -> "billion"
          "T" -> "trillion"
          else -> ""
        }
    }
  }

  private fun percentWord(locale: Locale): String =
    when (locale.language) {
      "hi" -> "प्रतिशत"
      "es" -> "por ciento"
      "fr" -> "pour cent"
      "de" -> "Prozent"
      else -> "percent"
    }

  private fun pointWord(locale: Locale): String =
    when (locale.language) {
      "hi" -> "दशमलव"
      "es" -> "punto"
      "fr" -> "virgule"
      "de" -> "Komma"
      else -> "point"
    }

  private fun minusWord(locale: Locale): String =
    when (locale.language) {
      "hi" -> "माइनस"
      "es" -> "menos"
      "fr" -> "moins"
      "de" -> "minus"
      else -> "minus"
    }

  private fun andWord(locale: Locale): String =
    when (locale.language) {
      "hi" -> "और"
      "es" -> "y"
      "fr" -> "et"
      "de" -> "und"
      else -> "and"
    }

  private fun toRangeWord(locale: Locale): String =
    when (locale.language) {
      "hi" -> "से"
      "es" -> "a"
      "fr" -> "à"
      "de" -> "bis"
      else -> "to"
    }

  private fun cleanWhitespace(input: String): String {
    return input
      .lines()
      .joinToString("\n") { line ->
        var cleaned = multiHorizontalSpaceRegex.replace(line.trim(), " ")
        cleaned = spaceBeforePunctRegex.replace(cleaned, "$1")
        cleaned
      }
      .replace(multiNewlineRegex, "\n\n")
      .trim()
  }
}
