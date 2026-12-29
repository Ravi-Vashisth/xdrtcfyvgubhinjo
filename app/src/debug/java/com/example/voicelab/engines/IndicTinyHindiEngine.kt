package com.example.voicelab.engines

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.text.SpokenTextNormalizer
import com.example.voicelab.BakeoffAudio
import com.example.voicelab.BakeoffEngine
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Locale
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class IndicTinyConfig(
  val sampleRateHz: Int = 24_000,
  val melMean: Float = -1.7384044f,
  val melStd: Float = 2.3521352f,
  val nMels: Int = 100,
  val condDim: Int = 112,
  val addBlank: Boolean = true,
  val blankId: Long = 0L,
  val unkId: Long = 1L,
  val symbolToId: Map<Char, Long> = emptyMap(),
  val vocabSize: Int = 0,
  val vocabMode: String = "chr",
  val nTimesteps: Int = 4,
  val defaultTemperature: Float = 0.667f,
  val lengthScale: Float = 1.0f,
  val speakerLengthScales: Map<String, Float> = emptyMap(),
  val sentencePauseS: Float = 0.15f,
  val languageId: Long = 1L,
  val speakers: Map<String, Long> = DEFAULT_SPEAKERS,
  val readStyleId: Long = 0L,
  val nFft: Int = 1024,
  val hopLength: Int = 256,
  val vocoderPadding: String = "center",
  val frameMultiple: Int = 2,
) {
  companion object {
    val DEFAULT_SPEAKERS: Map<String, Long> = linkedMapOf(
      "hi_F" to 2L,
      "hi_M" to 3L,
    )
    val DEFAULT_ENGLISH_SPEAKERS: Map<String, Long> = linkedMapOf(
      "en_lim_F" to 0L,
      "en_lim_M" to 1L,
    )
  }
}

/**
 * Pure-Kotlin ONNX Runtime runner for `sulabhkatiyar/indic-tiny-tts-hindi`
 * (`text_encoder.onnx` + `flow_decoder.onnx` + `vocoder.onnx` / Vocos 24 kHz),
 * strictly under `app/src/debug/`.
 *
 * Implements the full Matcha-TTS 4-step Euler ODE CFM loop, mel denormalization,
 * and center-padded 1024-pt Radix-2 Cooley-Tukey inverse STFT with periodic Hann window.
 */
