package com.example.engine.speech

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * Compact sorted-byte-array string table with O(log n) unsigned UTF-8 binary search and minimal
 * Java heap footprint (~0.4 MB for 32.6k proper nouns vs ~2.5 MB for `HashSet<String>`).
 */
class PackedWordSet private constructor(
  private val data: ByteArray,
  private val offsets: IntArray,
  private val freqs: LongArray?,
) {
  val size: Int get() = offsets.size - 1

  /** Approximate Java heap bytes consumed by backing arrays. */
  val estimatedHeapBytes: Long
    get() =
      data.size.toLong() +
        offsets.size.toLong() * 4L +
        (freqs?.size?.toLong() ?: 0L) * 8L

  fun contains(rawWord: String): Boolean = indexOf(rawWord) >= 0

  fun frequencyOf(rawWord: String): Long {
    val idx = indexOf(rawWord)
    return if (idx >= 0 && freqs != null) freqs[idx] else 0L
  }

  private fun indexOf(rawWord: String): Int {
    if (size <= 0 || rawWord.isEmpty()) return -1
    val target = rawWord.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8)
    var lo = 0
    var hi = size - 1
    while (lo <= hi) {
      val mid = (lo + hi) ushr 1
      val start = offsets[mid]
      val len = offsets[mid + 1] - start
      val cmp = compareUnsigned(data, start, len, target)
      when {
        cmp == 0 -> return mid
        cmp < 0 -> lo = mid + 1
        else -> hi = mid - 1
      }
    }
    return -1
  }

  companion object {
    val EMPTY = PackedWordSet(ByteArray(0), intArrayOf(0), null)

    fun fromAutoWords(input: InputStream): PackedWordSet =
      openGzipOrPlain(input).use(::fromPlainWords)

    fun fromAutoFreqTable(input: InputStream): PackedWordSet =
      openGzipOrPlain(input).use(::fromPlainFreqTable)

    fun fromGzipWords(input: InputStream): PackedWordSet =
      GZIPInputStream(input).use(::fromPlainWords)

    fun fromGzipFreqTable(input: InputStream): PackedWordSet =
      GZIPInputStream(input).use(::fromPlainFreqTable)

    internal fun fromPlainWords(input: InputStream): PackedWordSet =
      input.bufferedReader(Charsets.UTF_8).use { reader ->
        val entries = ArrayList<String>(33_000)
        reader.forEachLine { line ->
          val w = line.trim().lowercase(Locale.ROOT)
          if (w.isNotEmpty()) entries.add(w)
        }
        build(entries.map { it.toByteArray(Charsets.UTF_8) to 0L }, withFreqs = false)
      }

    internal fun fromPlainFreqTable(input: InputStream): PackedWordSet =
      input.bufferedReader(Charsets.UTF_8).use { reader ->
        val entries = ArrayList<Pair<ByteArray, Long>>(84_000)
        reader.forEachLine { raw ->
          val line = raw.trim()
          if (line.isEmpty()) return@forEachLine
          val sp = line.indexOfFirst { it.isWhitespace() }
          if (sp <= 0) return@forEachLine
          val word = line.substring(0, sp).lowercase(Locale.ROOT)
          val freq = line.substring(sp + 1).trim().toLongOrNull() ?: 0L
          if (word.isNotEmpty() && freq > 0L) {
            entries.add(word.toByteArray(Charsets.UTF_8) to freq)
          }
        }
        build(entries, withFreqs = true)
      }

    private fun openGzipOrPlain(input: InputStream): InputStream {
      val buffered = BufferedInputStream(input)
      buffered.mark(4)
      val b0 = buffered.read()
      val b1 = buffered.read()
      buffered.reset()
      return if (b0 == 0x1F && b1 == 0x8B) GZIPInputStream(buffered) else buffered
    }

    private fun build(
      rawEntries: List<Pair<ByteArray, Long>>,
      withFreqs: Boolean,
    ): PackedWordSet {
      if (rawEntries.isEmpty()) return EMPTY
      val sorted = rawEntries.sortedWith { a, b -> compareByteArraysUnsigned(a.first, b.first) }
      val baos = ByteArrayOutputStream(sorted.size * 8)
      val offList = IntArray(sorted.size + 1)
      val freqArr = if (withFreqs) LongArray(sorted.size) else null
      var outIdx = 0
      var prev: ByteArray? = null
      for ((key, freq) in sorted) {
        if (prev != null && key.contentEquals(prev)) {
          if (freqArr != null && freq > freqArr[outIdx - 1]) freqArr[outIdx - 1] = freq
          continue
        }
        offList[outIdx] = baos.size()
        baos.write(key)
        if (freqArr != null) freqArr[outIdx] = freq
        prev = key
        outIdx++
      }
      val finalOffsets = offList.copyOf(outIdx + 1)
      finalOffsets[outIdx] = baos.size()
      val finalFreqs = freqArr?.copyOf(outIdx)
      return PackedWordSet(baos.toByteArray(), finalOffsets, finalFreqs)
    }

    private fun compareUnsigned(buf: ByteArray, start: Int, len: Int, target: ByteArray): Int {
      val minLen = minOf(len, target.size)
      for (i in 0 until minLen) {
        val a = buf[start + i].toInt() and 0xFF
        val b = target[i].toInt() and 0xFF
        if (a != b) return a - b
      }
      return len - target.size
    }

    private fun compareByteArraysUnsigned(a: ByteArray, b: ByteArray): Int {
      val minLen = minOf(a.size, b.size)
      for (i in 0 until minLen) {
        val ca = a[i].toInt() and 0xFF
        val cb = b[i].toInt() and 0xFF
        if (ca != cb) return ca - cb
      }
      return a.size - b.size
    }
  }
}

