package com.example.voicelab.engines

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.speech.FolioBooksLoader
import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.speech.kokoro.KokoroIpaMapper
import com.example.engine.text.EnglishOovG2p
import com.example.engine.text.SpokenTextNormalizer
import com.example.voicelab.BakeoffAudio
import com.example.voicelab.BakeoffEngine
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Pure-Kotlin ONNX Runtime runner for `mesmertech/mesm-tts` (9 standalone per-voice `.onnx` models,
 * US + UK English, 24 kHz) strictly under `app/src/debug/`.
 *
 * Keeps at most ONE voice [OrtSession] loaded in RAM at a time, switching cleanly when requested
 * voice changes. Uses our existing pure-Kotlin English frontend (`FolioBooksLoader`,
 * `EnglishOovG2p`, `KokoroIpaMapper`) with zero eSpeak-NG / GPL code.
 */
class MesmTtsEngine(
  private val context: Context,
  private val speed: Float = DEFAULT_SPEED,
) : BakeoffEngine {
  override val id: String = "mesm_tts"
  override val sampleRateHz: Int = SAMPLE_RATE_HZ

  private var modelDir: File? = null
  private var vocab: Map<String, Long> = emptyMap()
  private var supportedCodepoints: Set<Int> = emptySet()
  private var maxTokenLen: Int = 1
  private var padTokenId: Long = 0L
  private var speechBooks: LoadedSpeechBooks? = null
  private var availableVoices: List<String> = emptyList()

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
      val tokFile = File(dir, "tokenizer.json")
      require(tokFile.isFile && tokFile.length() > 0L) { "Missing tokenizer.json in ${dir.name}/" }

      val parsedVocab = parseTokenizerJson(tokFile.readText(Charsets.UTF_8))
      require(parsedVocab.isNotEmpty()) { "tokenizer.json contained no usable vocab tokens" }

      val voices = listVoices(dir)
      require(voices.isNotEmpty()) { "No voice .onnx files found in ${dir.name}/" }

      val books = runCatching {
        FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(context.applicationContext)
      }.getOrNull()

      val codepoints = HashSet<Int>(parsedVocab.size)
      var longest = 1
      for (k in parsedVocab.keys) {
        if (k.length > longest) longest = k.length
        if (k.codePointCount(0, k.length) == 1) {
          codepoints.add(k.codePointAt(0))
        }
      }

      val padId = parsedVocab["$"] ?: parsedVocab["<pad>"] ?: 0L
      val env = OrtEnvironment.getEnvironment()
      val threads = KokoroOrtEngine.recommendedThreadsForCores(Runtime.getRuntime().availableProcessors())

      modelDir = dir
      vocab = parsedVocab
      supportedCodepoints = codepoints
      maxTokenLen = longest
      padTokenId = padId
      speechBooks = books
      availableVoices = voices
      envRef = env
      activeThreads = threads

      val initialVoice = voices.first()
      ensureVoiceSession(initialVoice)

      lastDiagnostics = "loaded: voices=${voices.size} vocab=${parsedVocab.size} initial=$initialVoice speed=$speed threads=${threads}t"
      "Loaded Mesm-TTS (${voices.size} voices, vocab=${parsedVocab.size}, ${threads}t)"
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
      ?: error("MesmTtsEngine not loaded")

    val session = ensureVoiceSession(resolvedVoice)
    val env = checkNotNull(envRef) { "MesmTtsEngine ORT env not loaded" }

    val isBritish = resolvedVoice in UK_VOICES || lang.equals("en-GB", ignoreCase = true)
    val enLang = if (isBritish) "en-GB" else "en-US"
    val locale = if (isBritish) Locale.UK else Locale.US

    val tStart = System.nanoTime()
    var ttfaMs = -1L

    val normalized = SpokenTextNormalizer.stripLeadingListHyphens(
      SpokenTextNormalizer.normalize(
        rawText = text.trim(),
        locale = locale,
        preserveQuotes = false,
      ),
    )
    if (normalized.isEmpty()) error("Empty text after English preprocessing")

    val books = speechBooks
    val rawIpa = if (books != null && books.hasAnyLoadedData) {
      EnglishOovG2p.toKokoroIpaWithBooks(
        text = normalized,
        language = enLang,
        books = books,
        supportedCodepoints = supportedCodepoints.ifEmpty { null },
      )
    } else {
      EnglishOovG2p.toIpa(
        text = normalized,
        lexicon = emptyMap(),
        supportedCodepoints = supportedCodepoints.ifEmpty { null },
      )
    }
    val sanitizedIpa = KokoroIpaMapper.sanitizeIpa(rawIpa, supportedCodepoints.ifEmpty { null })
    val (rawIds, dropped) = encodeIpaToIds(sanitizedIpa, vocab, maxTokenLen)
    if (rawIds.isEmpty()) {
      error("No synthesizable tokens for Mesm-TTS (dropped=${dropped.joinToString("")})")
    }

    val chunks = chunkTokenIds(rawIds, padTokenId = padTokenId, maxPayloadTokens = MAX_PAYLOAD_TOKENS)
    val pauseSamples = (CHUNK_PAUSE_S * SAMPLE_RATE_HZ).roundToInt()
    val audioChunks = ArrayList<FloatArray>(chunks.size)
    val effSpeed = speed.coerceIn(0.5f, 2.0f)

    for (chunkIds in chunks) {
      val pcm = runVoiceInference(env, session, chunkIds, effSpeed)
      if (pcm.isNotEmpty()) {
        val polished = polishChunk(pcm, SAMPLE_RATE_HZ)
        if (ttfaMs < 0L) ttfaMs = (System.nanoTime() - tStart) / 1_000_000L
        audioChunks += polished
      }
    }

    if (audioChunks.isEmpty()) {
      error("Mesm-TTS produced 0 audio samples")
    }

    val combined = concatWithPause(audioChunks, pauseSamples)
    var pMin = Float.POSITIVE_INFINITY
    var pMax = Float.NEGATIVE_INFINITY
    for (s in combined) {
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
      "mesm[%s %s speed=%.2f] chunks=%d tok=%d dropped=%d[%s] pcm=%.4f..%.4f",
      resolvedVoice,
      enLang,
      effSpeed,
      audioChunks.size,
      rawIds.size,
      dropped.size,
      dropped.joinToString(""),
      pMin,
      pMax,
    )

    val totalMs = (System.nanoTime() - tStart) / 1_000_000L
    BakeoffAudio(
      samples = combined,
      voice = resolvedVoice,
      ttfaMs = if (ttfaMs >= 0L) ttfaMs else totalMs,
      droppedTokens = dropped,
    )
  }

  override fun close() {
    runCatching { activeSession?.close() }
    activeSession = null
    activeVoiceKey = ""
    envRef = null
    modelDir = null
    vocab = emptyMap()
    supportedCodepoints = emptySet()
    availableVoices = emptyList()
    speechBooks = null
  }

  private fun ensureVoiceSession(voiceKey: String): OrtSession {
    val existing = activeSession
    if (existing != null && activeVoiceKey == voiceKey) return existing

    // Explicitly close previous voice session first so only 1 ONNX model lives in RAM.
    runCatching { existing?.close() }
    activeSession = null
    activeVoiceKey = ""

    val dir = checkNotNull(modelDir) { "MesmTtsEngine modelDir not set" }
    val env = checkNotNull(envRef) { "MesmTtsEngine ORT env not set" }
    val onnxFile = File(dir, "$voiceKey.onnx")
    require(onnxFile.isFile && onnxFile.length() > 0L) { "Missing voice model ${onnxFile.name} in ${dir.name}/" }

    val session = OrtSession.SessionOptions().use { opts ->
      opts.setIntraOpNumThreads(activeThreads)
      opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      opts.setCPUArenaAllocator(false)
      opts.setMemoryPatternOptimization(false)
      env.createSession(onnxFile.absolutePath, opts)
    }
    activeSession = session
    activeVoiceKey = voiceKey
    return session
  }

  private fun runVoiceInference(
    env: OrtEnvironment,
    session: OrtSession,
    inputIds: LongArray,
    effSpeed: Float,
  ): FloatArray {
    val inputs = LinkedHashMap<String, OnnxTensor>(2)
    var res: OrtSession.Result? = null
    return try {
      val idName = if ("input_ids" in session.inputNames) "input_ids" else session.inputNames.first()
      inputs[idName] = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), longArrayOf(1L, inputIds.size.toLong()))
      if ("speed" in session.inputNames) {
        inputs["speed"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(effSpeed)), longArrayOf(1L))
      }
      res = session.run(inputs)
      val outTensor = res.get("waveform").orElse(null) as? OnnxTensor ?: res.get(0) as OnnxTensor
      val buf = outTensor.floatBuffer.duplicate()
      val out = FloatArray(buf.remaining())
      buf.get(out)
      out
    } finally {
      runCatching { res?.close() }
      inputs.values.forEach { runCatching { it.close() } }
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

  companion object {
    const val SAMPLE_RATE_HZ = 24_000
    const val DEFAULT_SPEED = 1.0f
    private const val MAX_PAYLOAD_TOKENS = 510
    private const val CHUNK_PAUSE_S = 0.12f
    private const val EDGE_FADE_MS = 5f

    val US_VOICES = listOf("wren", "everly", "hadley", "miles", "trevor")
    val UK_VOICES = listOf("bryony", "maeve", "edwin", "hugh")
    val ALL_KNOWN_VOICES = US_VOICES + UK_VOICES

    fun listVoices(dir: File): List<String> {
      val stems = dir.listFiles()
        ?.filter { it.isFile && it.length() > 0L && it.extension.equals("onnx", ignoreCase = true) }
        ?.map { it.nameWithoutExtension.lowercase(Locale.ROOT) }
        ?.toSet()
        .orEmpty()
      if (stems.isEmpty()) return emptyList()
      val known = ALL_KNOWN_VOICES.filter { it in stems }
      val extra = stems.filter { it !in ALL_KNOWN_VOICES }.sorted()
      return known + extra
    }

    internal fun parseTokenizerJson(jsonText: String): Map<String, Long> {
      val root = JSONObject(jsonText)
      val vocabObj = root.optJSONObject("model")?.optJSONObject("vocab")
        ?: root.optJSONObject("vocab")
        ?: root
      val out = LinkedHashMap<String, Long>()
      val keys = vocabObj.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        val v = vocabObj.opt(k)
        if (v is Number) {
          out[k] = v.toLong()
        }
      }
      return out
    }

    internal fun encodeIpaToIds(
      ipa: String,
      vocab: Map<String, Long>,
      maxTokenLen: Int = vocab.keys.maxOfOrNull { it.length } ?: 1,
    ): Pair<LongArray, List<String>> {
      if (ipa.isEmpty() || vocab.isEmpty()) return LongArray(0) to emptyList()
      val ids = ArrayList<Long>(ipa.length)
      val dropped = linkedSetOf<String>()
      var i = 0
      while (i < ipa.length) {
        var matchedLen = 0
        var matchedId = -1L
        val maxTry = minOf(maxTokenLen, ipa.length - i)
        for (len in maxTry downTo 1) {
          val candidate = ipa.substring(i, i + len)
          val id = vocab[candidate]
          if (id != null) {
            matchedLen = len
            matchedId = id
            break
          }
        }
        if (matchedLen > 0) {
          ids += matchedId
          i += matchedLen
        } else {
          val cp = ipa.codePointAt(i)
          val step = Character.charCount(cp)
          if (!Character.isWhitespace(cp)) {
            dropped += String(Character.toChars(cp))
          }
          i += step
        }
      }
      return ids.toLongArray() to dropped.toList()
    }

    internal fun chunkTokenIds(
      ids: LongArray,
      padTokenId: Long = 0L,
      maxPayloadTokens: Int = MAX_PAYLOAD_TOKENS,
    ): List<LongArray> {
      if (ids.isEmpty()) return emptyList()
      val limit = maxPayloadTokens.coerceAtLeast(1)
      if (ids.size <= limit) {
        return listOf(LongArray(ids.size + 2).also { out ->
          out[0] = padTokenId
          System.arraycopy(ids, 0, out, 1, ids.size)
          out[ids.size + 1] = padTokenId
        })
      }
      val chunks = mutableListOf<LongArray>()
      var offset = 0
      while (offset < ids.size) {
        val end = minOf(offset + limit, ids.size)
        val len = end - offset
        val wrapped = LongArray(len + 2)
        wrapped[0] = padTokenId
        System.arraycopy(ids, offset, wrapped, 1, len)
        wrapped[len + 1] = padTokenId
        chunks += wrapped
        offset = end
      }
      return chunks
    }

    internal fun polishChunk(
      pcm: FloatArray,
      sampleRateHz: Int = SAMPLE_RATE_HZ,
    ): FloatArray {
      if (pcm.isEmpty()) return pcm
      val centered = DebugAudioPolish.removeDcOffset(pcm)
      val trimmed = DebugAudioPolish.trimEdgeSilence(
        samples = centered,
        sampleRateHz = sampleRateHz,
        threshold = DebugAudioPolish.DEFAULT_SILENCE_THRESHOLD,
        maxLeadMs = 60,
        targetLeadMs = 30,
        maxTrailMs = 200,
        targetTrailMs = 140,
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
        fadeMs = EDGE_FADE_MS.roundToInt(),
      )
    }

    internal fun applyEdgeFade(samples: FloatArray, fadeSamples: Int) {
      val n = minOf(fadeSamples, samples.size / 2)
      if (n <= 0) return
      for (i in 0 until n) {
        val gain = (i + 1).toFloat() / (n + 1).toFloat()
        samples[i] *= gain
        samples[samples.lastIndex - i] *= gain
      }
    }
  }
}
