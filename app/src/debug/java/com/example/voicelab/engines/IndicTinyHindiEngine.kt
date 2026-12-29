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
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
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
) : BakeoffEngine {
  override val id: String = "indic_tiny_hi"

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

      val parsedCfg = parseConfig(cfgFile, manifestFile)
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
      "Loaded Indic Tiny HI (${parsedCfg.vocabSize} syms, ${parsedCfg.speakers.keys.joinToString("/")}, ${threads}t, steps=${parsedCfg.nTimesteps})"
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

    val resolvedVoiceKey = voice.takeIf { it in config.speakers } ?: config.speakers.keys.firstOrNull() ?: "hi_F"
    val speakerId = config.speakers[resolvedVoiceKey] ?: 2L
    val effectiveTemp = (temperatureOverride ?: config.defaultTemperature).coerceIn(0f, 1.5f)
    val tStart = System.nanoTime()
    var ttfaMs = -1L

    val normalized = preprocessHindiText(text)
    val segments = splitIntoSentences(normalized)
    if (segments.isEmpty()) error("Empty text after Hindi preprocessing")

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
      val durations = computeDurations(encOut.logw, encOut.seqLen, config.lengthScale)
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
        seed = 42L + segIdx.toLong(),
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
      error("No synthesizable Devanagari tokens (dropped=$totalDroppedCount: ${allDropped.joinToString("")})")
    }

    val combined = concatWithPause(audioChunks, pauseSamples)
    var pcmMin = Float.POSITIVE_INFINITY
    var pcmMax = Float.NEGATIVE_INFINITY
    for (s in combined) {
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
      "indic[%s temp=%.3f segs=%d] tok=%d F_valid=%d dropped=%d[%s] | mel=%.2f..%.2f -> %.2f..%.2f | stftR=%.2f..%.2f stftI=%.2f..%.2f | pcm=%.4f..%.4f",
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
      pcmMin,
      pcmMax,
    )

    val totalMs = (System.nanoTime() - tStart) / 1_000_000L
    BakeoffAudio(
      samples = combined,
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
    private val HINDI_LOCALE: Locale = Locale.forLanguageTag("hi-IN")
    private val SENTENCE_SPLIT_REGEX = Regex("(?<=[।॥?!])\\s+|(?<!\\d)(?<![A-Z])\\.(?=\\s|$)")
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val NEEDS_NORMALIZE_REGEX = Regex("[0-9₹\$€£%°/=+×÷±≤≥≠≈]|\\b(?:Dr|Mr|Mrs|Ms|Prof|St|Sr|Jr|FY|Rs)\\.")

    fun parseConfig(cfgFile: File, manifestFile: File? = null): IndicTinyConfig {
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
      val lengthScale = synthObj.optDouble("length_scale", 1.0).toFloat()
      val pauseS = synthObj.optDouble("sentence_pause_s", 0.15).toFloat()

      val idsObj = root.optJSONObject("ids") ?: JSONObject()
      val langId = idsObj.optLong("language", 1L)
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

    fun listVoices(dir: File): List<String> {
      val cfgFile = File(dir, "config.json")
      if (!cfgFile.isFile || cfgFile.length() == 0L) return IndicTinyConfig.DEFAULT_SPEAKERS.keys.toList()
      return runCatching { parseConfig(cfgFile).speakers.keys.toList() }
        .getOrDefault(IndicTinyConfig.DEFAULT_SPEAKERS.keys.toList())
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
      "cfg: sr=%d mel=[%.4f,%.4f] vocab=%d(%s,blank=%b) steps=%d temp=%.3f len=%.2f pause=%.2fs spk=%s nfft=%d hop=%d pad=%s mult=%d",
      cfg.sampleRateHz,
      cfg.melMean,
      cfg.melStd,
      cfg.vocabSize,
      cfg.vocabMode,
      cfg.addBlank,
      cfg.nTimesteps,
      cfg.defaultTemperature,
      cfg.lengthScale,
      cfg.sentencePauseS,
      cfg.speakers.entries.joinToString(",") { "${it.key}=${it.value}" },
      cfg.nFft,
      cfg.hopLength,
      cfg.vocoderPadding,
      cfg.frameMultiple,
    )

    internal fun preprocessHindiText(raw: String): String {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return ""
      val normalized = if (NEEDS_NORMALIZE_REGEX.containsMatchIn(trimmed)) {
        SpokenTextNormalizer.stripLeadingListHyphens(
          SpokenTextNormalizer.normalize(
            rawText = trimmed,
            locale = HINDI_LOCALE,
            preserveQuotes = false,
          ),
        )
      } else {
        trimmed
      }
      return Normalizer.normalize(normalized, Normalizer.Form.NFC)
        .replace('\u00A0', ' ')
        .replace('’', '\'')
        .replace('‘', '\'')
        .replace('“', '"')
        .replace('”', '"')
        .replace('–', '-')
        .replace('—', '-')
        .replace('॥', '।')
        .replace("…", "...")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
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
