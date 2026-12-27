package com.example.engine.text

import com.example.engine.speech.AcronymsBook
import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.speech.contract.IpaLookupLayer
import com.example.engine.speech.contract.IpaOverrideResolver
import com.example.engine.speech.contract.IpaOverrideSource
import com.example.engine.speech.contract.IpaSpan
import com.example.engine.speech.kokoro.KokoroIpaMapper
import java.io.File
import java.util.Locale

/**
 * Pure-Kotlin English lexicon checker and rule-based OOV IPA fallback for Kokoro-82M
 * (zero GPL dependencies, pure Kotlin stdlib).
 *
 * [toIpa] converts all English words to Kokoro IPA using `lexicon-us-en.txt` + rule fallback.
 * [resolve] preserves [Resolution.NativeText] when every word hits the lexicon and returns
 * [Resolution.PhonemeFallback] when 1+ tokens remain unknown.
 *
 * Fallback path: when 1+ tokens remain unknown (e.g., proper nouns like `Vashisth` or `Bengaluru`),
 * uses lexicon IPA for known words and rule-based English/Indian-Romanized IPA for unknown words,
 * filtered strictly against `tokens.txt` codepoints and chunked `<= 299` codepoints per call.
 */
object EnglishOovG2p {

  const val MAX_PHONEME_CODEPOINTS = 299

  sealed class Resolution {
    data class NativeText(val text: String) : Resolution()

    data class PhonemeFallback(
      val ipa: String,
      val chunks: List<IntArray>,
    ) : Resolution()
  }

  private val punctuationPassThrough = setOf('.', ',', '!', '?', ';', ':', '-', '—', '–', '(', ')')
  private val whitespaceRegex = Regex("""\s+""")
  private val wordTokenRegex = Regex("""[A-Za-z0-9]+(?:['\u2019\-][A-Za-z0-9]+)*""")
  private val alphaDigitBoundaryRegex = Regex("""(?<=[A-Za-z])(?=\d)|(?<=\d)(?=[A-Za-z])""")
  private val uppercaseShortAcronymRegex = Regex("""^[A-Z]{2,5}$""")
  private val pluralOrPossessiveAcronymRegex = Regex("""^([A-Z]{2,5})('s|s)$""")
  private val uppercaseConsonantAcronymRegex = Regex("""^[B-DF-HJ-NP-TV-XZ]{6,12}$""")

  private val alwaysAcronymInMixedCase = setOf("US", "WHO", "IT", "AM", "PM")
  private val stateOrCommaAcronymInMixedCase = setOf("IN", "ON", "OR", "NO")

  private val knownAcronymIpa: Map<String, String> =
    mapOf(
      "unesco" to "juːnɛskoʊ",
      "unicef" to "juːnɪsɛf",
      "covid" to "koʊvɪd",
      "aadhaar" to "ɑːdɑːr",
      "isro" to "ɪsroʊ",
      "asean" to "ɑːsiɑːn",
      "opec" to "oʊpɛk",
      "nato" to "neɪtoʊ",
      "nasa" to "næsə",
      "brics" to "brɪks",
      "saarc" to "sɑːrk",
      "sebi" to "sɛbi",
      "niti" to "niːti",
      "swot" to "swɒt",
      "fema" to "fiːmə",
      "laser" to "leɪzər",
      "radar" to "reɪdɑːr",
      "scuba" to "skuːbə",
    )

  private val digitWords: Map<Char, String> =
    mapOf(
      '0' to "zero",
      '1' to "one",
      '2' to "two",
      '3' to "three",
      '4' to "four",
      '5' to "five",
      '6' to "six",
      '7' to "seven",
      '8' to "eight",
      '9' to "nine",
    )

  private val digitFallbackIpa: Map<Char, String> =
    mapOf(
      '0' to "zɪroʊ",
      '1' to "wʌn",
      '2' to "tuː",
      '3' to "θriː",
      '4' to "fɔːr",
      '5' to "faɪv",
      '6' to "sɪks",
      '7' to "sɛvən",
      '8' to "eɪt",
      '9' to "naɪn",
    )

  private val letterNamesIpa: Map<Char, String> =
    mapOf(
      'a' to "eɪ",
      'b' to "biː",
      'c' to "siː",
      'd' to "diː",
      'e' to "iː",
      'f' to "ɛf",
      'g' to "dʒiː",
      'h' to "eɪtʃ",
      'i' to "aɪ",
      'j' to "dʒeɪ",
      'k' to "keɪ",
      'l' to "ɛl",
      'm' to "ɛm",
      'n' to "ɛn",
      'o' to "oʊ",
      'p' to "piː",
      'q' to "kjuː",
      'r' to "ɑːr",
      's' to "ɛs",
      't' to "tiː",
      'u' to "juː",
      'v' to "viː",
      'w' to "dʌbəljuː",
      'x' to "ɛks",
      'y' to "waɪ",
      'z' to "ziː",
    )

