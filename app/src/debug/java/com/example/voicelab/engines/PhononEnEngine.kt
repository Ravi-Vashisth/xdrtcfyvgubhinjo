package com.example.voicelab.engines

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.example.engine.audio.KokoroOrtEngine
import com.example.voicelab.BakeoffAudio
import com.example.voicelab.BakeoffEngine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Locale
import java.util.Random
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class PhononVoiceOption(
  val fileName: String,
  val displayName: String,
)

data class PhononConfig(
  val padTokenId: Long = 3L,
  val audioBosTokenId: Long = 4L,
  val audioPromptTokenId: Long = 5L,
  val audioLatentTokenId: Long = 6L,
  val eosThreshold: Float = 4.0f,
  val numHiddenLayers: Int = 6,
  val numAttentionHeads: Int = 8,
  val headDim: Int = 64,
  val latentDim: Int = 32,
  val audioPromptDim: Int = 512,
  val blockSize: Int = 8,
  val samplesPerFrame: Int = 1920,
  val sampleRateHz: Int = 24_000,
)

/**
 * Pure-Kotlin ONNX Runtime runner for `onnx-community/phonon-31m-en-ONNX` (`model_int8.onnx` +
 * `mimi_decoder_int8.onnx`), strictly under `src/debug/`.
 *
 * Zero hardcoded tokenizer assumptions: reads `model.type` / `vocab` / `merges` / `normalizer` /
 * `pre_tokenizer` directly from `tokenizer.json`, logs exact step-0 tensor shapes for verification,
 * releases every intermediate `OnnxTensor` deterministically, and closes both sessions on [close].
 */
