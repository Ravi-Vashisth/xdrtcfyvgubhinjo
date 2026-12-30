package com.example.voicelab.engines

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.speech.FolioBooksLoader
import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.text.HindiDevanagariG2p
import com.example.voicelab.BakeoffAudio
import com.example.voicelab.BakeoffEngine
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Locale
import java.util.Random
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin ONNX Runtime runner for `Oomni/mithi-v1-edge` strictly under `app/src/debug/`.
 *
 * ZERO eSpeak-NG / GPL: uses existing `EnglishOovG2p` (US English, `british=false`),
 * `HindiDevanagariG2p`, and `KokoroIpaMapper`, plus pure-Kotlin SentencePiece `ModelProto`
 * (`spiece.model.gz`), `old2new.npy.gz`, and 13-head `depth.bin.gz` MLP.
 */
class MithiEdgeEngine(
  private val context: Context,
  private val unpackedDir: File,
  private val writerTemp: Float = DEFAULT_WRITER_TEMP,
  private val writerTopP: Float = DEFAULT_WRITER_TOP_P,
) : BakeoffEngine {
  override val id: String = "mithi_edge"
  override val sampleRateHz: Int = SAMPLE_RATE_HZ

  private var envRef: OrtEnvironment? = null
  private var bertSession: OrtSession? = null
  private var readerSession: OrtSession? = null
  private var writerMemSession: OrtSession? = null
  private var writerKvSession: OrtSession? = null
  private var writerStepSession: OrtSession? = null
  private var decoderSession: OrtSession? = null
  private var modelSrcDir: File? = null

  private var frontend: MithiFrontend? = null
  private var sentencePiece: MithiSentencePiece? = null
  private var old2new: LongArray? = null
  private var depthMlp: MithiDepthMlp? = null
  private var speechBooks: LoadedSpeechBooks? = null
  private var voices: Map<String, FloatArray> = emptyMap()
  private var voiceIndices: Map<String, Long> = emptyMap()
  private var writerLangIndices: Map<String, Long> = DEFAULT_WRITER_LANGS
  private var kvPastKShapeTemplate: LongArray = longArrayOf(3L, 1L, 4L, -1L, 64L)
  private var kvSeqAxis: Int = 3
  private var kvIoDesc: String = ""

  @Volatile var lastDiagnostics: String = ""
    private set

  override fun diagnosticsSummary(): String = lastDiagnostics

  override suspend fun load(dir: File): Result<String> = withContext(Dispatchers.IO) {
    close()
    runCatching {
      val cfgFile = File(dir, "config.json")
      val mithiFile = File(dir, "mithi.json")
      val voicesFile = File(dir, "voices.json")
      val depthJsonFile = File(dir, "depth.json")
      val depthBinFile = File(dir, "depth.bin.gz")
      val old2NewFile = File(dir, "old2new.npy.gz")
      val spieceFile = File(dir, "spiece.model.gz")

      require(cfgFile.isFile) { "Missing config.json in ${dir.name}/" }
      require(mithiFile.isFile) { "Missing mithi.json in ${dir.name}/" }
      require(voicesFile.isFile) { "Missing voices.json in ${dir.name}/" }
      require(depthJsonFile.isFile && depthBinFile.isFile) { "Missing depth.json/depth.bin.gz in ${dir.name}/" }

      val loadedFrontend = MithiFrontend.fromConfigFiles(cfgFile, mithiFile)
      val mithiJson = JSONObject(mithiFile.readText(Charsets.UTF_8))
      val loadedVoices = parseVoicesJson(voicesFile)
      require(loadedVoices.isNotEmpty()) { "No voices found in voices.json" }

      val spkMap = parseIndexMap(mithiJson.opt("voices"), DEFAULT_VOICE_ORDER)
      val langMap = parseIndexMap(mithiJson.opt("writer_langs"), DEFAULT_LANG_ORDER)
        .ifEmpty { DEFAULT_WRITER_LANGS }
      val loadedDepth = MithiDepthMlp.load(depthBinFile, depthJsonFile)
      val loadedSp = if (spieceFile.isFile) runCatching { MithiSentencePiece.loadFromGz(spieceFile) }.getOrNull() else null
      val loadedOld2New = if (old2NewFile.isFile) runCatching { MithiSentencePiece.loadOld2NewNpyGz(old2NewFile) }.getOrNull() else null
      val books = runCatching {
        FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(context.applicationContext)
      }.getOrNull()

      if (!unpackedDir.exists()) unpackedDir.mkdirs()
      val bertFile = resolveOnnxFile(dir, unpackedDir, "bert.onnx")
      val readerFile = resolveOnnxFile(dir, unpackedDir, "reader.onnx")
      val memFile = resolveOnnxFile(dir, unpackedDir, "writer_mem.onnx")
      val kvFile = resolveOnnxFile(dir, unpackedDir, "writer_kv.onnx")
      val decFile = resolveOnnxFile(dir, unpackedDir, "decoder.onnx")

      val env = OrtEnvironment.getEnvironment()
      val threads = KokoroOrtEngine.recommendedThreadsForCores(Runtime.getRuntime().availableProcessors())

      var sBert: OrtSession? = null
      var sReader: OrtSession? = null
      var sMem: OrtSession? = null
      var sKv: OrtSession? = null
      var sDec: OrtSession? = null
      try {
        sBert = createSession(env, bertFile, threads)
        sReader = createSession(env, readerFile, threads)
        sMem = createSession(env, memFile, 1)
        sKv = createSession(env, kvFile, 1)
        sDec = createSession(env, decFile, threads)
      } catch (t: Throwable) {
        listOf(sDec, sKv, sMem, sReader, sBert).forEach { s -> runCatching { s?.close() } }
        throw t
      }

      val pastKShapeRaw = (sKv.inputInfo["past_k"]?.info as? TensorInfo)?.shape
        ?: longArrayOf(3L, 1L, 4L, -1L, 64L)
      val detectedSeqAxis = pastKShapeRaw.indexOfFirst { it < 0L }
        .takeIf { it >= 0 }
        ?: (pastKShapeRaw.size - 2).coerceAtLeast(0)
      val kvDesc = "past_k=${pastKShapeRaw.contentToString()} seqAx=$detectedSeqAxis stepOuts=lazy"

      envRef = env
      modelSrcDir = dir
      bertSession = sBert
      readerSession = sReader
      writerMemSession = sMem
      writerKvSession = sKv
      writerStepSession = null
      decoderSession = sDec

      frontend = loadedFrontend
      sentencePiece = loadedSp
      old2new = loadedOld2New
      depthMlp = loadedDepth
      speechBooks = books
      voices = loadedVoices
      voiceIndices = spkMap
      writerLangIndices = langMap
      kvPastKShapeTemplate = pastKShapeRaw
      kvSeqAxis = detectedSeqAxis
      kvIoDesc = kvDesc

      val spStatus = if (loadedSp != null && loadedOld2New != null) "sp=OK" else "sp=FALLBACK_ZERO"
      lastDiagnostics = "loaded: voices=${loadedVoices.size} vocab=${loadedFrontend.vocab.size} $spStatus threads=${threads}t ar=1t arena=false temp=$writerTemp topP=$writerTopP $kvDesc"
      "Loaded Mithi v1-edge (${loadedVoices.size} voices, ${threads}t/ar1t, $spStatus)"
    }
  }

  override suspend fun synthesize(
    text: String,
    voice: String,
    lang: String,
  ): BakeoffAudio = withContext(Dispatchers.IO) {
    val requested = voice.trim().lowercase(Locale.ROOT)
    require(requested !in EXCLUDED_VOICES) {
      "Voice '$requested' is excluded from MithiEdgeEngine"
    }
    require(requested.isEmpty() || requested in ALLOWED_VOICES) {
      "Voice '$requested' is not in ALLOWED_VOICES ($ALLOWED_VOICES)"
    }

    val env = checkNotNull(envRef) { "MithiEdgeEngine not loaded" }
    val fe = checkNotNull(frontend) { "MithiFrontend not initialized" }
    val depth = checkNotNull(depthMlp) { "MithiDepthMlp not initialized" }

    val voiceKey = if (requested.isEmpty()) {
      voices.keys.firstOrNull { it in ALLOWED_VOICES } ?: error("No allowed voices loaded")
    } else {
      requested.takeIf { it in voices }
        ?: throw IllegalArgumentException("Allowed voice '$requested' missing from loaded voices.json")
    }
    val fullStyle = checkNotNull(voices[voiceKey]) { "Missing style vector for $voiceKey" }
    val style128 = if (fullStyle.size >= STYLE_DIM) fullStyle.copyOf(STYLE_DIM) else FloatArray(STYLE_DIM).also {
      System.arraycopy(fullStyle, 0, it, 0, fullStyle.size)
    }
    val spkId = voiceIndices[voiceKey] ?: DEFAULT_VOICE_ORDER.indexOf(voiceKey).takeIf { it >= 0 }?.toLong() ?: 0L
    val autoLangKey = if (HindiDevanagariG2p.containsDevanagari(text)) "hi" else "en"
    val langId = writerLangIndices[autoLangKey] ?: if (autoLangKey == "hi") 0L else 1L

    val chunks = splitTextIntoChunks(text, maxChars = MAX_CHARS_PER_CHUNK, sampleRateHz = SAMPLE_RATE_HZ)
    val pcmChunks = mutableListOf<Pair<FloatArray, Int>>()
    val allDropped = linkedSetOf<String>()

    var usedKvCache = true
    var kvFailureReason = ""
    var hasWordUsed = false
    var totalWords = 0
    var totalGroups = 0
    var totalBreaths = 0
    var totalT = 0
    var totalF = 0
    val tStart = System.nanoTime()
    var ttfaMs = -1L

    for ((chunkIdx, chunk) in chunks.withIndex()) {
      val subRes = synthesizeChunkRecursive(
        env = env,
        fe = fe,
        depth = depth,
        chunkText = chunk.text,
        pauseAfterSamples = chunk.pauseAfterSamples,
        style128 = style128,
        spkId = spkId,
        langId = langId,
        seed = chunkIdx.toLong(),
        depthLevel = 0,
        tStartNs = tStart,
      )
      allDropped.addAll(subRes.droppedTokens)
      if (!subRes.usedKv) usedKvCache = false
      if (subRes.kvErr.isNotBlank()) kvFailureReason = subRes.kvErr
      if (subRes.hasWordUsed) hasWordUsed = true
      totalWords += subRes.totalWords
      totalGroups += subRes.totalGroups
      totalBreaths += subRes.totalBreaths
      totalT += subRes.totalT
      totalF += subRes.totalF
      if (ttfaMs < 0L && subRes.ttfaMs >= 0L) ttfaMs = subRes.ttfaMs
      pcmChunks.addAll(subRes.audioWithPauses)
    }

    if (pcmChunks.isEmpty()) {
      error("Mithi generated 0 audio samples (dropped=${allDropped.joinToString("")})")
    }

    val combinedRaw = concatChunksWithPauses(pcmChunks)
    val combined = postProcessCombinedAudio(combinedRaw, SAMPLE_RATE_HZ)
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

    val droppedList = allDropped.toList()
    lastDiagnostics = String.format(
      Locale.ROOT,
      "mithi[%s lang=%s temp=%.2f topP=%.2f] chunks=%d kv=%b%s hasWord=%b words=%d/%d breaths=%d T=%d F=%d dropped=%d[%s] pcm=%.4f..%.4f",
      voiceKey,
      autoLangKey,
      writerTemp,
      writerTopP,
      pcmChunks.size,
      usedKvCache,
      if (kvFailureReason.isNotBlank()) "(${kvFailureReason.take(64)})" else "",
      hasWordUsed,
      totalGroups,
      totalWords,
      totalBreaths,
      totalT,
      totalF,
      droppedList.size,
      droppedList.joinToString(""),
      pMin,
      pMax,
    )

    val totalMs = (System.nanoTime() - tStart) / 1_000_000L
    BakeoffAudio(
      samples = combined,
      voice = voiceKey,
      ttfaMs = if (ttfaMs >= 0L) ttfaMs else totalMs,
      droppedTokens = droppedList,
    )
  }

  private class ChunkSynthResult(
    val audioWithPauses: List<Pair<FloatArray, Int>>,
    val droppedTokens: List<String>,
    val usedKv: Boolean,
    val kvErr: String,
    val hasWordUsed: Boolean,
    val totalWords: Int,
    val totalGroups: Int,
    val totalBreaths: Int,
    val totalT: Int,
    val totalF: Int,
    val ttfaMs: Long,
  )

  private fun synthesizeChunkRecursive(
    env: OrtEnvironment,
    fe: MithiFrontend,
    depth: MithiDepthMlp,
    chunkText: String,
    pauseAfterSamples: Int,
    style128: FloatArray,
    spkId: Long,
    langId: Long,
    seed: Long,
    depthLevel: Int,
    tStartNs: Long,
  ): ChunkSynthResult {
    val enc = fe.encode(chunkText, speechBooks)
    if (enc.encIds.size <= 2) {
      return ChunkSynthResult(emptyList(), enc.droppedTokens, true, "", false, 0, 0, 0, 0, 0, -1L)
    }

    if (enc.encIds.size > MAX_PHONEMES_PER_CHUNK && chunkText.contains(' ') && depthLevel < 4) {
      val (left, right) = splitAtWordMidpoint(chunkText)
      if (left.isNotEmpty() && right.isNotEmpty()) {
        val clausePause = (CLAUSE_PAUSE_S * SAMPLE_RATE_HZ).toInt()
        val resA = synthesizeChunkRecursive(
          env, fe, depth, left, clausePause, style128, spkId, langId, seed * 2L, depthLevel + 1, tStartNs,
        )
        val resB = synthesizeChunkRecursive(
          env, fe, depth, right, pauseAfterSamples, style128, spkId, langId, seed * 2L + 1L, depthLevel + 1, tStartNs,
        )
        return ChunkSynthResult(
          audioWithPauses = resA.audioWithPauses + resB.audioWithPauses,
          droppedTokens = (enc.droppedTokens + resA.droppedTokens + resB.droppedTokens).distinct(),
          usedKv = resA.usedKv && resB.usedKv,
          kvErr = resB.kvErr.ifBlank { resA.kvErr },
          hasWordUsed = resA.hasWordUsed || resB.hasWordUsed,
          totalWords = resA.totalWords + resB.totalWords,
          totalGroups = resA.totalGroups + resB.totalGroups,
          totalBreaths = resA.totalBreaths + resB.totalBreaths,
          totalT = resA.totalT + resB.totalT,
          totalF = resA.totalF + resB.totalF,
          ttfaMs = if (resA.ttfaMs >= 0L) resA.ttfaMs else resB.ttfaMs,
        )
      }
    }

    val ne = enc.encIds.size
    val (wordVec, hasWord) = runIndicBert(env, enc)
    val hEnc = runReader(env, enc.encIds, wordVec, hasWord, spkId, langId)
    val (memK, memV, memShape) = runWriterMem(env, hEnc, ne)
    val rng = Random(seed)

    val ar = runWriterLoop(
      env = env,
      encIds = enc.encIds,
      hEnc = hEnc,
      memK = memK,
      memV = memV,
      memShape = memShape,
      depth = depth,
      pauseIds = fe.pauseIds,
      rng = rng,
    )
    val pcm = decodeProsodyAndAudio(
      env = env,
      decIds = ar.decIds,
      codes = ar.codes,
      style128 = style128,
    )
    val chunkAudio = if (pcm.audio.isNotEmpty()) DebugAudioPolish.removeDcOffset(pcm.audio) else pcm.audio
    val list = if (chunkAudio.isNotEmpty()) listOf(chunkAudio to pauseAfterSamples) else emptyList()
    val ttfa = if (chunkAudio.isNotEmpty()) (System.nanoTime() - tStartNs) / 1_000_000L else -1L
    return ChunkSynthResult(
      audioWithPauses = list,
      droppedTokens = enc.droppedTokens,
      usedKv = ar.usedKv,
      kvErr = ar.kvErr,
      hasWordUsed = hasWord.any { it },
      totalWords = enc.words.size,
      totalGroups = enc.nGroups,
      totalBreaths = ar.breathsInserted,
      totalT = pcm.tFrames,
      totalF = pcm.fFrames,
      ttfaMs = ttfa,
    )
  }

  override fun close() {
    listOf(decoderSession, writerStepSession, writerKvSession, writerMemSession, readerSession, bertSession)
      .forEach { s -> runCatching { s?.close() } }
    decoderSession = null
    writerStepSession = null
    writerKvSession = null
    writerMemSession = null
    readerSession = null
    bertSession = null
    frontend = null
    sentencePiece = null
    old2new = null
    depthMlp = null
    modelSrcDir = null
    envRef = null
  }

  private fun runIndicBert(env: OrtEnvironment, enc: MithiFrontend.EncodedText): Pair<FloatArray, BooleanArray> {
    val ne = enc.encIds.size
    val bert = bertSession
    val sp = sentencePiece
    val map = old2new
    if (bert == null || sp == null || map == null || enc.nGroups <= 0 || enc.words.isEmpty()) {
      return FloatArray(ne * BERT_DIM) to BooleanArray(ne)
    }

    val piecesList = mutableListOf(CLS_ID)
    val ownerList = mutableListOf(-1)
    for ((wIdx, word) in enc.words.withIndex()) {
      val ids = sp.encodeWord(word)
      for (pid in ids) {
        val remapped = if (pid in map.indices) map[pid] else pid.toLong()
        piecesList += remapped
        ownerList += wIdx
      }
    }
    piecesList += SEP_ID
    ownerList += -1

    val np = piecesList.size
    val piecesArr = piecesList.toLongArray()
    val inputName = if ("pieces" in bert.inputNames) "pieces" else bert.inputNames.first()

    var inT: OnnxTensor? = null
    var res: OrtSession.Result? = null
    val hidden = try {
      inT = OnnxTensor.createTensor(env, LongBuffer.wrap(piecesArr), longArrayOf(1L, np.toLong()))
      res = bert.run(mapOf(inputName to inT))
      val outT = res.get("hidden").orElse(null) as? OnnxTensor ?: res.get(0) as OnnxTensor
      readFloatTensor(outT)
    } catch (_: Throwable) {
      return FloatArray(ne * BERT_DIM) to BooleanArray(ne)
    } finally {
      runCatching { res?.close() }
      runCatching { inT?.close() }
    }

    if (hidden.size < np * BERT_DIM) {
      return FloatArray(ne * BERT_DIM) to BooleanArray(ne)
    }

    val nWords = enc.words.size
    val pooled = Array(nWords) { FloatArray(BERT_DIM) }
    val counts = IntArray(nWords)
    for (p in 0 until np) {
      val owner = ownerList[p]
      if (owner in 0 until nWords) {
        counts[owner]++
        val base = p * BERT_DIM
        val dst = pooled[owner]
        for (d in 0 until BERT_DIM) dst[d] += hidden[base + d]
      }
    }
    for (w in 0 until nWords) {
      val c = counts[w]
      if (c > 0) {
        val inv = 1.0f / c.toFloat()
        val dst = pooled[w]
        for (d in 0 until BERT_DIM) dst[d] *= inv
      }
    }

    val wordVec = FloatArray(ne * BERT_DIM)
    val hasWord = BooleanArray(ne)
    for (t in 0 until ne) {
      val w = enc.tokenWords[t]
      if (w in 0 until nWords && counts[w] > 0) {
        System.arraycopy(pooled[w], 0, wordVec, t * BERT_DIM, BERT_DIM)
        hasWord[t] = true
      }
    }
    return wordVec to hasWord
  }

  private fun runReader(
    env: OrtEnvironment,
    encIds: LongArray,
    wordVec: FloatArray,
    hasWord: BooleanArray,
    spkId: Long,
    langId: Long,
  ): FloatArray {
    val reader = checkNotNull(readerSession)
    val ne = encIds.size.toLong()
    val inputs = LinkedHashMap<String, OnnxTensor>(5)
    var res: OrtSession.Result? = null
    return try {
      inputs["enc_ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(encIds), longArrayOf(1L, ne))
      inputs["word_vec"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(wordVec), longArrayOf(1L, ne, BERT_DIM.toLong()))
      inputs["has_word"] = OnnxTensor.createTensor(env, arrayOf(hasWord))
      inputs["spk"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(spkId)), longArrayOf(1L))
      inputs["lang"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(langId)), longArrayOf(1L))
      res = reader.run(inputs)
      val outT = res.get("H").orElse(null) as? OnnxTensor ?: res.get(0) as OnnxTensor
      readFloatTensor(outT)
    } finally {
      runCatching { res?.close() }
      inputs.values.forEach { runCatching { it.close() } }
    }
  }

  private fun runWriterMem(env: OrtEnvironment, hEnc: FloatArray, ne: Int): Triple<FloatArray, FloatArray, LongArray> {
    val mem = checkNotNull(writerMemSession)
    var hT: OnnxTensor? = null
    var res: OrtSession.Result? = null
    return try {
      hT = OnnxTensor.createTensor(env, FloatBuffer.wrap(hEnc), longArrayOf(1L, ne.toLong(), H_DIM.toLong()))
      val inName = if ("H" in mem.inputNames) "H" else mem.inputNames.first()
      res = mem.run(mapOf(inName to hT))
      val mkT = res.get("mem_k").orElse(null) as? OnnxTensor ?: res.get(0) as OnnxTensor
      val mvT = res.get("mem_v").orElse(null) as? OnnxTensor ?: res.get(1) as OnnxTensor
      Triple(readFloatTensor(mkT), readFloatTensor(mvT), mkT.info.shape)
    } finally {
      runCatching { res?.close() }
      runCatching { hT?.close() }
    }
  }

  private class ArOutput(
    val decIds: LongArray,
    val codes: List<IntArray>,
    val breathsInserted: Int,
    val usedKv: Boolean,
    val kvErr: String = "",
  )

  private fun runWriterLoop(
    env: OrtEnvironment,
    encIds: LongArray,
    hEnc: FloatArray,
    memK: FloatArray,
    memV: FloatArray,
    memShape: LongArray,
    depth: MithiDepthMlp,
    pauseIds: Set<Long>,
    rng: Random,
  ): ArOutput {
    val kv = checkNotNull(writerKvSession)
    val firstRank = (kv.inputInfo["first"]?.info as? TensorInfo)?.shape?.size ?: 1
    val hrowRank = (kv.inputInfo["hrow"]?.info as? TensorInfo)?.shape?.size ?: 2
    val maxSteps = max(encIds.size + 40, encIds.size * 2)
    val queue = ArrayDeque<Pair<Long, Int>>(encIds.size + 20)
    for (idx in encIds.indices) queue.addLast(encIds[idx] to idx)

    val decIds = mutableListOf<Long>()
    val codes = mutableListOf<IntArray>()
    var prevRow = LongArray(13)
    var prevP5 = 0
    var prevE3 = 0
    var nBreath = 0
    var pastK = FloatArray(0)
    var pastV = FloatArray(0)
    var pastLen = 0L
    var step = 0
    var useKv = true
    var kvErrMsg = ""

    // Track sequence history so writer_step fallback can take over seamlessly if needed.
    val histH = mutableListOf<FloatArray>()

    var memKT: OnnxTensor? = null
    var memVT: OnnxTensor? = null
    try {
      memKT = OnnxTensor.createTensor(env, FloatBuffer.wrap(memK), memShape)
      memVT = OnnxTensor.createTensor(env, FloatBuffer.wrap(memV), memShape)

      while (queue.isNotEmpty() && step < maxSteps) {
        val (tok, origIdx) = queue.removeFirst()
        val hrow = FloatArray(H_DIM)
        System.arraycopy(hEnc, origIdx * H_DIM, hrow, 0, H_DIM)
        histH += hrow
        val isFirst = if (step == 0) 1f else 0f

        val hOut: FloatArray = if (useKv) {
          val kvResult = runCatching {
            runWriterKvStep(
              env = env,
              kv = kv,
              hrow = hrow,
              hrowRank = hrowRank,
              tok = tok,
              prevRow = prevRow,
              isFirst = isFirst,
              firstRank = firstRank,
              pastK = pastK,
              pastV = pastV,
              pastLen = pastLen,
              memKT = memKT,
              memVT = memVT,
            )
          }
          if (kvResult.isSuccess) {
            val (hStep, newK, newV, newLen) = kvResult.getOrThrow()
            pastK = newK
            pastV = newV
            pastLen = newLen
            hStep
          } else {
            val fallback = runWriterStepFallback(env, decIds + tok, histH, codes, memKT, memVT)
            if (step == 0 && fallback.presentK != null && fallback.presentV != null) {
              pastK = fallback.presentK
              pastV = fallback.presentV
              pastLen = fallback.nextLen
              kvErrMsg = ""
            } else {
              val err = kvResult.exceptionOrNull()
              kvErrMsg = "step$step: ${err?.message ?: err?.javaClass?.simpleName ?: "kv error"}"
              useKv = false
            }
            fallback.h
          }
        } else {
          runWriterStepFallback(env, decIds + tok, histH, codes, memKT, memVT).h
        }

        val allowBreath = tok in pauseIds && tok != MithiFrontend.BREATH_ID && queue.isNotEmpty() && nBreath < MAX_BREATHS
        val row = depth.sampleRow(
          h = hOut,
          writerTemp = writerTemp,
          writerTopP = writerTopP,
          prevP5 = prevP5,
          prevE3 = prevE3,
          allowBreath = allowBreath,
          rng = rng,
        )
        if (row[1] == 1) prevP5 = row[8]
        prevE3 = row[11]
        if (row[12] == 1) {
          queue.addFirst(MithiFrontend.BREATH_ID to origIdx)
          nBreath++
        }

        decIds += tok
        codes += row
        for (k in 0..12) prevRow[k] = row[k].toLong()
        step++
      }
    } finally {
      runCatching { memKT?.close() }
      runCatching { memVT?.close() }
    }

    return ArOutput(
      decIds = decIds.toLongArray(),
      codes = codes,
      breathsInserted = nBreath,
      usedKv = useKv,
      kvErr = kvErrMsg,
    )
  }

  private data class KvStepOutput(
    val h: FloatArray,
    val presentK: FloatArray,
    val presentV: FloatArray,
    val nextLen: Long,
  )

  private class StepFallbackOutput(
    val h: FloatArray,
    val presentK: FloatArray? = null,
    val presentV: FloatArray? = null,
    val nextLen: Long = 1L,
  )

  private fun buildPastKvShape(pastLen: Long): LongArray =
    LongArray(kvPastKShapeTemplate.size) { idx ->
      when {
        idx == kvSeqAxis -> pastLen
        kvPastKShapeTemplate[idx] > 0L -> kvPastKShapeTemplate[idx]
        else -> 1L
      }
    }

  private fun runWriterKvStep(
    env: OrtEnvironment,
    kv: OrtSession,
    hrow: FloatArray,
    hrowRank: Int,
    tok: Long,
    prevRow: LongArray,
    isFirst: Float,
    firstRank: Int,
    pastK: FloatArray,
    pastV: FloatArray,
    pastLen: Long,
    memKT: OnnxTensor,
    memVT: OnnxTensor,
  ): KvStepOutput {
    val inputs = LinkedHashMap<String, OnnxTensor>(8)
    var res: OrtSession.Result? = null
    return try {
      val hShape = if (hrowRank == 3) longArrayOf(1L, 1L, H_DIM.toLong()) else longArrayOf(1L, H_DIM.toLong())
      val fShape = if (firstRank == 2) longArrayOf(1L, 1L) else longArrayOf(1L)
      val pkShape = buildPastKvShape(pastLen)
      inputs["hrow"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(hrow), hShape)
      inputs["dec_id"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(tok)), longArrayOf(1L, 1L))
      inputs["prev"] = OnnxTensor.createTensor(env, LongBuffer.wrap(prevRow), longArrayOf(1L, 13L))
      inputs["first"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(isFirst)), fShape)
      inputs["past_k"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(pastK), pkShape)
      inputs["past_v"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(pastV), pkShape)
      val runMap = HashMap<String, OnnxTensor>(8)
      runMap.putAll(inputs)
      runMap["mem_k"] = memKT
      runMap["mem_v"] = memVT

      res = kv.run(runMap)
      val hT = res.get("h").orElse(null) as? OnnxTensor ?: res.get(0) as OnnxTensor
      val pkOut = res.get("present_k").orElse(null) as? OnnxTensor ?: res.get(1) as OnnxTensor
      val pvOut = res.get("present_v").orElse(null) as? OnnxTensor ?: res.get(2) as OnnxTensor
      val nextLen = pkOut.info.shape.getOrNull(kvSeqAxis) ?: (pastLen + 1L)
      KvStepOutput(
        h = readFloatTensor(hT),
        presentK = readFloatTensor(pkOut),
        presentV = readFloatTensor(pvOut),
        nextLen = nextLen,
      )
    } finally {
      runCatching { res?.close() }
      inputs.values.forEach { runCatching { it.close() } }
    }
  }

  private fun runWriterStepFallback(
    env: OrtEnvironment,
    seqDecIds: List<Long>,
    seqHrows: List<FloatArray>,
    prevCodes: List<IntArray>,
    memKT: OnnxTensor,
    memVT: OnnxTensor,
  ): StepFallbackOutput {
    val stepSess = writerStepSession ?: run {
      val srcDir = checkNotNull(modelSrcDir) { "writer_step.onnx unavailable for fallback (modelDir not set)" }
      val stepFile = resolveOnnxFile(srcDir, unpackedDir, "writer_step.onnx")
      createSession(env, stepFile, 1).also { writerStepSession = it }
    }
    val sLen = seqDecIds.size
    val hFlat = FloatArray(sLen * H_DIM)
    for (i in 0 until sLen) System.arraycopy(seqHrows[i], 0, hFlat, i * H_DIM, H_DIM)
    val prevFlat = LongArray(sLen * 13)
    for (i in 1 until sLen) {
      val row = prevCodes.getOrNull(i - 1) ?: continue
      for (k in 0..12) prevFlat[i * 13 + k] = row[k].toLong()
    }

    val inputs = LinkedHashMap<String, OnnxTensor>(6)
    val runMap = LinkedHashMap<String, OnnxTensor>(6)
    var res: OrtSession.Result? = null
    return try {
      val names = stepSess.inputNames
      if ("dec_ids" in names) {
        inputs["dec_ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(seqDecIds.toLongArray()), longArrayOf(1L, sLen.toLong()))
      } else if ("dec_id" in names) {
        inputs["dec_id"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(seqDecIds.last())), longArrayOf(1L, 1L))
      }
      if ("hrows" in names) {
        inputs["hrows"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(hFlat), longArrayOf(1L, sLen.toLong(), H_DIM.toLong()))
      } else if ("hrow" in names) {
        inputs["hrow"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(seqHrows.last()), longArrayOf(1L, H_DIM.toLong()))
      }
      if ("prev" in names) {
        val prevInfo = stepSess.inputInfo["prev"]?.info as? TensorInfo
        if (prevInfo?.shape?.size == 3) {
          inputs["prev"] = OnnxTensor.createTensor(env, LongBuffer.wrap(prevFlat), longArrayOf(1L, sLen.toLong(), 13L))
        } else {
          val lastRow = LongArray(13) { k -> prevCodes.lastOrNull()?.get(k)?.toLong() ?: 0L }
          inputs["prev"] = OnnxTensor.createTensor(env, LongBuffer.wrap(lastRow), longArrayOf(1L, 13L))
        }
      }
      if ("first" in names) {
        val f = if (sLen == 1) 1f else 0f
        val fRank = (stepSess.inputInfo["first"]?.info as? TensorInfo)?.shape?.size ?: 1
        val fShape = if (fRank == 2) longArrayOf(1L, 1L) else longArrayOf(1L)
        inputs["first"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(f)), fShape)
      }
      runMap.putAll(inputs)
      if ("mem_k" in names) runMap["mem_k"] = memKT
      if ("mem_v" in names) runMap["mem_v"] = memVT

      res = stepSess.run(runMap)
      val outT = res.get("h").orElse(null) as? OnnxTensor ?: res.get(0) as OnnxTensor
      val full = readFloatTensor(outT)
      val hStep = if (full.size > H_DIM) full.copyOfRange(full.size - H_DIM, full.size) else full
      val pkT = res.get("present_k").orElse(null) as? OnnxTensor
      val pvT = res.get("present_v").orElse(null) as? OnnxTensor
      if (pkT != null && pvT != null) {
        val nextLen = pkT.info.shape.getOrNull(kvSeqAxis) ?: sLen.toLong()
        StepFallbackOutput(
          h = hStep,
          presentK = readFloatTensor(pkT),
          presentV = readFloatTensor(pvT),
          nextLen = nextLen,
        )
      } else {
        StepFallbackOutput(h = hStep)
      }
    } finally {
      runCatching { res?.close() }
      inputs.values.forEach { runCatching { it.close() } }
    }
  }

  private class DecodeOutput(val audio: FloatArray, val tFrames: Int, val fFrames: Int)

  private fun decodeProsodyAndAudio(
    env: OrtEnvironment,
    decIds: LongArray,
    codes: List<IntArray>,
    style128: FloatArray,
  ): DecodeOutput {
    val dec = checkNotNull(decoderSession)
    val nd = decIds.size
    if (nd == 0) return DecodeOutput(FloatArray(0), 0, 0)

    // Clamp edge durations (edge_max = 2).
    val dur = IntArray(nd) { idx -> codes[idx][0].coerceAtLeast(0) }
    dur[0] = min(dur[0], EDGE_MAX_DUR)
    dur[nd - 1] = min(dur[nd - 1], EDGE_MAX_DUR)

    val tFrames = dur.sum()
    if (tFrames < 1) error("Mithi prosody predicted T=0 total frames")
    val fFrames = 2 * tFrames

    val aln = FloatArray(nd * tFrames)
    val en = FloatArray(fFrames) { -6.0f }
    val f0 = FloatArray(fFrames)
    val pitchMul = 2.0.pow(PITCH_SHIFT_ST / 12.0)

    var s = 0
    for (t in 0 until nd) {
      val d = dur[t]
      if (d <= 0) continue
      val row = codes[t]
      val alnBase = t * tFrames
      for (fr in s until s + d) aln[alnBase + fr] = 1.0f

      val a = 2 * s
      val b = 2 * (s + d)
      val segLen = b - a
      val eKnots = DoubleArray(3) { i -> -6.0 + 0.25 * row[9 + i].toDouble() }
      val eVals = linearInterp(eKnots, segLen)
      for (i in 0 until segLen) en[a + i] = eVals[i].toFloat()

      val hasUnvoicedPitch = (4..8).any { row[it] == 81 }
      if (!hasUnvoicedPitch) {
        val v0 = a + min(row[2].coerceAtLeast(0), segLen)
        val v1 = b - min(row[3].coerceAtLeast(0), segLen)
        if (v1 > v0) {
          val pKnots = DoubleArray(5) { i -> -10.0 + 0.5 * row[4 + i].toDouble() }
          val stVals = linearInterp(pKnots, v1 - v0)
          for (i in stVals.indices) {
            f0[v0 + i] = (100.0 * 2.0.pow(stVals[i] / 12.0) * pitchMul).toFloat()
          }
        }
      }
      s += d
    }

    val inputs = LinkedHashMap<String, OnnxTensor>(5)
    var res: OrtSession.Result? = null
    return try {
      inputs["ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(decIds), longArrayOf(1L, nd.toLong()))
      inputs["aln"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(aln), longArrayOf(1L, nd.toLong(), tFrames.toLong()))
      inputs["f0"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(f0), longArrayOf(1L, fFrames.toLong()))
      inputs["en"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(en), longArrayOf(1L, fFrames.toLong()))
      inputs["style"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(style128), longArrayOf(1L, STYLE_DIM.toLong()))
      res = dec.run(inputs)
      val audioT = res.get("audio").orElse(null) as? OnnxTensor ?: res.get(0) as OnnxTensor
      DecodeOutput(readFloatTensor(audioT), tFrames, fFrames)
    } finally {
      runCatching { res?.close() }
      inputs.values.forEach { runCatching { it.close() } }
    }
  }

  private fun createSession(
    env: OrtEnvironment,
    modelFile: File,
    threads: Int,
  ): OrtSession =
    OrtSession.SessionOptions().use { opts ->
      opts.setIntraOpNumThreads(threads)
      opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      opts.setCPUArenaAllocator(false)
      opts.setMemoryPatternOptimization(false)
      env.createSession(modelFile.absolutePath, opts)
    }

  private fun resolveOnnxFile(srcDir: File, cacheDir: File, name: String): File {
    val unpacked = File(cacheDir, name)
    if (unpacked.isFile && unpacked.length() > 0L) return unpacked
    val raw = File(srcDir, name)
    if (raw.isFile && raw.length() > 0L) return raw
    val gz = File(srcDir, "$name.gz")
    require(gz.isFile && gz.length() > 0L) { "Missing $name (or $name.gz) in ${srcDir.name}/" }
    val tmp = File(cacheDir, "$name.tmp")
    GZIPInputStream(BufferedInputStream(FileInputStream(gz), 64 * 1024)).use { input ->
      BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { output ->
        input.copyTo(output, bufferSize = 64 * 1024)
        output.flush()
      }
    }
    if (unpacked.exists()) unpacked.delete()
    check(tmp.renameTo(unpacked)) { "Failed to rename unpacked $name" }
    return unpacked
  }

  private fun readFloatTensor(tensor: OnnxTensor): FloatArray {
    val buf = tensor.floatBuffer.duplicate()
    val out = FloatArray(buf.remaining())
    buf.get(out)
    return out
  }

  private fun linearInterp(knots: DoubleArray, len: Int): DoubleArray {
    if (len <= 0) return DoubleArray(0)
    if (len == 1) return doubleArrayOf(knots[0])
    val maxIdx = (knots.size - 1).toDouble()
    return DoubleArray(len) { i ->
      val pos = i.toDouble() * maxIdx / (len - 1).toDouble()
      val lo = floor(pos).toInt().coerceIn(0, knots.size - 2)
      val frac = pos - lo
      knots[lo] * (1.0 - frac) + knots[lo + 1] * frac
    }
  }

  private fun concatChunksWithPauses(chunks: List<Pair<FloatArray, Int>>): FloatArray {
    if (chunks.isEmpty()) return FloatArray(0)
    if (chunks.size == 1) return chunks.first().first
    var total = 0
    for ((idx, pair) in chunks.withIndex()) {
      total += pair.first.size
      if (idx < chunks.lastIndex) total += pair.second.coerceAtLeast(0)
    }
    val out = FloatArray(total)
    var pos = 0
    for ((idx, pair) in chunks.withIndex()) {
      System.arraycopy(pair.first, 0, out, pos, pair.first.size)
      pos += pair.first.size
      if (idx < chunks.lastIndex) pos += pair.second.coerceAtLeast(0)
    }
    return out
  }

  companion object {
    const val SAMPLE_RATE_HZ = 24_000
    const val DEFAULT_WRITER_TEMP = 0.7f
    const val DEFAULT_WRITER_TOP_P = 1.0f
    private const val BERT_DIM = 768
    private const val H_DIM = 256
    private const val STYLE_DIM = 128
    private const val CLS_ID = 2L
    private const val SEP_ID = 3L
    private const val MAX_BREATHS = 20
    private const val MAX_CHARS_PER_CHUNK = 140
    private const val CLAUSE_SPLIT_THRESHOLD = 120
    private const val MIN_CLAUSE_SIDE_CHARS = 25
    private const val MAX_PHONEMES_PER_CHUNK = 400
    private const val EDGE_MAX_DUR = 2
    private const val PITCH_SHIFT_ST = 0.6
    private const val SENTENCE_PAUSE_S = 0.15
    private const val CLAUSE_PAUSE_S = 0.06

    internal data class TextChunk(
      val text: String,
      val pauseAfterSamples: Int,
    )

    internal fun splitAtWordMidpoint(chunkText: String): Pair<String, String> {
      val mid = chunkText.length / 2
      val splitPos = chunkText.lastIndexOf(' ', mid).takeIf { it > 0 } ?: chunkText.indexOf(' ', mid)
      if (splitPos !in 1 until chunkText.length) return chunkText to ""
      return chunkText.substring(0, splitPos).trim() to chunkText.substring(splitPos + 1).trim()
    }

    internal fun splitTextIntoChunks(
      text: String,
      maxChars: Int = MAX_CHARS_PER_CHUNK,
      sampleRateHz: Int = SAMPLE_RATE_HZ,
    ): List<TextChunk> {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) return emptyList()
      val sentencePause = (SENTENCE_PAUSE_S * sampleRateHz).toInt()
      val clausePause = (CLAUSE_PAUSE_S * sampleRateHz).toInt()
      val sentenceParts = trimmed
        .split(Regex("(?<=[।॥.?!])\\s+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }

      val expanded = mutableListOf<TextChunk>()
      for (sent in sentenceParts) {
        if (sent.length > CLAUSE_SPLIT_THRESHOLD) {
          val clauses = splitOversizedSentenceAtClauses(sent)
          clauses.forEachIndexed { idx, clause ->
            val pause = if (idx < clauses.lastIndex) clausePause else sentencePause
            expanded += TextChunk(clause, pause)
          }
        } else {
          expanded += TextChunk(sent, sentencePause)
        }
      }

      val packed = mutableListOf<TextChunk>()
      val cur = StringBuilder()
      var curPause = sentencePause
      for (item in expanded) {
        if (cur.isNotEmpty() && cur.length + item.text.length + 1 > maxChars) {
          packed += TextChunk(cur.toString(), curPause)
          cur.setLength(0)
        }
        if (cur.isNotEmpty()) cur.append(' ')
        cur.append(item.text)
        curPause = item.pauseAfterSamples
      }
      if (cur.isNotEmpty()) packed += TextChunk(cur.toString(), curPause)
      return packed
    }

    private fun splitOversizedSentenceAtClauses(sentence: String): List<String> {
      val out = mutableListOf<String>()
      var remaining = sentence.trim()
      val delimiters = charArrayOf(',', '—', '–', ':', ';')
      while (remaining.length > CLAUSE_SPLIT_THRESHOLD) {
        val mid = remaining.length / 2
        var bestPos = -1
        var bestDist = Int.MAX_VALUE
        for (i in remaining.indices) {
          if (remaining[i] in delimiters) {
            val leftLen = remaining.substring(0, i + 1).trim().length
            val rightLen = remaining.substring(i + 1).trim().length
            if (leftLen >= MIN_CLAUSE_SIDE_CHARS && rightLen >= MIN_CLAUSE_SIDE_CHARS) {
              val dist = abs(i - mid)
              if (dist < bestDist) {
                bestDist = dist
                bestPos = i
              }
            }
          }
        }
        if (bestPos < 0) break
        val left = remaining.substring(0, bestPos + 1).trim()
        val right = remaining.substring(bestPos + 1).trim()
        out += left
        remaining = right
      }
      if (remaining.isNotEmpty()) out += remaining
      return out
    }

    internal fun postProcessCombinedAudio(
      combinedRaw: FloatArray,
      sampleRateHz: Int = SAMPLE_RATE_HZ,
    ): FloatArray {
      if (combinedRaw.isEmpty()) return combinedRaw
      val trimmed = DebugAudioPolish.trimEdgeSilence(
        samples = combinedRaw,
        sampleRateHz = sampleRateHz,
        threshold = DebugAudioPolish.DEFAULT_SILENCE_THRESHOLD,
        maxLeadMs = 80,
        targetLeadMs = 40,
        maxTrailMs = 220,
        targetTrailMs = 140,
      )
      val scaled = DebugAudioPolish.scaleLinearIfHot(
        samples = trimmed,
        ceiling = DebugAudioPolish.DEFAULT_PEAK_CEILING,
        target = DebugAudioPolish.DEFAULT_PEAK_TARGET,
      ).samples
      val safeBuf = if (scaled === combinedRaw) scaled.copyOf() else scaled
      return DebugAudioPolish.applyRaisedCosineEdgeFadeInPlace(safeBuf, sampleRateHz, fadeMs = 5)
    }

    val TOP_PICKS = listOf("charvi", "satvik", "vaidehi", "anirban")
    val EXCLUDED_VOICES = setOf("siddhant")
    val ALLOWED_VOICES = listOf(
      "charvi", "satvik", "vaidehi", "anirban",
      "ahana", "malini", "nakul", "vasant",
    )
    private val DEFAULT_VOICE_ORDER = ALLOWED_VOICES
    private val DEFAULT_LANG_ORDER = listOf("hi", "en")
    private val DEFAULT_WRITER_LANGS = mapOf("hi" to 0L, "en" to 1L)

    fun listVoices(dir: File): List<String> {
      val vf = File(dir, "voices.json")
      val rawKeys = if (vf.isFile && vf.length() > 0L) {
        runCatching {
          val obj = JSONObject(vf.readText(Charsets.UTF_8))
          obj.keys().asSequence().map { it.trim().lowercase(Locale.ROOT) }.toSet()
        }.getOrDefault(DEFAULT_VOICE_ORDER.toSet())
      } else {
        DEFAULT_VOICE_ORDER.toSet()
      }
      val filtered = rawKeys.filter { it !in EXCLUDED_VOICES && it in ALLOWED_VOICES }.toSet()
      val top = TOP_PICKS.filter { it in filtered }
      val rest = ALLOWED_VOICES.filter { it !in TOP_PICKS && it in filtered }
      return top + rest
    }

    internal fun parseVoicesJson(file: File): Map<String, FloatArray> {
      val root = JSONObject(file.readText(Charsets.UTF_8))
      val raw = LinkedHashMap<String, FloatArray>()
      val keys = root.keys()
      while (keys.hasNext()) {
        val rawKey = keys.next()
        val k = rawKey.trim().lowercase(Locale.ROOT)
        if (k in EXCLUDED_VOICES || k !in ALLOWED_VOICES) continue
        val arr = root.optJSONArray(rawKey) ?: continue
        val flat = mutableListOf<Float>()
        fun flatten(a: JSONArray) {
          for (i in 0 until a.length()) {
            when (val el = a.opt(i)) {
              is Number -> flat += el.toFloat()
              is JSONArray -> flatten(el)
            }
          }
        }
        flatten(arr)
        if (flat.isNotEmpty()) raw[k] = flat.toFloatArray()
      }
      val ordered = LinkedHashMap<String, FloatArray>(raw.size)
      for (k in ALLOWED_VOICES) {
        raw[k]?.let { ordered[k] = it }
      }
      return ordered
    }

    private fun parseIndexMap(node: Any?, fallbackOrder: List<String>): Map<String, Long> {
      val map = LinkedHashMap<String, Long>()
      when (node) {
        is JSONArray -> {
          for (i in 0 until node.length()) {
            val k = node.optString(i, "")
            if (k.isNotEmpty()) map[k] = i.toLong()
          }
        }
        is JSONObject -> {
          val keys = node.keys()
          while (keys.hasNext()) {
            val k = keys.next()
            map[k] = node.optLong(k, 0L)
          }
        }
      }
      if (map.isEmpty()) {
        fallbackOrder.forEachIndexed { idx, k -> map[k] = idx.toLong() }
      }
      return map
    }
  }
}
