package com.example.engine.text

import java.io.File
import java.util.Locale

/**
 * Pure-Kotlin Kokoro-82M tokenizer and chunker (zero GPL dependencies, pure Kotlin stdlib).
 *
 * Converts normalized English/Hindi text or pre-phonemized IPA into `LongArray` token IDs derived
 * from `tokens.txt` (preserving the space `' '` entry), splits chunks at punctuation/word
 * boundaries to `<= 508` inner tokens, and wraps each chunk in `[0, ...ids..., 0]` (`<= 510`).
 */
object KokoroTokenizer {

  const val MAX_INNER_TOKENS = 508
  const val MAX_PADDED_TOKENS = 510
  private const val PAD_TOKEN_ID = 0L

  private val PUNCTUATION_BREAK_CHARS = setOf('.', ',', '!', '?', ';', ':')

  /**
   * Normalizes curly quotes, em/en dashes, non-breaking spaces, and ellipses before G2P/tokenizing.
   */
  fun normalizeForTokenization(text: String): String {
    if (text.isEmpty()) return ""
    val sb = StringBuilder(text.length + 4)
    for (ch in text) {
      when (ch) {
        '\u2018', '\u2019' -> sb.append('\'')
        '\u201C', '\u201D' -> sb.append('"')
        '\u2014', '\u2013' -> sb.append('-')
        '\u00A0' -> sb.append(' ')
        '\u2026' -> sb.append("...")
        else -> sb.append(ch)
      }
    }
    return sb.toString()
  }

