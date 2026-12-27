package com.example.engine.speech.kokoro

import com.example.engine.speech.contract.IpaSpan
import com.example.engine.text.KokoroTokenizer

/**
 * Isolates all Kokoro-82M `tokens.txt` quirks, IPA codepoint fallbacks, and the missing-`\u0303`
 * nasalization workaround inside the Kokoro adapter layer so `speech/contract/` stays strictly
 * Standard IPA (NFC, slash-free).
 */
object KokoroIpaMapper {

  private val multiWhitespaceRegex = Regex("""\s{2,}""")

  val ipaFallbacks: Map<Int, String> =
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

  val secondaryFallbacks: Map<Int, String> =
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
      'ɑ'.code to "a",
      'ɜ'.code to "ə",
      'ɾ'.code to "r",
    )

  /**
   * Sanitizes a Standard-IPA string against [supportedCodepoints] loaded from Kokoro's `tokens.txt`.
   * Preserves Hindi nasalization before `ʋ/v/p/b/m/f` (`-> m`) and `ʃ/ʂ/s/ɦ/h/j` (`-> n`)
   * when `tokens.txt` lacks combining tilde `U+0303`.
   *
   * If [supportedCodepoints] is null or empty, returns [ipa] unchanged.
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
    return sb.toString().trim().replace(multiWhitespaceRegex, " ")
  }

  /**
   * Maps canonical Standard IPA (NFC) English sequences into Kokoro/Misaki shorthand single-char
   * tokens **only** when [supportedCodepoints] actually contains each target token:
   * - `eɪ → A`, `aɪ → I`, `aʊ → W`, `ɔɪ → Y`, `oʊ → O`, `əʊ → Q`
   * - `tʃ → ʧ`, `dʒ → ʤ`, `ɾ → T`
   *
   * When [supportedCodepoints] is null/empty or uses pure Standard IPA without Misaki shorthand
   * tokens, the input Standard IPA is returned unchanged so both token-set formats work safely.
   */
  fun standardIpaToKokoroEn(
    standardIpa: String,
    supportedCodepoints: Set<Int>?,
  ): String {
    if (standardIpa.isEmpty() || supportedCodepoints.isNullOrEmpty()) return standardIpa
    val clean = IpaSpan.normalizeStandardIpa(standardIpa)
    val sb = StringBuilder(clean.length)
    var i = 0
    while (i < clean.length) {
      val ch = clean[i]
      val next = clean.getOrNull(i + 1)
      if (next != null) {
        val mappedPair =
          when {
            ch == 'e' && next == 'ɪ' && 'A'.code in supportedCodepoints -> 'A'
            ch == 'a' && next == 'ɪ' && 'I'.code in supportedCodepoints -> 'I'
            ch == 'a' && next == 'ʊ' && 'W'.code in supportedCodepoints -> 'W'
            ch == 'ɔ' && next == 'ɪ' && 'Y'.code in supportedCodepoints -> 'Y'
            ch == 'o' && next == 'ʊ' && 'O'.code in supportedCodepoints -> 'O'
            ch == 'ə' && next == 'ʊ' && 'Q'.code in supportedCodepoints -> 'Q'
            ch == 't' && next == 'ʃ' && 'ʧ'.code in supportedCodepoints -> 'ʧ'
            ch == 'd' && next == 'ʒ' && 'ʤ'.code in supportedCodepoints -> 'ʤ'
            else -> null
          }
        if (mappedPair != null) {
          sb.append(mappedPair)
          i += 2
          continue
        }
      }
      if (ch == 'ɾ' && 'T'.code in supportedCodepoints) {
        sb.append('T')
      } else {
        sb.append(ch)
      }
      i++
    }
    return sb.toString()
  }

  /**
   * Normalizes Standard IPA (NFC, slash-free), applies Kokoro `tokens.txt` shorthand + fallback
   * mapping, and chunks token IDs strictly within `KokoroTokenizer.MAX_INNER_TOKENS`.
   */
  fun mapStandardIpaToTokenChunks(
    standardIpa: String,
    tokenToId: Map<Int, Long>,
    maxInnerTokens: Int = KokoroTokenizer.MAX_INNER_TOKENS,
    onDroppedChars: ((String) -> Unit)? = null,
  ): List<LongArray> {
    if (standardIpa.isBlank() || tokenToId.isEmpty()) return emptyList()
    val clean = IpaSpan.normalizeStandardIpa(standardIpa)
    val kokoroEn = standardIpaToKokoroEn(clean, tokenToId.keys)
    val sanitized = sanitizeIpa(kokoroEn, tokenToId.keys)
    return KokoroTokenizer.tokenizeIpaToChunks(sanitized, tokenToId, maxInnerTokens, onDroppedChars)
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
}
