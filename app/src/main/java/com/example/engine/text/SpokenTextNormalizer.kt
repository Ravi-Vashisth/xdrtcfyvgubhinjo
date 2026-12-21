package com.example.engine.text

import android.icu.text.MessageFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

/**
 * Normalizes raw document text (PDF/Web) into speakable prose for offline TTS models
 * (Kokoro/Piper via sherpa-onnx v2.0+ without espeak-ng).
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

  private val markdownLinkRegex = Regex("""\[([^\]]+)\]\((?:https?://|www\.)[^)\s]+\)""")
  private val urlRegex = Regex("""(?i)\b(?:https?://|www\.)[^\s<>()\[\]"']+""")
  private val emptyParensRegex = Regex("""\(\s*\)""")
  private val wordHyphenDigitRegex = Regex("""([A-Za-z])-?(\d)""")
  private val citationRegex = Regex("""\s*\[\s*\d+(?:\s*[-–—,]\s*\d+)*\s*]""")

  private val markdownSeparatorLineRegex = Regex("""^\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)+\|?$""")
  private val multiSpaceGapRegex = Regex("""\s{2,}""")

  private val isoDateRegex = Regex("""\b(1\d{3}|20\d{2})-(0?[1-9]|1[0-2])-(0?[1-9]|[12]\d|3[01])\b""")
  private val numericRangeRegex = Regex("""\b(\d+(?:,\d+)*(?:\.\d+)?)\s*[-–—]\s*(\d+(?:,\d+)*(?:\.\d+)?)\b""")
  private val versionNumberRegex = Regex("""\b(?:v\.?\s*)?(\d+(?:\.\d+){2,})\b""", RegexOption.IGNORE_CASE)
  private val ordinalRegex = Regex("""\b(\d+)(?:st|nd|rd|th)\b""", RegexOption.IGNORE_CASE)

  // Currency: optional negative sign, symbol (₹, $, €, £), number with optional commas & decimals, optional K/M/B/T suffix
  private val currencyRegex =
    Regex("""(?<![A-Za-z0-9.])(-)?([₹$€£])\s*(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?([KMBT])?(?![A-Za-z0-9])""")

  // Percentage: optional negative sign, digits with optional commas/decimals, followed by %
  private val percentRegex =
    Regex("""(?<![A-Za-z0-9.])(-)?(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?\s*%""")

  // Year cue context (e.g., "in 2026", "since 1995", "year 2000")
  private val cuedYearRegex =
    Regex("""(?i)\b(in|since|until|before|after|from|by|year|circa|c\.|copyright|©|born|died)\s+(1\d{3}|20\d{2})\b""")

  // Standalone numbers: optional leading negative sign after start/whitespace/delimiter (including '/')
  private val numberRegex =
    Regex("""(^|[\s(\[=:,;>/])(-)?(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?(?!\d)(?!\.\d)""")

  // Slash (/) rules run before numberRegex so dates, units, fractions, year pairs, and alternatives expand cleanly.
  private val slashDateRegex =
    Regex("""\b(\d{1,2})/(\d{1,2})/(1\d{3}|20\d{2})\b""")
  private val twentyFourSevenRegex = Regex("""(?<!\d)24/7(?!\d)""")
  private val kmPerHourRegex = Regex("""(?i)\bkm/hr?\b""")
  private val mPerSecRegex = Regex("""(?i)\bm/s\b""")
  private val kmPerLiterRegex = Regex("""(?i)\bkm/l\b""")
  private val rupeesPerKgRegex = Regex("""(?i)(?:₹|(?<!\w)rs\.?)\s*/\s*kg\b""")
  private val yearPairSlashRegex = Regex("""\b(1\d{3}|20\d{2})/(\d{2,4})\b""")
  private val fractionSlashRegex = Regex("""(?<!\d)(\d{1,3})/(\d{1,3})(?!\d)""")
  private val andOrRegex = Regex("""(?i)\band/or\b""")
  private val wordPairSlashRegex = Regex("""([A-Za-z]+)/([A-Za-z]+)""")
  private val remainingSlashRegex = Regex("""(\S)/(\S)""")

  // Common spoken symbols
  private val degreeCelsiusRegex = Regex("""°\s*C\b""")
  private val degreeFahrenheitRegex = Regex("""°\s*F\b""")
  private val degreeSymbolRegex = Regex("""°""")
  private val ampersandRegex = Regex("""\s*&\s*""")
  private val multiplySymbolRegex = Regex("""\s*×\s*""")
  private val atSymbolRegex = Regex("""\s*@\s*""")
  private val plusSymbolRegex = Regex("""\s*\+\s*""")
  private val equalsSymbolRegex = Regex("""\s*=\s*""")

  // Spoken punctuation unwrapping (used for Kokoro so attached quotes/brackets never trigger OOV drops)
  private val doubleQuoteBetweenWordsRegex = Regex("""(?<=\w)["\u201C\u201D](?=\w)""")
  private val doubleQuoteRegex = Regex("""["\u201C\u201D]""")
  private val curlySingleQuoteBetweenWordsRegex = Regex("""(?<=\w)\u2019(?=\w)""")
  private val strayCurlySingleQuoteRegex = Regex("""[\u2018\u2019]""")
  // Keep ASCII apostrophes inside contractions/possessives (don't, children's) and decades ('90s).
  private val strayAsciiApostropheRegex = Regex("""(?<![A-Za-z])'(?!\d0s\b)|(?<=[A-Za-z])'(?![A-Za-z])""")
  private val parenOrBracketRegex = Regex("""[()\[\]]""")
  private val leadingCommaLineRegex = Regex("""(?m)^\s*,\s*""")
  private val trailingCommaBeforeEndRegex = Regex("""(?m),\s*$""")

  // Quick guard for sanitizeForKokoro() so already-clean text returns in O(n) with zero allocations.
  private val kokoroDirtyCharRegex =
    Regex("""["'\u201C\u201D\u2018\u2019/()\[\]&+=°×@\d\u2014\u2013\-¹²³⁴⁵⁶⁷⁸⁹⁰*†‡§]""")

  private val footnoteSuperscriptRegex = Regex("""[¹²³⁴⁵⁶⁷⁸⁹⁰]+""")
  private val footnoteSymbolRegex = Regex("""(?<=\S)[*†‡§]+|(?<!\S)[*†‡§]+(?!\S)""")
  private val shortDecadeRegex = Regex("""(?<![A-Za-z0-9])['\u2018\u2019]([0-9]0)s\b""")
  private val emDashRegex = Regex("""[ \t]*\u2014[ \t]*""")
  private val enDashWordRegex = Regex("""[ \t]*\u2013[ \t]*""")
  private val ellipsisEndRegex = Regex("""(?:\.\.\.|\u2026)(?=[ \t]*(?:\n|$))""")
  private val ellipsisMidRegex = Regex("""(?:\.\.\.|\u2026)[ \t]*""")
  private val romanChapterRegex =
    Regex("""\b(Chapter|Part|Act|Book|Ch\.?)\s+([IVXLCDM]+)\b(?!\s+[a-z])""")
  private val timeRegex =
    Regex("""(?i)\b(0?\d|1\d|2[0-3]):([0-5]\d)(?:\s*(a\.?\s*m\.?|p\.?\s*m\.?))?\b""")
  private val decadeRegex = Regex("""\b(1[89]\d0|20\d0)s\b""")
  private val indianUnitCurrencyRegex =
    Regex("""(?<![A-Za-z0-9.])(-)?([₹$€£])\s*(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?\s*(Cr\.?|Crores?|Lakhs?|L)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
  private val standaloneIndianUnitRegex =
    Regex("""(?<![A-Za-z0-9.])(-)?(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?\s*(Cr\.?|Crores?|Lakhs?|L)(?![A-Za-z0-9])""")
  private val saintAbbrevRegex = Regex("""(?<!\w)St\.(?=\s+[A-Z])""")
  private val trailingUrlPunctuationRegex = Regex("""[.,;:!?]+$""")
  private val multiHorizontalSpaceRegex = Regex("""[ \t]{2,}""")
  private val spaceBeforePunctRegex = Regex("""\s+([.,;:!?])""")
  private val duplicateCommaRegex = Regex(""",\s*,+""")
  private val commaBeforePeriodRegex = Regex(""",\s*([.!?])""")

  private val abbreviationRules: List<Pair<Regex, String>> =
    listOf(
      Regex("""(?i)(?<!\w)e\.g\.(?!\w),?""") to "for example",
      Regex("""(?i)(?<!\w)i\.e\.(?!\w),?""") to "that is",
      Regex("""(?i)(?<!\w)et\s+al\.(?!\w)""") to "and others",
      Regex("""(?i)(?<!\w)etc\.(?!\w)""") to "et cetera",
      Regex("""(?i)(?<!\w)vs\.?(?!\w)""") to "versus",
      Regex("""(?<!\w)Dr\.(?!\w)""") to "Doctor",
      Regex("""(?<!\w)Mr\.(?!\w)""") to "Mister",
      Regex("""(?<!\w)Mrs\.(?!\w)""") to "Missus",
      Regex("""(?<!\w)Ms\.(?!\w)""") to "Miss",
      Regex("""(?<!\w)Prof\.(?!\w)""") to "Professor",
      Regex("""(?<!\w)Sr\.(?!\w)""") to "Senior",
      Regex("""(?<!\w)Jr\.(?!\w)""") to "Junior",
      Regex("""(?i)(?<!\w)figs?\.(?!\w)""") to "Figure",
      Regex("""(?i)(?<!\w)eqs?\.(?!\w)""") to "Equation",
      Regex("""(?i)(?<!\w)vol\.(?!\w)""") to "Volume",
      Regex("""(?i)(?<!\w)approx\.(?!\w)""") to "approximately",
      Regex("""(?i)(?<!\w)dept\.(?!\w)""") to "Department",
      Regex("""(?i)(?<!\w)ch\.(?=\s*(?:\d|[ivxlcdm]+\b))""") to "Chapter",
      Regex("""(?i)(?<!\w)no\.(?=\s*\d)""") to "Number",
      Regex("""(?i)(?<!\w)pp\.(?=\s*\d)""") to "pages",
      Regex("""(?i)(?<!\w)p\.(?=\s*\d)""") to "page",
    )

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
  ): String {
    if (rawText.isBlank()) return ""

    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(rawText)
    val effectiveLocale = if (hasDevanagari) hindiIndiaLocale else locale

    var text = if (hasDevanagari) convertDevanagariDigitsToAscii(rawText) else rawText
    text = replaceTableBlocks(text)
    text = dehyphenateAndStripClutter(text)
    text = unwrapSoftNewlines(text)
    text = stripUrlsAndCitations(text)
    text = applyCustomPronunciations(text, customPronunciations)
    text = applyPronunciationRules(text, customRules)
    text = expandRomanChapters(text, effectiveLocale)
    text = expandAbbreviations(text)
    text = saintAbbrevRegex.replace(text, "Saint")
    text = expandIndianShorthand(text, effectiveLocale)
    text = expandCurrencies(text, effectiveLocale)
    text = expandPercentages(text, effectiveLocale)
    text = expandTimes(text, effectiveLocale)
    text = expandDecades(text, effectiveLocale)
    text = expandShortDecades(text, effectiveLocale)
    text = expandIsoDates(text, effectiveLocale)
    text = expandSlashes(text, effectiveLocale)
    text = expandSymbols(text, effectiveLocale)
    text = stripFootnoteMarkers(text)
    text = expandVersionNumbers(text, effectiveLocale)
    text = expandOrdinals(text, effectiveLocale)
    text = expandNumericRanges(text, effectiveLocale)
    text = wordHyphenDigitRegex.replace(text, "$1 $2")
    text = expandCuedYears(text, effectiveLocale)
    text = expandNumbers(text, effectiveLocale)
    text = unwrapSpokenPunctuation(text)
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
    if (!kokoroDirtyCharRegex.containsMatchIn(rawText)) return rawText.trim()
    var text = stripFootnoteMarkers(rawText)
    text = expandDecades(text, locale)
    text = expandShortDecades(text, locale)
    text = expandSlashes(text, locale)
    text = expandSymbols(text, locale)
    text = expandNumbers(text, locale)
    text = unwrapSpokenPunctuation(text)
    text = normalizeDialoguePauses(text)
    return cleanWhitespace(text)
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
    text = stripUrlsAndCitations(text)
    text = applyPronunciationRules(text, customRules)
    text = normalizeDialoguePauses(text)
    return cleanWhitespace(text)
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
    val text = TextCleanupHelper.hyphenBreakRegex.replace(input, "$1$2")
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
    var text =
      slashDateRegex.replace(input) { match ->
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
        val dayText = spellOrdinalOrCardinal(day.toLong(), locale)
        val yearText = spellYear(year, locale)
        "$monthName $dayText, $yearText"
      }

    text = twentyFourSevenRegex.replace(text, if (isHindi) "चौबीस सात" else "twenty-four seven")
    text = kmPerHourRegex.replace(text, if (isHindi) "किलोमीटर प्रति घंटा" else "kilometers per hour")
    text = mPerSecRegex.replace(text, if (isHindi) "मीटर प्रति सेकंड" else "meters per second")
    text = kmPerLiterRegex.replace(text, if (isHindi) "किलोमीटर प्रति लीटर" else "kilometers per liter")
    text = rupeesPerKgRegex.replace(text, if (isHindi) "रुपये प्रति किलोग्राम" else "rupees per kg")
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

  private fun expandSymbols(input: String, locale: Locale): String {
    val isHindi = locale.language == "hi"
    var text = input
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
    if (text.contains('@')) {
      text = atSymbolRegex.replace(text, if (isHindi) " एट " else " at ")
    }
    if (text.contains('+')) {
      text = plusSymbolRegex.replace(text, if (isHindi) " प्लस " else " plus ")
    }
    if (text.contains('=')) {
      text = equalsSymbolRegex.replace(text, if (isHindi) " बराबर " else " equals ")
    }
    return text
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
        val unitToken = match.groupValues[4].lowercase(Locale.ROOT).trimEnd('.')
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

  private fun indianScaleWord(unitToken: String, locale: Locale): String {
    val isCrore = unitToken.startsWith("cr")
    return if (locale.language == "hi") {
      if (isCrore) "करोड़" else "लाख"
    } else {
      if (isCrore) "crore" else "lakh"
    }
  }

  private fun expandRomanChapters(input: String, locale: Locale): String {
    return romanChapterRegex.replace(input) { match ->
      val labelRaw = match.groupValues[1]
      val label = if (labelRaw.equals("Ch.", true) || labelRaw.equals("Ch", true)) "Chapter" else labelRaw
      val roman = match.groupValues[2]
      val number = parseRomanNumeral(roman) ?: return@replace match.value
      "$label ${spellCardinal(number.toLong(), locale)}"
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

  private fun expandTimes(input: String, locale: Locale): String {
    return timeRegex.replace(input) { match ->
      val hour = match.groupValues[1].toLongOrNull() ?: return@replace match.value
      val minuteRaw = match.groupValues[2]
      val minute = minuteRaw.toLongOrNull() ?: return@replace match.value
      val meridiemRaw = match.groupValues[3]
      val hasMeridiem = meridiemRaw.isNotBlank()
      if (!hasMeridiem && hour !in 0..23) return@replace match.value

      val hourSpoken = spellCardinal(hour, locale)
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

  private fun stripUrlsAndCitations(input: String): String {
    var text = markdownLinkRegex.replace(input) { match -> match.groupValues[1] }
    text =
      urlRegex.replace(text) { match ->
        val value = match.value
        val trailing = trailingUrlPunctuationRegex.find(value)?.value.orEmpty()
        if (trailing == "." || trailing == "?" || trailing == "!") trailing else ""
      }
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
   * Literal rules are sorted longest-first with word boundaries; invalid user regexes are ignored.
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
        if (term.first().isLetterOrDigit() || term.first() == '_') """(?<!\w)""" else """(?<!\S)"""
      val endBoundary =
        if (term.last().isLetterOrDigit() || term.last() == '_') """(?!\w)""" else """(?!\S)"""
      val pattern = Regex(startBoundary + Regex.escape(term) + endBoundary)
      text = pattern.replace(text) { Regex.escapeReplacement(rule.replacement) }
    }

    for (rule in rules) {
      if (!rule.isRegex || rule.pattern.isBlank()) continue
      text =
        runCatching {
          Regex(rule.pattern).replace(text, rule.replacement)
        }.getOrDefault(text)
    }

    return text
  }

  private fun expandAbbreviations(input: String): String {
    var text = input
    for ((regex, replacement) in abbreviationRules) {
      text = regex.replace(text, replacement)
    }
    return text
  }

  private fun expandCurrencies(input: String, locale: Locale): String {
    return currencyRegex.replace(input) { match ->
      val isNegative = match.groupValues[1].isNotEmpty()
      val symbol = match.groupValues[2]
      val wholeRaw = match.groupValues[3].replace(",", "")
      val fracRaw = match.groupValues[4]
      val scaleSuffix = match.groupValues[5]

      val wholeValue = wholeRaw.toLongOrNull() ?: return@replace match.value
      val negativePrefix = if (isNegative) "${minusWord(locale)} " else ""

      if (scaleSuffix.isNotEmpty()) {
        val scaleWord = scaleSuffixWord(scaleSuffix, locale)
        val numericText =
          if (fracRaw.isNotEmpty()) {
            formatDecimalDigits(wholeValue, fracRaw, locale)
          } else {
            spellCardinal(wholeValue, locale)
          }
        val unitPlural = currencyUnit(symbol, count = 2, locale = locale)
        return@replace "$negativePrefix$numericText $scaleWord $unitPlural"
      }

      val majorUnit = currencyUnit(symbol, wholeValue, locale)
      val majorText = "${spellCardinal(wholeValue, locale)} $majorUnit"

      if (fracRaw.isEmpty()) {
        return@replace "$negativePrefix$majorText"
      }

      val minorValue = normalizeMinorCurrencyDigits(fracRaw)
      if (minorValue == 0L) {
        return@replace "$negativePrefix$majorText"
      }

      val minorUnit = currencyMinorUnit(symbol, minorValue, locale)
      val minorText = "${spellCardinal(minorValue, locale)} $minorUnit"
      val conjunction = andWord(locale)
      "$negativePrefix$majorText $conjunction $minorText"
    }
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

  private fun expandNumericRanges(input: String, locale: Locale): String {
    return numericRangeRegex.replace(input) { match ->
      val left = expandPlainNumberToken(match.groupValues[1], locale)
      val right = expandPlainNumberToken(match.groupValues[2], locale)
      "$left ${toRangeWord(locale)} $right"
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
        } else {
          spellCardinal(wholeValue, locale)
        }
      "$leading$negativePrefix$spoken"
    }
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
          else -> ""
        }
      "es" ->
        when (symbol) {
          "₹" -> if (singular) "rupia" else "rupias"
          "$" -> if (singular) "dólar" else "dólares"
          "€" -> if (singular) "euro" else "euros"
          "£" -> if (singular) "libra" else "libras"
          else -> ""
        }
      "fr" ->
        when (symbol) {
          "₹" -> if (singular) "roupie" else "roupies"
          "$" -> if (singular) "dollar" else "dollars"
          "€" -> if (singular) "euro" else "euros"
          "£" -> if (singular) "livre" else "livres"
          else -> ""
        }
      "de" ->
        when (symbol) {
          "₹" -> if (singular) "Rupie" else "Rupien"
          "$" -> "Dollar"
          "€" -> "Euro"
          "£" -> "Pfund"
          else -> ""
        }
      else ->
        when (symbol) {
          "₹" -> if (singular) "rupee" else "rupees"
          "$" -> if (singular) "dollar" else "dollars"
          "€" -> if (singular) "euro" else "euros"
          "£" -> if (singular) "pound" else "pounds"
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
    return when (locale.language) {
      "hi" ->
        when (suffix) {
          "K" -> "हज़ार"
          "M" -> "मिलियन"
          "B" -> "बिलियन"
          "T" -> "ट्रिलियन"
          else -> ""
        }
      else ->
        when (suffix) {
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
      .replace(Regex("""\n{3,}"""), "\n\n")
      .trim()
  }
}