class IndicTinyHindiEngine(
  private val temperatureOverride: Float? = null,
  override val id: String = "indic_tiny_hi",
  private val isEnglishModel: Boolean = false,
) : BakeoffEngine {

  private var config = IndicTinyConfig()
  override val sampleRateHz: Int
    get() = config.sampleRateHz

  private var envRef: OrtEnvironment? = null
  private var textEncoderSession: OrtSession? = null
  private var flowDecoderSession: OrtSession? = null
  private var vocoderSession: OrtSession? = null
  private var istft: VocosIstft? = null

  @Volatile var lastDiagnostics: String = ""
    private set

  override fun diagnosticsSummary(): String = lastDiagnostics

  override suspend fun load(dir: File): Result<String> = withContext(Dispatchers.IO) {
    close()
    runCatching {
      val encFile = File(dir, "text_encoder.onnx")
      val flowFile = File(dir, "flow_decoder.onnx")
      val vocFile = File(dir, "vocoder.onnx")
      val cfgFile = File(dir, "config.json")
      val manifestFile = File(dir, "onnx_manifest.json")

      require(encFile.isFile && encFile.length() > 0L) { "Missing text_encoder.onnx in ${dir.name}/" }
      require(flowFile.isFile && flowFile.length() > 0L) { "Missing flow_decoder.onnx in ${dir.name}/" }
      require(vocFile.isFile && vocFile.length() > 0L) { "Missing vocoder.onnx in ${dir.name}/" }
      require(cfgFile.isFile && cfgFile.length() > 0L) { "Missing config.json in ${dir.name}/" }

      val parsedCfg = parseConfig(cfgFile, manifestFile, preferLang = if (isEnglishModel) "en" else "hi")
      require(parsedCfg.symbolToId.isNotEmpty()) { "config.json vocab.symbols is empty" }
      require(parsedCfg.nFft > 0 && (parsedCfg.nFft and (parsedCfg.nFft - 1)) == 0) {
        "vocoder n_fft=${parsedCfg.nFft} must be a power of 2"
      }
      require(parsedCfg.hopLength in 1..parsedCfg.nFft) {
        "Invalid vocoder hop_length=${parsedCfg.hopLength} for n_fft=${parsedCfg.nFft}"
      }
      require(parsedCfg.vocoderPadding.equals("center", ignoreCase = true)) {
        "Unsupported vocoder padding='${parsedCfg.vocoderPadding}' (expected 'center')"
      }

      val env = OrtEnvironment.getEnvironment()
      val threads = KokoroOrtEngine.recommendedThreadsForCores(Runtime.getRuntime().availableProcessors())

      var enc: OrtSession? = null
      var flow: OrtSession? = null
      var voc: OrtSession? = null
      try {
        enc = createSession(env, encFile, threads)
        flow = createSession(env, flowFile, threads)
        voc = createSession(env, vocFile, threads)
      } catch (t: Throwable) {
        runCatching { voc?.close() }
        runCatching { flow?.close() }
        runCatching { enc?.close() }
        throw t
      }

      envRef = env
      textEncoderSession = enc
      flowDecoderSession = flow
      vocoderSession = voc
      config = parsedCfg
      istft = VocosIstft(parsedCfg.nFft, parsedCfg.hopLength)
      lastDiagnostics = formatConfigHeader(parsedCfg)
      val label = if (isEnglishModel) "EN" else "HI"
      "Loaded Indic Tiny $label (${parsedCfg.vocabSize} syms, ${parsedCfg.speakers.keys.joinToString("/")}, ${threads}t, steps=${parsedCfg.nTimesteps})"
    }
  }

  override suspend fun synthesize(
    text: String,
    voice: String,
    lang: String,
  ): BakeoffAudio = withContext(Dispatchers.IO) {
    val env = checkNotNull(envRef) { "IndicTinyHindiEngine ORT env not loaded" }
    val enc = checkNotNull(textEncoderSession) { "IndicTinyHindiEngine text_encoder not loaded" }
    val flow = checkNotNull(flowDecoderSession) { "IndicTinyHindiEngine flow_decoder not loaded" }
    val voc = checkNotNull(vocoderSession) { "IndicTinyHindiEngine vocoder not loaded" }
    val stft = checkNotNull(istft) { "IndicTinyHindiEngine iSTFT not initialized" }

    val resolvedVoiceKey = voice.takeIf { it in config.speakers }
      ?: config.speakers.keys.firstOrNull()
      ?: if (isEnglishModel) "en_lim_F" else "hi_F"
    val speakerId = config.speakers[resolvedVoiceKey] ?: 2L
    val effectiveLengthScale = config.speakerLengthScales[resolvedVoiceKey] ?: config.lengthScale
    val effectiveTemp = (temperatureOverride ?: config.defaultTemperature).coerceIn(0f, 1.5f)
    val tStart = System.nanoTime()
    var ttfaMs = -1L

    val normalized = if (isEnglishModel) preprocessEnglishText(text) else preprocessHindiText(text)
    val segments = splitIntoSentences(normalized)
    if (segments.isEmpty()) {
      error(if (isEnglishModel) "Empty text after English preprocessing" else "Empty text after Hindi preprocessing")
    }

    val pauseSamples = (config.sentencePauseS * config.sampleRateHz).roundToInt().coerceAtLeast(0)
    val audioChunks = mutableListOf<FloatArray>()
    val allDropped = linkedSetOf<String>()
    var totalTokens = 0
    var totalValidFrames = 0
    var totalDroppedCount = 0

    var melRawMin = Float.POSITIVE_INFINITY
    var melRawMax = Float.NEGATIVE_INFINITY
    var melDenormMin = Float.POSITIVE_INFINITY
    var melDenormMax = Float.NEGATIVE_INFINITY
    var stftRealMin = Float.POSITIVE_INFINITY
    var stftRealMax = Float.NEGATIVE_INFINITY
    var stftImagMin = Float.POSITIVE_INFINITY
    var stftImagMax = Float.NEGATIVE_INFINITY

    for ((segIdx, segment) in segments.withIndex()) {
      val tokResult = tokenize(segment, config)
      totalTokens += tokResult.tokens.size
      allDropped.addAll(tokResult.droppedUnique)
      totalDroppedCount += tokResult.droppedCount

      // Require at least one non-blank token so empty/pure-Latin sentences fail honestly.
      val hasContent = tokResult.tokens.any { it != config.blankId }
      if (!hasContent) continue

      val encOut = runTextEncoder(env, enc, tokResult.tokens, speakerId)
      val durations = computeDurations(encOut.logw, encOut.seqLen, effectiveLengthScale)
      val fValid = durations.sum()
      if (fValid <= 0) error("Duration predictor emitted 0 frames for segment $segIdx")
      val mult = config.frameMultiple.coerceAtLeast(1)
      val rem = fValid % mult
      val fPad = if (rem == 0) fValid else fValid + (mult - rem)
      totalValidFrames += fValid

      val mu = expandMu(encOut.muX, encOut.nMels, encOut.seqLen, durations, fPad)
      val mask = FloatArray(fPad) { idx -> if (idx < fValid) 1.0f else 0.0f }

      val x = runFlowDecoderEuler(
        env = env,
        flow = flow,
        mu = mu,
        mask = mask,
        cond = encOut.cond,
        nMels = encOut.nMels,
        fPad = fPad,
        nTimesteps = config.nTimesteps.coerceAtLeast(1),
        temperature = effectiveTemp,
        seed = 0L + segIdx.toLong(),
      )

      // Slice to F_valid, verify finiteness, and denormalize mel: mel = z * std + mean.
      val melValid = FloatArray(encOut.nMels * fValid)
      var nonFiniteCount = 0
      for (c in 0 until encOut.nMels) {
        val srcBase = c * fPad
        val dstBase = c * fValid
        for (f in 0 until fValid) {
          val z = x[srcBase + f]
          if (!z.isFinite()) {
            nonFiniteCount++
            melValid[dstBase + f] = config.melMean
            continue
          }
          if (z < melRawMin) melRawMin = z
          if (z > melRawMax) melRawMax = z
          val d = z * config.melStd + config.melMean
          if (d < melDenormMin) melDenormMin = d
          if (d > melDenormMax) melDenormMax = d
          melValid[dstBase + f] = d
        }
      }
      if (nonFiniteCount > 0) {
        error("flow_decoder produced $nonFiniteCount non-finite mel value(s) in seg=$segIdx")
      }

      val vocOut = runVocoder(env, voc, melValid, encOut.nMels, fValid)
      for (v in vocOut.real) {
        if (!v.isFinite()) error("vocoder produced non-finite real STFT value in seg=$segIdx")
        if (v < stftRealMin) stftRealMin = v
        if (v > stftRealMax) stftRealMax = v
      }
      for (v in vocOut.imag) {
        if (!v.isFinite()) error("vocoder produced non-finite imag STFT value in seg=$segIdx")
        if (v < stftImagMin) stftImagMin = v
        if (v > stftImagMax) stftImagMax = v
      }

      val pcm = stft.inverseCenter(vocOut.real, vocOut.imag, vocOut.nBins, fValid)
      if (pcm.isNotEmpty()) {
        if (ttfaMs < 0L) ttfaMs = (System.nanoTime() - tStart) / 1_000_000L
        audioChunks += pcm
      }
    }

    if (audioChunks.isEmpty()) {
      val kind = if (isEnglishModel) "English" else "Devanagari"
      error("No synthesizable $kind tokens (dropped=$totalDroppedCount: ${allDropped.joinToString("")})")
    }

    val combined = concatWithPause(audioChunks, pauseSamples)
    val trimmed = trimExcessiveInternalSilence(combined, config.sampleRateHz)
    val deHarshed = applyDeHarshFilter(trimmed)
    val softLimited = applySoftPeakLimiter(deHarshed)
    val scaled = normalizeVocoderPeakIfHot(softLimited)
    val samples = scaled.samples

    var pcmMin = Float.POSITIVE_INFINITY
    var pcmMax = Float.NEGATIVE_INFINITY
    for (s in samples) {
      if (s.isFinite()) {
        if (s < pcmMin) pcmMin = s
        if (s > pcmMax) pcmMax = s
      }
    }
    if (!pcmMin.isFinite()) {
      pcmMin = 0f
      pcmMax = 0f
    }

    val droppedList = allDropped.toList()
    lastDiagnostics = String.format(
      Locale.ROOT,
      "indic[%s temp=%.3f segs=%d] tok=%d F_valid=%d dropped=%d[%s] | mel=%.2f..%.2f -> %.2f..%.2f | stftR=%.2f..%.2f stftI=%.2f..%.2f | rawPeak=%.4f scale=%.4f pcm=%.4f..%.4f",
      resolvedVoiceKey,
      effectiveTemp,
      audioChunks.size,
      totalTokens,
      totalValidFrames,
      totalDroppedCount,
      droppedList.joinToString(""),
      if (melRawMin.isFinite()) melRawMin else 0f,
      if (melRawMax.isFinite()) melRawMax else 0f,
      if (melDenormMin.isFinite()) melDenormMin else 0f,
      if (melDenormMax.isFinite()) melDenormMax else 0f,
      if (stftRealMin.isFinite()) stftRealMin else 0f,
      if (stftRealMax.isFinite()) stftRealMax else 0f,
      if (stftImagMin.isFinite()) stftImagMin else 0f,
      if (stftImagMax.isFinite()) stftImagMax else 0f,
      scaled.rawPeak,
      scaled.appliedGain,
      pcmMin,
      pcmMax,
    )

    val totalMs = (System.nanoTime() - tStart) / 1_000_000L
    BakeoffAudio(
      samples = samples,
      voice = resolvedVoiceKey,
      ttfaMs = if (ttfaMs >= 0L) ttfaMs else totalMs,
      droppedTokens = droppedList,
    )
  }

  override fun close() {
    runCatching { vocoderSession?.close() }
    runCatching { flowDecoderSession?.close() }
    runCatching { textEncoderSession?.close() }
    vocoderSession = null
    flowDecoderSession = null
    textEncoderSession = null
    istft = null
    envRef = null
  }

  private fun createSession(env: OrtEnvironment, modelFile: File, threads: Int): OrtSession =
    OrtSession.SessionOptions().use { opts ->
      opts.setIntraOpNumThreads(threads)
      opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      opts.setCPUArenaAllocator(false)
      opts.setMemoryPatternOptimization(false)
      env.createSession(modelFile.absolutePath, opts)
    }

  private class TextEncoderOutput(
    val muX: FloatArray,
    val logw: FloatArray,
    val cond: FloatArray,
    val nMels: Int,
    val seqLen: Int,
  )

  private fun runTextEncoder(
    env: OrtEnvironment,
    enc: OrtSession,
    tokens: LongArray,
    speakerId: Long,
  ): TextEncoderOutput {
    val tLen = tokens.size.toLong()
    val inputs = LinkedHashMap<String, OnnxTensor>(5)
    var res: OrtSession.Result? = null
    try {
      inputs["tokens"] = OnnxTensor.createTensor(env, LongBuffer.wrap(tokens), longArrayOf(1L, tLen))
      inputs["token_lengths"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(tLen)), longArrayOf(1L))
      inputs["language"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(config.languageId)), longArrayOf(1L))
      inputs["speaker"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(speakerId)), longArrayOf(1L))
      inputs["style"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(config.readStyleId)), longArrayOf(1L))

      res = enc.run(inputs)
      val muTensor = res.get("mu_x").orElse(null) as? OnnxTensor ?: error("text_encoder missing mu_x")
      val logwTensor = res.get("logw").orElse(null) as? OnnxTensor ?: error("text_encoder missing logw")
      val condTensor = res.get("cond").orElse(null) as? OnnxTensor ?: error("text_encoder missing cond")

      val muShape = muTensor.info.shape
      val nMels = muShape.getOrNull(1)?.toInt() ?: config.nMels
      val seqLen = muShape.getOrNull(2)?.toInt() ?: tokens.size
      return TextEncoderOutput(
        muX = readFloatTensor(muTensor),
        logw = readFloatTensor(logwTensor),
        cond = readFloatTensor(condTensor),
        nMels = nMels,
        seqLen = seqLen,
      )
    } finally {
      runCatching { res?.close() }
      for (tensor in inputs.values) runCatching { tensor.close() }
    }
  }

  private fun computeDurations(logw: FloatArray, seqLen: Int, lengthScale: Float): IntArray {
    val scale = lengthScale.toDouble().coerceIn(0.25, 4.0)
    val out = IntArray(seqLen)
    var total = 0
    for (j in 0 until seqLen) {
      val lv = logw.getOrElse(j) { -20f }
      val clamped = if (lv.isFinite()) lv.toDouble().coerceIn(-20.0, 10.0) else -20.0
      val w = max(0.0, exp(clamped) * scale)
      val d = max(1, ceil(w).toInt())
      out[j] = d
      total += d
      if (total > MAX_FRAMES_PER_SEGMENT) {
        error("Duration expansion exceeded $MAX_FRAMES_PER_SEGMENT frames (j=$j/$seqLen)")
      }
    }
    return out
  }

  private fun expandMu(
    muX: FloatArray,
    nMels: Int,
    seqLen: Int,
    durations: IntArray,
    fPad: Int,
  ): FloatArray {
    val mu = FloatArray(nMels * fPad)
    for (c in 0 until nMels) {
      val srcBase = c * seqLen
      val dstBase = c * fPad
      var outF = 0
      for (j in 0 until seqLen) {
        val value = muX[srcBase + j]
        val repeatCount = durations[j]
        for (r in 0 until repeatCount) {
          mu[dstBase + outF++] = value
        }
      }
    }
    return mu
  }

  private fun runFlowDecoderEuler(
    env: OrtEnvironment,
    flow: OrtSession,
    mu: FloatArray,
    mask: FloatArray,
    cond: FloatArray,
    nMels: Int,
    fPad: Int,
    nTimesteps: Int,
    temperature: Float,
    seed: Long,
  ): FloatArray {
    val rng = Random(seed)
    val x = FloatArray(nMels * fPad)
    for (c in 0 until nMels) {
      val base = c * fPad
      for (f in 0 until fPad) {
        val m = mask[f]
        if (m != 0f) {
          val z = rng.nextGaussian().toFloat()
          x[base + f] = (mu[base + f] + z * temperature) * m
        }
      }
    }

    val dt = 1.0f / nTimesteps.toFloat()
    val xShape = longArrayOf(1L, nMels.toLong(), fPad.toLong())
    val maskShape = longArrayOf(1L, 1L, fPad.toLong())
    val condShape = longArrayOf(1L, cond.size.toLong())
    val tShape = longArrayOf(1L)

    var maskT: OnnxTensor? = null
    var muT: OnnxTensor? = null
    var condT: OnnxTensor? = null
    try {
      maskT = OnnxTensor.createTensor(env, FloatBuffer.wrap(mask), maskShape)
      muT = OnnxTensor.createTensor(env, FloatBuffer.wrap(mu), xShape)
      condT = OnnxTensor.createTensor(env, FloatBuffer.wrap(cond), condShape)

      for (step in 0 until nTimesteps) {
        val tVal = step.toFloat() * dt
        var xT: OnnxTensor? = null
        var tT: OnnxTensor? = null
        var res: OrtSession.Result? = null
        try {
          xT = OnnxTensor.createTensor(env, FloatBuffer.wrap(x), xShape)
          tT = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(tVal)), tShape)
          res = flow.run(
            mapOf(
              "x" to xT,
              "mask" to maskT,
              "mu" to muT,
              "t" to tT,
              "cond" to condT,
            ),
          )
          val vTensor = res.get("v").orElse(null) as? OnnxTensor ?: error("flow_decoder missing output 'v'")
          val v = readFloatTensor(vTensor)
          if (v.size != x.size) error("flow_decoder v size=${v.size} != expected ${x.size}")
          for (c in 0 until nMels) {
            val base = c * fPad
            for (f in 0 until fPad) {
              val idx = base + f
              x[idx] = (x[idx] + dt * v[idx]) * mask[f]
            }
          }
        } finally {
          runCatching { res?.close() }
          runCatching { tT?.close() }
          runCatching { xT?.close() }
        }
      }
    } finally {
      runCatching { condT?.close() }
      runCatching { muT?.close() }
      runCatching { maskT?.close() }
    }
    return x
  }

  private class VocoderOutput(
    val real: FloatArray,
    val imag: FloatArray,
    val nBins: Int,
  )

  private fun runVocoder(
    env: OrtEnvironment,
    voc: OrtSession,
    melValid: FloatArray,
    nMels: Int,
    fValid: Int,
  ): VocoderOutput {
    var melT: OnnxTensor? = null
    var res: OrtSession.Result? = null
    try {
      melT = OnnxTensor.createTensor(
        env,
        FloatBuffer.wrap(melValid),
        longArrayOf(1L, nMels.toLong(), fValid.toLong()),
      )
      res = voc.run(mapOf("mel" to melT))
      val realT = res.get("real").orElse(null) as? OnnxTensor ?: error("vocoder missing output 'real'")
      val imagT = res.get("imag").orElse(null) as? OnnxTensor ?: error("vocoder missing output 'imag'")
      val nBins = realT.info.shape.getOrNull(1)?.toInt() ?: (config.nFft / 2 + 1)
      val expectedBins = config.nFft / 2 + 1
      require(nBins == expectedBins) { "vocoder nBins=$nBins != n_fft/2+1 ($expectedBins)" }
      return VocoderOutput(
        real = readFloatTensor(realT),
        imag = readFloatTensor(imagT),
        nBins = nBins,
      )
    } finally {
      runCatching { res?.close() }
      runCatching { melT?.close() }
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

  private fun readFloatTensor(tensor: OnnxTensor): FloatArray {
    val buf = tensor.floatBuffer.duplicate()
    val out = FloatArray(buf.remaining())
    buf.get(out)
    return out
  }

  companion object {
    private const val MAX_FRAMES_PER_SEGMENT = 3000 // ~32s @ 93.75 fps
    private const val VOCODER_PEAK_CEILING = 0.98f
    private const val VOCODER_PEAK_TARGET = 0.95f
    private val HINDI_LOCALE: Locale = Locale.forLanguageTag("hi-IN")
    private val ENGLISH_INDIA_LOCALE: Locale = Locale.forLanguageTag("en-IN")
    private val SENTENCE_SPLIT_REGEX = Regex("(?<=[।॥?!])\\s+|(?<!\\d)(?<![A-Z])\\.(?=\\s|$)")
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val MULTI_COMMA_REGEX = Regex(",\\s*,+")
    private val COMMA_BEFORE_END_PUNCT_REGEX = Regex(",\\s*([.?!।])")
    private val INTRA_WORD_HYPHEN_REGEX = Regex("(?<=[\\p{L}\\p{N}])[-–](?=[\\p{L}\\p{N}])")
    private val LATIN_WORD_REGEX = Regex("[A-Za-z]+(?:['’][A-Za-z]+)?")
    private val LETTER_BY_LETTER_DEVA = mapOf(
      'A' to "ए", 'B' to "बी", 'C' to "सी", 'D' to "डी", 'E' to "ई", 'F' to "एफ़",
      'G' to "जी", 'H' to "एच", 'I' to "आई", 'J' to "जे", 'K' to "के", 'L' to "एल",
      'M' to "एम", 'N' to "एन", 'O' to "ओ", 'P' to "पी", 'Q' to "क्यू", 'R' to "आर",
      'S' to "एस", 'T' to "टी", 'U' to "यू", 'V' to "वी", 'W' to "डब्ल्यू", 'X' to "एक्स",
      'Y' to "वाई", 'Z' to "ज़ेड",
    )
    private val HINGLISH_ACRONYM_MAP = mapOf(
      "RBI" to "आर बी आई", "GST" to "जी एस टी", "UPI" to "यू पी आई", "KYC" to "के वाई सी",
      "OTP" to "ओ टी पी", "PDF" to "पी डी एफ़", "PDFS" to "पी डी एफ़्स", "PPT" to "पी पी टी",
      "FY" to "एफ़ वाई", "YOY" to "वाई ओ वाई", "QOQ" to "क्यू ओ क्यू", "MOM" to "एम ओ एम",
      "NRI" to "एन आर आई", "NRIS" to "एन आर आइज़", "ATM" to "ए टी एम", "ATMS" to "ए टी एम्स",
      "CEO" to "सी ई ओ", "CEOS" to "सी ई ओज़", "GDP" to "जी डी पी", "EMI" to "ई एम आई",
      "EBITDA" to "इबिटडा", "CAGR" to "सी ए जी आर", "SEBI" to "सेबी", "ISRO" to "इसरो",
      "NITI" to "नीति", "BRICS" to "ब्रिक्स", "NASA" to "नासा", "NATO" to "नेटो",
      "UNESCO" to "यूनेस्को", "UNICEF" to "यूनिसेफ़", "AI" to "ए आई", "GB" to "जी बी",
      "MB" to "एम बी", "KB" to "के बी", "TB" to "टी बी", "AM" to "ए एम", "PM" to "पी एम",
      "IQ" to "आई क्यू", "IT" to "आई टी", "HR" to "एच आर", "URL" to "यू आर एल",
      "TV" to "टी वी", "OK" to "ओके", "USA" to "यू एस ए", "UK" to "यू के",
    )
    private val HINGLISH_WORD_MAP = mapOf(
      "zoom" to "ज़ूम", "meeting" to "मीटिंग", "revenue" to "रेवेन्यू", "profit" to "प्रॉफ़िट",
      "client" to "क्लाइंट", "call" to "कॉल", "report" to "रिपोर्ट", "deck" to "डेक",
      "budget" to "बजट", "marketing" to "मार्केटिंग", "cloud" to "क्लाउड", "backup" to "बैकअप",
      "wait" to "वेट", "bhai" to "भाई", "rohan" to "रोहन", "priya" to "प्रिया",
      "laughed" to "लाफ़्ड", "tension" to "टेंशन", "speed" to "स्पीड", "upload" to "अपलोड",
      "new" to "न्यू", "rules" to "रूल्स", "check" to "चेक", "corporate" to "कॉर्पोरेट",
      "accounts" to "अकाउंट्स", "account" to "अकाउंट", "key" to "की", "points" to "पॉइंट्स",
      "point" to "पॉइंट", "revise" to "रिवाइज़", "laxmikanth" to "लक्ष्मीकांत",
      "science" to "साइंस", "quick" to "क्विक", "exam" to "एग्ज़ाम", "he" to "ही",
      "paid" to "पेड", "for" to "फ़ॉर", "of" to "ऑफ़", "milk" to "मिल्क",
      "while" to "व्हाइल", "in" to "इन", "reserve" to "रिज़र्व", "remained" to "रिमेंड",
      "evening" to "ईवनिंग", "mock" to "मॉक", "test" to "टेस्ट", "review" to "रिव्यू",
      "custom" to "कस्टम", "word" to "वर्ड", "words" to "वर्ड्स", "keep" to "कीप",
      "going" to "गोइंग", "all" to "ऑल", "the" to "द", "best" to "बेस्ट",
      "approximately" to "अप्रॉक्सिमेटली", "year" to "ईयर", "years" to "ईयर्स",
      "over" to "ओवर", "basis" to "बेसिस", "quarter" to "क्वार्टर", "financial" to "फ़ाइनेंशियल",
      "section" to "सेक्शन", "article" to "आर्टिकल", "figure" to "फ़िगर", "figures" to "फ़िगर्स",
      "example" to "एग्ज़ाम्पल", "reference" to "रेफ़रेंस", "per" to "पर", "annum" to "एनम",
      "and" to "एंड", "or" to "ऑर", "to" to "टू", "from" to "फ़्रॉम", "with" to "विद",
      "is" to "इज़", "are" to "आर", "was" to "वॉज़", "were" to "वर", "a" to "अ",
      "an" to "एन", "on" to "ऑन", "at" to "एट", "by" to "बाई", "this" to "दिस",
      "that" to "दैट", "not" to "नॉट", "no" to "नो", "yes" to "यस", "sir" to "सर",
      "team" to "टीम", "office" to "ऑफ़िस", "email" to "ईमेल", "app" to "ऐप",
      "phone" to "फ़ोन", "bank" to "बैंक", "card" to "कार्ड", "link" to "लिंक",
      "data" to "डेटा", "file" to "फ़ाइल", "page" to "पेज", "pages" to "पेजेज़",
      "chapter" to "चैप्टर", "volume" to "वॉल्यूम", "versus" to "वर्सेस",
      "percent" to "परसेंट", "percentage" to "परसेंटेज", "plus" to "प्लस", "minus" to "माइनस",
      "zero" to "ज़ीरो", "one" to "वन", "two" to "टू", "three" to "थ्री", "four" to "फ़ोर",
      "five" to "फ़ाइव", "six" to "सिक्स", "seven" to "सेवन", "eight" to "एट", "nine" to "नाइन",
      "ten" to "टेन", "eleven" to "इलेवन", "twelve" to "ट्वेल्व", "fifteen" to "फ़िफ़्टीन",
      "twenty" to "ट्वेंटी", "thirty" to "थर्टी", "forty" to "फ़ॉर्टी", "fifty" to "फ़िफ़्टी",
      "hundred" to "हंड्रेड", "thousand" to "थाउज़ंड", "lakh" to "लाख", "crore" to "करोड़",
      "million" to "मिलियन", "billion" to "बिलियन",
      "gigabyte" to "गीगाबाइट", "gigabytes" to "गीगाबाइट्स",
      "megabyte" to "मेगाबाइट", "megabytes" to "मेगाबाइट्स",
      "kilobyte" to "किलोबाइट", "kilobytes" to "किलोबाइट्स",
      "kilometer" to "किलोमीटर", "kilometers" to "किलोमीटर्स",
      "millimeter" to "मिलीमीटर", "millimeters" to "मिलीमीटर्स",
      "milliliter" to "मिलीलीटर", "milliliters" to "मिलीलीटर्स",
      "liter" to "लीटर", "liters" to "लीटर्स", "hour" to "आवर", "hours" to "आवर्स",
      "minute" to "मिनट", "minutes" to "मिनट्स", "second" to "सेकंड", "seconds" to "सेकंड्स",
      "degree" to "डिग्री", "degrees" to "डिग्रीज़", "celsius" to "सेल्सियस", "fahrenheit" to "फ़ारेनहाइट",
      "rupee" to "रुपया", "rupees" to "रुपये", "dollar" to "डॉलर", "dollars" to "डॉलर्स",
    )

    internal data class PeakScaleResult(
      val samples: FloatArray,
      val rawPeak: Float,
      val appliedGain: Float,
    )

    /**
     * Vocos `vocoder.onnx` can emit raw STFT reconstructions above ±1.0 (`6.0–9.2x`).
     * Attenuate linearly instead of clipping so WAV output preserves headroom and zero clipped samples.
     */
    internal fun trimExcessiveInternalSilence(
      samples: FloatArray,
      sampleRateHz: Int,
      threshold: Float = 0.004f,
      maxPauseMs: Int = 350,
      targetPauseMs: Int = 220,
      crossfadeMs: Int = 5,
    ): FloatArray {
      if (samples.isEmpty() || sampleRateHz <= 0) return samples
      val maxPauseSamples = (maxPauseMs * sampleRateHz / 1000.0).roundToInt().coerceAtLeast(1)
      val targetPauseSamples = (targetPauseMs * sampleRateHz / 1000.0).roundToInt().coerceIn(0, maxPauseSamples)
      val crossfadeSamples = (crossfadeMs * sampleRateHz / 1000.0).roundToInt().coerceAtLeast(0)

      val firstActive = samples.indexOfFirst { it.isFinite() && abs(it) >= threshold }
      val lastActive = samples.indexOfLast { it.isFinite() && abs(it) >= threshold }
      if (firstActive < 0 || lastActive <= firstActive) return samples

      val out = ArrayList<Float>(samples.size)
      for (i in 0 until firstActive) out.add(samples[i])

      var i = firstActive
      while (i <= lastActive) {
        if (!samples[i].isFinite() || abs(samples[i]) < threshold) {
          val runStart = i
          while (i <= lastActive && (!samples[i].isFinite() || abs(samples[i]) < threshold)) {
            i++
          }
          val runLen = i - runStart
          if (runLen > maxPauseSamples) {
            val headLen = targetPauseSamples / 2
            val tailLen = targetPauseSamples - headLen
            val fade = minOf(crossfadeSamples, headLen, tailLen)
            for (k in 0 until headLen) {
              val s = samples[runStart + k]
              out.add(if (k >= headLen - fade && fade > 0) {
                val t = (k - (headLen - fade) + 1).toFloat() / (fade + 1).toFloat()
                s * (1f - t) + samples[i - tailLen + (k - (headLen - fade))] * t
              } else {
                s
              })
            }
            for (k in fade until tailLen) {
              out.add(samples[i - tailLen + k])
            }
          } else {
            for (k in runStart until i) out.add(samples[k])
          }
        } else {
          out.add(samples[i])
          i++
        }
      }
      for (k in lastActive + 1 until samples.size) out.add(samples[k])
      if (out.size == samples.size) return samples
      return FloatArray(out.size) { idx -> out[idx] }
    }

    internal fun applyDeHarshFilter(samples: FloatArray, alpha: Float = 0.12f): FloatArray {
      if (samples.isEmpty()) return samples
      val a = alpha.coerceIn(0f, 0.95f)
      if (a == 0f) return samples
      val oneMinusA = 1f - a
      val out = FloatArray(samples.size)
      var prev = if (samples[0].isFinite()) samples[0] else 0f
      out[0] = prev
      for (i in 1 until samples.size) {
        val x = if (samples[i].isFinite()) samples[i] else 0f
        prev = oneMinusA * x + a * prev
        out[i] = prev
      }
      return out
    }

    internal fun applySoftPeakLimiter(
      samples: FloatArray,
      threshold: Float = 0.70f,
      ceiling: Float = 0.92f,
    ): FloatArray {
      if (samples.isEmpty()) return samples
      val range = (ceiling - threshold).coerceAtLeast(1e-4f)
      var needsLimit = false
      for (s in samples) {
        if (s.isFinite() && abs(s) > threshold) {
          needsLimit = true
          break
        }
      }
      if (!needsLimit) return samples
      return FloatArray(samples.size) { i ->
        val x = samples[i]
        if (!x.isFinite()) {
          0f
        } else {
          val a = abs(x)
          if (a <= threshold) {
            x
          } else {
            val shaped = threshold + range * tanh(((a - threshold) / range).toDouble()).toFloat()
            if (x < 0f) -shaped else shaped
          }
        }
      }
    }

    internal fun normalizeVocoderPeakIfHot(combined: FloatArray): PeakScaleResult {
      var rawPeak = 0f
      for (s in combined) {
        if (s.isFinite()) {
          val a = abs(s)
          if (a > rawPeak) rawPeak = a
        }
      }
      if (rawPeak <= VOCODER_PEAK_CEILING || rawPeak <= 0f) {
        return PeakScaleResult(combined, rawPeak, 1.0f)
      }
      val gain = VOCODER_PEAK_TARGET / rawPeak
      val out = FloatArray(combined.size) { i ->
        val s = combined[i]
        if (s.isFinite()) s * gain else 0f
      }
      return PeakScaleResult(out, rawPeak, gain)
    }

    fun parseConfig(cfgFile: File, manifestFile: File? = null, preferLang: String? = null): IndicTinyConfig {
      val root = JSONObject(cfgFile.readText(Charsets.UTF_8))
      val sampleRate = root.optInt("sample_rate", 24_000)

      val melStats = root.optJSONArray("mel_stats")
      val melMean = melStats?.optDouble(0, -1.73840439356988)?.toFloat() ?: -1.7384044f
      val melStd = melStats?.optDouble(1, 2.352135264770519)?.toFloat() ?: 2.3521352f

      val vocabObj = root.optJSONObject("vocab") ?: JSONObject()
      val vocabMode = vocabObj.optString("mode", "chr")
      val addBlank = vocabObj.optBoolean("add_blank", true)
      val symbolsArr = vocabObj.optJSONArray("symbols")
      var blankId = 0L
      var unkId = 1L
      val symMap = LinkedHashMap<Char, Long>()
      val totalSyms = symbolsArr?.length() ?: 0
      if (symbolsArr != null) {
        for (i in 0 until totalSyms) {
          val raw = symbolsArr.optString(i, "")
          when {
            raw == "<blank>" -> blankId = i.toLong()
            raw == "<unk>" -> unkId = i.toLong()
            raw.startsWith("c:") -> {
              val chStr = raw.removePrefix("c:")
              if (chStr.length == 1) symMap[chStr[0]] = i.toLong()
            }
            raw.length == 1 -> symMap[raw[0]] = i.toLong()
          }
        }
      }

      val synthObj = root.optJSONObject("synthesis") ?: JSONObject()
      val nTimesteps = synthObj.optInt("n_timesteps", 4)
      val temp = synthObj.optDouble("temperature", 0.667).toFloat()
      val speakerLengthScales = LinkedHashMap<String, Float>()
      val rawLenScale = synthObj.opt("length_scale")
      val lengthScale = when (rawLenScale) {
        is JSONObject -> {
          val keys = rawLenScale.keys()
          var firstScale: Float? = null
          while (keys.hasNext()) {
            val k = keys.next()
            val v = rawLenScale.optDouble(k, Double.NaN)
            if (v.isFinite()) {
              val fv = v.toFloat()
              speakerLengthScales[k] = fv
              if (firstScale == null) firstScale = fv
            }
          }
          speakerLengthScales["default"] ?: firstScale ?: 1.0f
        }
        is Number -> rawLenScale.toFloat()
        else -> 1.0f
      }
      val pauseS = synthObj.optDouble("sentence_pause_s", 0.15).toFloat()

      val idsObj = root.optJSONObject("ids") ?: JSONObject()
      val langId = if (idsObj.has("language")) {
        idsObj.optLong("language", 1L)
      } else {
        val langsObj = idsObj.optJSONObject("languages")
        when {
          langsObj == null -> 1L
          preferLang != null && langsObj.has(preferLang) -> langsObj.optLong(preferLang, 0L)
          langsObj.has("en") -> langsObj.optLong("en", 0L)
          langsObj.has("hi") -> langsObj.optLong("hi", 1L)
          else -> {
            val firstKey = langsObj.keys().asSequence().firstOrNull()
            if (firstKey != null) langsObj.optLong(firstKey, 0L) else 0L
          }
        }
      }
      val speakers = LinkedHashMap<String, Long>()
      val spkObj = idsObj.optJSONObject("speakers")
      if (spkObj != null) {
        val keys = spkObj.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          speakers[k] = spkObj.optLong(k, 0L)
        }
      }
      if (speakers.isEmpty()) speakers.putAll(IndicTinyConfig.DEFAULT_SPEAKERS)
      val stylesObj = idsObj.optJSONObject("styles")
      val readStyleId = stylesObj?.optLong("read", 0L) ?: 0L

      val vocObj = root.optJSONObject("vocoder") ?: JSONObject()
      val nFft = vocObj.optInt("n_fft", 1024)
      val hopLength = vocObj.optInt("hop_length", 256)
      val padding = vocObj.optString("padding", "center")

      var frameMultiple = root.optInt("frame_multiple", 2)
      var nMels = root.optInt("n_mels", 100)
      if (manifestFile != null && manifestFile.isFile && manifestFile.length() > 0L) {
        runCatching {
          val m = JSONObject(manifestFile.readText(Charsets.UTF_8))
          val fm = m.optInt("frame_multiple", 0)
          if (fm > 0) frameMultiple = fm
          val nm = m.optInt("n_mels", 0)
          if (nm > 0) nMels = nm
        }
      }

      return IndicTinyConfig(
        sampleRateHz = sampleRate,
        melMean = melMean,
        melStd = melStd,
        nMels = nMels,
        addBlank = addBlank,
        blankId = blankId,
        unkId = unkId,
        symbolToId = symMap,
        vocabSize = totalSyms,
        vocabMode = vocabMode,
        nTimesteps = nTimesteps,
        defaultTemperature = temp,
        lengthScale = lengthScale,
        speakerLengthScales = speakerLengthScales,
        sentencePauseS = pauseS,
        languageId = langId,
        speakers = speakers,
        readStyleId = readStyleId,
        nFft = nFft,
        hopLength = hopLength,
        vocoderPadding = padding,
        frameMultiple = frameMultiple,
      )
    }

    fun listVoices(dir: File, isEnglishModel: Boolean = false): List<String> {
      val fallback = if (isEnglishModel) {
        IndicTinyConfig.DEFAULT_ENGLISH_SPEAKERS.keys.toList()
      } else {
        IndicTinyConfig.DEFAULT_SPEAKERS.keys.toList()
      }
      val cfgFile = File(dir, "config.json")
      if (!cfgFile.isFile || cfgFile.length() == 0L) return fallback
      return runCatching {
        parseConfig(cfgFile, preferLang = if (isEnglishModel) "en" else "hi").speakers.keys.toList()
      }.getOrDefault(fallback)
    }

    fun dumpConfigHeader(dir: File): String {
      val cfgFile = File(dir, "config.json")
      val manifestFile = File(dir, "onnx_manifest.json")
      if (!cfgFile.isFile || cfgFile.length() == 0L) return "config.json missing"
      return runCatching { formatConfigHeader(parseConfig(cfgFile, manifestFile)) }
        .getOrElse { "config.json parse error: ${it.message}" }
    }

    private fun formatConfigHeader(cfg: IndicTinyConfig): String = String.format(
      Locale.ROOT,
      "cfg: sr=%d mel=[%.4f,%.4f] vocab=%d(%s,blank=%b) steps=%d temp=%.3f len=%.2f%s pause=%.2fs lang=%d spk=%s nfft=%d hop=%d pad=%s mult=%d",
      cfg.sampleRateHz,
      cfg.melMean,
      cfg.melStd,
      cfg.vocabSize,
      cfg.vocabMode,
      cfg.addBlank,
      cfg.nTimesteps,
      cfg.defaultTemperature,
      cfg.lengthScale,
      if (cfg.speakerLengthScales.isNotEmpty()) "(${cfg.speakerLengthScales.entries.joinToString(",") { "${it.key}=${it.value}" }})" else "",
      cfg.sentencePauseS,
      cfg.languageId,
      cfg.speakers.entries.joinToString(",") { "${it.key}=${it.value}" },
      cfg.nFft,
      cfg.hopLength,
      cfg.vocoderPadding,
      cfg.frameMultiple,
    )

    internal fun preprocessEnglishText(raw: String): String {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return ""
      val normalized = SpokenTextNormalizer.stripLeadingListHyphens(
        SpokenTextNormalizer.normalize(
          rawText = trimmed,
          locale = ENGLISH_INDIA_LOCALE,
          preserveQuotes = false,
        ),
      )
      return Normalizer.normalize(normalized, Normalizer.Form.NFC)
        .replace('\u00A0', ' ')
        .replace('’', '\'')
        .replace('‘', '\'')
        .replace('“', '"')
        .replace('”', '"')
        .replace("—", ", ")
        .replace("–", ", ")
        .replace(';', ',')
        .replace(':', ',')
        .replace('(', ',')
        .replace(')', ',')
        .replace("\"", "")
        .replace("[", "")
        .replace("]", "")
        .replace("…", ".")
        .replace(INTRA_WORD_HYPHEN_REGEX, " ")
        .replace("-", " ")
        .replace(MULTI_COMMA_REGEX, ",")
        .replace(COMMA_BEFORE_END_PUNCT_REGEX, "$1")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
        .trim(',')
        .trim()
    }

    internal fun preprocessHindiText(raw: String): String {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return ""
      val normalized = SpokenTextNormalizer.stripLeadingListHyphens(
        SpokenTextNormalizer.normalize(
          rawText = trimmed,
          locale = HINDI_LOCALE,
          preserveQuotes = false,
        ),
      )
      val transliterated = transliterateLatinToDevanagari(normalized)
      return Normalizer.normalize(transliterated, Normalizer.Form.NFC)
        .replace('\u00A0', ' ')
        .replace('’', '\'')
        .replace('‘', '\'')
        .replace('“', '"')
        .replace('”', '"')
        .replace("—", ", ")
        .replace("–", ", ")
        .replace(';', ',')
        .replace(':', ',')
        .replace('(', ',')
        .replace(')', ',')
        .replace("\"", "")
        .replace("'", "")
        .replace("[", "")
        .replace("]", "")
        .replace('॥', '।')
        .replace("…", ".")
        .replace(INTRA_WORD_HYPHEN_REGEX, " ")
        .replace("-", ", ")
        .replace(MULTI_COMMA_REGEX, ",")
        .replace(COMMA_BEFORE_END_PUNCT_REGEX, "$1")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
        .trim(',')
        .trim()
    }

    internal fun transliterateLatinToDevanagari(input: String): String {
      if (input.none { it in 'A'..'Z' || it in 'a'..'z' }) return input
      return LATIN_WORD_REGEX.replace(input) { m ->
        transliterateSingleLatinToken(m.value)
      }
    }

    private fun transliterateSingleLatinToken(raw: String): String {
      val possessive = raw.endsWith("'s", ignoreCase = true) || raw.endsWith("’s", ignoreCase = true)
      val base = if (possessive) raw.dropLast(2) else raw
      if (base.isEmpty()) return raw

      val upper = base.uppercase(Locale.ROOT)
      val lower = base.lowercase(Locale.ROOT)
      val mapped = HINGLISH_ACRONYM_MAP[upper]
        ?: HINGLISH_WORD_MAP[lower]
        ?: if (base.length in 2..5 && base.all { it in 'A'..'Z' } && upper != "ZOOM") {
          base.mapNotNull { LETTER_BY_LETTER_DEVA[it] }.joinToString(" ")
        } else {
          convertLatinWordPhoneticToDevanagari(lower)
        }
      return if (possessive) "${mapped}्स" else mapped
    }

    private fun convertLatinWordPhoneticToDevanagari(word: String): String {
      if (word.isEmpty()) return ""
      val sb = StringBuilder(word.length * 2)
      var i = 0
      var atWordStart = true

      fun appendVowel(indep: String, matra: String) {
        if (atWordStart) sb.append(indep) else sb.append(matra)
        atWordStart = false
      }

      while (i < word.length) {
        val rem = word.length - i
        if (rem >= 4 && word.startsWith("tion", i)) {
          sb.append("शन"); i += 4; atWordStart = false; continue
        }
        if (rem >= 4 && word.startsWith("sion", i)) {
          sb.append("ज़न"); i += 4; atWordStart = false; continue
        }
        if (rem >= 3 && word.startsWith("ing", i)) {
          sb.append(if (atWordStart) "इंग" else "िंग"); i += 3; atWordStart = false; continue
        }
        if (rem >= 2) {
          when (word.substring(i, i + 2)) {
            "sh" -> { sb.append("श"); i += 2; atWordStart = false; continue }
            "ch" -> { sb.append("च"); i += 2; atWordStart = false; continue }
            "th" -> { sb.append("थ"); i += 2; atWordStart = false; continue }
            "dh" -> { sb.append("ध"); i += 2; atWordStart = false; continue }
            "bh" -> { sb.append("भ"); i += 2; atWordStart = false; continue }
            "ph" -> { sb.append("फ़"); i += 2; atWordStart = false; continue }
            "kh" -> { sb.append("ख"); i += 2; atWordStart = false; continue }
            "gh" -> { sb.append("घ"); i += 2; atWordStart = false; continue }
            "jh" -> { sb.append("झ"); i += 2; atWordStart = false; continue }
            "ng" -> { sb.append("ंग"); i += 2; atWordStart = false; continue }
            "ee" -> { appendVowel("ई", "ी"); i += 2; continue }
            "oo" -> { appendVowel("ऊ", "ू"); i += 2; continue }
            "ai" -> { appendVowel("ए", "े"); i += 2; continue }
            "au", "aw" -> { appendVowel("ऑ", "ॉ"); i += 2; continue }
            "ou", "ow" -> { appendVowel("आउ", "ाउ"); i += 2; continue }
            "ck" -> { sb.append("क"); i += 2; atWordStart = false; continue }
            "qu" -> { sb.append("क्व"); i += 2; atWordStart = false; continue }
          }
        }
        val ch = word[i]
        when (ch) {
          'a' -> appendVowel("अ", "ा")
          'e' -> if (i == word.lastIndex && sb.isNotEmpty()) Unit else appendVowel("ए", "े")
          'i' -> appendVowel("इ", "ि")
          'o' -> appendVowel("ओ", "ो")
          'u' -> appendVowel("उ", "ु")
          'y' -> if (i == 0) { sb.append("य"); atWordStart = false } else appendVowel("ई", "ी")
          'b' -> { sb.append("ब"); atWordStart = false }
          'c' -> {
            val next = word.getOrNull(i + 1)
            sb.append(if (next == 'e' || next == 'i' || next == 'y') "स" else "क")
            atWordStart = false
          }
          'd' -> { sb.append("ड"); atWordStart = false }
          'f' -> { sb.append("फ़"); atWordStart = false }
          'g' -> { sb.append("ग"); atWordStart = false }
          'h' -> { sb.append("ह"); atWordStart = false }
          'j' -> { sb.append("ज"); atWordStart = false }
          'k' -> { sb.append("क"); atWordStart = false }
          'l' -> { sb.append("ल"); atWordStart = false }
          'm' -> { sb.append("म"); atWordStart = false }
          'n' -> { sb.append("न"); atWordStart = false }
          'p' -> { sb.append("प"); atWordStart = false }
          'q' -> { sb.append("क"); atWordStart = false }
          'r' -> { sb.append("र"); atWordStart = false }
          's' -> { sb.append("स"); atWordStart = false }
          't' -> { sb.append("ट"); atWordStart = false }
          'v', 'w' -> { sb.append("व"); atWordStart = false }
          'x' -> { sb.append("क्स"); atWordStart = false }
          'z' -> { sb.append("ज़"); atWordStart = false }
        }
        i++
      }
      return sb.toString()
    }

    internal fun splitIntoSentences(text: String): List<String> {
      if (text.isBlank()) return emptyList()
      return text.split(SENTENCE_SPLIT_REGEX)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    }

    internal data class TokenizeResult(
      val tokens: LongArray,
      val droppedUnique: List<String>,
      val droppedCount: Int,
    )

    internal fun tokenize(text: String, cfg: IndicTinyConfig): TokenizeResult {
      val map = cfg.symbolToId
      val spaceId = map[' ']
      val ids = mutableListOf<Long>()
      val dropped = linkedSetOf<String>()
      var droppedCount = 0
      var lastWasSpace = true

      fun emitChar(ch: Char) {
        val exact = map[ch]
        if (exact != null) {
          if (spaceId != null && exact == spaceId) {
            if (!lastWasSpace) {
              ids += exact
              lastWasSpace = true
            }
          } else {
            ids += exact
            lastWasSpace = false
          }
          return
        }

        // Normalize Hindi danda fallback only if '।' is absent from vocab.
        if (ch == '।') {
          val dot = map['.']
          if (dot != null) {
            ids += dot
            lastWasSpace = false
            return
          }
        }

        // Handle precomposed nukta consonants (e.g. फ़ U+095E -> फ + ़) against vocab.
        if (ch in '\u0958'..'\u095F') {
          val decomp = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
          for (part in decomp) {
            val pid = map[part]
            if (pid != null) {
              ids += pid
              lastWasSpace = false
            } else {
              dropped += part.toString()
              droppedCount++
            }
          }
          return
        }

        // Collapse whitespace even if mapped symbol wasn't found.
        if (ch.isWhitespace()) {
          if (spaceId != null && !lastWasSpace) {
            ids += spaceId
            lastWasSpace = true
          }
          return
        }

        dropped += ch.toString()
        droppedCount++
      }

      for (ch in text) {
        emitChar(ch)
      }
      // Trim trailing space token if unmapped tail left one.
      if (spaceId != null && ids.isNotEmpty() && ids.last() == spaceId) {
        ids.removeAt(ids.lastIndex)
      }

      val finalIds = if (cfg.addBlank) {
        LongArray(ids.size * 2 + 1) { idx ->
          if (idx % 2 == 0) cfg.blankId else ids[idx / 2]
        }
      } else {
        ids.toLongArray()
      }
      return TokenizeResult(
        tokens = finalIds,
        droppedUnique = dropped.toList(),
        droppedCount = droppedCount,
      )
    }
  }
}