  private val exactBritishToUs: Map<String, String> =
    mapOf(
      "centre" to "center",
      "centres" to "centers",
      "metre" to "meter",
      "metres" to "meters",
      "litre" to "liter",
      "litres" to "liters",
      "theatre" to "theater",
      "theatres" to "theaters",
      "fibre" to "fiber",
      "programme" to "program",
      "programmes" to "programs",
      "catalogue" to "catalog",
      "dialogue" to "dialog",
      "analyse" to "analyze",
      "analysed" to "analyzed",
      "organise" to "organize",
      "organised" to "organized",
      "realise" to "realize",
      "realised" to "realized",
      "recognise" to "recognize",
      "recognised" to "recognized",
      "apologise" to "apologize",
      "grey" to "gray",
      "tyre" to "tire",
      "travelling" to "traveling",
      "travelled" to "traveled",
      "cancelled" to "canceled",
      "cancelling" to "canceling",
      "defence" to "defense",
      "offence" to "offense",
      "licence" to "license",
      "practise" to "practice",
      "jewellery" to "jewelry",
      "plough" to "plow",
      "cheque" to "check",
    )

  private val ipaFallbacks: Map<Int, String> =
    mapOf(
      'ɡ'.code to "g",
      'ː'.code to "",
      'ʰ'.code to "h",
      'ɒ'.code to "ɔ",
      'ɔ'.code to "o",
      'ɑ'.code to "a",
      'æ'.code to "a",
      'ɛ'.code to "e",
      'ɪ'.code to "i",
      'ʊ'.code to "u",
      'ʌ'.code to "ə",
      'ɜ'.code to "ə",
      'ə'.code to "a",
      'ʃ'.code to "s",
      'ʒ'.code to "z",
      'θ'.code to "t",
      'ð'.code to "d",
      'ŋ'.code to "n",
      '\u032A'.code to "",
    )

  /**
   * Streams `lexicon-us-en.txt` from disk into a compact lowercase-word -> IPA map.
   * Supports both space-separated (`hello h ə l ˈ o ʊ`) and compact tab-separated (`hello\thəlˈoʊ`) formats.
   */
  fun loadLexicon(
    lexiconFile: File,
    supportedCodepoints: Set<Int>? = null,
  ): Map<String, String> {
    if (!lexiconFile.isFile || !lexiconFile.canRead()) return emptyMap()
    val map = HashMap<String, String>(65_536)
    runCatching {
      lexiconFile.forEachLine(Charsets.UTF_8) { rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachLine

        val tabIdx = line.indexOf('\t')
        val word: String
        val rawIpa: String
        if (tabIdx > 0) {
          word = line.substring(0, tabIdx).trim().lowercase(Locale.ROOT)
          rawIpa = line.substring(tabIdx + 1)
        } else {
          val firstSpace = line.indexOfFirst { it.isWhitespace() }
          if (firstSpace <= 0) return@forEachLine
          word = line.substring(0, firstSpace).lowercase(Locale.ROOT)
          rawIpa = line.substring(firstSpace + 1)
        }
        if (word.isEmpty()) return@forEachLine
        val compactIpa = compactAndFilterIpa(rawIpa, supportedCodepoints)
        if (compactIpa.isNotEmpty()) {
          map.putIfAbsent(word, compactIpa)
        }
      }
    }
    return map
  }

  private data class ResolveAccum(
    val rewritten: String,
    val ipa: String,
    val hasOov: Boolean,
  )

  private fun resolveInternal(
    text: String,
    lexicon: Map<String, String>,
  ): ResolveAccum {
    var hasOov = false
    val rewrittenBuilder = StringBuilder(text.length + 16)
    val ipaBuilder = StringBuilder(text.length * 2)
    var cursor = 0

    val matches = wordTokenRegex.findAll(text).toList()
    val isAllCapsContext = isAllCapsText(matches)

    for ((idx, match) in matches.withIndex()) {
      val gap = if (match.range.first > cursor) text.substring(cursor, match.range.first) else ""
      if (gap.isNotEmpty()) {
        rewrittenBuilder.append(gap)
        appendPunctuationGap(gap, ipaBuilder)
      }

      val token = match.value
      val precededByCommaOrColon = gap.trimEnd().endsWith(',') || gap.trimEnd().endsWith(':')
      val resolved =
        resolveToken(
          token = token,
          lexicon = lexicon,
          isAllCapsContext = isAllCapsContext,
          precededByCommaOrColon = precededByCommaOrColon && idx > 0,
        )
      rewrittenBuilder.append(resolved.nativeText)
      if (!resolved.allNative) {
        hasOov = true
      }
      if (ipaBuilder.isNotEmpty() && ipaBuilder.last() != ' ' && resolved.ipa.isNotEmpty() && ipaBuilder.last() !in setOf('(', '—', '–', '-')) {
        // Only insert a space when preceded by a letter/digit/closing punct (preserve existing gaps).
        if (match.range.first == cursor && cursor > 0 && text[cursor - 1].isLetterOrDigit()) {
          ipaBuilder.append(' ')
        }
      }
      ipaBuilder.append(resolved.ipa)

      cursor = match.range.last + 1
    }

    if (cursor < text.length) {
      val tail = text.substring(cursor)
      rewrittenBuilder.append(tail)
      appendPunctuationGap(tail, ipaBuilder)
    }

    return ResolveAccum(
      rewritten = rewrittenBuilder.toString(),
      ipa = ipaBuilder.toString(),
      hasOov = hasOov,
    )
  }

