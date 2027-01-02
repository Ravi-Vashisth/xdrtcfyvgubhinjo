package com.example.voicelab.engines

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.speech.FolioBooksLoader
import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.text.SpokenTextNormalizer
import com.example.voicelab.BakeoffAudio
import com.example.voicelab.BakeoffEngine
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Pure-Kotlin ONNX Runtime runner for `gnumanth/ninada` (`onnx_mobile/` iSTFTNet 24 kHz specialists)
 * strictly under `app/src/debug/`.
 *
 * Keeps at most ONE voice `.onnx` [OrtSession] resident in RAM at a time, switching cleanly
 * when the requested voice changes. Uses [SpokenTextNormalizer] + Ninada's exact native character
 * vocabularies (`hi`: 120 tokens, `en`: 102 tokens) with zero eSpeak-NG / GPL code.
 */
class NinadaEngine(
  private val context: Context,
  private val speed: Float = DEFAULT_SPEED,
) : BakeoffEngine {
  override val id: String = "ninada"
  override val sampleRateHz: Int = SAMPLE_RATE_HZ

  private data class CharVocab(
    val charToId: Map<String, Int>,
    val padId: Int,
    val blankId: Int,
    val numChars: Int,
  )

  private var modelDir: File? = null
  private var speechBooks: LoadedSpeechBooks? = null
  private var availableVoices: List<String> = emptyList()
  private var hiVocab: CharVocab = DEFAULT_HI_VOCAB
  private var enVocab: CharVocab = DEFAULT_EN_VOCAB

  private var envRef: OrtEnvironment? = null
  private var activeSession: OrtSession? = null
  private var activeVoiceKey: String = ""
  private var activeThreads: Int = 1

  @Volatile var lastDiagnostics: String = ""
    private set

  override fun diagnosticsSummary(): String = lastDiagnostics

  override suspend fun load(dir: File): Result<String> = withContext(Dispatchers.IO) {
    close()
    runCatching {
      val voices = listVoices(dir)
      require(voices.isNotEmpty()) { "No Ninada mobile voice .onnx files found in ${dir.name}/" }

      val loadedBooks = runCatching {
        val books = FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(context.applicationContext)
        SpokenTextNormalizer.installRuleBooks(
          abbrevEn = books.abbrevEn,
          abbrevHi = books.abbrevHi,
          acronyms = books.acronyms,
          hinglish = books.hinglishCore,
        )
        books
      }.getOrNull()

      val vocabsFile = File(dir, "vocabs.json")
      val parsedHi = if (vocabsFile.isFile && vocabsFile.length() > 0L) {
        parseVocabsJson(vocabsFile.readText(Charsets.UTF_8), "hi") ?: DEFAULT_HI_VOCAB
      } else {
        DEFAULT_HI_VOCAB
      }
      val parsedEn = if (vocabsFile.isFile && vocabsFile.length() > 0L) {
        parseVocabsJson(vocabsFile.readText(Charsets.UTF_8), "en") ?: DEFAULT_EN_VOCAB
      } else {
        DEFAULT_EN_VOCAB
      }

      val env = OrtEnvironment.getEnvironment()
      val threads = KokoroOrtEngine.recommendedThreadsForCores(Runtime.getRuntime().availableProcessors())

      modelDir = dir
      speechBooks = loadedBooks
      availableVoices = voices
      hiVocab = parsedHi
      enVocab = parsedEn
      envRef = env
      activeThreads = threads

      val initialVoice = voices.first()
      ensureVoiceSession(initialVoice)

      lastDiagnostics = "loaded: voices=${voices.size} hiTok=${parsedHi.numChars} enTok=${parsedEn.numChars} initial=$initialVoice speed=$speed threads=${threads}t"
      "Loaded Ninada Mobile (${voices.size} voices, 24 kHz, ${threads}t)"
    }
  }

  override suspend fun synthesize(
    text: String,
    voice: String,
    lang: String,
  ): BakeoffAudio = withContext(Dispatchers.IO) {
    val requested = voice.trim().lowercase(Locale.ROOT)
    val resolvedVoice = requested.takeIf { it in availableVoices }
      ?: availableVoices.firstOrNull()
      ?: error("NinadaEngine not loaded")

    val session = ensureVoiceSession(resolvedVoice)
    val env = checkNotNull(envRef) { "NinadaEngine ORT env not loaded" }

    val isEn = resolvedVoice.startsWith("en")
    val langCode = if (isEn) "en" else "hi"
    val locale = if (isEn) Locale.US else HINDI_LOCALE
    val vocab = if (isEn) enVocab else hiVocab
    val effRate = speed.coerceIn(0.45f, 2.5f)
    val scales = computeScales(isEn = isEn, speed = effRate)

    val tStart = System.nanoTime()
    var ttfaMs = -1L

    val normalizedRaw = SpokenTextNormalizer.stripLeadingListHyphens(
      SpokenTextNormalizer.normalize(
        rawText = text.trim(),
        locale = locale,
        preserveQuotes = false,
      ),
    )
    if (normalizedRaw.isEmpty()) {
      return@withContext quietFallbackAudio(resolvedVoice, (System.nanoTime() - tStart) / 1_000_000L, emptyList())
    }

    val normalized = if (!isEn) {
      DebugHinglishDevanagariHelper.transliterateResidualLatinToDevanagari(normalizedRaw, speechBooks)
    } else {
      normalizedRaw
    }
    if (normalized.isEmpty()) {
      return@withContext quietFallbackAudio(resolvedVoice, (System.nanoTime() - tStart) / 1_000_000L, emptyList())
    }

    val clauses = splitClauses(normalized, maxChars = MAX_CLAUSE_CHARS)
    if (clauses.isEmpty()) {
      return@withContext quietFallbackAudio(resolvedVoice, (System.nanoTime() - tStart) / 1_000_000L, emptyList())
    }

    val pauseMs = if (isEn) EN_CLAUSE_PAUSE_MS else HI_CLAUSE_PAUSE_MS
    val pauseSamples = ((pauseMs / 1000.0) / effRate * SAMPLE_RATE_HZ).roundToInt().coerceAtLeast(0)
    val audioChunks = ArrayList<FloatArray>(clauses.size)
    val droppedAll = LinkedHashSet<String>()
    var dcXPrev = 0f
    var dcYPrev = 0f
    var totalTokens = 0

    for (clause in clauses) {
      val cleaned = cleanStudioText(clause, langCode)
      if (cleaned.isEmpty()) continue
      val (rawIds, dropped) = encodeCleanedText(cleaned, vocab.charToId, vocab.padId)
      droppedAll += dropped
      val interleaved = interleaveBlank(rawIds, vocab.blankId)
      totalTokens += interleaved.size

      val rawWav = runInference(env, session, interleaved, scales)
      if (rawWav.isNotEmpty()) {
        val (dcBlocked, nextState) = applyDcBlocker1Pole(rawWav, r = DC_BLOCK_R, xPrev = dcXPrev, yPrev = dcYPrev)
        dcXPrev = nextState.first
        dcYPrev = nextState.second
        if (ttfaMs < 0L) ttfaMs = (System.nanoTime() - tStart) / 1_000_000L
        audioChunks += dcBlocked
      }
    }

    if (audioChunks.isEmpty()) {
      return@withContext quietFallbackAudio(
        resolvedVoice,
        if (ttfaMs >= 0L) ttfaMs else (System.nanoTime() - tStart) / 1_000_000L,
        droppedAll.toList(),
      )
    }

    val combined = concatWithPause(audioChunks, pauseSamples)
    val polished = polishAudio(combined, SAMPLE_RATE_HZ)

    var pMin = Float.POSITIVE_INFINITY
    var pMax = Float.NEGATIVE_INFINITY
    for (s in polished) {
      if (s.isFinite()) {
        if (s < pMin) pMin = s
        if (s > pMax) pMax = s
      }
    }
    if (!pMin.isFinite()) {
      pMin = 0f
      pMax = 0f
    }

    lastDiagnostics = String.format(
      Locale.ROOT,
      "ninada[%s %s rate=%.2f scales=%.3f,%.2f,%.3f] clauses=%d tok=%d dropped=%d[%s] pcm=%.4f..%.4f",
      resolvedVoice,
      langCode,
      effRate,
      scales[0],
      scales[1],
      scales[2],
      audioChunks.size,
      totalTokens,
      droppedAll.size,
      droppedAll.joinToString(""),
      pMin,
      pMax,
    )

    val totalMs = (System.nanoTime() - tStart) / 1_000_000L
    BakeoffAudio(
      samples = polished,
      voice = resolvedVoice,
      ttfaMs = if (ttfaMs >= 0L) ttfaMs else totalMs,
      droppedTokens = droppedAll.toList(),
    )
  }

  override fun close() {
    runCatching { activeSession?.close() }
    activeSession = null
    activeVoiceKey = ""
    envRef = null
    modelDir = null
    speechBooks = null
    availableVoices = emptyList()
  }

  private fun ensureVoiceSession(voiceKey: String): OrtSession {
    val existing = activeSession
    if (existing != null && activeVoiceKey == voiceKey) return existing

    // Explicitly close previous voice session first so only 1 ONNX model lives in RAM.
    runCatching { existing?.close() }
    activeSession = null
    activeVoiceKey = ""

    val dir = checkNotNull(modelDir) { "NinadaEngine modelDir not set" }
    val env = checkNotNull(envRef) { "NinadaEngine ORT env not set" }
    val onnxFile = File(dir, "$voiceKey.onnx")
    require(onnxFile.isFile && onnxFile.length() > 0L) { "Missing Ninada model ${onnxFile.name} in ${dir.name}/" }

    val session = OrtSession.SessionOptions().use { opts ->
      opts.setIntraOpNumThreads(activeThreads)
      opts.setInterOpNumThreads(1)
      opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      opts.setCPUArenaAllocator(false)
      opts.setMemoryPatternOptimization(false)
      env.createSession(onnxFile.absolutePath, opts)
    }
    activeSession = session
    activeVoiceKey = voiceKey
    return session
  }

  private fun runInference(
    env: OrtEnvironment,
    session: OrtSession,
    inputIds: LongArray,
    scales: FloatArray,
  ): FloatArray {
    var idsTensor: OnnxTensor? = null
    var scalesTensor: OnnxTensor? = null
    var res: OrtSession.Result? = null
    return try {
      idsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), longArrayOf(1L, inputIds.size.toLong()))
      scalesTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(scales), longArrayOf(scales.size.toLong()))
      val inputs = LinkedHashMap<String, OnnxTensor>(2).apply {
        put("input_ids", idsTensor)
        put("scales", scalesTensor)
      }
      res = session.run(inputs)
      val outTensor = res.get(0) as OnnxTensor
      val buf = outTensor.floatBuffer.duplicate()
      val out = FloatArray(buf.remaining())
      buf.get(out)
      out
    } finally {
      runCatching { res?.close() }
      runCatching { idsTensor?.close() }
      runCatching { scalesTensor?.close() }
    }
  }

  private fun concatWithPause(chunks: List<FloatArray>, pauseSamples: Int): FloatArray {
    if (chunks.size == 1) return chunks.first()
    val totalLen = chunks.sumOf { it.size } + pauseSamples * (chunks.size - 1)
    val out = FloatArray(totalLen)
    var pos = 0
    for ((idx, chunk) in chunks.withIndex()) {
      System.arraycopy(chunk, 0, out, pos, chunk.size)
      pos += chunk.size
      if (idx < chunks.lastIndex) pos += pauseSamples
    }
    return out
  }

  private fun quietFallbackAudio(
    voice: String,
    ttfaMs: Long,
    droppedTokens: List<String>,
  ): BakeoffAudio {
    lastDiagnostics = "ninada[$voice] fallback=quiet_100ms dropped=${droppedTokens.size}"
    return BakeoffAudio(
      samples = FloatArray(SAMPLE_RATE_HZ / 10),
      voice = voice,
      ttfaMs = ttfaMs,
      droppedTokens = droppedTokens,
    )
  }

  companion object {
    const val SAMPLE_RATE_HZ = 24_000
    const val DEFAULT_SPEED = 1.0f
    const val MAX_CLAUSE_CHARS = 220
    const val HI_PAD_ID = 0
    const val HI_BLANK_ID = 119
    const val HI_NUM_CHARS = 120
    const val EN_PAD_ID = 0
    const val EN_BLANK_ID = 101
    const val EN_NUM_CHARS = 102
    private const val DC_BLOCK_R = 0.9965f
    private const val EN_CLAUSE_PAUSE_MS = 165.0
    private const val HI_CLAUSE_PAUSE_MS = 60.0
    private const val EDGE_FADE_MS = 5
    private val HINDI_LOCALE: Locale = Locale.forLanguageTag("hi-IN")

    val ALLOWED_VOICES = listOf("hi_female", "hi", "en_female", "en")

    private val WHITESPACE_RE = Regex("\\s+")
    private val AUX_SYMBOLS_RE = Regex("[<>()\\[\\]\"]+")
    private val VEDIC_MARKS_RE = Regex("[\u0951-\u0954\u1CD0-\u1CFF]")
    private val SENTENCE_BOUNDARY_RE = Regex("([.!?।॥|]+)\\s+")
    private val CLAUSE_SPLIT_RE = Regex("(?<=[,;:])\\s+")
    private val NON_BREAKING_ABBREVS = setOf(
      "mr", "mrs", "ms", "dr", "prof", "st", "sr", "jr", "vs", "no", "rs", "etc",
    )

    // Exact char_to_id maps from gnumanth/ninada vocabs.json (v5.0.1, sample_rate=24000, hop_length=256).
    internal val HI_CHAR_TO_ID: Map<String, Int> = mapOf(
      "!" to 1, "\u00a1" to 2, "-" to 7, "." to 8, ":" to 9, ";" to 10, "\u00bf" to 11,
      "\u096e" to 14, "\u0922" to 15, "\u0940" to 16, "\u096b" to 17, "\u0942" to 18, ")" to 19,
      "\u092c" to 20, "\u0916" to 21, "\u201d" to 22, "\u0902" to 23, "\u0928" to 24, "\u095a" to 25,
      "\u0901" to 26, "\u0958" to 27, "\u0919" to 28, "\u0924" to 29, "1" to 30, "\u0964" to 31,
      "\u0935" to 32, "2" to 33, "\u091f" to 34, "(" to 35, "\u0911" to 36, "\u0913" to 37,
      "\u0917" to 38, "\u093c" to 39, "\u092b" to 40, "\u091c" to 41, "9" to 42, "\u094d" to 43,
      "\u0925" to 44, "\u0941" to 45, "\u0959" to 46, "\u0966" to 47, "\u091b" to 48, "\u091e" to 49,
      "\u0921" to 50, "5" to 51, "\u095c" to 52, "\u0914" to 53, "\u0967" to 54, "\u0948" to 55,
      "\u091a" to 56, "\u095e" to 57, "\u0930" to 58, "\u0923" to 59, "?" to 60, "\u0950" to 61,
      "\u0968" to 62, "\u0932" to 63, "\u0960" to 64, "\u0926" to 65, "\u095f" to 66, "\u092e" to 67,
      "\u2018" to 68, "\u2013" to 69, "\"" to 70, "6" to 71, "\u092d" to 72, "\u0949" to 73,
      "7" to 74, "\u2019" to 75, "\u0908" to 76, "\u092f" to 77, "\u096a" to 78, "\u096d" to 79,
      "\u0907" to 80, "\u0936" to 81, "\u094b" to 82, "\u0920" to 83, "3" to 84, "\u096f" to 85,
      "\u0909" to 86, "\u201c" to 87, "\u095b" to 88, "\u0937" to 89, "\u0969" to 90, "\u093f" to 91,
      "\u094c" to 92, "4" to 93, "\u090a" to 94, "\u0903" to 95, "\u0939" to 96, "\u095d" to 97,
      "\u090b" to 98, "\u0905" to 99, "\u0945" to 100, "\u0906" to 101, "\u0910" to 102, "\u090f" to 103,
      "0" to 104, "\u0915" to 105, "\u096c" to 106, "\u0918" to 107, "\u091d" to 108, "\u0927" to 109,
      "\u0938" to 110, "," to 111, "'" to 112, "\u0943" to 113, "\u092a" to 114, "\u0947" to 115,
      " " to 116, "8" to 117, "\u093e" to 118,
    )

    internal val EN_CHAR_TO_ID: Map<String, Int> = mapOf(
      "!" to 1, "\u00a1" to 2, "-" to 7, "." to 8, ":" to 9, ";" to 10, "\u00bf" to 11,
      "\u00e2" to 14, "," to 15, "p" to 16, "G" to 17, "Y" to 18, "I" to 19, "&" to 20,
      "\u201c" to 21, "U" to 22, "S" to 23, "7" to 24, "(" to 25, "9" to 26, "\u2026" to 27,
      "Z" to 28, "\u2013" to 29, "v" to 30, "1" to 31, "y" to 32, "a" to 33, "d" to 34,
      "H" to 35, "N" to 36, "D" to 37, "`" to 38, "@" to 39, "l" to 40, "w" to 41,
      "\u201d" to 42, "8" to 43, "0" to 44, "t" to 45, "i" to 46, "?" to 47, "4" to 48,
      "2" to 49, "m" to 50, "O" to 51, "g" to 52, "C" to 53, "E" to 54, "_" to 55,
      "X" to 56, "R" to 57, "M" to 58, "z" to 59, "\ufe0f" to 60, "k" to 61, "3" to 62,
      "\u2018" to 63, "V" to 64, "e" to 65, "P" to 66, "5" to 67, "j" to 68, "\u00e8" to 69,
      "\"" to 70, "r" to 71, "K" to 72, "#" to 73, "F" to 74, "\u2019" to 75, ")" to 76,
      "s" to 77, "c" to 78, "Q" to 79, "'" to 80, "J" to 81, "\u00f4" to 82, "f" to 83,
      "q" to 84, " " to 85, "x" to 86, "A" to 87, "\u00bb" to 88, "b" to 89, "T" to 90,
      "o" to 91, "u" to 92, "h" to 93, "n" to 94, "B" to 95, "W" to 96, "L" to 97,
      "6" to 98, "\u00e0" to 99, "\u00e9" to 100,
    )

    private val DEFAULT_HI_VOCAB = CharVocab(HI_CHAR_TO_ID, HI_PAD_ID, HI_BLANK_ID, HI_NUM_CHARS)
    private val DEFAULT_EN_VOCAB = CharVocab(EN_CHAR_TO_ID, EN_PAD_ID, EN_BLANK_ID, EN_NUM_CHARS)

    private val DEV_CONSONANTS: Set<Char> =
      ((0x0915..0x0939).map { it.toChar() } + listOf('\u0931', '\u0934', '\u0929')).toSet()
    private val DEV_VOWELS_INDEP: Set<Char> =
      ((0x0904..0x0914).map { it.toChar() } + listOf('\u0960', '\u090C')).toSet()
    private val DEV_MATRAS: Set<Char> =
      ((0x093E..0x094C).map { it.toChar() } + listOf('\u0944', '\u0962', '\u0963')).toSet()
    private const val VIRAMA = '\u094D'
    private const val ANUSVARA = '\u0902'
    private const val VISARGA = '\u0903'

    private val IAST_CONSONANTS: List<Pair<String, String>> = listOf(
      "k\u1E63" to "\u0915\u094D\u0937", "j\u00F1" to "\u091C\u094D\u091E",
      "kh" to "\u0916", "gh" to "\u0918", "\u1E45" to "\u0919",
      "ch" to "\u091B", "jh" to "\u091D", "\u00F1" to "\u091E",
      "\u1E6Dh" to "\u0920", "\u1E0Dh" to "\u0922", "\u1E47" to "\u0923", "\u1E6D" to "\u091F", "\u1E0D" to "\u0921",
      "th" to "\u0925", "dh" to "\u0927",
      "ph" to "\u092B", "bh" to "\u092D",
      "\u015B" to "\u0936", "\u1E63" to "\u0937", "\u1E3B" to "\u0934", "\u1E37" to "\u0933", "\u1E5F" to "\u0931", "\u1E49" to "\u0929",
      "k" to "\u0915", "g" to "\u0917", "c" to "\u091A", "j" to "\u091C",
      "t" to "\u0924", "d" to "\u0926", "n" to "\u0928",
      "p" to "\u092A", "b" to "\u092C", "m" to "\u092E",
      "y" to "\u092F", "r" to "\u0930", "l" to "\u0932", "v" to "\u0935", "w" to "\u0935",
      "s" to "\u0938", "h" to "\u0939",
    )

    private val IAST_VOWELS: List<Triple<String, String, String>> = listOf(
      Triple("ai", "\u0910", "\u0948"), Triple("au", "\u0914", "\u094C"),
      Triple("\u0101", "\u0906", "\u093E"), Triple("\u012B", "\u0908", "\u0940"), Triple("\u016B", "\u090A", "\u0942"),
      Triple("\u1E5D", "\u0960", "\u0944"), Triple("\u1E5B", "\u090B", "\u0943"),
      Triple("\u0113", "\u090F", "\u0947"), Triple("\u014D", "\u0913", "\u094B"),
      Triple("a", "\u0905", ""), Triple("i", "\u0907", "\u093F"), Triple("u", "\u0909", "\u0941"),
      Triple("e", "\u090F", "\u0947"), Triple("o", "\u0913", "\u094B"),
    )

    private val EN_ONES = arrayOf(
      "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
      "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
      "seventeen", "eighteen", "nineteen",
    )
    private val EN_TENS = arrayOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    private val EN_ORD_MAP = mapOf(
      "one" to "first", "two" to "second", "three" to "third", "five" to "fifth",
      "eight" to "eighth", "nine" to "ninth", "twelve" to "twelfth",
    )
    private val EN_ABBREVS: List<Pair<Regex, String>> = listOf(
      Regex("\\bmrs\\.", RegexOption.IGNORE_CASE) to "missus",
      Regex("\\bmr\\.", RegexOption.IGNORE_CASE) to "mister",
      Regex("\\bms\\.", RegexOption.IGNORE_CASE) to "miss",
      Regex("\\bdr\\.", RegexOption.IGNORE_CASE) to "doctor",
      Regex("\\bprof\\.", RegexOption.IGNORE_CASE) to "professor",
      Regex("\\bst\\.", RegexOption.IGNORE_CASE) to "saint",
      Regex("\\bvs\\.", RegexOption.IGNORE_CASE) to "versus",
      Regex("\\binc\\.", RegexOption.IGNORE_CASE) to "incorporated",
      Regex("\\bcorp\\.", RegexOption.IGNORE_CASE) to "corporation",
      Regex("\\bltd\\.", RegexOption.IGNORE_CASE) to "limited",
      Regex("\\bco\\.", RegexOption.IGNORE_CASE) to "company",
      Regex("\\bjr\\.", RegexOption.IGNORE_CASE) to "junior",
      Regex("\\bsr\\.", RegexOption.IGNORE_CASE) to "senior",
      Regex("\\bdept\\.", RegexOption.IGNORE_CASE) to "department",
      Regex("\\buniv\\.", RegexOption.IGNORE_CASE) to "university",
      Regex("\\bno\\.", RegexOption.IGNORE_CASE) to "number",
      Regex("\\bapprox\\.", RegexOption.IGNORE_CASE) to "approximately",
      Regex("\\betc\\.", RegexOption.IGNORE_CASE) to "et cetera",
      Regex("\\be\\.g\\.", RegexOption.IGNORE_CASE) to "for example",
      Regex("\\bi\\.e\\.", RegexOption.IGNORE_CASE) to "that is",
      Regex("\\brs\\.", RegexOption.IGNORE_CASE) to "rupees",
      Regex("\\bcached\\b", RegexOption.IGNORE_CASE) to "cashed",
      Regex("\\bcaches\\b", RegexOption.IGNORE_CASE) to "cashes",
      Regex("\\bcaching\\b", RegexOption.IGNORE_CASE) to "cashing",
      Regex("\\bcache\\b", RegexOption.IGNORE_CASE) to "cash",
    )

    fun listVoices(dir: File): List<String> =
      ALLOWED_VOICES.filter { v ->
        File(dir, "$v.onnx").let { it.isFile && it.length() > 0L }
      }

    fun isInstalled(dir: File): Boolean = listVoices(dir).isNotEmpty()

    private fun parseVocabsJson(jsonText: String, lang: String): CharVocab? =
      runCatching {
        val root = JSONObject(jsonText)
        val langObj = root.optJSONObject("languages")?.optJSONObject(lang) ?: return null
        val c2iObj = langObj.optJSONObject("char_to_id") ?: return null
        val map = LinkedHashMap<String, Int>(c2iObj.length())
        val keys = c2iObj.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          if (k == "<PAD>" || k == "<BLNK>") continue
          map[k] = c2iObj.getInt(k)
        }
        val padId = langObj.optInt("pad_id", 0)
        val blankId = langObj.optInt("blank_id", if (lang == "en") EN_BLANK_ID else HI_BLANK_ID)
        val numChars = langObj.optInt("num_chars", if (lang == "en") EN_NUM_CHARS else HI_NUM_CHARS)
        CharVocab(map, padId, blankId, numChars)
      }.getOrNull()

    internal fun computeScales(isEn: Boolean, speed: Float): FloatArray {
      val effRate = speed.coerceIn(0.45f, 2.5f)
      val effNoise = if (isEn) 0.56f else 0.40f
      val effNoiseDp = if (isEn) min(0.80f, effNoise * 1.10f) else 0.0f
      return floatArrayOf(1.0f / effRate, effNoise, effNoiseDp)
    }

    internal fun enIntToWords(n: Long): String {
      if (n < 0L) return "minus " + enIntToWords(-n)
      if (n < 20L) return EN_ONES[n.toInt()]
      if (n < 100L) {
        val t = (n / 10L).toInt()
        val r = (n % 10L).toInt()
        return if (r == 0) EN_TENS[t] else "${EN_TENS[t]} ${EN_ONES[r]}"
      }
      if (n < 1000L) {
        val h = (n / 100L).toInt()
        val r = n % 100L
        return if (r == 0L) "${EN_ONES[h]} hundred" else "${EN_ONES[h]} hundred ${enIntToWords(r)}"
      }
      if (n in 1900L..2099L && n % 100L != 0L && n !in 2001L..2009L) {
        val hi = n / 100L
        val lo = n % 100L
        val loStr = if (lo < 10L) "oh ${EN_ONES[lo.toInt()]}" else enIntToWords(lo)
        return "${enIntToWords(hi)} $loStr"
      }
      if (n < 1_000_000L) {
        val k = n / 1000L
        val r = n % 1000L
        return if (r == 0L) "${enIntToWords(k)} thousand" else "${enIntToWords(k)} thousand ${enIntToWords(r)}"
      }
      if (n < 1_000_000_000L) {
        val m = n / 1_000_000L
        val r = n % 1_000_000L
        return if (r == 0L) "${enIntToWords(m)} million" else "${enIntToWords(m)} million ${enIntToWords(r)}"
      }
      if (n < 1_000_000_000_000L) {
        val b = n / 1_000_000_000L
        val r = n % 1_000_000_000L
        return if (r == 0L) "${enIntToWords(b)} billion" else "${enIntToWords(b)} billion ${enIntToWords(r)}"
      }
      return n.toString().map { EN_ONES[it - '0'] }.joinToString(" ")
    }

    internal fun enOrdinalToWords(n: Long): String {
      val words = enIntToWords(n).split(" ").toMutableList()
      val last = words.last()
      words[words.lastIndex] = EN_ORD_MAP[last]
        ?: if (last.endsWith("y")) last.dropLast(1) + "ieth" else last + "th"
      return words.joinToString(" ")
    }

    internal fun normalizeEnglishText(raw: String): String {
      var t = raw
      t = t.replace(Regex("(?<=\\d)\\s*kHz\\b", RegexOption.IGNORE_CASE), " kilohertz")
      t = t.replace(Regex("(?<=\\d)\\s*MHz\\b", RegexOption.IGNORE_CASE), " megahertz")
      t = t.replace(Regex("(?<=\\d)\\s*GHz\\b", RegexOption.IGNORE_CASE), " gigahertz")
      t = t.replace(Regex("\\bkHz\\b", RegexOption.IGNORE_CASE), "kilohertz")
      t = t.replace(Regex("\\bMHz\\b", RegexOption.IGNORE_CASE), "megahertz")
      t = t.replace(Regex("\\bGHz\\b", RegexOption.IGNORE_CASE), "gigahertz")
      t = t.replace(Regex("(?<=\\d)\\s*Hz\\b", RegexOption.IGNORE_CASE), " hertz")
      t = t.replace(Regex("(?<=\\d)\\s*ms\\b", RegexOption.IGNORE_CASE), " milliseconds")
      t = t.replace(Regex("(?<=\\d)\\s*MB\\b", RegexOption.IGNORE_CASE), " megabytes")
      t = t.replace(Regex("(?<=\\d)\\s*GB\\b", RegexOption.IGNORE_CASE), " gigabytes")
      t = t.replace(Regex("(?<=\\d)\\s*KB\\b", RegexOption.IGNORE_CASE), " kilobytes")
      t = Regex("\\b(\\d{1,12})(st|nd|rd|th)\\b", RegexOption.IGNORE_CASE).replace(t) { m ->
        enOrdinalToWords(m.groupValues[1].toLong())
      }
      t = t.replace(Regex("([a-z])([A-Z])"), "$1 $2")
      t = t.replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1 $2")
      t = t.replace(Regex("([A-Za-z])(\\d)"), "$1 $2")
      t = t.replace(Regex("(\\d)([A-Za-z])"), "$1 $2")
      for ((pat, rep) in EN_ABBREVS) {
        t = pat.replace(t, rep)
      }
      // Collapse single-letter initials (e.g., "R. K. Sharma" -> "R K Sharma") to avoid artificial pauses.
      t = t.replace(Regex("""\b([A-Z])\.\s+(?=[A-Z]\.)"""), "$1 ")
      t = t.replace(Regex("""\b([A-HJ-Z])\.\s+(?=[A-Z][a-z]+)"""), "$1 ")
      t = t.replace(Regex("(?<=\\d),(?=\\d{3}\\b)"), "")
      t = Regex("([\\$€₹])(\\d+)\\.(\\d{2})\\b").replace(t) { m ->
        val sym = m.groupValues[1]
        val whole = m.groupValues[2].toLong()
        val sub = m.groupValues[3].toLong()
        val (cSing, cPlur, sSing, sPlur) = when (sym) {
          "$" -> listOf("dollar", "dollars", "cent", "cents")
          "€" -> listOf("euro", "euros", "cent", "cents")
          else -> listOf("rupee", "rupees", "paise", "paise")
        }
        val parts = mutableListOf<String>()
        if (whole > 0L || sub == 0L) {
          parts += "${enIntToWords(whole)} ${if (whole == 1L) cSing else cPlur}"
        }
        if (sub > 0L) {
          val subName = if (sub == 1L) sSing else sPlur
          parts += if (parts.isNotEmpty()) "and ${enIntToWords(sub)} $subName" else "${enIntToWords(sub)} $subName"
        }
        parts.joinToString(" ")
      }
      t = Regex("([\\$€₹])(\\d+)\\b").replace(t) { m ->
        val sym = m.groupValues[1]
        val value = m.groupValues[2].toLong()
        val (cSing, cPlur) = when (sym) {
          "$" -> "dollar" to "dollars"
          "€" -> "euro" to "euros"
          else -> "rupee" to "rupees"
        }
        "${enIntToWords(value)} ${if (value == 1L) cSing else cPlur}"
      }
      t = t.replace("&", " and ")
        .replace("%", " percent ")
        .replace("₹", " rupees ")
        .replace("$", " dollars ")
        .replace("€", " euros ")
      t = Regex("\\b\\d+(?:\\.\\d+)+\\b").replace(t) { m ->
        val parts = m.value.split(".")
        if (parts.size == 2) {
          val whole = enIntToWords(parts[0].toLong())
          val frac = parts[1].map { EN_ONES[it - '0'] }.joinToString(" ")
          "$whole point $frac"
        } else {
          parts.joinToString(" point ") { p ->
            when {
              p == "0" -> "zero"
              p.length > 1 && p.startsWith("0") -> p.map { EN_ONES[it - '0'] }.joinToString(" ")
              else -> enIntToWords(p.toLong())
            }
          }
        }
      }
      t = Regex("\\b(\\d{1,12})\\b").replace(t) { m ->
        enIntToWords(m.groupValues[1].toLong())
      }
      return t
    }

    internal fun iastToDevanagari(text: String): String {
      var s = Normalizer.normalize(text.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)
      s = s.replace(Regex("o\u1E41"), "\u0913\u092E\u094D")
      s = s.replace(Regex("\\bom\\b"), "\u0913\u092E\u094D")
      val out = StringBuilder(s.length)
      var i = 0
      var prevCons = false
      while (i < s.length) {
        val ch = s[i]
        if (ch.isWhitespace()) {
          if (prevCons) {
            out.append(VIRAMA)
            prevCons = false
          }
          out.append(' ')
          i++
          continue
        }
        if (ch == '|' || ch == '/') {
          if (prevCons) {
            out.append(VIRAMA)
            prevCons = false
          }
          if (i + 1 < s.length && s[i + 1] == ch) {
            out.append('\u0965')
            i += 2
          } else {
            out.append('\u0964')
            i++
          }
          continue
        }
        if (ch == '\'' || ch == '\u2019') {
          out.append('\u093D')
          prevCons = false
          i++
          continue
        }
        if (ch == '\u1E41' || ch == '\u1E43') {
          out.append(ANUSVARA)
          prevCons = false
          i++
          continue
        }
        if (ch == '\u1E25') {
          out.append(VISARGA)
          prevCons = false
          i++
          continue
        }
        var matched = false
        for ((rom, indep, matra) in IAST_VOWELS) {
          if (s.startsWith(rom, i)) {
            if (prevCons) {
              if (matra.isNotEmpty()) out.append(matra)
            } else {
              out.append(indep)
            }
            prevCons = false
            i += rom.length
            matched = true
            break
          }
        }
        if (matched) continue
        for ((rom, dev) in IAST_CONSONANTS) {
          if (s.startsWith(rom, i)) {
            if (prevCons) out.append(VIRAMA)
            out.append(dev)
            prevCons = true
            i += rom.length
            matched = true
            break
          }
        }
        if (matched) continue
        if (prevCons) {
          out.append(VIRAMA)
          prevCons = false
        }
        if (ch in "-,.") out.append('-') else if (ch.isDigit()) out.append(ch)
        i++
      }
      if (prevCons) out.append(VIRAMA)
      return out.toString()
    }

    internal fun deleteHindiSchwaWord(word: String): String {
      val leadMatch = Regex("^[^\\w\u0900-\u097F]+").find(word)
      val lead = leadMatch?.value.orEmpty()
      val trailMatch = Regex("[^\\w\u0900-\u097F]+$").find(word)
      val trail = trailMatch?.value.orEmpty()
      if (lead.length + trail.length >= word.length) return word
      val core = word.substring(lead.length, word.length - trail.length)
      if (core.isEmpty()) return word

      data class Tok(
        val ch: Char,
        val nukta: Boolean,
        val isC: Boolean,
        val isV: Boolean,
        val isM: Boolean,
        val isVir: Boolean,
        var hasSchwa: Boolean = false,
        var deleteSchwa: Boolean = false,
      )

      val tokens = ArrayList<Tok>(core.length)
      var i = 0
      while (i < core.length) {
        val c = core[i]
        val hasNukta = i + 1 < core.length && core[i + 1] == '\u093C'
        tokens += Tok(
          ch = c,
          nukta = hasNukta,
          isC = c in DEV_CONSONANTS,
          isV = c in DEV_VOWELS_INDEP,
          isM = c in DEV_MATRAS,
          isVir = c == VIRAMA,
        )
        i += if (hasNukta) 2 else 1
      }

      for (idx in tokens.indices) {
        val t = tokens[idx]
        if (t.isC) {
          val next = tokens.getOrNull(idx + 1)
          if (next != null && (next.isVir || next.isM)) {
            t.hasSchwa = false
          } else {
            t.hasSchwa = true
          }
        }
      }

      val totalNuclei = tokens.count { it.isV || it.isM || it.hasSchwa }
      if (totalNuclei <= 1) return word

      var lastCIdx = -1
      for (idx in tokens.lastIndex downTo 0) {
        if (tokens[idx].isC) {
          lastCIdx = idx
          break
        } else if (tokens[idx].isV || tokens[idx].isM) {
          break
        }
      }
      if (lastCIdx >= 0 && tokens[lastCIdx].hasSchwa) {
        if (!(lastCIdx > 0 && tokens[lastCIdx - 1].isVir)) {
          tokens[lastCIdx].hasSchwa = false
          tokens[lastCIdx].deleteSchwa = true
        }
      }

      val firstNucleus = tokens.indexOfFirst { it.isV || it.isM || it.hasSchwa }
      for (idx in tokens.lastIndex downTo 0) {
        val t = tokens[idx]
        if (!t.hasSchwa || t.ch == '\u0939') continue
        if (firstNucleus >= 0 && idx <= firstNucleus) continue
        if (idx > 0 && tokens[idx - 1].isVir) continue
        if (idx >= 2 && tokens[idx - 2].isVir) continue
        if (idx + 2 < tokens.size && tokens[idx + 2].isVir) continue
        val hasPrecV = (0 until idx).any { p -> tokens[p].isV || tokens[p].isM || tokens[p].hasSchwa }
        if (!hasPrecV) continue
        val follC = ((idx + 1) until tokens.size).firstOrNull { f -> tokens[f].isC }
        val hasFollCv = follC != null && follC + 1 < tokens.size && (tokens[follC + 1].isM || tokens[follC + 1].isV)
        if (hasFollCv) {
          t.hasSchwa = false
          t.deleteSchwa = true
        }
      }

      val out = StringBuilder(core.length + 2)
      for (t in tokens) {
        out.append(t.ch)
        if (t.nukta) out.append('\u093C')
        if (t.deleteSchwa) out.append(VIRAMA)
      }
      return lead + out.toString() + trail
    }

    internal fun deleteHindiSchwa(text: String): String =
      text.split(" ").joinToString(" ") { deleteHindiSchwaWord(it) }

    internal fun cleanStudioText(text: String, lang: String): String {
      var t = Normalizer.normalize(text, Normalizer.Form.NFC).trim()
      if (t.isEmpty()) return ""
      if (lang == "en") {
        t = normalizeEnglishText(t)
      } else {
        val hasDevanagari = t.any { it.code in 0x0900..0x097F }
        if (!hasDevanagari) {
          t = deleteHindiSchwa(iastToDevanagari(t))
            .replace(Regex("[\u0964\u0965|.,;:!?]+"), " ")
            .replace(WHITESPACE_RE, " ")
            .trim()
        }
        t = VEDIC_MARKS_RE.replace(t, "")
        t = t.replace("||", "।").replace("|", "।").replace("।।", "।")
      }
      t = t.replace("\u200C", "").replace("\u200D", "").replace("\uFEFF", "")
      t = t.replace("“", "\"")
        .replace("”", "\"")
        .replace("‘", "'")
        .replace("’", "'")
        .replace("–", " ")
        .replace("—", ", ")
        .replace("…", ".")
        .replace(";", ",")
        .replace(":", ",")
        .replace("-", " ")
      if (lang == "en") {
        t = t.replace("॥", ".").replace("।", ".")
      } else {
        t = t.replace("॥", "।")
      }
      t = t.lowercase(Locale.ROOT)
      t = AUX_SYMBOLS_RE.replace(t, "")
      t = WHITESPACE_RE.replace(t, " ").trim()
      return t
    }

    internal fun encodeCleanedText(
      cleaned: String,
      charToId: Map<String, Int>,
      padId: Int,
    ): Pair<IntArray, List<String>> {
      val ids = ArrayList<Int>(cleaned.length)
      val dropped = LinkedHashSet<String>()
      var i = 0
      while (i < cleaned.length) {
        val cp = cleaned.codePointAt(i)
        val ch = String(Character.toChars(cp))
        val id = charToId[ch]
        if (id != null) {
          ids += id
        } else if (!Character.isWhitespace(cp)) {
          dropped += ch
        }
        i += Character.charCount(cp)
      }
      if (ids.isEmpty()) {
        ids += (charToId[" "] ?: padId)
      }
      return ids.toIntArray() to dropped.toList()
    }

    internal fun interleaveBlank(rawIds: IntArray, blankId: Int): LongArray {
      val out = LongArray(rawIds.size * 2 + 1)
      out[0] = blankId.toLong()
      for (i in rawIds.indices) {
        out[i * 2 + 1] = rawIds[i].toLong()
        out[i * 2 + 2] = blankId.toLong()
      }
      return out
    }

    internal fun splitClauses(text: String, maxChars: Int = MAX_CLAUSE_CHARS): List<String> {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) return emptyList()
      val out = mutableListOf<String>()
      val sentences = splitSentencesRespectingInitials(trimmed)
      for (s in sentences) {
        if (s.length <= maxChars) {
          out += s
        } else {
          val parts = s.split(CLAUSE_SPLIT_RE).map { it.trim() }.filter { it.isNotEmpty() }
          var buf = StringBuilder()
          for (p in parts) {
            if (p.length > maxChars) {
              if (buf.isNotEmpty()) {
                out += buf.toString()
                buf = StringBuilder()
              }
              var start = 0
              while (start < p.length) {
                var end = min(start + maxChars, p.length)
                if (end < p.length) {
                  val sp = p.lastIndexOf(' ', end)
                  if (sp > start) end = sp
                }
                val chunk = p.substring(start, end).trim()
                if (chunk.isNotEmpty()) out += chunk
                start = end
                while (start < p.length && p[start].isWhitespace()) start++
              }
            } else if (buf.isEmpty()) {
              buf.append(p)
            } else if (buf.length + 1 + p.length <= maxChars) {
              buf.append(' ').append(p)
            } else {
              out += buf.toString()
              buf = StringBuilder(p)
            }
          }
          if (buf.isNotEmpty()) out += buf.toString()
        }
      }
      return out
    }

    private fun splitSentencesRespectingInitials(text: String): List<String> {
      val sentences = mutableListOf<String>()
      var start = 0
      for (match in SENTENCE_BOUNDARY_RE.findAll(text)) {
        val punct = match.groupValues[1]
        val punctStart = match.range.first
        if (punct == ".") {
          var wordEnd = punctStart
          var wordStart = wordEnd
          while (wordStart > 0 && text[wordStart - 1].isLetter()) wordStart--
          val prevWord = if (wordStart < wordEnd) text.substring(wordStart, wordEnd) else ""
          val isSingleInitial = prevWord.length == 1 && prevWord[0] in 'A'..'Z' && prevWord[0] != 'I'
          val isAbbrev = prevWord.lowercase(Locale.ROOT) in NON_BREAKING_ABBREVS
          if (isSingleInitial || isAbbrev) continue
        }
        val segEnd = match.groupValues[1].length + punctStart
        val seg = text.substring(start, segEnd).trim()
        if (seg.isNotEmpty()) sentences += seg
        start = match.range.last + 1
      }
      if (start < text.length) {
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) sentences += tail
      }
      return sentences
    }

    internal fun applyDcBlocker1Pole(
      pcm: FloatArray,
      r: Float = DC_BLOCK_R,
      xPrev: Float = 0f,
      yPrev: Float = 0f,
    ): Pair<FloatArray, Pair<Float, Float>> {
      if (pcm.isEmpty()) return pcm to (xPrev to yPrev)
      val out = FloatArray(pcm.size)
      var xp = xPrev
      var yp = yPrev
      for (i in pcm.indices) {
        val xn = if (pcm[i].isFinite()) pcm[i] else 0f
        val yn = xn - xp + r * yp
        out[i] = if (yn.isFinite()) yn else 0f
        xp = xn
        yp = out[i]
      }
      return out to (xp to yp)
    }

    internal fun polishAudio(pcm: FloatArray, sampleRateHz: Int = SAMPLE_RATE_HZ): FloatArray {
      if (pcm.isEmpty()) return pcm
      val centered = DebugAudioPolish.removeDcOffset(pcm)
      val trimmed = DebugAudioPolish.trimEdgeSilence(
        samples = centered,
        sampleRateHz = sampleRateHz,
        threshold = DebugAudioPolish.DEFAULT_SILENCE_THRESHOLD,
        maxLeadMs = 80,
        targetLeadMs = 40,
        maxTrailMs = 200,
        targetTrailMs = 120,
      )
      val scaled = DebugAudioPolish.scaleLinearIfHot(
        samples = trimmed,
        ceiling = DebugAudioPolish.DEFAULT_PEAK_CEILING,
        target = DebugAudioPolish.DEFAULT_PEAK_TARGET,
      ).samples
      val safeBuf = if (scaled === pcm) scaled.copyOf() else scaled
      return DebugAudioPolish.applyRaisedCosineEdgeFadeInPlace(
        samples = safeBuf,
        sampleRateHz = sampleRateHz,
        fadeMs = EDGE_FADE_MS,
      )
    }
  }
}