/**
 * Lean, pure-Kotlin edit-distance-1 OCR repair helper (SymSpell-inspired frequency selection)
 * strictly shielded by `proper_noun_shield_en.txt.gz` and the active English lexicon.
 *
 * Guarantees:
 * - Only runs when explicitly invoked on OCR-sourced text (or obvious OCR confusables).
 * - Never modifies valid lexicon words, proper nouns/cities, capitalized tokens, acronyms,
 *   numbers, URLs, or user custom words.
 */
class OcrLexiconRepair(
  private val freqTable: PackedWordSet,
  private val properNounShield: PackedWordSet,
  private val confusables: OcrConfusablesBook = OcrConfusablesBook.EMPTY,
  private val lexicon: LayeredEnglishLexicon? = null,
  private val extraProtectedWords: Set<String> = emptySet(),
) {

  val estimatedHeapBytes: Long
    get() = freqTable.estimatedHeapBytes + properNounShield.estimatedHeapBytes

  /** Applies exact OCR confusables first, then shielded edit-distance-1 repair on lowercase OOV tokens. */
  fun repairOcrText(rawText: String): String {
    if (rawText.isBlank()) return rawText
    val text = applyConfusables(rawText)
    if (freqTable.size == 0) return text
    return wordTokenRegex.replace(text) { match ->
      val token = match.value
      repairTokenIfSafe(token, text, match.range.first, match.range.last + 1)
    }
  }

  /** Applies context-safe ligature/OCR confusable replacements only (safe for any OCR snippet). */
  fun applyConfusables(rawText: String): String {
    if (rawText.isEmpty()) return rawText
    var text = rawText
    for ((from, to) in confusables.ligatures) {
      if (text.contains(from)) text = text.replace(from, to)
    }
    for (rule in confusables.regexRules) {
      if (rule.trigger.isEmpty() || text.contains(rule.trigger)) {
        text = rule.regex.replace(text, rule.replacement)
      }
    }
    return text
  }

  private fun repairTokenIfSafe(
    token: String,
    fullText: String,
    start: Int,
    end: Int,
  ): String {
    if (token.length < 4 || token.length > 24) return token
    // Never touch URLs, emails, paths, acronyms, numbers, or capitalized proper nouns.
    if (token.any { it.isDigit() || !it.isLetter() }) return token
    if (token[0].isUpperCase() || token.all { it.isUpperCase() }) return token
    val prev = fullText.getOrNull(start - 1)
    val next = fullText.getOrNull(end)
    if (prev == '/' || prev == '@' || prev == '.' || next == '/' || next == '@') return token

    val lower = token.lowercase(Locale.ROOT)
    if (lower in extraProtectedWords) return token
    if (properNounShield.contains(lower)) return token
    if (lexicon?.isKnownWord(lower) == true) return token
    if (freqTable.frequencyOf(lower) > 0L) return token

    return bestEditDistance1Candidate(lower) ?: token
  }

  private fun bestEditDistance1Candidate(word: String): String? {
    var bestWord: String? = null
    var bestFreq = MIN_REPAIR_FREQUENCY
    val len = word.length

    fun consider(candidate: String) {
      if (candidate == word) return
      val freq = freqTable.frequencyOf(candidate)
      if (freq > bestFreq) {
        bestFreq = freq
        bestWord = candidate
      }
    }

    // Deletions
    for (i in 0 until len) {
      consider(word.substring(0, i) + word.substring(i + 1))
    }
    // Adjacent transpositions
    for (i in 0 until len - 1) {
      val chars = word.toCharArray()
      val tmp = chars[i]
      chars[i] = chars[i + 1]
      chars[i + 1] = tmp
      consider(String(chars))
    }
    // Substitutions
    val chars = word.toCharArray()
    for (i in 0 until len) {
      val orig = chars[i]
      for (c in 'a'..'z') {
        if (c == orig) continue
        chars[i] = c
        consider(String(chars))
      }
      chars[i] = orig
    }
    // Insertions
    val buf = CharArray(len + 1)
    for (i in 0..len) {
      word.toCharArray(buf, 0, 0, i)
      word.toCharArray(buf, i + 1, i, len)
      for (c in 'a'..'z') {
        buf[i] = c
        consider(String(buf))
      }
    }
    return bestWord
  }

  companion object {
    private const val MIN_REPAIR_FREQUENCY = 500_000L
    private val wordTokenRegex = Regex("""[A-Za-z0-9]+""")
  }
}