  /**
   * Converts English [text] directly to Kokoro-compatible IPA using [lexicon] for known words
   * and rule-based fallback for OOV words, filtered against [supportedCodepoints].
   */
  fun toIpa(
    text: String,
    lexicon: Map<String, String>,
    supportedCodepoints: Set<Int>? = null,
  ): String {
    if (text.isBlank()) return ""
    val acc = resolveInternal(text, lexicon)
    return compactSpaceAndFilterIpa(acc.ipa, supportedCodepoints)
  }

  /**
   * Resolves [text] against [lexicon]:
   * - If every word is resolved natively (or via safe text rewrites), returns [Resolution.NativeText].
   * - If any word remains OOV (e.g., proper noun or possessive not literally listed), returns [Resolution.PhonemeFallback].
   */
  fun resolve(
    text: String,
    lexicon: Map<String, String>,
    supportedCodepoints: Set<Int>? = null,
  ): Resolution {
    if (text.isBlank() || lexicon.isEmpty()) {
      return Resolution.NativeText(text)
    }

    val acc = resolveInternal(text, lexicon)
    if (!acc.hasOov) {
      return Resolution.NativeText(acc.rewritten)
    }

    val cleanedIpa =
      compactSpaceAndFilterIpa(acc.ipa, supportedCodepoints)
    val chunks = chunkCodepoints(cleanedIpa, MAX_PHONEME_CODEPOINTS)
    return if (chunks.isEmpty()) {
      Resolution.NativeText(acc.rewritten)
    } else {
      Resolution.PhonemeFallback(ipa = cleanedIpa, chunks = chunks)
    }
  }

  private val slashIpaReplacementRegex = Regex("""^/([^/]+)/$""")

  /**
   * Returns true if [rule] specifies a slash-delimited Standard-IPA replacement (e.g. `"/ˈjuːzər/"`)
   * meant to flow into `IpaOverrideResolver`'s `USER_CUSTOM` tier rather than raw text replacement.
   */
  internal fun isSlashIpaRule(rule: SpokenTextNormalizer.PronunciationRule): Boolean =
    !rule.isRegex && rule.pattern.isNotBlank() && slashIpaReplacementRegex.matches(rule.replacement.trim())

  /**
   * Builds a `USER_CUSTOM` [IpaLookupLayer] from slash-delimited IPA user rules (`"/.../"`).
   * Plain text-replacement rules continue to run earlier in `SpokenTextNormalizer.applyPronunciationRules()`.
   */
  internal fun buildUserCustomIpaLayer(
    rules: List<SpokenTextNormalizer.PronunciationRule>,
  ): IpaLookupLayer {
    val ipaRules =
      rules.mapNotNull { rule ->
        val match = if (!rule.isRegex && rule.pattern.isNotBlank()) {
          slashIpaReplacementRegex.matchEntire(rule.replacement.trim())
        } else {
          null
        }
        val ipa = match?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        rule.pattern.trim() to ipa
      }
    if (ipaRules.isEmpty()) return IpaOverrideResolver.EmptyLayer
    val compiled =
      ipaRules
        .sortedByDescending { it.first.length }
        .map { (term, ipa) ->
          val pattern = Regex("""(?<![\p{L}\p{M}\p{N}_])""" + Regex.escape(term) + """(?![\p{L}\p{M}\p{N}_])""", RegexOption.IGNORE_CASE)
          pattern to ipa
        }
    return IpaLookupLayer { text, _ ->
      val spans = ArrayList<IpaSpan>()
      for ((regex, ipa) in compiled) {
        for (m in regex.findAll(text)) {
          spans.add(IpaSpan(m.range.first, m.range.last + 1, ipa))
        }
      }
      spans
    }
  }

