package com.example.voicelab.engines

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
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
import java.text.Normalizer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.expm1
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Pure-Kotlin ONNX Runtime runner for `viswamaicoe/vachik-spanda-hindi-5M` and
 * `viswamaicoe/vachik-spanda-english-5M` (16 kHz acoustic + FARGAN vocoder, 4 ONNX graphs)
 * strictly under `app/src/debug/`.
 *
 * Uses zero eSpeak-NG / GPL code:
 * - Hindi uses [SpokenTextNormalizer] + deterministic Devanagari syllabification + schwa deletion.
 * - English uses [EnglishOovG2p] + [KokoroIpaMapper] mapped to Vachik's `en_*` (or Indian-English
 *   rewritten) phone tokens.
 */
class VachikSpandaEngine(
  private val context: Context,
  override val id: String = "vachik_spanda_hi",
  private val isEnglishModel: Boolean = false,
  private val speed: Float = DEFAULT_SPEED,
) : BakeoffEngine {
  override val sampleRateHz: Int = SAMPLE_RATE_HZ

  private data class ModelConfig(
    val voices: List<String>,
    val width: Int,
    val heads: Int,
    val kvHeads: Int,
    val decoderLayers: Int,
    val featureDim: Int,
    val maxTokenFrames: Int,
    val maxUtteranceFrames: Int,
    val edgeTokenFrames: Boolean,
    val pauseFloor: Int,
    val durationScale: Map<Int, Pair<Float, Float>>,
    val featSharpen: FloatArray?,
    val isInt8: Boolean,
    val spokenIds: Set<Int>,
  )

  private var cfg: ModelConfig? = null
  private var speechBooks: LoadedSpeechBooks? = null
  private var envRef: OrtEnvironment? = null
  private var encSession: OrtSession? = null
  private var decSession: OrtSession? = null
  private var condSession: OrtSession? = null
  private var stepSession: OrtSession? = null
  private var stateWidths: IntArray = DEFAULT_STATE_WIDTHS.clone()
  private var decPositionIsScalar: Boolean = true
  private var stepPeriodIsScalar: Boolean = false

  @Volatile var lastDiagnostics: String = ""
    private set

  override fun diagnosticsSummary(): String = lastDiagnostics

  override suspend fun load(dir: File): Result<String> = withContext(Dispatchers.IO) {
    close()
    runCatching {
      val cfgFile = File(dir, "config.json")
      val tokFile = File(dir, "tokenizer.json")
      val encFile = File(dir, "encoder.onnx")
      val decFile = File(dir, "decoder.onnx")
      val condFile = File(dir, "conditioning.onnx")
      val stepFile = File(dir, "vocoder_step.onnx")

      require(cfgFile.isFile && cfgFile.length() > 0L) { "Missing config.json in ${dir.name}/" }
      require(tokFile.isFile && tokFile.length() > 0L) { "Missing tokenizer.json in ${dir.name}/" }
      listOf(encFile, decFile, condFile, stepFile).forEach { f ->
        require(f.isFile && f.length() > 0L) { "Missing ${f.name} in ${dir.name}/" }
      }

      val tokObj = JSONObject(tokFile.readText(Charsets.UTF_8))
      val tokPhonesArr = tokObj.getJSONArray("phones")
      val tokPhones = List(tokPhonesArr.length()) { tokPhonesArr.getString(it) }
      require(tokPhones.size <= PHONES.size && PHONES.subList(0, tokPhones.size) == tokPhones) {
        "tokenizer.json phone table mismatch against vachik/text/phones.py"
      }
      val spokenArr = tokObj.getJSONArray("spoken_ids")
      val spokenIds = HashSet<Int>(spokenArr.length())
      for (i in 0 until spokenArr.length()) spokenIds += spokenArr.getInt(i)

      val parsedCfg = parseConfigJson(cfgFile.readText(Charsets.UTF_8), spokenIds)

      val books = runCatching {
        val loaded = FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(context.applicationContext)
        SpokenTextNormalizer.installRuleBooks(
          abbrevEn = loaded.abbrevEn,
          abbrevHi = loaded.abbrevHi,
          acronyms = loaded.acronyms,
          hinglish = loaded.hinglishCore,
        )
        loaded
      }.getOrNull()

      val env = OrtEnvironment.getEnvironment()
      val threads = KokoroOrtEngine.recommendedThreadsForCores(Runtime.getRuntime().availableProcessors()).coerceIn(1, 2)

      val enc = openSession(env, encFile, threads, parsedCfg.isInt8)
      val dec = openSession(env, decFile, threads, parsedCfg.isInt8)
      val cond = openSession(env, condFile, threads, parsedCfg.isInt8)
      val step = openSession(env, stepFile, threads, parsedCfg.isInt8)

      val dynamicWidths = IntArray(STATE_NAMES.size) { idx ->
        val info = step.inputInfo[STATE_NAMES[idx]]?.info as? TensorInfo
        val dim1 = info?.shape?.getOrNull(1)?.toInt() ?: 0
        if (dim1 > 0) dim1 else DEFAULT_STATE_WIDTHS[idx]
      }
      val posInfo = dec.inputInfo["position"]?.info as? TensorInfo
      val periodInfo = step.inputInfo["period"]?.info as? TensorInfo

      cfg = parsedCfg
      speechBooks = books
      envRef = env
      encSession = enc
      decSession = dec
      condSession = cond
      stepSession = step
      stateWidths = dynamicWidths
      decPositionIsScalar = posInfo?.shape?.isEmpty() ?: true
      stepPeriodIsScalar = periodInfo?.shape?.isEmpty() ?: false

      lastDiagnostics = "loaded: id=$id en=$isEnglishModel voices=${parsedCfg.voices} int8=${parsedCfg.isInt8} stateW=${dynamicWidths.contentToString()} threads=${threads}t"
      "Loaded Vachik Spanda ($id, 16 kHz, 4 graphs, ${threads}t)"
    }
  }

  override suspend fun synthesize(
    text: String,
    voice: String,
    lang: String,
  ): BakeoffAudio = withContext(Dispatchers.IO) {
    val modelCfg = checkNotNull(cfg) { "$id not loaded" }
    val env = checkNotNull(envRef) { "$id ORT env not loaded" }
    val enc = checkNotNull(encSession) { "$id encoder not loaded" }
    val dec = checkNotNull(decSession) { "$id decoder not loaded" }
    val cond = checkNotNull(condSession) { "$id conditioning not loaded" }
    val step = checkNotNull(stepSession) { "$id vocoder_step not loaded" }

    val allowedVoices = if (isEnglishModel) ALLOWED_VOICES_EN else ALLOWED_VOICES_HI
    val requested = voice.trim().lowercase(Locale.ROOT)
    val resolvedVoice = requested.takeIf { it in allowedVoices } ?: allowedVoices.first()
    val useIndianRewrite = isEnglishModel && resolvedVoice == "synth_en_in"
    val effSpeed = speed.coerceIn(0.5f, 2.0f)

    val tStart = System.nanoTime()
    var ttfaMs = -1L

    val locale = if (isEnglishModel) Locale.US else HINDI_LOCALE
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

    val normalized = if (!isEnglishModel) {
      DebugHinglishDevanagariHelper.transliterateResidualLatinToDevanagari(normalizedRaw, speechBooks)
    } else {
      normalizedRaw
    }
    if (normalized.isEmpty()) {
      return@withContext quietFallbackAudio(resolvedVoice, (System.nanoTime() - tStart) / 1_000_000L, emptyList())
    }

    val sentences = normalized.split(SENTENCE_SPLIT_RE).map { it.trim() }.filter { it.isNotEmpty() }
    if (sentences.isEmpty()) {
      return@withContext quietFallbackAudio(resolvedVoice, (System.nanoTime() - tStart) / 1_000_000L, emptyList())
    }

    val droppedAll = LinkedHashSet<String>()
    val sentenceAudio = ArrayList<FloatArray>(sentences.size)
    var totalTokens = 0
    var totalFrames = 0

    for (sentence in sentences) {
      val plans = mutableListOf<Array<FloatArray>>()
      val countTokens = IntArray(1)
      fitPlansRecursive(
        text = sentence,
        modelCfg = modelCfg,
        env = env,
        enc = enc,
        useIndianRewrite = useIndianRewrite,
        speed = effSpeed,
        outPlans = plans,
        droppedOut = droppedAll,
        tokenCounter = countTokens,
      )
      totalTokens += countTokens[0]
      for (expanded in plans) {
        if (expanded.isEmpty()) continue
        totalFrames += expanded.size
        val pcm = decodeAndVocode(env, dec, cond, step, modelCfg, expanded)
        if (pcm.isNotEmpty()) {
          if (ttfaMs < 0L) ttfaMs = (System.nanoTime() - tStart) / 1_000_000L
          sentenceAudio += pcm
        }
      }
    }

    if (sentenceAudio.isEmpty()) {
      return@withContext quietFallbackAudio(
        resolvedVoice,
        if (ttfaMs >= 0L) ttfaMs else (System.nanoTime() - tStart) / 1_000_000L,
        droppedAll.toList(),
      )
    }

    val pauseSamples = ((JOIN_PAUSE_S / effSpeed) * SAMPLE_RATE_HZ).roundToInt().coerceAtLeast(0)
    val combined = concatWithPause(sentenceAudio, pauseSamples)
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
      "vachik[%s %s speed=%.2f] chunks=%d tok=%d frames=%d dropped=%d[%s] pcm=%.4f..%.4f",
      id,
      resolvedVoice,
      effSpeed,
      sentenceAudio.size,
      totalTokens,
      totalFrames,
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
    runCatching { encSession?.close() }
    runCatching { decSession?.close() }
    runCatching { condSession?.close() }
    runCatching { stepSession?.close() }
    encSession = null
    decSession = null
    condSession = null
    stepSession = null
    envRef = null
    cfg = null
    speechBooks = null
  }

  private fun openSession(env: OrtEnvironment, file: File, threads: Int, cfgInt8: Boolean): OrtSession {
    val isQdq = cfgInt8 || fileContainsAscii(file, "DequantizeLinear")
    return OrtSession.SessionOptions().use { opts ->
      opts.setIntraOpNumThreads(threads)
      opts.setInterOpNumThreads(1)
      opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      opts.setCPUArenaAllocator(false)
      opts.setMemoryPatternOptimization(false)
      if (isQdq) {
        opts.addConfigEntry("session.disable_quant_qdq", "1")
      }
      env.createSession(file.absolutePath, opts)
    }
  }

  private fun fitPlansRecursive(
    text: String,
    modelCfg: ModelConfig,
    env: OrtEnvironment,
    enc: OrtSession,
    useIndianRewrite: Boolean,
    speed: Float,
    outPlans: MutableList<Array<FloatArray>>,
    droppedOut: MutableSet<String>,
    tokenCounter: IntArray,
  ) {
    val trimmed = text.trim()
    if (trimmed.isEmpty() || trimmed.none { it.isLetter() }) return

    val (tokens, dropped) = if (isEnglishModel) {
      val books = speechBooks
      val ipa = if (books != null && books.hasAnyLoadedData) {
        EnglishOovG2p.toKokoroIpaWithBooks(
          text = trimmed,
          language = "en-US",
          books = books,
          supportedCodepoints = ENGLISH_SUPPORTED_CODEPOINTS,
        )
      } else {
        KokoroIpaMapper.standardIpaToKokoroEn(
          EnglishOovG2p.toIpa(
            text = trimmed,
            lexicon = emptyMap(),
            supportedCodepoints = ENGLISH_SUPPORTED_CODEPOINTS,
          ),
          ENGLISH_SUPPORTED_CODEPOINTS,
        )
      }
      englishIpaToTokens(ipa, useIndianRewrite)
    } else {
      hindiTextToPhones(trimmed)
    }

    if (tokens.size <= 3) {
      droppedOut += dropped
      return
    }

    if (tokens.size > MAX_FRONTEND_TOKENS) {
      val (left, right) = bisectText(trimmed)
      if (left.isNotEmpty() && right.isNotEmpty()) {
        fitPlansRecursive(left, modelCfg, env, enc, useIndianRewrite, speed, outPlans, droppedOut, tokenCounter)
        fitPlansRecursive(right, modelCfg, env, enc, useIndianRewrite, speed, outPlans, droppedOut, tokenCounter)
        return
      }
    }

    val ids = encodePhones(tokens)
    val encOut = runEncoder(env, enc, ids, voiceId = 0L)
    val durs = computeDurations(
      logDur = encOut.second,
      tokens = ids,
      spokenIds = modelCfg.spokenIds,
      voiceId = 0,
      speed = speed,
      maxTokenFrames = modelCfg.maxTokenFrames,
      pauseFloor = modelCfg.pauseFloor,
      edgeTokenFrames = modelCfg.edgeTokenFrames,
      durationScale = modelCfg.durationScale,
    )
    val totalFrames = durs.sum()
    if (totalFrames > modelCfg.maxUtteranceFrames) {
      val (left, right) = bisectText(trimmed)
      if (left.isNotEmpty() && right.isNotEmpty()) {
        fitPlansRecursive(left, modelCfg, env, enc, useIndianRewrite, speed, outPlans, droppedOut, tokenCounter)
        fitPlansRecursive(right, modelCfg, env, enc, useIndianRewrite, speed, outPlans, droppedOut, tokenCounter)
        return
      }
    }

    droppedOut += dropped
    tokenCounter[0] += ids.size
    if (totalFrames > 0) {
      outPlans += expandEncoder(encOut.first, durs, modelCfg.maxTokenFrames)
    }
  }

  private fun runEncoder(
    env: OrtEnvironment,
    enc: OrtSession,
    ids: LongArray,
    voiceId: Long,
  ): Pair<Array<FloatArray>, FloatArray> {
    var tokTensor: OnnxTensor? = null
    var voiceTensor: OnnxTensor? = null
    var lenTensor: OnnxTensor? = null
    var res: OrtSession.Result? = null
    return try {
      tokTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1L, ids.size.toLong()))
      voiceTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(voiceId)), longArrayOf(1L))
      lenTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(ids.size.toLong())), longArrayOf(1L))
      val inputs = LinkedHashMap<String, OnnxTensor>(3).apply {
        put("tokens", tokTensor)
        put("voice", voiceTensor)
        put("lengths", lenTensor)
      }
      res = enc.run(inputs)
      val encTensor = res.get(0) as OnnxTensor
      val durTensor = res.get(1) as OnnxTensor

      val encShape = (encTensor.info as TensorInfo).shape
      val seqLen = encShape[1].toInt()
      val dim = encShape[2].toInt()
      val encBuf = encTensor.floatBuffer.duplicate()
      val encFlat = FloatArray(encBuf.remaining())
      encBuf.get(encFlat)
      val encMatrix = Array(seqLen) { r ->
        FloatArray(dim) { c -> encFlat[r * dim + c] }
      }

      val durBuf = durTensor.floatBuffer.duplicate()
      val durFlat = FloatArray(durBuf.remaining())
      durBuf.get(durFlat)
      encMatrix to durFlat
    } finally {
      runCatching { res?.close() }
      runCatching { tokTensor?.close() }
      runCatching { voiceTensor?.close() }
      runCatching { lenTensor?.close() }
    }
  }

  private fun decodeAndVocode(
    env: OrtEnvironment,
    dec: OrtSession,
    cond: OrtSession,
    step: OrtSession,
    modelCfg: ModelConfig,
    expanded: Array<FloatArray>,
  ): FloatArray {
    val totalT = expanded.size
    val expDim = expanded[0].size
    val featDim = modelCfg.featureDim
    val dh = modelCfg.width / modelCfg.heads
    val kvHeads = modelCfg.kvHeads
    val numCache = modelCfg.decoderLayers * 2
    val cacheNames = ArrayList<String>(numCache)
    for (l in 0 until modelCfg.decoderLayers) {
      cacheNames += "key$l"
      cacheNames += "value$l"
    }

    // Hold KV cache as raw FloatArray + shape[2] (cacheLen) so tensors are cleanly closed each step.
    var cacheLen = 0
    val cacheData = Array(numCache) { FloatArray(0) }

    val featFrames = ArrayList<FloatArray>(totalT)
    var pos = 0
    try {
      while (pos < totalT) {
        val chunkN = min(if (pos == 0) DECODER_FIRST_CHUNK else DECODER_CHUNK, totalT - pos)
        val expFlat = FloatArray(chunkN * expDim)
        for (r in 0 until chunkN) {
          System.arraycopy(expanded[pos + r], 0, expFlat, r * expDim, expDim)
        }

        val inputs = LinkedHashMap<String, OnnxTensor>(2 + numCache)
        var res: OrtSession.Result? = null
        try {
          inputs["expanded"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(expFlat), longArrayOf(1L, chunkN.toLong(), expDim.toLong()))
          val posShape = if (decPositionIsScalar) longArrayOf() else longArrayOf(1L)
          inputs["position"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(pos.toLong())), posShape)
          for (ci in 0 until numCache) {
            inputs[cacheNames[ci]] = OnnxTensor.createTensor(
              env,
              FloatBuffer.wrap(cacheData[ci]),
              longArrayOf(1L, kvHeads.toLong(), cacheLen.toLong(), dh.toLong()),
            )
          }
          res = dec.run(inputs)
          val featTensor = res.get(0) as OnnxTensor
          val outFrames = (featTensor.info as TensorInfo).shape[1].toInt()
          val featBuf = featTensor.floatBuffer.duplicate()
          val featFlat = FloatArray(featBuf.remaining())
          featBuf.get(featFlat)
          for (f in 0 until outFrames) {
            val row = FloatArray(featDim)
            System.arraycopy(featFlat, f * featDim, row, 0, featDim)
            featFrames += row
          }
          val firstKey = res.get(1) as OnnxTensor
          cacheLen = (firstKey.info as TensorInfo).shape[2].toInt()
          for (ci in 0 until numCache) {
            val ct = res.get(1 + ci) as OnnxTensor
            val cb = ct.floatBuffer.duplicate()
            val arr = FloatArray(cb.remaining())
            cb.get(arr)
            cacheData[ci] = arr
          }
          pos += outFrames
        } finally {
          runCatching { res?.close() }
          inputs.values.forEach { runCatching { it.close() } }
        }
      }
    } catch (t: Throwable) {
      throw t
    }

    if (featFrames.isEmpty()) return FloatArray(0)

    val sharpened = modelCfg.featSharpen?.let { applyFeatSharpen(featFrames, it) } ?: featFrames
    val nFrames = sharpened.size
    val outPcm = FloatArray(nFrames * SAMPLES_PER_FRAME)

    val states = Array(STATE_NAMES.size) { idx -> FloatArray(stateWidths[idx]) }
    var deemphMem = 0.0
    val ctxFlat = FloatArray(3 * featDim)
    val periods = LongArray(3)
    val subCond = FloatArray(SUBFRAME_COND_DIM)
    val frameExc = FloatArray(SAMPLES_PER_FRAME)

    for (fi in 0 until nFrames) {
      val prev = sharpened[max(fi - 1, 0)]
      val cur = sharpened[fi]
      val nxt = sharpened[min(fi + 1, nFrames - 1)]

      System.arraycopy(prev, 0, ctxFlat, 0, featDim)
      System.arraycopy(cur, 0, ctxFlat, featDim, featDim)
      System.arraycopy(nxt, 0, ctxFlat, 2 * featDim, featDim)
      periods[0] = pitchPeriodFromFeat18(prev[18])
      periods[1] = pitchPeriodFromFeat18(cur[18])
      periods[2] = pitchPeriodFromFeat18(nxt[18])

      val condFlat = runConditioning(env, cond, ctxFlat, featDim, periods)
      for (s in 0 until SUBFRAMES_PER_FRAME) {
        System.arraycopy(condFlat, s * SUBFRAME_COND_DIM, subCond, 0, SUBFRAME_COND_DIM)
        val exc = runVocoderStep(env, step, subCond, periods[1], states)
        System.arraycopy(exc, 0, frameExc, s * SUBFRAME_SAMPLES, min(exc.size, SUBFRAME_SAMPLES))
      }

      deemphMem = deemphasizeFrameInPlace(frameExc, deemphMem, DEEMPHASIS_COEF, outPcm, fi * SAMPLES_PER_FRAME)
    }

    return outPcm
  }

  private fun runConditioning(
    env: OrtEnvironment,
    cond: OrtSession,
    ctxFlat: FloatArray,
    featDim: Int,
    periods: LongArray,
  ): FloatArray {
    var featTensor: OnnxTensor? = null
    var perTensor: OnnxTensor? = null
    var res: OrtSession.Result? = null
    return try {
      featTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(ctxFlat), longArrayOf(1L, 3L, featDim.toLong()))
      perTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(periods), longArrayOf(1L, 3L))
      val inputs = LinkedHashMap<String, OnnxTensor>(2).apply {
        put("features", featTensor)
        put("periods", perTensor)
      }
      res = cond.run(inputs)
      val outTensor = res.get(0) as OnnxTensor
      val buf = outTensor.floatBuffer.duplicate()
      val out = FloatArray(buf.remaining())
      buf.get(out)
      out
    } finally {
      runCatching { res?.close() }
      runCatching { featTensor?.close() }
      runCatching { perTensor?.close() }
    }
  }

  private fun runVocoderStep(
    env: OrtEnvironment,
    step: OrtSession,
    subCond: FloatArray,
    period: Long,
    states: Array<FloatArray>,
  ): FloatArray {
    val inputs = LinkedHashMap<String, OnnxTensor>(2 + STATE_NAMES.size)
    var res: OrtSession.Result? = null
    return try {
      inputs["conditioning"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(subCond), longArrayOf(1L, subCond.size.toLong()))
      val perShape = if (stepPeriodIsScalar) longArrayOf() else longArrayOf(1L)
      inputs["period"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(period)), perShape)
      for (i in STATE_NAMES.indices) {
        inputs[STATE_NAMES[i]] = OnnxTensor.createTensor(env, FloatBuffer.wrap(states[i]), longArrayOf(1L, states[i].size.toLong()))
      }
      res = step.run(inputs)
      val excTensor = res.get(0) as OnnxTensor
      val excBuf = excTensor.floatBuffer.duplicate()
      val exc = FloatArray(excBuf.remaining())
      excBuf.get(exc)
      for (i in STATE_NAMES.indices) {
        val stTensor = res.get(1 + i) as OnnxTensor
        val sb = stTensor.floatBuffer.duplicate()
        val nextArr = FloatArray(sb.remaining())
        sb.get(nextArr)
        states[i] = nextArr
      }
      exc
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

  private fun quietFallbackAudio(
    voice: String,
    ttfaMs: Long,
    droppedTokens: List<String>,
  ): BakeoffAudio {
    lastDiagnostics = "vachik[$id $voice] fallback=quiet_100ms dropped=${droppedTokens.size}"
    return BakeoffAudio(
      samples = FloatArray(SAMPLE_RATE_HZ / 10),
      voice = voice,
      ttfaMs = ttfaMs,
      droppedTokens = droppedTokens,
    )
  }

  companion object {
    const val SAMPLE_RATE_HZ = 16_000
    const val DEFAULT_SPEED = 1.0f
    const val DEEMPHASIS_COEF = 0.85
    private const val JOIN_PAUSE_S = 0.25f
    private const val DECODER_FIRST_CHUNK = 2
    private const val DECODER_CHUNK = 16
    private const val MAX_FRONTEND_TOKENS = 512
    private const val SUBFRAMES_PER_FRAME = 4
    private const val SUBFRAME_SAMPLES = 40
    private const val SAMPLES_PER_FRAME = SUBFRAMES_PER_FRAME * SUBFRAME_SAMPLES
    private const val SUBFRAME_COND_DIM = 80
    private const val EDGE_FADE_MS = 5
    private val HINDI_LOCALE: Locale = Locale.forLanguageTag("hi-IN")
    private val SENTENCE_SPLIT_RE = Regex("(?<=[.!?।|])\\s+")
    private val TOKEN_SPLIT_RE = Regex("[^\\s,;:\\-—–.।॥|?!]+|[,;:\\-—–.।॥|?!]")

    val ALLOWED_VOICES_HI = listOf("synth_hi_kk")
    val ALLOWED_VOICES_EN = listOf("synth_en_in", "synth_en_kk")

    private val STATE_NAMES = listOf("memory", "gru1", "gru2", "gru3", "frame_state")
    private val DEFAULT_STATE_WIDTHS = intArrayOf(256, 160, 128, 128, 164)

    // Exact append-only phone inventory from vachik/text/phones.py (vachik==0.2.2)
    internal val PHONES: List<String> = listOf(
      "<pad>", "<bos>", "<eos>",
      "_", ",", ".", "?", "!",
      "a", "aa", "i", "ii", "u", "uu", "e", "ee", "o", "oo", "ae", "ao", "ai", "au",
      "~",
      "k", "kh", "g", "gh", "ng",
      "c", "ch", "j", "jh", "nj",
      "tx", "txh", "dx", "dxh", "nx",
      "t", "th", "d", "dh", "n",
      "p", "ph", "b", "bh", "m",
      "y", "r", "l", "w",
      "sh", "sx", "s", "h",
      "lx", "rx", "q", "x", "gq", "z", "f", "rr", "rrh",
      "en_ə", "en_ɪ", "en_ɛ", "en_æ", "en_ʌ", "en_ɔ", "en_ɑ", "en_ʊ", "en_ɜ", "en_ɐ", "en_ᵊ", "en_ᵻ",
      "en_A", "en_I", "en_O", "en_W", "en_Y",
      "en_ɹ", "en_ð", "en_θ", "en_v", "en_ʒ", "en_T",
      "en_ˈ", "en_ˌ",
      "zh",
      "bo",
    )
    internal val PHONE_TO_ID: Map<String, Int> = PHONES.withIndex().associate { (i, p) -> p to i }
    private val CONSONANT_SET: Set<String> = setOf(
      "k", "kh", "g", "gh", "ng", "c", "ch", "j", "jh", "nj",
      "tx", "txh", "dx", "dxh", "nx", "t", "th", "d", "dh", "n",
      "p", "ph", "b", "bh", "m", "y", "r", "l", "w", "sh", "sx", "s", "h",
      "lx", "rx", "q", "x", "gq", "z", "f", "rr", "rrh",
      "en_ɹ", "en_ð", "en_θ", "en_v", "en_ʒ", "en_T", "zh",
    )
    private val PUNCT_TOKENS = setOf("_", ",", ".", "?", "!")

    // Devanagari maps from vachik/text/frontend.py
    private val DEV_VOWELS: Map<Char, List<String>> = mapOf(
      'अ' to listOf("a"), 'आ' to listOf("aa"), 'इ' to listOf("i"), 'ई' to listOf("ii"),
      'उ' to listOf("u"), 'ऊ' to listOf("uu"), 'ऋ' to listOf("r", "i"),
      'ए' to listOf("ee"), 'ऐ' to listOf("ae"), 'ओ' to listOf("oo"), 'औ' to listOf("ao"),
      'ऍ' to listOf("ae"), 'ॲ' to listOf("ae"), 'ऑ' to listOf("ao"),
      'ऎ' to listOf("e"), 'ऒ' to listOf("o"),
    )
    private val DEV_MATRAS: Map<Char, List<String>> = mapOf(
      'ा' to listOf("aa"), 'ि' to listOf("i"), 'ी' to listOf("ii"), 'ु' to listOf("u"), 'ू' to listOf("uu"),
      'ृ' to listOf("r", "i"), 'े' to listOf("ee"), 'ै' to listOf("ae"), 'ो' to listOf("oo"), 'ौ' to listOf("ao"),
      'ॅ' to listOf("ae"), 'ॉ' to listOf("ao"), 'ॆ' to listOf("e"), 'ॊ' to listOf("o"),
    )
    private val DEV_CONS: Map<Char, String> = mapOf(
      'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
      'च' to "c", 'छ' to "ch", 'ज' to "j", 'झ' to "jh", 'ञ' to "nj",
      'ट' to "tx", 'ठ' to "txh", 'ड' to "dx", 'ढ' to "dxh", 'ण' to "nx",
      'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
      'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
      'य' to "y", 'र' to "r", 'ल' to "l", 'ळ' to "lx", 'व' to "w",
      'श' to "sh", 'ष' to "sx", 'स' to "s", 'ह' to "h",
      // Precomposed nukta forms (NFC)
      '\u0958' to "q", '\u0959' to "x", '\u095A' to "gq", '\u095B' to "z",
      '\u095C' to "rr", '\u095D' to "rrh", '\u095E' to "f", '\u095F' to "y",
    )
    private val DEV_NUKTA: Map<String, String> = mapOf(
      "k" to "q", "kh" to "x", "g" to "gq", "j" to "z",
      "dx" to "rr", "dxh" to "rrh", "ph" to "f", "y" to "y",
    )
    private val HOMORGANIC: Map<String, String> = buildMap {
      listOf(
        "ng" to listOf("k", "kh", "g", "gh", "q", "x", "gq"),
        "nj" to listOf("c", "ch", "j", "jh", "z"),
        "nx" to listOf("tx", "txh", "dx", "dxh", "rr", "rrh"),
        "n" to listOf("t", "th", "d", "dh"),
        "m" to listOf("p", "ph", "b", "bh", "f"),
      ).forEach { (nasal, group) ->
        group.forEach { put(it, nasal) }
      }
    }
    private val PUNCT_MAP: Map<String, String?> = mapOf(
      "," to ",", ";" to ",", ":" to ",", "-" to null, "—" to ",", "–" to ",",
      "." to ".", "।" to ".", "॥" to ".", "|" to ".", "?" to "?", "!" to "!",
    )
    private val STRIP_CHARS = setOf('"', '\'', '“', '”', '‘', '’', '(', ')', '[', ']', '{', '}', '«', '»')
    private val ZW_CHARS = setOf('\u200C', '\u200D', '\uFEFF')

    // Exact SHARED, DROP, and INDIAN tables from vachik/text/en_g2p.py
    private val EN_SHARED: Map<Char, String> = mapOf(
      'n' to "n", 't' to "t", 's' to "s", 'd' to "d", 'l' to "l", 'k' to "k", 'm' to "m",
      'p' to "p", 'f' to "f", 'b' to "b", 'w' to "w", 'h' to "h", 'z' to "z",
      'i' to "ii", 'u' to "uu", 'j' to "y", 'ɡ' to "g", 'g' to "g", 'ŋ' to "ng",
      'o' to "en_O", 'e' to "en_ɛ", 'a' to "en_ɑ",
      'ʃ' to "sh", 'ʤ' to "j", 'ʧ' to "c",
      ' ' to "_", '.' to ".", ',' to ",", '?' to "?", '!' to "!",
      ':' to ",", ';' to ",", '—' to ",", '–' to ",",
    )
    private val EN_DROP = setOf('“', '”', '"', '(', ')', '\'', '‘', '’', 'ː')
    internal val EN_INDIAN: Map<String, String> = mapOf(
      "t" to "tx", "d" to "dx", "en_T" to "tx",
      "en_θ" to "th", "en_ð" to "d",
      "en_ɹ" to "r", "en_v" to "w",
      "en_A" to "ee", "en_O" to "oo",
      "en_ɑ" to "aa", "en_ɜ" to "a", "en_ʌ" to "a",
    )

    internal val ENGLISH_SUPPORTED_CODEPOINTS: Set<Int> = buildSet {
      EN_SHARED.keys.forEach { add(it.code) }
      listOf(
        'ə', 'ɪ', 'ɛ', 'æ', 'ʌ', 'ɔ', 'ɑ', 'ʊ', 'ɜ', 'ɐ', 'ᵊ', 'ᵻ',
        'A', 'I', 'O', 'W', 'Y', 'Q', 'ɹ', 'ð', 'θ', 'v', 'ʒ', 'T', 'ˈ', 'ˌ',
        'ʃ', 'ʧ', 'ʤ', 'ɾ',
      ).forEach { add(it.code) }
    }

    fun listVoices(dir: File, isEnglishModel: Boolean): List<String> =
      if (isInstalled(dir)) {
        if (isEnglishModel) ALLOWED_VOICES_EN else ALLOWED_VOICES_HI
      } else {
        emptyList()
      }

    fun isInstalled(dir: File): Boolean =
      listOf("config.json", "tokenizer.json", "encoder.onnx", "decoder.onnx", "conditioning.onnx", "vocoder_step.onnx")
        .all { name -> File(dir, name).let { it.isFile && it.length() > 0L } }

    private fun parseConfigJson(jsonText: String, spokenIds: Set<Int>): ModelConfig {
      val root = JSONObject(jsonText)
      val arch = root.getJSONObject("architecture")
      val voicesArr = root.optJSONArray("voices")
      val voices = if (voicesArr != null) {
        List(voicesArr.length()) { voicesArr.getString(it) }
      } else {
        emptyList()
      }
      val durScale = LinkedHashMap<Int, Pair<Float, Float>>()
      root.optJSONObject("duration_scale")?.let { ds ->
        val keys = ds.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          val arr = ds.optJSONArray(k) ?: continue
          if (arr.length() >= 2) {
            durScale[k.toInt()] = arr.getDouble(0).toFloat() to arr.getDouble(1).toFloat()
          }
        }
      }
      val sharpen = root.optJSONArray("feat_sharpen")?.let { arr ->
        FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
      }
      return ModelConfig(
        voices = voices,
        width = arch.optInt("width", 256),
        heads = arch.optInt("heads", 8),
        kvHeads = arch.optInt("kv_heads", 2),
        decoderLayers = arch.optInt("decoder_layers", 3),
        featureDim = arch.optInt("feature_dim", 20),
        maxTokenFrames = arch.optInt("max_token_frames", 200),
        maxUtteranceFrames = arch.optInt("max_utterance_frames", 3000),
        edgeTokenFrames = arch.optBoolean("edge_token_frames", true),
        pauseFloor = root.optInt("pause_floor", 5),
        durationScale = durScale,
        featSharpen = sharpen,
        isInt8 = root.optBoolean("int8", false),
        spokenIds = spokenIds,
      )
    }

    private fun fileContainsAscii(file: File, needle: String): Boolean {
      val target = needle.toByteArray(Charsets.US_ASCII)
      if (target.isEmpty() || !file.isFile) return false
      return runCatching {
        val bytes = file.readBytes()
        val limit = bytes.size - target.size
        var i = 0
        while (i <= limit) {
          var match = true
          for (j in target.indices) {
            if (bytes[i + j] != target[j]) {
              match = false
              break
            }
          }
          if (match) return@runCatching true
          i++
        }
        false
      }.getOrDefault(false)
    }

    internal data class Seg(val kind: Char, val phone: String, var inherent: Boolean, var alive: Boolean = true)

    internal fun syllabifyHindiWord(word: String, droppedOut: MutableSet<String>): MutableList<Seg> {
      val segs = ArrayList<Seg>(word.length * 2)
      var pending: String? = null
      val pendingAnusvara = ArrayList<Int>()

      fun flush() {
        if (pending != null) {
          segs += Seg('V', "a", inherent = true)
          pending = null
        }
      }

      var i = 0
      while (i < word.length) {
        val ch = word[i]
        when {
          ch in DEV_CONS -> {
            flush()
            var ph = DEV_CONS.getValue(ch)
            if (i + 1 < word.length && word[i + 1] == '\u093C') {
              ph = DEV_NUKTA[ph] ?: ph
              i++
            }
            segs += Seg('C', ph, inherent = false)
            pending = ph
          }
          ch in DEV_MATRAS -> {
            if (pending == null) {
              droppedOut += ch.toString()
            } else {
              for (ph in DEV_MATRAS.getValue(ch)) {
                segs += Seg(if (ph in CONSONANT_SET) 'C' else 'V', ph, inherent = false)
              }
              pending = null
            }
          }
          ch == '\u094D' -> {
            if (pending == null) droppedOut += ch.toString() else pending = null
          }
          ch in DEV_VOWELS -> {
            flush()
            for (ph in DEV_VOWELS.getValue(ch)) {
              segs += Seg(if (ph in CONSONANT_SET) 'C' else 'V', ph, inherent = false)
            }
          }
          ch == '\u0902' -> {
            flush()
            pendingAnusvara += segs.size
            segs += Seg('A', "", inherent = false)
          }
          ch == '\u0901' -> {
            flush()
            segs += Seg('N', "~", inherent = false)
          }
          ch == '\u0903' -> {
            flush()
            segs += Seg('C', "h", inherent = false)
          }
          ch == '\u093D' -> {
            // Avagraha: silent
          }
          ch == 'ॐ' -> {
            flush()
            segs += Seg('V', "oo", inherent = false)
            segs += Seg('C', "m", inherent = false)
          }
          else -> {
            if (!ch.isWhitespace()) droppedOut += ch.toString()
          }
        }
        i++
      }
      flush()

      for (idx in pendingAnusvara) {
        val nxt = ((idx + 1) until segs.size).firstOrNull { segs[it].kind == 'C' || segs[it].kind == 'V' }?.let { segs[it] }
        segs[idx] = if (nxt != null && nxt.kind == 'C' && nxt.phone in HOMORGANIC) {
          Seg('C', HOMORGANIC.getValue(nxt.phone), inherent = false)
        } else {
          Seg('N', "~", inherent = false)
        }
      }
      return segs
    }

    internal fun applySchwaDeletion(segs: MutableList<Seg>): List<Seg> {
      val vowelIdx = segs.indices.filter { segs[it].kind == 'V' }

      fun isV(i: Int): Boolean = i in segs.indices && segs[i].alive && segs[i].kind == 'V'

      fun prevKind(i: Int): Int {
        var j = i - 1
        while (j >= 0 && (!segs[j].alive || segs[j].kind == 'N')) j--
        return j
      }

      fun nextKind(i: Int): Int {
        var j = i + 1
        while (j < segs.size && (!segs[j].alive || segs[j].kind == 'N')) j++
        return j
      }

      if (vowelIdx.size > 1) {
        val last = vowelIdx.last()
        val c1 = prevKind(last)
        val c0 = if (c1 >= 0) prevKind(c1) else -1
        val clusterGlide = c1 >= 0 && c0 >= 0 &&
          segs[c1].kind == 'C' && segs[c0].kind == 'C' &&
          segs[c1].phone in setOf("y", "r", "w")
        if (segs[last].inherent && nextKind(last) >= segs.size && !clusterGlide) {
          segs[last].alive = false
        }
      }

      for (idxPos in vowelIdx.lastIndex downTo 1) {
        val i = vowelIdx[idxPos]
        if (!(segs[i].alive && segs[i].inherent)) continue
        val c1 = prevKind(i)
        val v1 = if (c1 >= 0) prevKind(c1) else -1
        val c2 = nextKind(i)
        val v2 = if (c2 < segs.size) nextKind(c2) else segs.size
        if (c1 >= 0 && segs[c1].kind == 'C' && isV(v1) &&
          c2 < segs.size && segs[c2].kind == 'C' && isV(v2)
        ) {
          segs[i].alive = false
        }
      }
      return segs.filter { it.alive }
    }

    internal fun hindiTextToPhones(rawText: String): Pair<List<String>, List<String>> {
      var text = Normalizer.normalize(rawText, Normalizer.Form.NFC)
      text = text.filterNot { it in ZW_CHARS || it in STRIP_CHARS }
      val out = mutableListOf("<bos>")
      val dropped = LinkedHashSet<String>()

      for (match in TOKEN_SPLIT_RE.findAll(text)) {
        val raw = match.value
        if (raw in PUNCT_MAP) {
          val p = PUNCT_MAP[raw] ?: continue
          if (out.last() == "<bos>") continue
          if (out.last() == "_") out.removeAt(out.lastIndex)
          if (out.last() in PUNCT_TOKENS) {
            if (p != ",") out[out.lastIndex] = p
            continue
          }
          out += p
          continue
        }
        val segs = applySchwaDeletion(syllabifyHindiWord(raw, dropped))
        if (segs.isEmpty()) continue
        if (out.last() != "<bos>" && out.last() != "_" && out.last() !in PUNCT_TOKENS) {
          out += "_"
        }
        segs.forEach { out += it.phone }
      }

      while (out.size > 1 && out.last() == "_") out.removeAt(out.lastIndex)
      if (out.size == 1) return out to dropped.toList()
      if (out.last() !in PUNCT_TOKENS) out += "."
      out += "<eos>"
      return out to dropped.toList()
    }

    internal fun indianiseTokens(tokens: List<String>): List<String> =
      tokens.map { EN_INDIAN[it] ?: it }

    internal fun englishIpaToTokens(ipa: String, indian: Boolean): Pair<List<String>, List<String>> {
      val out = mutableListOf("<bos>")
      val dropped = LinkedHashSet<String>()
      var i = 0
      while (i < ipa.length) {
        val c = ipa[i]
        if (c in EN_DROP) {
          i++
          continue
        }
        val tok = EN_SHARED[c] ?: if (c == 'Q') "en_O" else "en_$c".takeIf { it in PHONE_TO_ID }
        if (tok == null) {
          if (!c.isWhitespace()) dropped += c.toString()
          i++
          continue
        }
        if (tok == "_" && (out.last() == "_" || out.last() == "<bos>" || out.last() in PUNCT_TOKENS)) {
          i++
          continue
        }
        if (tok in setOf(",", ".", "?", "!") && out.last() == "_") {
          out[out.lastIndex] = tok
          i++
          continue
        }
        out += tok
        i++
      }
      while (out.size > 1 && out.last() == "_") out.removeAt(out.lastIndex)
      if (out.size == 1) return out to dropped.toList()
      if (out.last() !in PUNCT_TOKENS) out += "."
      out += "<eos>"
      val finalTokens = if (indian) indianiseTokens(out) else out
      return finalTokens to dropped.toList()
    }

    internal fun encodePhones(tokens: List<String>): LongArray =
      LongArray(tokens.size) { i -> (PHONE_TO_ID[tokens[i]] ?: 0).toLong() }

    internal fun computeDurations(
      logDur: FloatArray,
      tokens: LongArray,
      spokenIds: Set<Int>,
      voiceId: Int,
      speed: Float,
      maxTokenFrames: Int = 200,
      pauseFloor: Int = 5,
      edgeTokenFrames: Boolean = true,
      durationScale: Map<Int, Pair<Float, Float>> = emptyMap(),
    ): IntArray {
      val maxLog = ln(1.0 + maxTokenFrames.toDouble())
      val (s0, s1) = durationScale[voiceId] ?: (1.0f to 1.0f)
      return IntArray(tokens.size) { i ->
        val tok = tokens[i].toInt()
        val isSpoken = tok in spokenIds
        val isPause = !isSpoken && tok > 2
        val raw = expm1(logDur[i].toDouble().coerceIn(0.0, maxLog))
        val scaled = raw * when {
          isSpoken -> s0.toDouble()
          isPause -> s1.toDouble()
          else -> 1.0
        }
        var d = (scaled / speed.toDouble()).roundToInt().coerceIn(0, maxTokenFrames)
        if (isSpoken && d < 1) d = 1
        if (pauseFloor > 0 && isPause && d < pauseFloor) d = 0
        val zero = tok == 0 || (!edgeTokenFrames && (tok == 1 || tok == 2))
        if (zero) 0 else d
      }
    }

    internal fun expandEncoder(
      enc: Array<FloatArray>,
      durations: IntArray,
      maxTokenFrames: Int = 200,
    ): Array<FloatArray> {
      val totalT = durations.sum()
      if (totalT <= 0 || enc.isEmpty()) return emptyArray()
      val dim = enc[0].size
      val logDenom = ln(1.0 + maxTokenFrames.toDouble())
      val out = Array(totalT) { FloatArray(dim + 4) }
      var t = 0
      for (idx in durations.indices) {
        val d = durations[idx]
        if (d <= 0) continue
        val encRow = enc[min(idx, enc.lastIndex)]
        val dd = d.toDouble()
        val logDd = (ln(1.0 + dd) / logDenom).toFloat()
        for (k in 0 until d) {
          val f = (k + 0.5) / dd
          val row = out[t++]
          System.arraycopy(encRow, 0, row, 0, dim)
          row[dim] = (2.0 * f - 1.0).toFloat()
          row[dim + 1] = sin(PI * f).toFloat()
          row[dim + 2] = cos(PI * f).toFloat()
          row[dim + 3] = logDd
        }
      }
      return out
    }

    internal fun applyFeatSharpen(frames: List<FloatArray>, sharpen: FloatArray): List<FloatArray> {
      val n = frames.size
      val bands = min(18, sharpen.size)
      return List(n) { i ->
        val src = frames[i]
        val dst = src.copyOf()
        for (b in 0 until bands) {
          var sum = 0f
          for (j in (i - 2)..(i + 2)) {
            sum += frames[j.coerceIn(0, n - 1)][b]
          }
          val mean = sum / 5f
          dst[b] = src[b] + sharpen[b] * (src[b] - mean)
        }
        dst
      }
    }

    internal fun pitchPeriodFromFeat18(feat18: Float): Long {
      val clamped = feat18.toDouble().coerceIn(-10.0, 10.0)
      return round(256.0 / 2.0.pow(clamped + 1.5)).toLong().coerceIn(32L, 255L)
    }

    internal fun deemphasizeFrameInPlace(
      exc: FloatArray,
      initialMem: Double,
      coef: Double = DEEMPHASIS_COEF,
      out: FloatArray = FloatArray(exc.size),
      outOffset: Int = 0,
    ): Double {
      var mem = initialMem
      for (k in exc.indices) {
        val x = if (exc[k].isFinite()) exc[k].toDouble() else 0.0
        val y = x + coef * mem
        out[outOffset + k] = y.toFloat()
        mem = y
      }
      return mem
    }

    internal fun deemphasizeFrame(exc: FloatArray, initialMem: Double = 0.0, coef: Double = DEEMPHASIS_COEF): Pair<FloatArray, Double> {
      val out = FloatArray(exc.size)
      val nextMem = deemphasizeFrameInPlace(exc, initialMem, coef, out, 0)
      return out to nextMem
    }

    private fun bisectText(text: String): Pair<String, String> {
      val mid = text.length / 2
      val punctCuts = text.indices.filter { text[it] in ",;:.।?!" }.map { it + 1 }.filter { it in 1 until text.length }
      val spaceCuts = text.indices.filter { text[it] == ' ' && it in 1 until text.length }
      val cuts = punctCuts.ifEmpty { spaceCuts }
      if (cuts.isEmpty()) return "" to ""
      val cut = cuts.minBy { abs(it - mid) }
      return text.substring(0, cut).trim() to text.substring(cut).trim()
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