class PhononEnEngine(
  private val temperature: Float = DEFAULT_TEMPERATURE,
) : BakeoffEngine {
  enum class PrefillLayout {
    TEXT_IDS_FULL_POS_FULL_MASK,
    TEXT_ONLY_NO_BOS_FULL_POS,
    PROMPT1_TEXT_FULL_POS,
    PROMPT1_TEXT_P1T_POS,
    TEXT_IDS_TEXT_POS_FULL_MASK,
    TEXT_IDS_TEXT_POS_TEXT_MASK,
    FULL_IDS_FULL_POS,
    FULL_IDS_P_PLUS_FULL,
  }

  override val id: String = "phonon_en"
  private var config = PhononConfig()
  override val sampleRateHz: Int
    get() = config.sampleRateHz

  private var envRef: OrtEnvironment? = null
  private var lmSession: OrtSession? = null
  private var mimiSession: OrtSession? = null
  private var tokenizer: PhononTokenizer? = null
  private var baseDir: File? = null
  private var availableVoices: List<PhononVoiceOption> = emptyList()
  private var loggedFirstCall = false
  private var cachedPrefillLayout: PrefillLayout? = null
  private var lmIoSummary: String = ""

  @Volatile var lastDiagnostics: String = ""
    private set

  override fun diagnosticsSummary(): String = lastDiagnostics

  override suspend fun load(dir: File): Result<String> = withContext(Dispatchers.IO) {
    close()
    runCatching {
      val lmFile = File(dir, "model_int8.onnx")
      val mimiFile = File(dir, "mimi_decoder_int8.onnx")
      val tokFile = File(dir, "tokenizer.json")
      val cfgFile = File(dir, "config.json")
      require(lmFile.isFile && lmFile.length() > 0L) { "Missing model_int8.onnx in ${dir.name}/" }
      require(mimiFile.isFile && mimiFile.length() > 0L) { "Missing mimi_decoder_int8.onnx in ${dir.name}/" }
      require(tokFile.isFile && tokFile.length() > 0L) { "Missing tokenizer.json in ${dir.name}/" }

      val parsedCfg = parseConfig(cfgFile)
      val parsedTok = PhononTokenizer.fromFile(tokFile)
      val voices = listVoices(dir)
      require(voices.isNotEmpty()) { "No speaker .bin files found in ${dir.name}/" }

      val env = OrtEnvironment.getEnvironment()
      val threads = KokoroOrtEngine.recommendedThreadsForCores(Runtime.getRuntime().availableProcessors())
      val lm = OrtSession.SessionOptions().use { opts ->
        opts.setIntraOpNumThreads(threads)
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.setCPUArenaAllocator(false)
        opts.setMemoryPatternOptimization(false)
        env.createSession(lmFile.absolutePath, opts)
      }
      val mimi = try {
        OrtSession.SessionOptions().use { opts ->
          opts.setIntraOpNumThreads(threads)
          opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
          opts.setCPUArenaAllocator(false)
          opts.setMemoryPatternOptimization(false)
          env.createSession(mimiFile.absolutePath, opts)
        }
      } catch (t: Throwable) {
        runCatching { lm.close() }
        throw t
      }

      // Inspect dynamic LM input/output tensor metadata so prefill sequence alignment stays explicit.
      val noiseInfo = lm.inputInfo["noise"]?.info as? TensorInfo
      val detectedBlock = noiseInfo?.shape?.getOrNull(1)?.toInt()?.takeIf { it > 0 } ?: parsedCfg.blockSize
      val detectedLatentDim = noiseInfo?.shape?.getOrNull(2)?.toInt()?.takeIf { it > 0 } ?: parsedCfg.latentDim
      val ioDesc = listOf("input_ids", "attention_mask", "position_ids", "audio_prompt_latents", "noise")
        .joinToString(" ") { name ->
          val shape = (lm.inputInfo[name]?.info as? TensorInfo)?.shape?.contentToString() ?: "?"
          "$name=$shape"
        }

      envRef = env
      lmSession = lm
      mimiSession = mimi
      tokenizer = parsedTok
      baseDir = dir
      availableVoices = voices
      loggedFirstCall = false
      cachedPrefillLayout = null
      lmIoSummary = ioDesc
      config = parsedCfg.copy(blockSize = detectedBlock, latentDim = detectedLatentDim)
      lastDiagnostics = "${parsedTok.dumpHeader()} | lmIo: $ioDesc | temp=$temperature"
      "Loaded Phonon-31M-EN (${voices.size} voices, ${threads}t, block=${config.blockSize}, temp=$temperature, ${parsedTok.modelType})"
    }
  }

  override suspend fun synthesize(
    text: String,
    voice: String,
    lang: String,
  ): BakeoffAudio = withContext(Dispatchers.IO) {
    val lm = checkNotNull(lmSession) { "PhononEnEngine LM not loaded" }
    val mimi = checkNotNull(mimiSession) { "PhononEnEngine Mimi decoder not loaded" }
    val tok = checkNotNull(tokenizer) { "PhononEnEngine tokenizer not loaded" }
    val dir = checkNotNull(baseDir) { "PhononEnEngine directory missing" }
    val env = checkNotNull(envRef) { "ORT environment missing" }

    val selectedVoice = availableVoices.firstOrNull {
      it.fileName == voice || it.displayName.equals(voice, ignoreCase = true)
    } ?: availableVoices.firstOrNull { it.fileName == "default.bin" } ?: availableVoices.first()

    val (promptLatents, promptFrames) = loadSpeakerPrompt(File(dir, selectedVoice.fileName), config.audioPromptDim)
    val textIds = tok.encode(text)
    val dropped = if (textIds.isEmpty()) listOf("<empty>") else emptyList()
    val maxFrames = max(32, textIds.size * 12).coerceAtMost(MAX_FRAMES_CAP)
    val rng = Random(0L)

    val tStart = System.nanoTime()
    var ttfaMs = -1L

    val collectedLatents = FloatArrayList()
    var pastAudioLatents = FloatArray(0)
    var pastAudioFrames = 0L
    val pastKeys = Array(config.numHiddenLayers) { FloatArray(0) }
    val pastValues = Array(config.numHiddenLayers) { FloatArray(0) }
    var pastKvLen = 0L

    var step = 0
    var generatedFrames = 0
    var eosTriggered = false

    while (generatedFrames < maxFrames && !eosTriggered && step < MAX_STEPS_CAP) {
      val isPrefill = step == 0
      val noiseData = buildNoiseBlock(config.blockSize * config.latentDim, rng)

      val inputs = LinkedHashMap<String, OnnxTensor>(18)
      var result: OrtSession.Result? = null
      try {
        val chosenLayout: PrefillLayout?
        val seqLenUsed: Long
        val totalAttnLenUsed: Long
        if (isPrefill) {
          val attemptOrder = cachedPrefillLayout?.let { listOf(it) } ?: PrefillLayout.entries
          var matchedLayout: PrefillLayout? = null
          var matchedSeqLen = 0L
          var matchedAttnLen = 0L
          var lastPrefillErr: Throwable? = null
          for (cand in attemptOrder) {
            if (cand == PrefillLayout.TEXT_ONLY_NO_BOS_FULL_POS && textIds.isEmpty()) continue
            val (stepIds, posIds, attnMask) = buildPrefillVectors(cand, promptFrames, textIds)
            val stepSeqLen = stepIds.size.toLong()
            val stepAttnLen = attnMask.size.toLong()
            try {
              populateStepInputs(
                inputs = inputs,
                env = env,
                stepInputIds = stepIds,
                posIds = posIds,
                attnMask = attnMask,
                stepPromptData = promptLatents,
                stepPromptFrames = promptFrames.toLong(),
                pastAudioLatents = pastAudioLatents,
                pastAudioFrames = pastAudioFrames,
                noiseData = noiseData,
                pastKeys = pastKeys,
                pastValues = pastValues,
                pastKvLen = pastKvLen,
              )
              result = lm.run(inputs)
              matchedLayout = cand
              matchedSeqLen = stepSeqLen
              matchedAttnLen = stepAttnLen
              break
            } catch (t: Throwable) {
              lastPrefillErr = t
              runCatching { result?.close() }
              result = null
              for (tensor in inputs.values) runCatching { tensor.close() }
              inputs.clear()
            }
          }
          if (matchedLayout == null || result == null) {
            error(
              "Phonon prefill failed across ${attemptOrder.size} layouts " +
                "(P=$promptFrames, T_raw=${textIds.size}, $lmIoSummary): ${lastPrefillErr?.message}",
            )
          }
          cachedPrefillLayout = matchedLayout
          chosenLayout = matchedLayout
          seqLenUsed = matchedSeqLen
          totalAttnLenUsed = matchedAttnLen
        } else {
          val stepInputIds = LongArray(config.blockSize) { config.audioLatentTokenId }
          val stepSeqLen = stepInputIds.size.toLong()
          val totalAttnLen = pastKvLen + stepSeqLen
          val attnMask = LongArray(totalAttnLen.toInt()) { 1L }
          val posIds = LongArray(stepInputIds.size) { idx -> pastKvLen + idx.toLong() }
          populateStepInputs(
            inputs = inputs,
            env = env,
            stepInputIds = stepInputIds,
            posIds = posIds,
            attnMask = attnMask,
            stepPromptData = EMPTY_FLOATS,
            stepPromptFrames = 0L,
            pastAudioLatents = pastAudioLatents,
            pastAudioFrames = pastAudioFrames,
            noiseData = noiseData,
            pastKeys = pastKeys,
            pastValues = pastValues,
            pastKvLen = pastKvLen,
          )
          result = lm.run(inputs)
          chosenLayout = cachedPrefillLayout
          seqLenUsed = stepSeqLen
          totalAttnLenUsed = totalAttnLen
        }

        val latTensor = result.get("audio_latents").orElse(null) as? OnnxTensor
          ?: error("Missing output audio_latents")
        val presAudioTensor = result.get("present.audio_latents").orElse(null) as? OnnxTensor
          ?: error("Missing output present.audio_latents")
        val eosTensor = result.get("eos_logits").orElse(null) as? OnnxTensor
          ?: error("Missing output eos_logits")
        val presK0Tensor = result.get("present.0.key").orElse(null) as? OnnxTensor
          ?: error("Missing output present.0.key")

        val latShape = latTensor.info.shape
        val presAudioShape = presAudioTensor.info.shape
        val k0Shape = presK0Tensor.info.shape
        val eosVals = readFloatTensor(eosTensor)
        val newLatents = readFloatTensor(latTensor)
        val newPresAudio = readFloatTensor(presAudioTensor)

        val outFrames = latShape.getOrNull(1)?.toInt() ?: 0
        if (!loggedFirstCall) {
          loggedFirstCall = true
          val eosMin = eosVals.minOrNull() ?: 0f
          val eosMax = eosVals.maxOrNull() ?: 0f
          lastDiagnostics = buildString {
            append(tok.dumpHeader())
            append("\nlmIo: ").append(lmIoSummary)
            append("\nstep0: layout=").append(chosenLayout?.name ?: "unknown")
            append(" voice=").append(selectedVoice.fileName)
            append(" temp=").append(temperature)
            append(" P=").append(promptFrames)
            append(" T=").append(textIds.size)
            append(" inIds=").append(seqLenUsed)
            append(" attn=").append(totalAttnLenUsed)
            append(" audio_latents=").append(latShape.contentToString())
            append(" present.audio_latents=").append(presAudioShape.contentToString())
            append(" present.0.key=").append(k0Shape.contentToString())
            append(String.format(Locale.ROOT, " eos=[%.2f..%.2f]", eosMin, eosMax))
          }
        }

        // Check EOS across emitted frames inside this block; keep frames up to & including EOS frame.
        var keepFrames = outFrames
        for (f in 0 until minOf(outFrames, eosVals.size)) {
          if (eosVals[f] > config.eosThreshold) {
            keepFrames = f + 1
            eosTriggered = true
            break
          }
        }
        val keepFloats = keepFrames * config.latentDim
        if (keepFloats > 0 && keepFloats <= newLatents.size) {
          collectedLatents.append(newLatents, keepFloats)
          generatedFrames += keepFrames
          if (ttfaMs < 0L) {
            ttfaMs = (System.nanoTime() - tStart) / 1_000_000L
          }
        }

        pastAudioLatents = newPresAudio
        pastAudioFrames = presAudioShape.getOrNull(1) ?: (pastAudioFrames + outFrames)
        pastKvLen = k0Shape.getOrNull(2) ?: totalAttnLenUsed

        for (layer in 0 until config.numHiddenLayers) {
          val kT = result.get("present.$layer.key").orElse(null) as? OnnxTensor
            ?: error("Missing output present.$layer.key")
          val vT = result.get("present.$layer.value").orElse(null) as? OnnxTensor
            ?: error("Missing output present.$layer.value")
          pastKeys[layer] = readFloatTensor(kT)
          pastValues[layer] = readFloatTensor(vT)
        }

        if (outFrames <= 0) break
      } finally {
        runCatching { result?.close() }
        for (tensor in inputs.values) {
          runCatching { tensor.close() }
        }
      }
      step++
    }

    if (generatedFrames <= 0) {
      error("Phonon generated 0 latent frames (steps=$step)")
    }

    val pcm = decodeMimi(env, mimi, collectedLatents.toFloatArray(), generatedFrames)
    val totalMs = (System.nanoTime() - tStart) / 1_000_000L
    BakeoffAudio(
      samples = pcm,
      voice = selectedVoice.displayName,
      ttfaMs = if (ttfaMs >= 0L) ttfaMs else totalMs,
      droppedTokens = dropped,
    )
  }

  private fun decodeMimi(
    env: OrtEnvironment,
    mimi: OrtSession,
    latents: FloatArray,
    numFrames: Int,
  ): FloatArray {
    var latT: OnnxTensor? = null
    var lenT: OnnxTensor? = null
    var res: OrtSession.Result? = null
    return try {
      latT = OnnxTensor.createTensor(
        env,
        FloatBuffer.wrap(latents),
        longArrayOf(1L, numFrames.toLong(), config.latentDim.toLong()),
      )
      lenT = OnnxTensor.createTensor(
        env,
        LongBuffer.wrap(longArrayOf(numFrames.toLong())),
        longArrayOf(1L),
      )
      res = mimi.run(mapOf("audio_latents" to latT, "num_frames" to lenT))
      val audioTensor = res.get("audio_values").orElse(null) as? OnnxTensor
        ?: error("Missing Mimi output audio_values")
      val lengthsTensor = res.get("audio_lengths").orElse(null) as? OnnxTensor
      val rawAudio = readFloatTensor(audioTensor)
      val targetLen = if (lengthsTensor != null) {
        val lenArr = LongArray(lengthsTensor.longBuffer.remaining())
        lengthsTensor.longBuffer.duplicate().get(lenArr)
        lenArr.firstOrNull()?.toInt()?.coerceIn(0, rawAudio.size) ?: rawAudio.size
      } else {
        (numFrames * config.samplesPerFrame).coerceAtMost(rawAudio.size)
      }
      if (targetLen == rawAudio.size) rawAudio else rawAudio.copyOf(targetLen)
    } finally {
      runCatching { res?.close() }
      runCatching { latT?.close() }
      runCatching { lenT?.close() }
    }
  }

  private fun buildPrefillVectors(
    layout: PrefillLayout,
    promptFrames: Int,
    textIds: LongArray,
  ): Triple<LongArray, LongArray, LongArray> {
    val tFull = textIds.size + 1
    val p = promptFrames.coerceAtLeast(0)
    val inIds: LongArray
    val posLen: Int
    val posStart: Long
    val maskLen: Int
    when (layout) {
      PrefillLayout.TEXT_IDS_FULL_POS_FULL_MASK -> {
        inIds = LongArray(tFull) { i -> if (i < textIds.size) textIds[i] else config.audioBosTokenId }
        posLen = p + tFull
        posStart = 0L
        maskLen = p + tFull
      }
      PrefillLayout.TEXT_ONLY_NO_BOS_FULL_POS -> {
        inIds = textIds
        posLen = p + textIds.size
        posStart = 0L
        maskLen = p + textIds.size
      }
      PrefillLayout.PROMPT1_TEXT_FULL_POS -> {
        inIds = LongArray(tFull + 1) { i ->
          when (i) {
            0 -> config.audioPromptTokenId
            tFull -> config.audioBosTokenId
            else -> textIds[i - 1]
          }
        }
        posLen = p + tFull
        posStart = 0L
        maskLen = p + tFull
      }
      PrefillLayout.PROMPT1_TEXT_P1T_POS -> {
        inIds = LongArray(tFull + 1) { i ->
          when (i) {
            0 -> config.audioPromptTokenId
            tFull -> config.audioBosTokenId
            else -> textIds[i - 1]
          }
        }
        posLen = p + tFull + 1
        posStart = 0L
        maskLen = p + tFull + 1
      }
      PrefillLayout.TEXT_IDS_TEXT_POS_FULL_MASK -> {
        inIds = LongArray(tFull) { i -> if (i < textIds.size) textIds[i] else config.audioBosTokenId }
        posLen = tFull
        posStart = p.toLong()
        maskLen = p + tFull
      }
      PrefillLayout.TEXT_IDS_TEXT_POS_TEXT_MASK -> {
        inIds = LongArray(tFull) { i -> if (i < textIds.size) textIds[i] else config.audioBosTokenId }
        posLen = tFull
        posStart = 0L
        maskLen = tFull
      }
      PrefillLayout.FULL_IDS_FULL_POS -> {
        inIds = LongArray(p + tFull) { i ->
          when {
            i < p -> config.audioPromptTokenId
            i - p < textIds.size -> textIds[i - p]
            else -> config.audioBosTokenId
          }
        }
        posLen = p + tFull
        posStart = 0L
        maskLen = p + tFull
      }
      PrefillLayout.FULL_IDS_P_PLUS_FULL -> {
        inIds = LongArray(p + tFull) { i ->
          when {
            i < p -> config.audioPromptTokenId
            i - p < textIds.size -> textIds[i - p]
            else -> config.audioBosTokenId
          }
        }
        posLen = p + p + tFull
        posStart = 0L
        maskLen = p + p + tFull
      }
    }
    val posIds = LongArray(posLen) { i -> posStart + i.toLong() }
    val attnMask = LongArray(maskLen) { 1L }
    return Triple(inIds, posIds, attnMask)
  }

  private fun populateStepInputs(
    inputs: MutableMap<String, OnnxTensor>,
    env: OrtEnvironment,
    stepInputIds: LongArray,
    posIds: LongArray,
    attnMask: LongArray,
    stepPromptData: FloatArray,
    stepPromptFrames: Long,
    pastAudioLatents: FloatArray,
    pastAudioFrames: Long,
    noiseData: FloatArray,
    pastKeys: Array<FloatArray>,
    pastValues: Array<FloatArray>,
    pastKvLen: Long,
  ) {
    inputs["input_ids"] = OnnxTensor.createTensor(
      env,
      LongBuffer.wrap(stepInputIds),
      longArrayOf(1L, stepInputIds.size.toLong()),
    )
    inputs["audio_prompt_latents"] = OnnxTensor.createTensor(
      env,
      FloatBuffer.wrap(stepPromptData),
      longArrayOf(1L, stepPromptFrames, config.audioPromptDim.toLong()),
    )
    inputs["attention_mask"] = OnnxTensor.createTensor(
      env,
      LongBuffer.wrap(attnMask),
      longArrayOf(1L, attnMask.size.toLong()),
    )
    inputs["position_ids"] = OnnxTensor.createTensor(
      env,
      LongBuffer.wrap(posIds),
      longArrayOf(1L, posIds.size.toLong()),
    )
    inputs["past_key_values.audio_latents"] = OnnxTensor.createTensor(
      env,
      FloatBuffer.wrap(pastAudioLatents),
      longArrayOf(1L, pastAudioFrames, config.latentDim.toLong()),
    )
    inputs["noise"] = OnnxTensor.createTensor(
      env,
      FloatBuffer.wrap(noiseData),
      longArrayOf(1L, config.blockSize.toLong(), config.latentDim.toLong()),
    )
    for (layer in 0 until config.numHiddenLayers) {
      val kvShape = longArrayOf(1L, config.numAttentionHeads.toLong(), pastKvLen, config.headDim.toLong())
      inputs["past_key_values.$layer.key"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(pastKeys[layer]), kvShape)
      inputs["past_key_values.$layer.value"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(pastValues[layer]), kvShape)
    }
  }

  override fun close() {
    runCatching { lmSession?.close() }
    runCatching { mimiSession?.close() }
    lmSession = null
    mimiSession = null
    tokenizer = null
    baseDir = null
    envRef = null
    availableVoices = emptyList()
    cachedPrefillLayout = null
    lmIoSummary = ""
  }

  private fun buildNoiseBlock(size: Int, rng: Random): FloatArray {
    if (temperature <= 0f) return FloatArray(size)
    val scale = sqrt(temperature)
    return FloatArray(size) { (rng.nextGaussian().toFloat() * scale) }
  }

  private fun loadSpeakerPrompt(binFile: File, promptDim: Int): Pair<FloatArray, Int> {
    val bytes = binFile.readBytes()
    val floats = FloatArray(bytes.size / 4)
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
    require(floats.isNotEmpty() && floats.size % promptDim == 0) {
      "Invalid speaker .bin size=${bytes.size} for promptDim=$promptDim (${binFile.name})"
    }
    return floats to (floats.size / promptDim)
  }

  private fun readFloatTensor(tensor: OnnxTensor): FloatArray {
    val buf = tensor.floatBuffer.duplicate()
    val out = FloatArray(buf.remaining())
    buf.get(out)
    return out
  }

  companion object {
    const val DEFAULT_TEMPERATURE = 0.3f
    private const val MAX_FRAMES_CAP = 375 // 30s @ 12.5 Hz
    private const val MAX_STEPS_CAP = 96
    private val EMPTY_FLOATS = FloatArray(0)

    fun parseConfig(cfgFile: File): PhononConfig {
      if (!cfgFile.isFile || cfgFile.length() == 0L) return PhononConfig()
      return runCatching {
        val obj = JSONObject(cfgFile.readText(Charsets.UTF_8))
        val frameRate = obj.optDouble("frame_rate", 12.5).takeIf { it > 0.0 } ?: 12.5
        val sr = obj.optInt("sample_rate", obj.optInt("sampling_rate", 24_000))
        PhononConfig(
          padTokenId = obj.optLong("pad_token_id", 3L),
          audioBosTokenId = obj.optLong("audio_bos_token_id", 4L),
          audioPromptTokenId = obj.optLong("audio_prompt_token_id", 5L),
          audioLatentTokenId = obj.optLong("audio_latent_token_id", 6L),
          eosThreshold = obj.optDouble("eos_threshold", 4.0).toFloat(),
          numHiddenLayers = obj.optInt("num_hidden_layers", 6),
          numAttentionHeads = obj.optInt("num_attention_heads", 8),
          headDim = obj.optInt("head_dim", 64),
          latentDim = obj.optInt("latent_dim", 32),
          audioPromptDim = obj.optInt("audio_prompt_dim", 512),
          samplesPerFrame = (sr / frameRate).toInt().coerceAtLeast(1),
          sampleRateHz = sr,
        )
      }.getOrDefault(PhononConfig())
    }

    fun listVoices(dir: File): List<PhononVoiceOption> {
      if (!dir.isDirectory) return emptyList()
      val nameMap = mutableMapOf<String, String>()
      val jsonl = File(dir, "voices.jsonl")
      if (jsonl.isFile) {
        runCatching {
          jsonl.forEachLine(Charsets.UTF_8) { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEachLine
            val obj = JSONObject(trimmed)
            val id = listOf("id", "voice_id", "speaker_id", "key", "file", "filename")
              .firstNotNullOfOrNull { k -> obj.optString(k).takeIf { it.isNotBlank() } }
              ?.substringBeforeLast('.')
              ?: return@forEachLine
            val label = listOf("name", "display_name", "label", "voice_name")
              .firstNotNullOfOrNull { k -> obj.optString(k).takeIf { it.isNotBlank() } }
              ?: id
            nameMap[id] = label
          }
        }
      }
      val bins = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".bin", ignoreCase = true) }
        ?.sortedBy { if (it.name == "default.bin") "" else it.name }
        .orEmpty()
      return bins.map { f ->
        val stem = f.name.removeSuffix(".bin")
        val label = nameMap[stem] ?: when (stem) {
          "default" -> "Default"
          "LMDIYE0Oa377Qh6Z" -> "Easton"
          "40QrMVgAxFiUnP9f" -> "Micah"
          "NbpkqMVS3CJeq2j8" -> "Zoey"
          "NIWIOv5vTi5eRMj8" -> "Juniper"
          else -> stem
        }
        PhononVoiceOption(fileName = f.name, displayName = label)
      }
    }

    fun dumpTokenizerHeader(dir: File): String {
      val tokFile = File(dir, "tokenizer.json")
      if (!tokFile.isFile || tokFile.length() == 0L) return "tokenizer.json missing"
      return runCatching { PhononTokenizer.fromFile(tokFile).dumpHeader() }
        .getOrElse { "tokenizer parse error: ${it.message}" }
    }
  }
}

