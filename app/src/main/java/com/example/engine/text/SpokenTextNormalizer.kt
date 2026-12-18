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

  private const val TABLE_SPOKEN_CUE = "There is a data table here. Tap screen to inspect."

  private val spelloutCache = ConcurrentHashMap<String, MessageFormat>()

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

  // Standalone numbers: optional leading negative sign only after start/whitespace/delimiter
  private val numberRegex =
    Regex("""(^|[\s(\[=:,;>])(-)?(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d+))?(?!\d)(?!\.\d)""")

  private val trailingUrlPunctuationRegex = Regex("""[.,;:!?]+$""")
  private val multiHorizontalSpaceRegex = Regex("""[ \t]{2,}""")
  private val spaceBeforePunctRegex = Regex("""\s+([.,;:!?])""")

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
  ): String {
    if (rawText.isBlank()) return ""

    var text = replaceTableBlocks(rawText)
    text = stripUrlsAndCitations(text)
    text = applyCustomPronunciations(text, customPronunciations)
    text = expandAbbreviations(text)
    text = expandCurrencies(text, locale)
    text = expandPercentages(text, locale)
    text = expandIsoDates(text, locale)
    text = expandVersionNumbers(text, locale)
    text = expandOrdinals(text, locale)
    text = expandNumericRanges(text, locale)
    text = wordHyphenDigitRegex.replace(text, "$1 $2")
    text = expandCuedYears(text, locale)
    text = expandNumbers(text, locale)
    return cleanWhitespace(text)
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
    var text = input
    // Longest keys first so multi-word or longer symbols take precedence
    val sortedEntries =
      customPronunciations.entries
        .filter { it.key.isNotBlank() }
        .sortedByDescending { it.key.length }

    for ((term, pronunciation) in sortedEntries) {
      val startBoundary =
        if (term.first().isLetterOrDigit() || term.first() == '_') """(?<!\w)""" else """(?<!\S)"""
      val endBoundary =
        if (term.last().isLetterOrDigit() || term.last() == '_') """(?!\w)""" else """(?!\S)"""
      val pattern = Regex(startBoundary + Regex.escape(term) + endBoundary)
      text = pattern.replace(text) { Regex.escapeReplacement(pronunciation) }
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