  /**
   * Resolves English [text] once directly into Kokoro-ready IPA using the full Phase 2B chain:
   * `User Custom Rules` > `Active Domain Pack` > `Heteronyms (context)` > `Names Book` >
   * `Acronyms (acronyms_caps.json)` > `.fdict` (`en-GB` delta for UK/`b*` voices, else `en-US` core) >
   * legacy `lexicon-us-en.txt` / contractions / compounds > rule-based `wordToIpa()`.
   *
   * Each Standard-IPA span is converted once through [KokoroIpaMapper.standardIpaToKokoroEn] and
   * [KokoroIpaMapper.sanitizeIpa] against [supportedCodepoints] so no characters drop and nothing
   * is double-phonemized. Whitespace, punctuation, and sentence pauses are preserved verbatim.
   */
  internal fun toKokoroIpaWithBooks(
    text: String,
    language: String,
    books: LoadedSpeechBooks,
    legacyLexicon: Map<String, String> = emptyMap(),
    supportedCodepoints: Set<Int>? = null,
    userCustomLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
    domainPackLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
  ): String {
    if (text.isBlank()) return ""
    val resolver =
      books.buildIpaOverrideResolver(
        userCustomLayer = userCustomLayer,
        domainPackLayer = domainPackLayer,
      )
    val resolvedSpans = resolver.resolve(text, language)
    val matches = wordTokenRegex.findAll(text).toList()
    if (matches.isEmpty()) return ""
    val isAllCapsContext = isAllCapsText(matches)
    val ipaBuilder = StringBuilder(text.length * 2)
    var cursor = 0

    fun adaptStandardIpa(stdIpa: String): String {
      val mapped = KokoroIpaMapper.standardIpaToKokoroEn(stdIpa, supportedCodepoints)
      return KokoroIpaMapper.sanitizeIpa(mapped, supportedCodepoints)
    }

    for ((idx, match) in matches.withIndex()) {
      val gap = if (match.range.first > cursor) text.substring(cursor, match.range.first) else ""
      if (gap.isNotEmpty()) {
        appendPunctuationGap(gap, ipaBuilder)
      }

      val token = match.value
      val start = match.range.first
      val end = match.range.last + 1
      val precededByCommaOrColon = idx > 0 && (gap.trimEnd().endsWith(',') || gap.trimEnd().endsWith(':'))

      // 1. High-priority override spans: USER_CUSTOM > DOMAIN_PACK > NAMES_HETERONYMS
      val highOverride =
        resolvedSpans.firstOrNull { r ->
          r.source != IpaOverrideSource.CORE_LEXICON &&
            r.source != IpaOverrideSource.OOV_G2P &&
            r.span.start <= start &&
            r.span.end >= end
        }
      val resolvedIpa: String =
        if (highOverride != null) {
          adaptStandardIpa(highOverride.span.standardIpa)
        } else {
          // 2. Acronyms policy (acronyms_caps.json) checked BEFORE .fdict so "US" spells while "us" hits .fdict
          val acronymIpa =
            resolveBookAcronymIpa(
              token = token,
              acronyms = books.acronyms,
              books = books,
              language = language,
              isAllCapsContext = isAllCapsContext,
              precededByCommaOrColon = precededByCommaOrColon,
            )
          if (acronymIpa != null) {
            adaptStandardIpa(acronymIpa)
          } else {
            // 3. Exact-match CORE_LEXICON (.fdict with en-GB delta when language is en-GB)
            val coreExact =
              resolvedSpans.firstOrNull { r ->
                r.source == IpaOverrideSource.CORE_LEXICON &&
                  r.span.start == start &&
                  r.span.end == end
              }
            if (coreExact != null) {
              adaptStandardIpa(coreExact.span.standardIpa)
            } else {
              // 4. Contractions / possessives / compounds / legacy lexicon / British->US / rule-based OOV G2P
              val normalizedToken = if ('\u2019' in token) token.replace('\u2019', '\'') else token
              val fallback =
                resolveToken(
                  token = normalizedToken,
                  lexicon = legacyLexicon,
                  isAllCapsContext = isAllCapsContext,
                  precededByCommaOrColon = precededByCommaOrColon,
                )
              adaptStandardIpa(fallback.ipa)
            }
          }
        }

      if (ipaBuilder.isNotEmpty() && ipaBuilder.last() != ' ' && resolvedIpa.isNotEmpty() && ipaBuilder.last() !in setOf('(', '—', '–', '-')) {
        if (start == cursor && cursor > 0 && text[cursor - 1].isLetterOrDigit()) {
          ipaBuilder.append(' ')
        }
      }
      ipaBuilder.append(resolvedIpa)
      cursor = end
    }

    if (cursor < text.length) {
      appendPunctuationGap(text.substring(cursor), ipaBuilder)
    }

    return ipaBuilder
      .toString()
      .trim()
      .replace(Regex("""\s+([.,!?;:])"""), "$1")
      .replace(whitespaceRegex, " ")
  }

