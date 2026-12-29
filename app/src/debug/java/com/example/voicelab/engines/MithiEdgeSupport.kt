package com.example.voicelab.engines

import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.speech.kokoro.KokoroIpaMapper
import com.example.engine.text.EnglishOovG2p
import com.example.engine.text.HindiDevanagariG2p
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import java.util.Random
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin SentencePiece `ModelProto` parser + Unigram Viterbi DP encoder for `spiece.model.gz`,
 * plus `.npy.gz` loader for `old2new.npy.gz`. Zero external protobuf dependencies.
 */
internal class MithiSentencePiece private constructor(
  private val pieceToEntry: Map<String, PieceEntry>,
  private val maxPieceLen: Int,
  private val unkId: Int,
) {
  data class PieceEntry(val id: Int, val score: Float, val type: Int)

  fun encodeWord(rawWord: String): IntArray {
    val norm = normalizeIndicWord(rawWord)
    if (norm.isEmpty()) return IntArray(0)
    val text = "▁$norm"
    val n = text.length
    val bestScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
    val bestPrev = IntArray(n + 1) { -1 }
    val bestId = IntArray(n + 1) { unkId }
    bestScore[0] = 0.0

    for (i in 0 until n) {
      if (bestScore[i] == Double.NEGATIVE_INFINITY) continue
      val limit = minOf(n, i + maxPieceLen)
      var matched = false
      for (j in i + 1..limit) {
        val entry = pieceToEntry[text.substring(i, j)] ?: continue
        if (entry.type != TYPE_NORMAL && entry.type != TYPE_USER_DEFINED) continue
        matched = true
        val cand = bestScore[i] + entry.score.toDouble()
        if (cand > bestScore[j]) {
          bestScore[j] = cand
          bestPrev[j] = i
          bestId[j] = entry.id
        }
      }
      if (!matched) {
        val stepEnd = if (Character.isHighSurrogate(text[i]) && i + 1 < n) i + 2 else i + 1
        val single = text.substring(i, stepEnd)
        val singleEntry = pieceToEntry[single]
        val cand = bestScore[i] + (singleEntry?.score?.toDouble() ?: -20.0)
        if (cand > bestScore[stepEnd]) {
          bestScore[stepEnd] = cand
          bestPrev[stepEnd] = i
          bestId[stepEnd] = singleEntry?.id ?: unkId
        }
      }
    }

    val rev = mutableListOf<Int>()
    var cur = n
    while (cur > 0) {
      val prev = bestPrev[cur]
      if (prev < 0) break
      rev += bestId[cur]
      cur = prev
    }
    return IntArray(rev.size) { idx -> rev[rev.size - 1 - idx] }
  }

  companion object {
    private const val TYPE_NORMAL = 1
    private const val TYPE_UNKNOWN = 2
    private const val TYPE_USER_DEFINED = 4
    private val MULTI_SPACE = Regex("\\s+")

    fun normalizeIndicWord(word: String): String {
      val collapsed = word.trim().replace(MULTI_SPACE, " ")
      if (collapsed.isEmpty()) return ""
      val nfkd = Normalizer.normalize(collapsed, Normalizer.Form.NFKD)
      val sb = StringBuilder(nfkd.length)
      for (ch in nfkd) {
        val t = Character.getType(ch)
        if (
          t != Character.NON_SPACING_MARK.toInt() &&
          t != Character.COMBINING_SPACING_MARK.toInt() &&
          t != Character.ENCLOSING_MARK.toInt()
        ) {
          sb.append(ch)
        }
      }
      return sb.toString().lowercase(Locale.ROOT)
    }

    fun loadFromGz(file: File): MithiSentencePiece {
      val data = GZIPInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { it.readBytes() }
      val map = HashMap<String, PieceEntry>(250_000)
      var maxLen = 1
      var unkId = 0
      var pieceIdx = 0
      var pos = 0
      val end = data.size

      fun readVarint(buf: ByteArray, start: Int, limit: Int): Pair<Long, Int> {
        var idx = start
        var shift = 0
        var res = 0L
        while (idx < limit && shift <= 63) {
          val b = buf[idx++].toInt() and 0xFF
          res = res or ((b and 0x7F).toLong() shl shift)
          if ((b and 0x80) == 0) return res to idx
          shift += 7
        }
        error("Truncated protobuf varint at $start")
      }

      fun skipField(wireType: Int, start: Int, limit: Int): Int =
        when (wireType) {
          0 -> readVarint(data, start, limit).second
          1 -> start + 8
          2 -> {
            val (len, next) = readVarint(data, start, limit)
            next + len.toInt()
          }
          5 -> start + 4
          else -> error("Unsupported protobuf wireType=$wireType at $start")
        }

      while (pos < end) {
        val (tag, afterTag) = readVarint(data, pos, end)
        val fieldNo = (tag ushr 3).toInt()
        val wireType = (tag and 0x7L).toInt()
        if (fieldNo == 1 && wireType == 2) {
          val (msgLen, msgStart) = readVarint(data, afterTag, end)
          val msgEnd = (msgStart + msgLen.toInt()).coerceAtMost(end)
          var mp = msgStart
          var pieceStr = ""
          var score = 0f
          var pType = TYPE_NORMAL
          while (mp < msgEnd) {
            val (subTag, subAfter) = readVarint(data, mp, msgEnd)
            val subField = (subTag ushr 3).toInt()
            val subWire = (subTag and 0x7L).toInt()
            mp = when {
              subField == 1 && subWire == 2 -> {
                val (sLen, sStart) = readVarint(data, subAfter, msgEnd)
                val sEnd = (sStart + sLen.toInt()).coerceAtMost(msgEnd)
                pieceStr = String(data, sStart, sEnd - sStart, Charsets.UTF_8)
                sEnd
              }
              subField == 2 && subWire == 5 -> {
                score = ByteBuffer.wrap(data, subAfter, 4).order(ByteOrder.LITTLE_ENDIAN).float
                subAfter + 4
              }
              subField == 3 && subWire == 0 -> {
                val (tv, nxt) = readVarint(data, subAfter, msgEnd)
                pType = tv.toInt()
                nxt
              }
              else -> skipField(subWire, subAfter, msgEnd)
            }
          }
          if (pType == TYPE_UNKNOWN) unkId = pieceIdx
          if (pieceStr.isNotEmpty() && !map.containsKey(pieceStr)) {
            map[pieceStr] = PieceEntry(pieceIdx, score, pType)
            if (pieceStr.length > maxLen) maxLen = pieceStr.length
          }
          pieceIdx++
          pos = msgEnd
        } else {
          pos = skipField(wireType, afterTag, end)
        }
      }

      require(map.isNotEmpty()) { "No SentencePiece entries parsed from ${file.name}" }
      return MithiSentencePiece(map, maxLen, unkId)
    }

    fun loadOld2NewNpyGz(file: File): LongArray {
      val bytes = GZIPInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { it.readBytes() }
      require(
        bytes.size >= 10 &&
          bytes[0] == 0x93.toByte() && bytes[1] == 'N'.code.toByte() &&
          bytes[2] == 'U'.code.toByte() && bytes[3] == 'M'.code.toByte() &&
          bytes[4] == 'P'.code.toByte() && bytes[5] == 'Y'.code.toByte(),
      ) { "Invalid .npy header in ${file.name}" }
      val major = bytes[6].toInt() and 0xFF
      val dataStart = if (major == 1) {
        val hLen = ByteBuffer.wrap(bytes, 8, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        10 + hLen
      } else {
        val hLen = ByteBuffer.wrap(bytes, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        12 + hLen
      }
      val count = (bytes.size - dataStart) / 8
      val out = LongArray(count)
      val bb = ByteBuffer.wrap(bytes, dataStart, count * 8).order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until count) out[i] = bb.long
      return out
    }
  }
}

/**
 * Pure-Kotlin 13-head Depth MLP loaded from `depth.bin.gz` + `depth.json`.
 * Dequantizes `int8` rows strictly via `w[r, c] = q[r, c] * s[r]`.
 */
internal class MithiDepthMlp private constructor(
  private val heads: Array<HeadWeights>,
) {
  class HeadWeights(
    val w1: FloatArray,
    val w1Rows: Int,
    val w1Cols: Int,
    val b1: FloatArray,
    val w2: FloatArray,
    val w2Rows: Int,
    val w2Cols: Int,
    val b2: FloatArray,
    val emb: FloatArray,
    val embRows: Int,
    val embCols: Int,
  )

  fun sampleRow(
    h: FloatArray,
    writerTemp: Float,
    writerTopP: Float = 1.0f,
    prevP5: Int,
    prevE3: Int,
    allowBreath: Boolean,
    rng: Random,
  ): IntArray {
    val acc = h.copyOf()
    val row = IntArray(13)
    for (k in 0..12) {
      val hw = heads[k]
      val hidden = FloatArray(hw.w1Rows)
      for (r in 0 until hw.w1Rows) {
        var sum = hw.b1.getOrElse(r) { 0f }
        val base = r * hw.w1Cols
        for (c in 0 until hw.w1Cols) {
          sum += hw.w1[base + c] * acc[c]
        }
        hidden[r] = geluExact(sum)
      }
      val logits = FloatArray(hw.w2Rows)
      for (r in 0 until hw.w2Rows) {
        var sum = hw.b2.getOrElse(r) { 0f }
        val base = r * hw.w2Cols
        for (c in 0 until hw.w2Cols) {
          sum += hw.w2[base + c] * hidden[c]
        }
        logits[r] = sum
      }

      val a = when {
        k in 2..8 && row[1] == 0 -> if (k >= 4) 81 else 0
        k == 12 && !allowBreath -> 0
        else -> {
          val temp = if (k in 1..3) 0.0f else writerTemp
          val c = sampleLogits(logits, temp, writerTopP, rng)
          when (k) {
            4 -> (prevP5 + c - 80).coerceIn(0, 80)
            in 5..8 -> (row[k - 1] + c - 80).coerceIn(0, 80)
            9 -> (prevE3 + c - 64).coerceIn(0, 64)
            in 10..11 -> (row[k - 1] + c - 64).coerceIn(0, 64)
            else -> c
          }
        }
      }
      row[k] = a
      val embIdx = a.coerceIn(0, hw.embRows - 1)
      val embBase = embIdx * hw.embCols
      val accLen = minOf(acc.size, hw.embCols)
      for (d in 0 until accLen) {
        acc[d] += hw.emb[embBase + d]
      }
    }
    return row
  }

  companion object {
    private val INV_SQRT2 = 1.0 / sqrt(2.0)

    internal fun sampleLogits(logits: FloatArray, temp: Float, topP: Float = 1.0f, rng: Random): Int {
      if (logits.isEmpty()) return 0
      if (temp <= 1e-4f) {
        var bestIdx = 0
        var bestVal = Float.NEGATIVE_INFINITY
        for (i in logits.indices) {
          val v = logits[i]
          if (v.isFinite() && v > bestVal) {
            bestVal = v
            bestIdx = i
          }
        }
        return bestIdx
      }
      var maxL = Double.NEGATIVE_INFINITY
      val probs = DoubleArray(logits.size)
      for (i in logits.indices) {
        val v = if (logits[i].isFinite()) logits[i].toDouble() / temp.toDouble() else -1e9
        probs[i] = v
        if (v > maxL) maxL = v
      }
      var sumExp = 0.0
      for (i in probs.indices) {
        val e = exp(probs[i] - maxL)
        probs[i] = e
        sumExp += e
      }
      if (topP > 0f && topP < 0.9999f && sumExp > 0.0) {
        val inv = 1.0 / sumExp
        val sorted = probs.indices.sortedByDescending { probs[it] }
        var cum = 0.0
        var keptSum = 0.0
        val keep = BooleanArray(probs.size)
        for ((rank, idx) in sorted.withIndex()) {
          val p = probs[idx] * inv
          if (rank == 0 || cum < topP.toDouble()) {
            keep[idx] = true
            cum += p
            keptSum += probs[idx]
          }
        }
        var r = rng.nextDouble() * keptSum
        for (i in probs.indices) {
          if (!keep[i]) continue
          r -= probs[i]
          if (r <= 0.0) return i
        }
        return sorted.first()
      }
      var r = rng.nextDouble() * sumExp
      for (i in probs.indices) {
        r -= probs[i]
        if (r <= 0.0) return i
      }
      return probs.lastIndex
    }

    private fun geluExact(x: Float): Float {
      val xd = x.toDouble()
      return (0.5 * xd * (1.0 + erfApprox(xd * INV_SQRT2))).toFloat()
    }

    /** Abramowitz & Stegun 7.1.26 erf approximation (max error < 1.5e-7). */
    private fun erfApprox(x: Double): Double {
      val sign = if (x < 0.0) -1.0 else 1.0
      val ax = abs(x)
      val t = 1.0 / (1.0 + 0.3275911 * ax)
      val poly = (((((1.061405429 * t) - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592
      return sign * (1.0 - poly * t * exp(-ax * ax))
    }

    private class RawTensor(
      val name: String,
      var qData: ByteArray? = null,
      var qShape: IntArray = intArrayOf(),
      var sData: FloatArray? = null,
      var fData: FloatArray? = null,
      var fShape: IntArray = intArrayOf(),
    ) {
      fun toFloatArray(): Pair<FloatArray, IntArray> {
        fData?.let { return it to fShape }
        val q = checkNotNull(qData) { "Depth tensor '$name' missing both f and q parts" }
        val rows = qShape.getOrElse(0) { 1 }.coerceAtLeast(1)
        val cols = if (qShape.size >= 2) q.size / rows else q.size
        val s = sData
        val out = FloatArray(q.size)
        for (r in 0 until rows) {
          val scale = when {
            s == null || s.isEmpty() -> 1.0f
            s.size == 1 -> s[0]
            else -> s[r.coerceAtMost(s.lastIndex)]
          }
          val base = r * cols
          for (c in 0 until cols) {
            out[base + c] = q[base + c].toFloat() * scale
          }
        }
        return out to qShape
      }
    }

    fun load(depthBinGz: File, depthJsonFile: File): MithiDepthMlp {
      val bin = GZIPInputStream(BufferedInputStream(FileInputStream(depthBinGz), 64 * 1024)).use { it.readBytes() }
      val root = JSONObject(depthJsonFile.readText(Charsets.UTF_8))
      val tensorsArr = root.optJSONArray("tensors") ?: error("depth.json missing 'tensors' array")
      val byName = LinkedHashMap<String, RawTensor>()

      for (i in 0 until tensorsArr.length()) {
        val obj = tensorsArr.optJSONObject(i) ?: continue
        val name = obj.optString("name", "")
        if (name.isEmpty()) continue
        val part = obj.optString("part", "f")
        val dtype = obj.optString("dtype", "float32")
        val offset = obj.optInt("offset", 0)
        val shapeArr = obj.optJSONArray("shape") ?: JSONArray()
        val shape = IntArray(shapeArr.length()) { idx -> shapeArr.optInt(idx, 1) }
        val count = shape.fold(1) { acc, d -> acc * max(1, d) }
        val entry = byName.getOrPut(name) { RawTensor(name) }

        if (part == "q" || dtype == "int8") {
          require(offset + count <= bin.size) { "depth.bin overflow for $name (q)" }
          entry.qData = bin.copyOfRange(offset, offset + count)
          entry.qShape = shape
        } else {
          val nBytes = count * 4
          require(offset + nBytes <= bin.size) { "depth.bin overflow for $name ($part)" }
          val floats = FloatArray(count)
          ByteBuffer.wrap(bin, offset, nBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
          if (part == "s") {
            entry.sData = floats
          } else {
            entry.fData = floats
            entry.fShape = shape
          }
        }
      }

      fun findHeadTensor(k: Int, vararg tokens: String): Pair<FloatArray, IntArray> {
        val explicitHeadRegex = Regex("(?:^|[._/])(?:h|head|heads|layer|layers|step|steps|mlp)?[._/]?$k(?:[._/]|$)")
        for (tok in tokens) {
          val roleRegex = Regex("(?:^|[._/])${Regex.escape(tok)}(?:[._/]|$)")
          val matched = byName.entries.firstOrNull { (name, _) ->
            val low = name.lowercase(Locale.ROOT)
            val m = roleRegex.find(low) ?: return@firstOrNull false
            val withoutRole = low.removeRange(m.range)
            explicitHeadRegex.containsMatchIn(withoutRole)
          }
          if (matched != null) return matched.value.toFloatArray()
        }
        error(
          "depth.json missing head=$k role=${tokens.joinToString("/")} (available: ${byName.keys.take(16).joinToString(", ")})",
        )
      }

      val heads = Array(13) { k ->
        val (w1, w1Shape) = findHeadTensor(k, "w1", "fc1", "lin1", "l1", "0")
        val (b1, _) = findHeadTensor(k, "b1", "bias1", "fc1_b")
        val (w2, w2Shape) = findHeadTensor(k, "w2", "fc2", "lin2", "l2", "2")
        val (b2, _) = findHeadTensor(k, "b2", "bias2", "fc2_b")
        val (emb, embShape) = findHeadTensor(k, "emb", "embed", "embedding", "e")
        val w1Rows = w1Shape.getOrElse(0) { 1 }.coerceAtLeast(1)
        val w1Cols = if (w1Shape.size >= 2) w1.size / w1Rows else w1.size
        val w2Rows = w2Shape.getOrElse(0) { 1 }.coerceAtLeast(1)
        val w2Cols = if (w2Shape.size >= 2) w2.size / w2Rows else w2.size
        val embRows = embShape.getOrElse(0) { 1 }.coerceAtLeast(1)
        val embCols = if (embShape.size >= 2) emb.size / embRows else emb.size
        HeadWeights(w1, w1Rows, w1Cols, b1, w2, w2Rows, w2Cols, b2, emb, embRows, embCols)
      }
      return MithiDepthMlp(heads)
    }
  }
}

/**
 * Pure-Kotlin Mithi frontend reusing existing `EnglishOovG2p` (US English, `british=false`),
 * `HindiDevanagariG2p`, and `KokoroIpaMapper`. Zero eSpeak-NG / GPL code.
 */
internal class MithiFrontend(
  val vocab: Map<String, Long>,
  val pauseIds: Set<Long>,
) {
  private val vocabCodepoints: Set<Int> = vocab.keys
    .filter { it.codePointCount(0, it.length) == 1 }
    .map { it.codePointAt(0) }
    .toSet()

  val spaceId: Long = vocab[" "] ?: SPACE_ID_DEFAULT
  private val punctIds: Set<Long> = buildSet {
    for (ch in PUNCT_CHARS) {
      vocab[ch.toString()]?.let(::add)
    }
    add(BREATH_ID)
  }

  data class EncodedText(
    val encIds: LongArray,
    val tokenWords: IntArray,
    val words: List<String>,
    val nGroups: Int,
    val droppedTokens: List<String>,
  )

  fun encode(rawText: String, books: LoadedSpeechBooks?): EncodedText {
    val normText = preprocessText(rawText)
    val words = wordsOf(normText)
    val enWordFn: (String) -> String = { w ->
      if (books != null) {
        EnglishOovG2p.toKokoroIpaWithBooks(
          text = w,
          language = "en-US",
          books = books,
          supportedCodepoints = vocabCodepoints,
        )
      } else {
        EnglishOovG2p.toIpa(w, emptyMap(), vocabCodepoints)
      }
    }

    val ids = mutableListOf<Long>()
    val tokenWordsList = mutableListOf<Int>()
    val cleanedWords = ArrayList<String>(words.size)
    val dropped = linkedSetOf<String>()
    var lastWasSpace = true

    fun emitSymbol(sym: String, ownerWordIdx: Int) {
      val vid = vocab[sym]
      if (vid != null) {
        if (vid == spaceId) {
          if (!lastWasSpace) {
            ids += vid
            tokenWordsList += -1
            lastWasSpace = true
          }
        } else {
          ids += vid
          val tw = if (vid in punctIds) -1 else ownerWordIdx
          tokenWordsList += tw
          lastWasSpace = false
        }
      } else if (sym.length == 1 && sym[0].isWhitespace()) {
        if (!lastWasSpace) {
          ids += spaceId
          tokenWordsList += -1
          lastWasSpace = true
        }
      } else {
        dropped += sym
      }
    }

    fun emitIpaText(rawPiece: String, ownerWordIdx: Int) {
      if (rawPiece.isEmpty()) return
      var aliased = rawPiece
      for ((src, dst) in IPA_ALIASES) {
        aliased = aliased.replace(src, dst)
      }
      aliased = KokoroIpaMapper.standardIpaToKokoroEn(aliased, vocabCodepoints)
      var i = 0
      while (i < aliased.length) {
        val cp = aliased.codePointAt(i)
        i += Character.charCount(cp)
        val sym = String(Character.toChars(cp))
        emitSymbol(sym, ownerWordIdx)
      }
    }

    for (wIdx in words.indices) {
      val rawWord = words[wIdx]
      var leadEnd = 0
      while (leadEnd < rawWord.length && (rawWord[leadEnd] in PUNCT_CHARS || rawWord[leadEnd] == '\'')) {
        leadEnd++
      }
      var trailStart = rawWord.length
      while (trailStart > leadEnd && (rawWord[trailStart - 1] in PUNCT_CHARS || rawWord[trailStart - 1] == '\'')) {
        trailStart--
      }
      val leadPunct = rawWord.substring(0, leadEnd)
      val core = rawWord.substring(leadEnd, trailStart)
      val trailPunct = rawWord.substring(trailStart)
      cleanedWords += core.ifEmpty { rawWord }

      for (ch in leadPunct) {
        if (ch in PUNCT_CHARS) emitSymbol(ch.toString(), -1)
      }

      if (core.isNotEmpty()) {
        val runs = HindiDevanagariG2p.splitHinglishRuns(core, minLatinRunWords = 1)
        for ((rIdx, run) in runs.withIndex()) {
          val piece = if (run.isDevanagari) {
            HindiDevanagariG2p.toIpa(
              text = run.text,
              supportedCodepoints = vocabCodepoints,
              englishWordToIpa = enWordFn,
            )
          } else {
            enWordFn(run.text)
          }
          if (rIdx > 0 && piece.isNotBlank() && !lastWasSpace) {
            emitSymbol(" ", -1)
          }
          emitIpaText(piece, wIdx)
        }
      }

      for (ch in trailPunct) {
        if (ch in PUNCT_CHARS) emitSymbol(ch.toString(), -1)
      }

      if (wIdx < words.lastIndex && !lastWasSpace) {
        emitSymbol(" ", -1)
      }
    }

    while (ids.isNotEmpty() && ids.last() == spaceId) {
      ids.removeAt(ids.lastIndex)
      tokenWordsList.removeAt(tokenWordsList.lastIndex)
    }

    val encIds = LongArray(ids.size + 2)
    val tw = IntArray(ids.size + 2) { -1 }
    for (idx in ids.indices) {
      encIds[idx + 1] = ids[idx]
      tw[idx + 1] = tokenWordsList[idx]
    }
    val alignedGroups = tw.asSequence().filter { it >= 0 }.distinct().count()
    return EncodedText(
      encIds = encIds,
      tokenWords = tw,
      words = cleanedWords,
      nGroups = alignedGroups,
      droppedTokens = dropped.toList(),
    )
  }

  companion object {
    const val BREATH_ID = 7L
    const val SPACE_ID_DEFAULT = 16L
    private const val PUNCT_CHARS = ",.!?;:—…\"“”()"
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val WORD_OR_PUNCT_REGEX = Regex("[,.!?;:—…\"“”()]+|[^\\s,.!?;:—…\"“”()]+")
    private val INTRA_WORD_HYPHEN_REGEX = Regex("(?<=[\\p{L}\\p{N}])[-–](?=[\\p{L}\\p{N}])")
    private val CONSECUTIVE_MATRA_REGEX = Regex("([\\u093E-\\u094C\\u0901-\\u0903])\\1+")
    private val MATRA_BEFORE_NUKTA_REGEX = Regex("([\\u093E-\\u094C])\\u093C")
    private val ALL_CAPS_WORD_REGEX = Regex("\\b([A-Z]{4,})\\b")

    val IPA_ALIASES: Map<String, String> = mapOf(
      "ɭ" to "l",
      "ʉ" to "u",
      "\u0329" to "",
      "+" to "",
    )

    private val NUKTA_RESTORE_MAP = mapOf(
      "जरूर" to "ज़रूर", "जरूरी" to "ज़रूरी", "जरूरत" to "ज़रूरत",
      "जिंदगी" to "ज़िंदगी", "जिन्दगी" to "ज़िन्दगी", "ज्यादा" to "ज़्यादा",
      "जमीन" to "ज़मीन", "जमाने" to "ज़माने", "मजबूत" to "मज़बूत",
      "मजा" to "मज़ा", "मजे" to "मज़े", "फैसला" to "फ़ैसला",
      "सिर्फ" to "सिर्फ़", "साफ" to "साफ़", "फायदा" to "फ़ायदा",
      "फिल्म" to "फ़िल्म", "फोन" to "फ़ोन", "फीस" to "फ़ीस",
      "हफ्ता" to "हफ़्ता", "हफ्तों" to "हफ़्तों", "कागज" to "काग़ज़",
      "कानून" to "क़ानून", "खबर" to "ख़बर", "खबरें" to "ख़बरें",
      "खत्म" to "ख़त्म", "खास" to "ख़ास", "बाजार" to "बाज़ार",
      "हजार" to "हज़ार", "हजारों" to "हज़ारों", "चीज" to "चीज़",
      "चीजें" to "चीज़ें", "तेज" to "तेज़", "अंग्रेजी" to "अंग्रेज़ी",
      "नजर" to "नज़र", "आजाद" to "आज़ाद", "आजादी" to "आज़ादी",
      "रोज" to "रोज़", "रोजाना" to "रोज़ाना",
    )
    private val DEVA_WORD_REGEX = Regex("(?<![\\u0900-\\u097F])[\\u0900-\\u097F]+(?![\\u0900-\\u097F])")

    internal fun preprocessText(rawText: String): String {
      var t = rawText
        .replace('।', '.')
        .replace('॥', '.')
        .replace('\u00A0', ' ')
        .replace('–', '—')
      t = INTRA_WORD_HYPHEN_REGEX.replace(t, " ")
      t = t.replace(" - ", ", ")
      t = fixMatras(t)
      t = restoreNukta(t)
      t = applyMayaTitleCase(t)
      return t.replace(MULTI_SPACE_REGEX, " ").trim()
    }

    internal fun fixMatras(text: String): String {
      var t = Normalizer.normalize(text, Normalizer.Form.NFC)
        .replace("अा", "आ")
        .replace("अो", "ओ")
        .replace("अौ", "औ")
        .replace("अॉ", "ऑ")
        .replace("अे", "ए")
        .replace("एे", "ऐ")
        .replace("ाॅ", "ॉ")
        .replace("ाॉ", "ॉ")
        .replace("ाे", "ो")
        .replace("ाै", "ौ")
      t = MATRA_BEFORE_NUKTA_REGEX.replace(t, "\u093C$1")
      return CONSECUTIVE_MATRA_REGEX.replace(t, "$1")
    }

    internal fun restoreNukta(text: String): String =
      DEVA_WORD_REGEX.replace(text) { m ->
        val w = m.value
        if (w.any { it == '\u093C' || it in '\u0958'..'\u095F' }) w else NUKTA_RESTORE_MAP[w] ?: w
      }

    internal fun applyMayaTitleCase(text: String): String =
      ALL_CAPS_WORD_REGEX.replace(text) { m ->
        val w = m.groupValues[1]
        val vowels = w.count { it == 'A' || it == 'E' || it == 'I' || it == 'O' || it == 'U' }
        if (vowels >= 2) {
          w[0] + w.substring(1).lowercase(Locale.ROOT)
        } else {
          w
        }
      }

    fun wordsOf(normText: String): List<String> {
      val out = mutableListOf<String>()
      for (m in WORD_OR_PUNCT_REGEX.findAll(normText)) {
        val tok = m.value.trim()
        if (tok.isEmpty()) continue
        val isPunctOnly = tok.all { it in PUNCT_CHARS }
        if (isPunctOnly) {
          if (out.isNotEmpty()) out[out.lastIndex] = out.last() + tok
        } else {
          out += tok
        }
      }
      return out
    }

    fun fromConfigFiles(configFile: File, mithiJsonFile: File?): MithiFrontend {
      val cfgRoot = JSONObject(configFile.readText(Charsets.UTF_8))
      val vocabObj = cfgRoot.optJSONObject("kokoro")?.optJSONObject("vocab")
        ?: cfgRoot.optJSONObject("vocab")
        ?: error("config.json missing kokoro.vocab")
      val vocab = LinkedHashMap<String, Long>(vocabObj.length() + 2)
      val keys = vocabObj.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        vocab[k] = vocabObj.optLong(k, 0L)
      }
      vocab.putIfAbsent("⁂", BREATH_ID)

      val pauseIds = linkedSetOf<Long>()
      if (mithiJsonFile != null && mithiJsonFile.isFile) {
        runCatching {
          val m = JSONObject(mithiJsonFile.readText(Charsets.UTF_8))
          val arr = m.optJSONArray("pause_ids")
          if (arr != null) {
            for (i in 0 until arr.length()) pauseIds += arr.optLong(i, -1L)
          }
        }
      }
      pauseIds.remove(-1L)
      if (pauseIds.isEmpty()) {
        for (ch in ",.!?;:—… ") {
          vocab[ch.toString()]?.let(pauseIds::add)
        }
      }
      return MithiFrontend(vocab, pauseIds)
    }
  }
}
