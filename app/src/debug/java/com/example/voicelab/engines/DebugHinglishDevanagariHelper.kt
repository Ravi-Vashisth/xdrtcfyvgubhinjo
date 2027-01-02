package com.example.voicelab.engines

import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.text.EnglishOovG2p
import java.util.Locale

/**
 * Debug-only fallback transliterator ensuring Hindi-only engines (`NinadaEngine` hi/hi_female and
 * `VachikSpandaEngine` vachik_spanda_hi) never drop residual ASCII/Latin words or acronyms in real
 * Hindi/Hinglish PDFs.
 *
 * Pure Kotlin stdlib + existing [EnglishOovG2p] (zero new dependencies, zero GPL/eSpeak-NG code).
 */
internal object DebugHinglishDevanagariHelper {

  private val LATIN_RUN_RE = Regex("""[A-Za-z]+(?:['’][A-Za-z]+)?""")
  private val ASCII_LETTER_RE = Regex("""[A-Za-z]""")
  private val VOWEL_RE = Regex("""[aeiouAEIOU]""")

  private val LETTER_NAMES_HI: Map<Char, String> = mapOf(
    'A' to "ए",
    'B' to "बी",
    'C' to "सी",
    'D' to "डी",
    'E' to "ई",
    'F' to "एफ़",
    'G' to "जी",
    'H' to "एच",
    'I' to "आई",
    'J' to "जे",
    'K' to "के",
    'L' to "एल",
    'M' to "एम",
    'N' to "एन",
    'O' to "ओ",
    'P' to "पी",
    'Q' to "क्यू",
    'R' to "आर",
    'S' to "एस",
    'T' to "टी",
    'U' to "यू",
    'V' to "वी",
    'W' to "डब्ल्यू",
    'X' to "एक्स",
    'Y' to "वाई",
    'Z' to "ज़ेड",
  )

  private val SINGLE_CONSONANT_HI: Map<Char, String> = mapOf(
    'p' to "प",
    'b' to "ब",
    't' to "ट",
    'T' to "ट",
    'd' to "ड",
    'k' to "क",
    'g' to "ग",
    'ɡ' to "ग",
    'm' to "म",
    'n' to "न",
    'l' to "ल",
    's' to "स",
    'h' to "ह",
    'ʃ' to "श",
    'ʒ' to "ज़",
    'θ' to "थ",
    'ð' to "द",
    'ɹ' to "र",
    'r' to "र",
    'ɾ' to "र",
    'v' to "व",
    'w' to "व",
    'f' to "फ़",
    'z' to "ज़",
    'j' to "य",
    'ʧ' to "च",
    'ʤ' to "ज",
  )

  /**
   * Replaces every residual ASCII/Latin run in [text] with clean Devanagari while leaving existing
   * Devanagari, digits, and punctuation untouched. Guarantees zero ASCII `[A-Za-z]` remain.
   */
  fun transliterateResidualLatinToDevanagari(
    text: String,
    books: LoadedSpeechBooks?,
  ): String {
    if (text.isEmpty() || !ASCII_LETTER_RE.containsMatchIn(text)) return text
    val replaced = LATIN_RUN_RE.replace(text) { match ->
      convertLatinTokenToDevanagari(match.value, books)
    }
    // Final guarantee: zero leftover ASCII letters even after unusual apostrophe/edge shapes.
    return if (ASCII_LETTER_RE.containsMatchIn(replaced)) {
      ASCII_LETTER_RE.replace(replaced) { m ->
        LETTER_NAMES_HI[m.value[0].uppercaseChar()].orEmpty()
      }
    } else {
      replaced
    }
  }

  private fun convertLatinTokenToDevanagari(
    token: String,
    books: LoadedSpeechBooks?,
  ): String {
    val apoIdx = token.indexOfFirst { it == '\'' || it == '’' }
    val base = if (apoIdx >= 0) token.substring(0, apoIdx) else token
    val suffix = if (apoIdx >= 0) token.substring(apoIdx + 1) else ""

    if (isAcronym(base)) {
      val expandedBase = expandAcronymLetters(base)
      return when {
        suffix.equals("s", ignoreCase = true) -> "${expandedBase}ज़"
        suffix.isNotEmpty() -> "$expandedBase ${convertPronounceableWordToDevanagari(suffix, books)}"
        else -> expandedBase
      }
    }

    // Handle plural acronyms like PDFs / NRIs / EMIs (2..6 uppercase letters + lowercase 's').
    if (suffix.isEmpty() && base.length in 3..7 && base.endsWith('s') &&
      base.dropLast(1).all { it in 'A'..'Z' }
    ) {
      return "${expandAcronymLetters(base.dropLast(1))} एस"
    }

    return convertPronounceableWordToDevanagari(token, books)
  }

  internal fun isAcronym(word: String): Boolean {
    if (word.length !in 2..6) return false
    if (word.all { it in 'A'..'Z' }) return true
    if (word.length in 2..4 && !VOWEL_RE.containsMatchIn(word)) return true
    return false
  }

  private fun expandAcronymLetters(word: String): String =
    word.uppercase(Locale.ROOT).mapNotNull { LETTER_NAMES_HI[it] }.joinToString(" ")

  private fun convertPronounceableWordToDevanagari(
    word: String,
    books: LoadedSpeechBooks?,
  ): String {
    val ipa = resolveEnglishIpa(word, books)
    val dev = if (ipa.isNotBlank()) ipaToDevanagari(ipa) else ""
    return dev.ifBlank { expandAcronymLetters(word) }
  }