  private fun resolveBookAcronymIpa(
    token: String,
    acronyms: AcronymsBook,
    books: LoadedSpeechBooks,
    language: String,
    isAllCapsContext: Boolean,
    precededByCommaOrColon: Boolean,
  ): String? {
    val normalizedToken = if ('\u2019' in token) token.replace('\u2019', '\'') else token
    val kind =
      acronyms.classify(
        token = normalizedToken,
        isAllCapsHeading = isAllCapsContext,
        precededByCommaOrColon = precededByCommaOrColon,
      )
    if (kind == AcronymsBook.AcronymKind.NONE || kind == AcronymsBook.AcronymKind.AMBIGUOUS) {
      return null
    }
    val pluralMatch = pluralOrPossessiveAcronymRegex.matchEntire(normalizedToken)
    val base = pluralMatch?.groupValues?.get(1) ?: normalizedToken
    val suffix = pluralMatch?.groupValues?.get(2).orEmpty()

    if (kind == AcronymsBook.AcronymKind.SPEAK_AS_WORD) {
      val wordIpa = acronyms.wordIpa(base) ?: return null
      return if (suffix.isEmpty()) wordIpa else wordIpa + possessiveSuffixIpa(wordIpa)
    }

    // SPELL_LETTERS
    val letterIpas =
      base.map { ch ->
        val lower = ch.lowercaseChar()
        books.lexicon.lookupIpa(lower.toString(), language) ?: letterNamesIpa[lower] ?: lower.toString()
      }
    return if (suffix.isEmpty()) {
      letterIpas.joinToString(" ")
    } else {
      val sibilantSuffix =
        when (base.last()) {
          'S', 'X', 'H' -> "ɪz"
          'F' -> "s"
          else -> "z"
        }
      val prefix = if (letterIpas.size > 1) letterIpas.dropLast(1).joinToString(" ") + " " else ""
      prefix + letterIpas.last() + sibilantSuffix
    }
  }

  private data class TokenResolution(
    val nativeText: String,
    val ipa: String,
    val allNative: Boolean,
  )

  private fun isAllCapsText(matches: List<MatchResult>): Boolean {
    var alphaTokens = 0
    var allCapsTokens = 0
    for (match in matches) {
      val token = match.value
      var hasLetter = false
      var hasLower = false
      for (ch in token) {
        if (ch.isLetter()) {
          hasLetter = true
          if (ch.isLowerCase()) {
            hasLower = true
            break
          }
        }
      }
      if (hasLetter) {
        alphaTokens++
        if (!hasLower) allCapsTokens++
      }
    }
    return alphaTokens >= 2 && allCapsTokens * 4 >= alphaTokens * 3
  }

  private fun resolveSpelledAcronym(
    baseUpper: String,
    suffix: String,
    lexicon: Map<String, String>,
  ): TokenResolution {
    val letters = baseUpper.map { it.lowercaseChar() }
    val spacedNative = baseUpper.toCharArray().joinToString(" ") + suffix
    var allLettersInLexicon = suffix.isEmpty()
    val letterIpas =
      letters.map { ch ->
        val lex = lexicon[ch.toString()]
        if (lex != null) {
          lex
        } else {
          allLettersInLexicon = false
          letterNamesIpa[ch] ?: ch.toString()
        }
      }
    val ipaJoined =
      if (suffix.isEmpty()) {
        letterIpas.joinToString(" ")
      } else {
        val lastChar = baseUpper.last()
        val sibilantSuffix =
          when (lastChar) {
            'S', 'X', 'H' -> "ɪz"
            'F' -> "s"
            else -> "z"
          }
        val prefix = if (letterIpas.size > 1) letterIpas.dropLast(1).joinToString(" ") + " " else ""
        prefix + letterIpas.last() + sibilantSuffix
      }
    return TokenResolution(
      nativeText = spacedNative,
      ipa = ipaJoined,
      allNative = allLettersInLexicon,
    )
  }