/**
 * Pure-Kotlin center-padded Vocos Inverse STFT matching PyTorch `torch.istft(..., center=True)`
 * with a periodic Hann window (`w[n] = 0.5 * (1 - cos(2*pi*n / N))`) and Radix-2 Cooley-Tukey IFFT.
 */
internal class VocosIstft(
  private val nFft: Int,
  private val hopLength: Int,
) {
  private val half = nFft / 2
  private val log2N = Integer.numberOfTrailingZeros(nFft)
  private val hann = DoubleArray(nFft) { n -> 0.5 * (1.0 - cos(2.0 * PI * n / nFft)) }
  private val hannSq = DoubleArray(nFft) { n -> hann[n] * hann[n] }
  private val bitRev = IntArray(nFft) { i -> Integer.reverse(i) ushr (32 - log2N) }
  private val twiddleRe = DoubleArray(half)
  private val twiddleIm = DoubleArray(half)
  private val re = DoubleArray(nFft)
  private val im = DoubleArray(nFft)

  init {
    for (k in 0 until half) {
      val angle = 2.0 * PI * k / nFft // Positive angle for inverse DFT.
      twiddleRe[k] = cos(angle)
      twiddleIm[k] = sin(angle)
    }
  }

  fun inverseCenter(realSpec: FloatArray, imagSpec: FloatArray, nBins: Int, nFrames: Int): FloatArray {
    if (nFrames <= 0) return FloatArray(0)
    val bufLen = (nFrames - 1) * hopLength + nFft
    val ola = DoubleArray(bufLen)
    val norm = DoubleArray(bufLen)
    val invN = 1.0 / nFft.toDouble()

    for (f in 0 until nFrames) {
      // Reconstruct Hermitian-symmetric full spectrum; zero DC/Nyquist imaginary components.
      re[0] = realSpec[f].toDouble()
      im[0] = 0.0
      for (k in 1 until half) {
        val srcIdx = k * nFrames + f
        val r = if (k < nBins) realSpec[srcIdx].toDouble() else 0.0
        val j = if (k < nBins) imagSpec[srcIdx].toDouble() else 0.0
        re[k] = r
        im[k] = j
        re[nFft - k] = r
        im[nFft - k] = -j
      }
      re[half] = if (half < nBins) realSpec[half * nFrames + f].toDouble() else 0.0
      im[half] = 0.0

      ifftInPlace()

      val offset = f * hopLength
      for (n in 0 until nFft) {
        val sample = re[n] * invN
        ola[offset + n] += sample * hann[n]
        norm[offset + n] += hannSq[n]
      }
    }

    val pad = half
    val outLen = (bufLen - 2 * pad).coerceAtLeast(0)
    val out = FloatArray(outLen)
    for (i in 0 until outLen) {
      val w2 = norm[pad + i]
      out[i] = if (w2 > 1e-8) (ola[pad + i] / w2).toFloat() else 0f
    }
    return out
  }

  private fun ifftInPlace() {
    for (i in 0 until nFft) {
      val j = bitRev[i]
      if (j > i) {
        val tr = re[i]; re[i] = re[j]; re[j] = tr
        val ti = im[i]; im[i] = im[j]; im[j] = ti
      }
    }

    var len = 2
    while (len <= nFft) {
      val subHalf = len ushr 1
      val step = nFft / len
      var start = 0
      while (start < nFft) {
        var twIdx = 0
        for (k in 0 until subHalf) {
          val wRe = twiddleRe[twIdx]
          val wIm = twiddleIm[twIdx]
          val i0 = start + k
          val i1 = i0 + subHalf
          val vRe = re[i1] * wRe - im[i1] * wIm
          val vIm = re[i1] * wIm + im[i1] * wRe
          re[i1] = re[i0] - vRe
          im[i1] = im[i0] - vIm
          re[i0] += vRe
          im[i0] += vIm
          twIdx += step
        }
        start += len
      }
      len = len shl 1
    }
  }
}