private class FloatArrayList(initialCapacity: Int = 4096) {
  private var data = FloatArray(initialCapacity)
  private var size = 0

  fun append(src: FloatArray, count: Int) {
    if (count <= 0) return
    val needed = size + count
    if (needed > data.size) {
      val nextCap = max(needed, data.size * 2)
      data = data.copyOf(nextCap)
    }
    System.arraycopy(src, 0, data, size, count)
    size = needed
  }

  fun toFloatArray(): FloatArray = data.copyOf(size)
}

/**
 * Pure-Kotlin reader for Hugging Face `tokenizer.json` supporting both SentencePiece Unigram
 * (Viterbi DP) and BPE merges, driven strictly by the loaded JSON metadata.
 */
internal class PhononTokenizer private constructor(
  val modelType: String,
  private val vocabSize: Int,
  private val normalizerDesc: String,
  private val preTokenizerDesc: String,
  private val unkId: Long,
  private val spaceChar: String,
  private val prependSpace: Boolean,
  private val lowercase: Boolean,
  private val unigramScores: Map<String, Pair<Long, Double>>?,
  private val maxUnigramLen: Int,
  private val bpeVocab: Map<String, Long>?,
  private val bpeMergeRanks: Map<Pair<String, String>, Int>?,
  private val normalizerReplaces: List<Pair<Regex, String>>,
) {
  fun encode(rawText: String): LongArray {
    var text = Normalizer.normalize(rawText, Normalizer.Form.NFC)
    if (lowercase) text = text.lowercase(Locale.ROOT)
    for ((regex, repl) in normalizerReplaces) {
      text = regex.replace(text, repl)
    }
    if (text.isEmpty()) return LongArray(0)

    val normalized = if (spaceChar.isNotEmpty()) {
      val replaced = text.replace(" ", spaceChar)
      if (prependSpace && !replaced.startsWith(spaceChar)) spaceChar + replaced else replaced
    } else {
      text
    }

    val ids = mutableListOf<Long>()
    if (unigramScores != null) {
      encodeUnigram(normalized, ids)
    } else if (bpeVocab != null && bpeMergeRanks != null) {
      encodeBpe(normalized, ids)
    }
    return ids.toLongArray()
  }

  fun dumpHeader(sample: String = "Hello, Doctor Sharma!"): String {
    val ids = encode(sample).joinToString(",")
    return "tok: type=$modelType vocab=$vocabSize norm=$normalizerDesc pre=$preTokenizerDesc sample(\"$sample\")=[$ids]"
  }

  private fun encodeUnigram(text: String, out: MutableList<Long>) {
    val table = unigramScores ?: return
    val n = text.length
    val bestScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
    val bestPrev = IntArray(n + 1) { -1 }
    val bestId = LongArray(n + 1) { unkId }
    bestScore[0] = 0.0

    for (i in 0 until n) {
      if (bestScore[i] == Double.NEGATIVE_INFINITY) continue
      val limit = minOf(n, i + maxUnigramLen)
      var matchedAny = false
      for (j in i + 1..limit) {
        val piece = text.substring(i, j)
        val entry = table[piece] ?: continue
        matchedAny = true
        val cand = bestScore[i] + entry.second
        if (cand > bestScore[j]) {
          bestScore[j] = cand
          bestPrev[j] = i
          bestId[j] = entry.first
        }
      }
      if (!matchedAny) {
        val stepEnd = if (Character.isHighSurrogate(text[i]) && i + 1 < n) i + 2 else i + 1
        val single = text.substring(i, stepEnd)
        val singleEntry = table[single]
        val cand = bestScore[i] + (singleEntry?.second ?: -20.0)
        if (cand > bestScore[stepEnd]) {
          bestScore[stepEnd] = cand
          bestPrev[stepEnd] = i
          bestId[stepEnd] = singleEntry?.first ?: unkId
        }
      }
    }

    val rev = mutableListOf<Long>()
    var cur = n
    while (cur > 0) {
      val prev = bestPrev[cur]
      if (prev < 0) break
      rev += bestId[cur]
      cur = prev
    }
    for (k in rev.indices.reversed()) out += rev[k]
  }

  private fun encodeBpe(text: String, out: MutableList<Long>) {
    val vocab = bpeVocab ?: return
    val ranks = bpeMergeRanks ?: return
    val symbols = mutableListOf<String>()
    var i = 0
    while (i < text.length) {
      val cp = text.codePointAt(i)
      symbols += String(Character.toChars(cp))
      i += Character.charCount(cp)
    }
    while (symbols.size >= 2) {
      var bestRank = Int.MAX_VALUE
      var bestIdx = -1
      for (k in 0 until symbols.size - 1) {
        val rank = ranks[symbols[k] to symbols[k + 1]] ?: continue
        if (rank < bestRank) {
          bestRank = rank
          bestIdx = k
        }
      }
      if (bestIdx < 0) break
      val merged = symbols[bestIdx] + symbols[bestIdx + 1]
      symbols[bestIdx] = merged
      symbols.removeAt(bestIdx + 1)
    }
    for (sym in symbols) {
      out += (vocab[sym] ?: unkId)
    }
  }

  companion object {
    fun fromFile(file: File): PhononTokenizer {
      val root = JSONObject(file.readText(Charsets.UTF_8))
      val model = root.optJSONObject("model") ?: error("tokenizer.json missing 'model'")
      val type = model.optString("type", "Unknown")

      val normalizerObj = root.optJSONObject("normalizer")
      val normDesc = normalizerObj?.optString("type", "None") ?: "None"
      val (lowercase, normReplaces) = parseNormalizer(normalizerObj)

      val preObj = root.optJSONObject("pre_tokenizer")
      val preDesc = preObj?.optString("type", "None") ?: "None"
      val (spaceChar, prependSpace) = parseMetaspace(preObj, normalizerObj)

      return when {
        type.equals("Unigram", ignoreCase = true) -> {
          val arr = model.optJSONArray("vocab") ?: JSONArray()
          val table = HashMap<String, Pair<Long, Double>>(arr.length() * 2)
          var maxLen = 1
          for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i) ?: continue
            val piece = pair.optString(0)
            val score = pair.optDouble(1, -10.0)
            table[piece] = i.toLong() to score
            if (piece.length > maxLen) maxLen = piece.length
          }
          val unk = model.optLong("unk_id", 0L)
          PhononTokenizer(
            modelType = type,
            vocabSize = arr.length(),
            normalizerDesc = normDesc,
            preTokenizerDesc = preDesc,
            unkId = unk,
            spaceChar = spaceChar,
            prependSpace = prependSpace,
            lowercase = lowercase,
            unigramScores = table,
            maxUnigramLen = maxLen,
            bpeVocab = null,
            bpeMergeRanks = null,
            normalizerReplaces = normReplaces,
          )
        }
        type.equals("BPE", ignoreCase = true) -> {
          val vocabObj = model.optJSONObject("vocab") ?: JSONObject()
          val vocabMap = HashMap<String, Long>(vocabObj.length() * 2)
          val keys = vocabObj.keys()
          while (keys.hasNext()) {
            val k = keys.next()
            vocabMap[k] = vocabObj.optLong(k, 0L)
          }
          val mergesArr = model.optJSONArray("merges") ?: JSONArray()
          val ranks = HashMap<Pair<String, String>, Int>(mergesArr.length() * 2)
          for (i in 0 until mergesArr.length()) {
            val item = mergesArr.opt(i)
            val pair = when (item) {
              is String -> {
                val parts = item.split(' ', limit = 2)
                if (parts.size == 2) parts[0] to parts[1] else null
              }
              is JSONArray -> {
                if (item.length() >= 2) item.optString(0) to item.optString(1) else null
              }
              else -> null
            }
            if (pair != null) ranks[pair] = i
          }
          val unkToken = model.optString("unk_token", "")
          val unk = vocabMap[unkToken] ?: 0L
          PhononTokenizer(
            modelType = type,
            vocabSize = vocabMap.size,
            normalizerDesc = normDesc,
            preTokenizerDesc = preDesc,
            unkId = unk,
            spaceChar = spaceChar,
            prependSpace = prependSpace,
            lowercase = lowercase,
            unigramScores = null,
            maxUnigramLen = 1,
            bpeVocab = vocabMap,
            bpeMergeRanks = ranks,
            normalizerReplaces = normReplaces,
          )
        }
        else -> error("Unsupported tokenizer model.type='$type'")
      }
    }

    private fun parseNormalizer(obj: JSONObject?): Pair<Boolean, List<Pair<Regex, String>>> {
      if (obj == null) return false to emptyList()
      var lower = false
      val replaces = mutableListOf<Pair<Regex, String>>()
      fun walk(node: JSONObject) {
        when (node.optString("type")) {
          "Lowercase" -> lower = true
          "Sequence" -> {
            val list = node.optJSONArray("normalizers") ?: return
            for (i in 0 until list.length()) {
              list.optJSONObject(i)?.let(::walk)
            }
          }
          "Replace" -> {
            val pat = node.optJSONObject("pattern") ?: return
            val str = pat.optString("String", "")
            val regexStr = pat.optString("Regex", "")
            val content = node.optString("content", "")
            if (str.isNotEmpty()) {
              replaces += Regex(Regex.escape(str)) to content
            } else if (regexStr.isNotEmpty()) {
              runCatching { Regex(regexStr) }.getOrNull()?.let { replaces += it to content }
            }
          }
        }
      }
      walk(obj)
      return lower to replaces
    }

    private fun parseMetaspace(preObj: JSONObject?, normObj: JSONObject?): Pair<String, Boolean> {
      var replacement = ""
      var prepend = false
      fun walkPre(node: JSONObject?) {
        if (node == null) return
        when (node.optString("type")) {
          "Metaspace" -> {
            replacement = node.optString("replacement", "▁")
            val scheme = node.optString("prepend_scheme", "")
            prepend = if (scheme.isNotEmpty()) scheme != "never" else node.optBoolean("add_prefix_space", true)
          }
          "Sequence" -> {
            val list = node.optJSONArray("pretokenizers") ?: return
            for (i in 0 until list.length()) walkPre(list.optJSONObject(i))
          }
        }
      }
      walkPre(preObj)
      // Fallback for HuggingFace tokenizers that put Prepend("▁") in normalizer instead of Metaspace.
      if (replacement.isEmpty() && normObj != null) {
        fun walkNorm(node: JSONObject) {
          when (node.optString("type")) {
            "Prepend" -> {
              val p = node.optString("prepend", "")
              if (p == "▁") {
                replacement = "▁"
                prepend = true
              }
            }
            "Replace" -> {
              val pat = node.optJSONObject("pattern")
              val c = node.optString("content", "")
              if (pat?.optString("String") == " " && c == "▁") replacement = "▁"
            }
            "Sequence" -> {
              val list = node.optJSONArray("normalizers") ?: return
              for (i in 0 until list.length()) list.optJSONObject(i)?.let(::walkNorm)
            }
          }
        }
        walkNorm(normObj)
      }
      return replacement to prepend
    }
  }
}