  private fun resolveEnglishIpa(
    word: String,
    books: LoadedSpeechBooks?,
  ): String {
    val fromBooks = if (books != null && books.hasAnyLoadedData) {
      EnglishOovG2p.toKokoroIpaWithBooks(
        text = word,
        language = "en-US",
        books = books,
        supportedCodepoints = null,
      )
    } else {
      ""
    }
    return fromBooks.ifBlank {
      EnglishOovG2p.toIpa(
        text = word,
        lexicon = emptyMap(),
        supportedCodepoints = null,
      )
    }
  }

  /**
   * Deterministically converts English Standard/Kokoro IPA to Devanagari while tracking
   * consonant-vs-vowel state so clusters receive virama (`्`) and post-consonant vowels use matras.
   */
  internal fun ipaToDevanagari(ipa: String): String {
    val out = StringBuilder(ipa.length * 2)
    var pendingConsonant = false
    var i = 0

    fun emitConsonant(dev: String) {
      if (pendingConsonant) out.append('\u094D')
      out.append(dev)
      pendingConsonant = true
    }

    fun emitVowel(independent: String, matra: String) {
      if (pendingConsonant) {
        if (matra.isNotEmpty()) out.append(matra)
        pendingConsonant = false
      } else {
        out.append(independent)
      }
    }

    while (i < ipa.length) {
      val ch = ipa[i]
      val next = ipa.getOrNull(i + 1)

      if (ch == 'ˈ' || ch == 'ˌ' || ch == 'ː' || ch == '/' || ch == '\u200C' || ch == '\u200D') {
        i++
        continue
      }
      if (ch.isWhitespace()) {
        pendingConsonant = false
        out.append(' ')
        i++
        continue
      }

      // 1. Multi-char consonant digraphs & diphthongs (longest match first).
      if (next != null) {
        when {
          ch == 't' && next == 'ʃ' -> { emitConsonant("च"); i += 2; continue }
          ch == 'd' && next == 'ʒ' -> { emitConsonant("ज"); i += 2; continue }
          ch == 'a' && next == 'ɪ' -> { emitVowel("आय", "ाय"); i += 2; continue }
          ch == 'e' && next == 'ɪ' -> { emitVowel("ए", "े"); i += 2; continue }
          (ch == 'o' || ch == 'ə') && next == 'ʊ' -> { emitVowel("ओ", "ो"); i += 2; continue }
          ch == 'a' && next == 'ʊ' -> { emitVowel("आउ", "ाउ"); i += 2; continue }
          ch == 'ɔ' && next == 'ɪ' -> { emitVowel("ऑय", "ॉय"); i += 2; continue }
          ch == 'i' && next == 'ː' -> { emitVowel("ई", "ी"); i += 2; continue }
          ch == 'u' && next == 'ː' -> { emitVowel("ऊ", "ू"); i += 2; continue }
          ch == 'ɑ' && next == 'ː' -> { emitVowel("आ", "ा"); i += 2; continue }
          ch == 'ɔ' && next == 'ː' -> { emitVowel("ऑ", "ॉ"); i += 2; continue }
          ch == 'ɜ' && next == 'ː' -> { emitVowel("अ", ""); i += 2; continue }
        }
      }

      // 2. Special velar nasal ŋ -> ंग (never takes virama before anusvara).
      if (ch == 'ŋ') {
        out.append("ंग")
        pendingConsonant = false
        i++
        continue
      }

      // 3. Single-char Kokoro/Misaki shorthand vowels & Standard IPA vowels.
      when (ch) {
        'A' -> { emitVowel("ए", "े"); i++; continue }
        'I' -> { emitVowel("आय", "ाय"); i++; continue }
        'O', 'Q' -> { emitVowel("ओ", "ो"); i++; continue }
        'W' -> { emitVowel("आउ", "ाउ"); i++; continue }
        'Y' -> { emitVowel("ऑय", "ॉय"); i++; continue }
        'U' -> { emitVowel("ऊ", "ू"); i++; continue }
        'ə', 'ʌ', 'ɜ', 'ɐ', 'ᵊ' -> { emitVowel("अ", ""); i++; continue }
        'æ' -> { emitVowel("ऐ", "ै"); i++; continue }
        'ɛ', 'e' -> { emitVowel("ए", "े"); i++; continue }
        'ɪ', 'ᵻ' -> { emitVowel("इ", "ि"); i++; continue }
        'i' -> { emitVowel("ई", "ी"); i++; continue }
        'ɒ', 'ɔ' -> { emitVowel("ऑ", "ॉ"); i++; continue }
        'ʊ' -> { emitVowel("उ", "ु"); i++; continue }
        'u' -> { emitVowel("ऊ", "ू"); i++; continue }
        'ɑ', 'a' -> { emitVowel("आ", "ा"); i++; continue }
        'o' -> { emitVowel("ओ", "ो"); i++; continue }
      }

      // 4. Single-char consonants.
      val cons = SINGLE_CONSONANT_HI[ch]
      if (cons != null) {
        emitConsonant(cons)
        i++
        continue
      }

      // 5. Fallback for any stray ASCII letter that leaked into IPA.
      val letterFallback = LETTER_NAMES_HI[ch.uppercaseChar()]
      if (letterFallback != null) {
        pendingConsonant = false
        out.append(letterFallback)
      }
      i++
    }

    return out.toString()
  }
}