  /**
   * Parses Kokoro's `tokens.txt` (`<token> <id>` or `<token>\t<id>`) into a Unicode codepoint -> ID
   * map while accurately preserving the literal space (`' '`) token entry.
   */
  fun parseTokensFile(tokensFile: File): Map<Int, Long> {
    if (!tokensFile.isFile || !tokensFile.canRead()) return emptyMap()
    val content = runCatching { tokensFile.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyMap()
    return parseTokensText(content)
  }

  internal fun parseTokensText(content: String): Map<Int, Long> {
    if (content.isEmpty()) return emptyMap()
    val map = HashMap<Int, Long>(256)
    content.lineSequence().forEach { raw ->
      // Strip only CR so a leading space token entry (e.g. "  16") is preserved intact.
      val line = raw.trimEnd('\r')
      if (line.isEmpty()) return@forEach

      val token: String
      val idText: String
      when {
        line.startsWith("  ") -> {
          token = " "
          idText = line.substring(2).trim()
        }
        line.startsWith(" \t") -> {
          token = " "
          idText = line.substring(2).trim()
        }
        else -> {
          val lastSpace = line.lastIndexOf(' ')
          val lastTab = line.lastIndexOf('\t')
          val sep = maxOf(lastSpace, lastTab)
          if (sep <= 0) return@forEach
          token = line.substring(0, sep)
          idText = line.substring(sep + 1).trim()
        }
      }

      if (token.isEmpty()) return@forEach
      val id = idText.toLongOrNull() ?: return@forEach
      if (id < 0L) return@forEach
      if (token.codePointCount(0, token.length) == 1) {
        map.putIfAbsent(token.codePointAt(0), id)
      }
    }
    return map
  }

  /**
   * Maps English text to chunked inner token ID arrays (`<= 508` IDs each) using `lexicon-us-en.txt`
   * + `EnglishOovG2p` rule-based fallback.
   */
  fun tokenizeEnglishToChunks(
    text: String,
    lexicon: Map<String, String>,
    tokenToId: Map<Int, Long>,
    maxInnerTokens: Int = MAX_INNER_TOKENS,
    onDroppedChars: ((String) -> Unit)? = null,
  ): List<LongArray> {
    if (text.isBlank() || tokenToId.isEmpty()) return emptyList()
    val normalized =
      SpokenTextNormalizer.expandUnexpandedSymbols(
        rawText = normalizeForTokenization(text),
        isHindi = false,
      )
    val ipa = EnglishOovG2p.toIpa(normalized, lexicon, tokenToId.keys)
    return tokenizeIpaToChunks(ipa, tokenToId, maxInnerTokens, onDroppedChars)
  }

  /**
   * Maps Hindi Devanagari (or mixed Hinglish) text to chunked inner token ID arrays (`<= 508` IDs each).
   */
  fun tokenizeHindiToChunks(
    text: String,
    tokenToId: Map<Int, Long>,
    englishLexicon: Map<String, String> = emptyMap(),
    maxInnerTokens: Int = MAX_INNER_TOKENS,
    onDroppedChars: ((String) -> Unit)? = null,
    englishWordToIpa: ((String) -> String)? = null,
  ): List<LongArray> {
    if (text.isBlank() || tokenToId.isEmpty()) return emptyList()
    val normalized =
      SpokenTextNormalizer.expandUnexpandedSymbols(
        rawText = normalizeForTokenization(text),
        isHindi = true,
      )
    val ipa =
      HindiDevanagariG2p.toIpa(
        text = normalized,
        supportedCodepoints = tokenToId.keys,
        englishLexicon = englishLexicon,
        englishWordToIpa = englishWordToIpa,
      )
    return tokenizeIpaToChunks(ipa, tokenToId, maxInnerTokens, onDroppedChars)
  }

  /**
   * Converts an IPA string into chunked inner token ID arrays (`size <= maxInnerTokens`).
   * Unknown codepoints are skipped cleanly.
   */
  fun tokenizeIpaToChunks(
    ipa: String,
    tokenToId: Map<Int, Long>,
    maxInnerTokens: Int = MAX_INNER_TOKENS,
    onDroppedChars: ((String) -> Unit)? = null,
  ): List<LongArray> {
    if (ipa.isEmpty() || tokenToId.isEmpty()) return emptyList()
    val spaceId = tokenToId[' '.code]
    val ids = ArrayList<Long>(ipa.length)
    val punctBreakIds = HashSet<Long>(PUNCTUATION_BREAK_CHARS.size)
    for (ch in PUNCTUATION_BREAK_CHARS) {
      tokenToId[ch.code]?.let { punctBreakIds.add(it) }
    }
    val dropped = if (onDroppedChars != null) LinkedHashSet<String>() else null

    var i = 0
    while (i < ipa.length) {
      val cp = ipa.codePointAt(i)
      i += Character.charCount(cp)
      val id = tokenToId[cp]
      if (id == null) {
        if (dropped != null && dropped.size < 20 && !Character.isWhitespace(cp)) {
          dropped.add(String(Character.toChars(cp)))
        }
        continue
      }
      if (spaceId != null && id == spaceId) {
        if (ids.isNotEmpty() && ids[ids.lastIndex] != spaceId) {
          ids.add(spaceId)
        }
      } else {
        ids.add(id)
      }
    }
    if (dropped != null && dropped.isNotEmpty()) {
      onDroppedChars?.invoke(dropped.joinToString(""))
    }
    trimEdgeSpaces(ids, spaceId)
    if (ids.isEmpty()) return emptyList()
    return chunkTokenIds(ids, spaceId, punctBreakIds, maxInnerTokens)
  }

  /**
   * Converts pre-phonemized Unicode codepoints into chunked inner token ID arrays (`<= 508` IDs).
   * Unknown codepoints are skipped cleanly.
   */
  fun tokenizeCodepointsToChunks(
    codepoints: IntArray,
    tokenToId: Map<Int, Long>,
    maxInnerTokens: Int = MAX_INNER_TOKENS,
    onDroppedChars: ((String) -> Unit)? = null,
  ): List<LongArray> {
    if (codepoints.isEmpty() || tokenToId.isEmpty()) return emptyList()
    val spaceId = tokenToId[' '.code]
    val punctBreakIds = HashSet<Long>(PUNCTUATION_BREAK_CHARS.size)
    for (ch in PUNCTUATION_BREAK_CHARS) {
      tokenToId[ch.code]?.let { punctBreakIds.add(it) }
    }
    val dropped = if (onDroppedChars != null) LinkedHashSet<String>() else null
    val ids = ArrayList<Long>(codepoints.size)
    for (cp in codepoints) {
      val id = tokenToId[cp]
      if (id == null) {
        if (dropped != null && dropped.size < 20 && !Character.isWhitespace(cp)) {
          dropped.add(String(Character.toChars(cp)))
        }
        continue
      }
      if (spaceId != null && id == spaceId) {
        if (ids.isNotEmpty() && ids[ids.lastIndex] != spaceId) {
          ids.add(spaceId)
        }
      } else {
        ids.add(id)
      }
    }
    if (dropped != null && dropped.isNotEmpty()) {
      onDroppedChars?.invoke(dropped.joinToString(""))
    }
    trimEdgeSpaces(ids, spaceId)
    if (ids.isEmpty()) return emptyList()
    return chunkTokenIds(ids, spaceId, punctBreakIds, maxInnerTokens)
  }

  /**
   * Wraps inner Kokoro token IDs with leading and trailing `0` pad tokens (`<= 510` total).
   */
  fun wrapWithPad(innerIds: LongArray): LongArray {
    val safeLen = innerIds.size.coerceAtMost(MAX_INNER_TOKENS)
    val padded = LongArray(safeLen + 2)
    padded[0] = PAD_TOKEN_ID
    if (safeLen > 0) {
      innerIds.copyInto(padded, destinationOffset = 1, startIndex = 0, endIndex = safeLen)
    }
    padded[safeLen + 1] = PAD_TOKEN_ID
    return padded
  }

  private fun chunkTokenIds(
    ids: List<Long>,
    spaceId: Long?,
    punctBreakIds: Set<Long>,
    maxInnerTokens: Int,
  ): List<LongArray> {
    val safeMax = maxInnerTokens.coerceIn(1, MAX_INNER_TOKENS)
    if (ids.size <= safeMax) {
      return listOf(ids.toLongArray())
    }

    val chunks = ArrayList<LongArray>()
    var start = 0
    while (start < ids.size) {
      val maxEnd = minOf(start + safeMax, ids.size)
      var end = maxEnd
      if (end < ids.size) {
        val minSplit = start + (safeMax / 3)
        var split = -1
        for (idx in maxEnd - 1 downTo minSplit) {
          if (ids[idx] in punctBreakIds) {
            split = idx + 1
            break
          }
        }
        if (split == -1 && spaceId != null) {
          for (idx in maxEnd - 1 downTo start + 1) {
            if (ids[idx] == spaceId) {
              split = idx
              break
            }
          }
        }
        if (split > start) {
          end = split
        }
      }

      var sliceEnd = end
      if (spaceId != null) {
        while (sliceEnd > start && ids[sliceEnd - 1] == spaceId) sliceEnd--
      }
      if (sliceEnd > start) {
        val chunk = LongArray(sliceEnd - start)
        for (k in start until sliceEnd) {
          chunk[k - start] = ids[k]
        }
        chunks.add(chunk)
      }
      start = end
      if (spaceId != null) {
        while (start < ids.size && ids[start] == spaceId) start++
      }
    }
    return chunks
  }

  private fun trimEdgeSpaces(ids: MutableList<Long>, spaceId: Long?) {
    if (spaceId == null || ids.isEmpty()) return
    while (ids.isNotEmpty() && ids.last() == spaceId) {
      ids.removeAt(ids.lastIndex)
    }
    var firstNonSpace = 0
    while (firstNonSpace < ids.size && ids[firstNonSpace] == spaceId) {
      firstNonSpace++
    }
    if (firstNonSpace > 0) {
      ids.subList(0, firstNonSpace).clear()
    }
  }

  /**
   * Locale-safe lowercase helper used across tokenization utilities to prevent Turkish/Arabic bugs.
   */
  internal fun lowerRoot(text: String): String = text.lowercase(Locale.ROOT)
}