  private fun resolveToken(
    token: String,
    lexicon: Map<String, String>,
    isAllCapsContext: Boolean = false,
    precededByCommaOrColon: Boolean = false,
  ): TokenResolution {
    if (token.all { it.isDigit() }) {
      return resolveDigitRun(token, lexicon)
    }

    val normalizedToken = if ('\u2019' in token) token.replace('\u2019', '\'') else token
    val lower = normalizedToken.lowercase(Locale.ROOT)

    // 0. Context-safe ambiguous ALL-CAPS acronyms (avoid breaking ALL-CAPS headings like "IN THE BEGINNING")
    if (!isAllCapsContext) {
      if (normalizedToken in alwaysAcronymInMixedCase ||
        (precededByCommaOrColon && normalizedToken in stateOrCommaAcronymInMixedCase)
      ) {
        return resolveSpelledAcronym(normalizedToken, suffix = "", lexicon = lexicon)
      }
    }

    // 0b. Verified acronym words (UNESCO, UNICEF, COVID, AADHAAR, ISRO, etc.)
    if (normalizedToken.length >= 4 && normalizedToken.all { it.isUpperCase() }) {
      knownAcronymIpa[lower]?.let { acronymIpa ->
        val lexHit = lexicon[lower]
        return if (lexHit != null) {
          TokenResolution(normalizedToken, lexHit, allNative = true)
        } else {
          TokenResolution(normalizedToken, acronymIpa, allNative = false)
        }
      }
    }

    // 0c. Plural or possessive uppercase acronyms (NRIs, PDFs, ATMs, UPI's, RBI's, CEO's)
    pluralOrPossessiveAcronymRegex.matchEntire(normalizedToken)?.let { pluralMatch ->
      val base = pluralMatch.groupValues[1]
      val suffix = pluralMatch.groupValues[2]
      return resolveSpelledAcronym(base, suffix = suffix, lexicon = lexicon)
    }

    // 1. Direct lexicon hit
    lexicon[lower]?.let { return TokenResolution(normalizedToken, it, allNative = true) }

    // 2. British -> US spelling rewrite
    britishToUs(lower, lexicon)?.let { (usWord, usIpa) ->
      return TokenResolution(usWord, usIpa, allNative = true)
    }

    // 2b. Known acronym word fallback for mixed-case/lowercase occurrences missing from lexicon
    knownAcronymIpa[lower]?.let { acronymIpa ->
      return TokenResolution(normalizedToken, acronymIpa, allNative = false)
    }

    // 3. Uppercase acronym (2..5 letters, or >5 strictly vowel-less consonants) -> spaced letters
    if (uppercaseShortAcronymRegex.matches(normalizedToken) || uppercaseConsonantAcronymRegex.matches(normalizedToken)) {
      return resolveSpelledAcronym(normalizedToken, suffix = "", lexicon = lexicon)
    }

    // 4. Hyphenated compound (e.g., well-known -> well known, ChatGPT-5 -> ChatGPT five)
    if (normalizedToken.contains('-')) {
      val parts = normalizedToken.split('-').filter { it.isNotEmpty() }
      if (parts.size > 1) {
        val partResolutions = parts.map { resolveToken(it, lexicon) }
        return TokenResolution(
          nativeText = partResolutions.joinToString(" ") { it.nativeText },
          ipa = partResolutions.joinToString(" ") { it.ipa },
          allNative = partResolutions.all { it.allNative },
        )
      }
    }

    // 4b. Unhyphenated alphanumeric compound (e.g., ChatGPT5, B2B, 4G)
    if (normalizedToken.any { it.isDigit() } && normalizedToken.any { it.isLetter() }) {
      val parts = normalizedToken.split(alphaDigitBoundaryRegex).filter { it.isNotEmpty() }
      if (parts.size > 1) {
        val partResolutions = parts.map { resolveToken(it, lexicon) }
        return TokenResolution(
          nativeText = partResolutions.joinToString(" ") { it.nativeText },
          ipa = partResolutions.joinToString(" ") { it.ipa },
          allNative = partResolutions.all { it.allNative },
        )
      }
    }

    // 5. Possessives ('s/’s) & common contractions when base word is in-vocab -> stay on NativeText fast path.
    resolvePossessiveOrContraction(normalizedToken, lower, lexicon)?.let { return it }

    // 6. Pure-Kotlin English / Indian-Romanized rule-based G2P fallback
    return TokenResolution(
      nativeText = normalizedToken,
      ipa = wordToIpa(normalizedToken),
      allNative = false,
    )
  }

  private fun resolvePossessiveOrContraction(
    normalizedToken: String,
    lower: String,
    lexicon: Map<String, String>,
  ): TokenResolution? {
    val matchedSuffix =
      CONTRACTION_SUFFIXES.firstOrNull { suffix ->
        lower.endsWith(suffix) && normalizedToken.length > suffix.length
      } ?: return null

    val base = normalizedToken.substring(0, normalizedToken.length - matchedSuffix.length)
    val baseLower = base.lowercase(Locale.ROOT)
    val directBaseIpa = lexicon[baseLower]
    val britishBase = if (directBaseIpa == null) britishToUs(baseLower, lexicon) else null
    val baseIpa = directBaseIpa ?: britishBase?.second ?: return null

    // Guard irregular stems like won't/shan't/ain't where bare stem is not an English word or flips vowel.
    if (matchedSuffix == "n't" && baseLower !in SAFE_NT_BASES) {
      return null
    }

    val nativeBase = britishBase?.first ?: base
    val canonicalSuffix = normalizedToken.substring(normalizedToken.length - matchedSuffix.length).lowercase(Locale.ROOT)
    val suffixIpa =
      when (matchedSuffix) {
        "'s" -> possessiveSuffixIpa(baseIpa)
        "'re" -> "r"
        "'ve" -> "v"
        "'ll" -> "l"
        "'m" -> "m"
        "'d" -> if (baseIpa.lastOrNull() in setOf('t', 'd')) "ɪd" else "d"
        "n't" -> if (baseIpa.lastOrNull() in setOf('t', 'd', 'n', 's', 'z')) "ənt" else "nt"
        else -> ""
      }
    return TokenResolution(
      nativeText = nativeBase + canonicalSuffix,
      ipa = baseIpa + suffixIpa,
      allNative = true,
    )
  }

  private fun resolveDigitRun(
    digits: String,
    lexicon: Map<String, String>,
  ): TokenResolution {
    val words = ArrayList<String>(digits.length)
    val ipas = ArrayList<String>(digits.length)
    var allNative = true
    for (ch in digits) {
      val word = digitWords[ch] ?: continue
      words.add(word)
      val lex = lexicon[word]
      if (lex != null) {
        ipas.add(lex)
      } else {
        allNative = false
        ipas.add(digitFallbackIpa[ch].orEmpty())
      }
    }
    return TokenResolution(
      nativeText = words.joinToString(" "),
      ipa = ipas.joinToString(" "),
      allNative = allNative && words.isNotEmpty(),
    )
  }

  private fun britishToUs(
    lower: String,
    lexicon: Map<String, String>,
  ): Pair<String, String>? {
    exactBritishToUs[lower]?.let { us ->
      lexicon[us]?.let { return us to it }
    }
    val candidates = mutableListOf<String>()
    when {
      lower.endsWith("isation") && lower.length > 8 -> candidates.add(lower.dropLast(7) + "ization")
      lower.endsWith("ising") && lower.length > 6 -> candidates.add(lower.dropLast(5) + "izing")
      lower.endsWith("ised") && lower.length > 5 -> candidates.add(lower.dropLast(4) + "ized")
      lower.endsWith("ises") && lower.length > 5 -> candidates.add(lower.dropLast(4) + "izes")
      lower.endsWith("ise") && lower.length > 4 -> candidates.add(lower.dropLast(3) + "ize")
      lower.endsWith("ouring") && lower.length > 7 -> candidates.add(lower.dropLast(6) + "oring")
      lower.endsWith("oured") && lower.length > 6 -> candidates.add(lower.dropLast(5) + "ored")
      lower.endsWith("ours") && lower.length > 5 -> candidates.add(lower.dropLast(4) + "ors")
      lower.endsWith("our") && lower.length > 4 -> candidates.add(lower.dropLast(3) + "or")
      lower.endsWith("re") && lower.length > 4 -> candidates.add(lower.dropLast(2) + "er")
    }
    for (candidate in candidates) {
      lexicon[candidate]?.let { return candidate to it }
    }
    return null
  }

  private fun possessiveSuffixIpa(baseIpa: String): String {
    val last = baseIpa.lastOrNull() ?: return "z"
    return when (last) {
      's', 'z', 'ʃ', 'ʒ' -> "ɪz"
      'p', 't', 'k', 'f', 'θ' -> "s"
      else -> "z"
    }
  }

  /**
   * Rule-based English / Indian-Romanized letter-to-IPA converter for OOV words.
   */
  fun wordToIpa(rawWord: String): String {
    val lower = rawWord.trim().lowercase(Locale.ROOT)
    if (lower.isEmpty()) return ""
    if (lower.length == 1) {
      return letterNamesIpa[lower[0]] ?: lower
    }
    if (lower.endsWith("'s") && lower.length > 2) {
      val baseIpa = wordToIpa(lower.dropLast(2))
      return baseIpa + possessiveSuffixIpa(baseIpa)
    }

    val word = lower.replace("'", "").replace("\u2019", "")
    val len = word.length
    val out = StringBuilder(len * 2)
    var i = 0
    val hasSilentFinalE =
      len > 2 &&
        word[len - 1] == 'e' &&
        isConsonant(word[len - 2]) &&
        isVowel(word[len - 3]) &&
        (len == 3 || !isVowel(word[len - 4]))
    val effectiveLen = if (hasSilentFinalE) len - 1 else len

    while (i < effectiveLen) {
      val rem = effectiveLen - i
      // 4-char patterns
      if (rem >= 4) {
        val four = word.substring(i, i + 4)
        when (four) {
          "tion" -> {
            out.append("ʃən")
            i += 4
            continue
          }
          "sion" -> {
            val afterVowel = i > 0 && isVowel(word[i - 1])
            out.append(if (afterVowel) "ʒən" else "ʃən")
            i += 4
            continue
          }
          "tial", "cial" -> {
            out.append("ʃəl")
            i += 4
            continue
          }
          "ough" -> {
            out.append("ɔː")
            i += 4
            continue
          }
          "ight" -> {
            out.append("aɪt")
            i += 4
            continue
          }
        }
      }
      // 4-char -ture at end (check against full word for silent final e)
      if (i + 4 == len && word.endsWith("ture")) {
        out.append("tʃər")
        break
      }
      // 3-char final -ing
      if (i + 3 == len && len > 4 && word.endsWith("ing")) {
        out.append("ɪŋ")
        break
      }
      // 2-char digraphs & Indian-Romanized double vowels / aspirates
      if (rem >= 2) {
        val two = word.substring(i, i + 2)
        val mappedTwo =
          when (two) {
            "sh" -> "ʃ"
            "ch" -> "tʃ"
            "th" -> "θ"
            "ph" -> "f"
            "ng" -> "ŋ"
            "zh" -> "ʒ"
            "wh" -> "w"
            "ck" -> "k"
            "qu" -> "kw"
            // Indian-Romanized aspirates & long vowels
            "kh" -> "kʰ"
            "gh" -> "ɡ"
            "bh" -> "b"
            "dh" -> "d"
            "jh" -> "dʒ"
            "aa" -> "ɑː"
            "ee" -> "iː"
            "oo" -> "uː"
            "ai", "ay", "ei" -> "eɪ"
            "ea", "ie" -> "iː"
            "oa" -> "oʊ"
            "oi", "oy" -> "ɔɪ"
            "ou", "ow" -> "aʊ"
            "au", "aw" -> "ɔː"
            "ue" -> "uː"
            else -> null
          }
        if (mappedTwo != null) {
          out.append(mappedTwo)
          i += 2
          continue
        }
      }

      val ch = word[i]
      val next = word.getOrNull(i + 1)
      // Collapse identical adjacent consonants (e.g., "ll", "tt", "ss")
      if (isConsonant(ch) && ch == next) {
        i++
        continue
      }
      val lengthenForSilentE = hasSilentFinalE && i == len - 3
      val ipa =
        when (ch) {
          'a' -> if (lengthenForSilentE) "eɪ" else "æ"
          'e' -> if (lengthenForSilentE) "iː" else "ɛ"
          'i' -> if (lengthenForSilentE) "aɪ" else "ɪ"
          'o' -> if (lengthenForSilentE) "oʊ" else "ɒ"
          'u' -> if (lengthenForSilentE) "juː" else "ʌ"
          'y' ->
            when {
              i == effectiveLen - 1 && len <= 3 -> "aɪ"
              i == effectiveLen - 1 -> "i"
              next != null && isVowel(next) -> "j"
              else -> "ɪ"
            }
          'c' -> if (next in setOf('e', 'i', 'y')) "s" else "k"
          'g' -> if (next in setOf('e', 'i', 'y')) "dʒ" else "ɡ"
          'j' -> "dʒ"
          'q' -> "k"
          'x' -> "ks"
          else -> ch.toString()
        }
      out.append(ipa)
      i++
    }
    return out.toString()
  }

  private fun appendPunctuationGap(gap: String, out: StringBuilder) {
    for (ch in gap) {
      when {
        ch in punctuationPassThrough -> out.append(ch)
        ch.isWhitespace() -> {
          if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
        }
      }
    }
  }

  private fun compactAndFilterIpa(rawIpa: String, supportedCodepoints: Set<Int>?): String {
    val sb = StringBuilder(rawIpa.length)
    for (ch in rawIpa) {
      if (!ch.isWhitespace()) sb.append(ch)
    }
    return filterCodepoints(sb.toString(), supportedCodepoints)
  }

  private fun compactSpaceAndFilterIpa(rawIpa: String, supportedCodepoints: Set<Int>?): String {
    val normalized =
      rawIpa
        .trim()
        .replace(Regex("""\s+([.,!?;:])"""), "$1")
        .replace(whitespaceRegex, " ")
    return filterCodepoints(normalized, supportedCodepoints)
  }

  private fun filterCodepoints(ipa: String, supportedCodepoints: Set<Int>?): String {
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
      val fallback = ipaFallbacks[cp] ?: continue
      var j = 0
      while (j < fallback.length) {
        val fcp = fallback.codePointAt(j)
        j += Character.charCount(fcp)
        if (fcp in supportedCodepoints) {
          sb.appendCodePoint(fcp)
        }
      }
    }
    return sb.toString().trim().replace(whitespaceRegex, " ")
  }

  private fun chunkCodepoints(ipa: String, maxCodepoints: Int): List<IntArray> {
    if (ipa.isBlank()) return emptyList()
    val safeMax = maxCodepoints.coerceAtLeast(16)
    val allPoints = ipa.codePoints().toArray()
    if (allPoints.size <= safeMax) return listOf(allPoints)

    val chunks = mutableListOf<IntArray>()
    var start = 0
    while (start < allPoints.size) {
      val maxEnd = minOf(start + safeMax, allPoints.size)
      var end = maxEnd
      if (end < allPoints.size) {
        var split = -1
        val minSplit = start + (safeMax / 3)
        for (idx in maxEnd - 1 downTo minSplit) {
          val cp = allPoints[idx]
          if (cp == '.'.code || cp == ','.code || cp == '!'.code || cp == '?'.code || cp == ';'.code || cp == ':'.code) {
            split = idx + 1
            break
          }
        }
        if (split == -1) {
          for (idx in maxEnd - 1 downTo minSplit) {
            if (allPoints[idx] == ' '.code) {
              split = idx
              break
            }
          }
        }
        if (split > start) end = split
      }
      val slice = allPoints.copyOfRange(start, end)
      if (slice.isNotEmpty()) chunks.add(slice)
      start = end
      while (start < allPoints.size && allPoints[start] == ' '.code) start++
    }
    return chunks
  }

  private fun isVowel(ch: Char): Boolean = ch == 'a' || ch == 'e' || ch == 'i' || ch == 'o' || ch == 'u'

  private fun isConsonant(ch: Char): Boolean = ch in 'a'..'z' && !isVowel(ch)

  private val CONTRACTION_SUFFIXES = listOf("n't", "'re", "'ve", "'ll", "'s", "'d", "'m")
  private val SAFE_NT_BASES =
    setOf("is", "are", "was", "were", "have", "has", "had", "do", "does", "did", "could", "would", "should", "might", "must", "need", "dare")
}
