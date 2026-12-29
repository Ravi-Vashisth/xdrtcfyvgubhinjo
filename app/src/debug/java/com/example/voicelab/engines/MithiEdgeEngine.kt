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
      val stepFile = resolveOnnxFile(dir, unpackedDir, "writer_step.onnx")
      val decFile = resolveOnnxFile(dir, unpackedDir, "decoder.onnx")

      val env = OrtEnvironment.getEnvironment()
      val threads = KokoroOrtEngine.recommendedThreadsForCores(Runtime.getRuntime().availableProcessors())
      val enableArena = hasHighRamForArena(context)

      var sBert: OrtSession? = null
      var sReader: OrtSession? = null
      var sMem: OrtSession? = null
      var sKv: OrtSession? = null
      var sStep: OrtSession? = null
      var sDec: OrtSession? = null
      try {
        sBert = createSession(env, bertFile, threads, enableArena)
        sReader = createSession(env, readerFile, threads, enableArena)
        sMem = createSession(env, memFile, threads, enableArena)
        sKv = createSession(env, kvFile, threads, enableArena)
        sStep = createSession(env, stepFile, threads, enableArena)
        sDec = createSession(env, decFile, threads, enableArena)
      } catch (t: Throwable) {
        listOf(sDec, sStep, sKv, sMem, sReader, sBert).forEach { s -> runCatching { s?.close() } }
        throw t
      }

      val pastKShapeRaw = (sKv.inputInfo["past_k"]?.info as? TensorInfo)?.shape
        ?: longArrayOf(3L, 1L, 4L, -1L, 64L)
      val detectedSeqAxis = pastKShapeRaw.indexOfFirst { it < 0L }
        .takeIf { it >= 0 }
        ?: (pastKShapeRaw.size - 2).coerceAtLeast(0)
      val kvDesc = "past_k=${pastKShapeRaw.contentToString()} seqAx=$detectedSeqAxis stepOuts=${sStep.outputNames.joinToString(",")}"

      envRef = env
      bertSession = sBert
      readerSession = sReader
      writerMemSession = sMem
      writerKvSession = sKv
      writerStepSession = sStep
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
      lastDiagnostics = "loaded: voices=${loadedVoices.size} vocab=${loadedFrontend.vocab.size} $spStatus threads=${threads}t arena=$enableArena temp=$writerTemp topP=$writerTopP $kvDesc"
      "Loaded Mithi v1-edge (${loadedVoices.size} voices, ${threads}t, $spStatus)"
    }
  }

  override suspend fun synthesize(
    text: String,
    voice: String,
    lang: String,
  ): BakeoffAudio = withContext(Dispatchers.IO) {
    val env = checkNotNull(envRef) { "MithiEdgeEngine not loaded" }
    val fe = checkNotNull(frontend) { "MithiFrontend not initialized" }
    val depth = checkNotNull(depthMlp) { "MithiDepthMlp not initialized" }

    val voiceKey = voice.takeIf { it in voices } ?: voices.keys.first()
    val fullStyle = checkNotNull(voices[voiceKey]) { "Missing style vector for $voiceKey" }
    val style128 = if (fullStyle.size >= STYLE_DIM) fullStyle.copyOf(STYLE_DIM) else FloatArray(STYLE_DIM).also {
      System.arraycopy(fullStyle, 0, it, 0, fullStyle.size)
    }
    val spkId = voiceIndices[voiceKey] ?: DEFAULT_VOICE_ORDER.indexOf(voiceKey).takeIf { it >= 0 }?.toLong() ?: 0L
    val autoLangKey = if (HindiDevanagariG2p.containsDevanagari(text)) "hi" else "en"
    val langId = writerLangIndices[autoLangKey] ?: if (autoLangKey == "hi") 0L else 1L

    val chunks = splitLongText(text, maxChars = 260)
    val pauseSamples = (SENTENCE_PAUSE_S * SAMPLE_RATE_HZ).toInt()
    val pcmChunks = mutableListOf<FloatArray>()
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

    for ((chunkIdx, chunkText) in chunks.withIndex()) {
      val enc = fe.encode(chunkText, speechBooks)
      allDropped.addAll(enc.droppedTokens)
      if (enc.encIds.size <= 2) continue

      // If phoneme sequence exceeds 400 tokens, sub-split by word halves cleanly.
      if (enc.encIds.size > MAX_PHONEMES_PER_CHUNK && chunkText.contains(' ')) {
        val mid = chunkText.length / 2
        val splitPos = chunkText.lastIndexOf(' ', mid).takeIf { it > 0 } ?: chunkText.indexOf(' ', mid)
        if (splitPos in 1 until chunkText.length) {
          val subA = synthesize(chunkText.substring(0, splitPos).trim(), voiceKey, lang)
          val subB = synthesize(chunkText.substring(splitPos + 1).trim(), voiceKey, lang)
          return@withContext BakeoffAudio(
            samples = concatWithPause(listOf(subA.samples, subB.samples), pauseSamples),
            voice = voiceKey,
            ttfaMs = subA.ttfaMs,
            droppedTokens = (subA.droppedTokens + subB.droppedTokens).distinct(),
          )
        }
      }

      val ne = enc.encIds.size
      totalWords += enc.words.size
      totalGroups += enc.nGroups

      val (wordVec, hasWord) = runIndicBert(env, enc)
      if (hasWord.any { it }) hasWordUsed = true

      val hEnc = runReader(env, enc.encIds, wordVec, hasWord, spkId, langId)
      val (memK, memV, memShape) = runWriterMem(env, hEnc, ne)
      val rng = Random(0L + chunkIdx.toLong())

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
      if (!ar.usedKv) {
        usedKvCache = false
        if (ar.kvErr.isNotBlank()) kvFailureReason = ar.kvErr
      }
      totalBreaths += ar.breathsInserted

      val pcm = decodeProsodyAndAudio(
        env = env,
        decIds = ar.decIds,
        codes = ar.codes,
        style128 = style128,
      )
      totalT += pcm.tFrames
      totalF += pcm.fFrames
      if (pcm.audio.isNotEmpty()) {
        if (ttfaMs < 0L) ttfaMs = (System.nanoTime() - tStart) / 1_000_000L
        pcmChunks += pcm.audio
      }
    }

    if (pcmChunks.isEmpty()) {
      error("Mithi generated 0 audio samples (dropped=${allDropped.joinToString("")})")
    }

    val combined = concatWithPause(pcmChunks, pauseSamples)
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
      "mithi[%s lang=%s temp=%.2f topP=%.2f] kv=%b%s hasWord=%b words=%d/%d breaths=%d T=%d F=%d dropped=%d[%s] pcm=%.4f..%.4f",
      voiceKey,
      autoLangKey,
      writerTemp,
      writerTopP,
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
            val err = kvResult.exceptionOrNull()
            kvErrMsg = "step$step: ${err?.message ?: err?.javaClass?.simpleName ?: "kv error"}"
            val fallback = runWriterStepFallback(env, decIds + tok, histH, codes, memKT, memVT)
            if (step == 0 && fallback.presentK != null && fallback.presentV != null) {
              pastK = fallback.presentK
              pastV = fallback.presentV
              pastLen = fallback.nextLen
            } else {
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
    val stepSess = checkNotNull(writerStepSession) { "writer_step.onnx unavailable for fallback" }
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
    enableArena: Boolean,
  ): OrtSession =
    OrtSession.SessionOptions().use { opts ->
      opts.setIntraOpNumThreads(threads)
      opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      opts.setCPUArenaAllocator(enableArena)
      opts.setMemoryPatternOptimization(enableArena)
      env.createSession(modelFile.absolutePath, opts)
    }

  private fun hasHighRamForArena(ctx: Context): Boolean = runCatching {
    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return false
    val mi = android.app.ActivityManager.MemoryInfo()
    am.getMemoryInfo(mi)
    mi.totalMem >= 3_500L * 1024L * 1024L
  }.getOrDefault(false)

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

  private fun splitLongText(text: String, maxChars: Int): List<String> {
    val trimmed = text.trim()
    if (trimmed.length <= maxChars) return listOf(trimmed)
    val parts = trimmed.split(Regex("(?<=[।॥.?!;])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.size <= 1) return listOf(trimmed)
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    for (p in parts) {
      if (cur.isNotEmpty() && cur.length + p.length + 1 > maxChars) {
        out += cur.toString()
        cur.setLength(0)
      }
      if (cur.isNotEmpty()) cur.append(' ')
      cur.append(p)
    }
    if (cur.isNotEmpty()) out += cur.toString()
    return out
  }

  private fun concatWithPause(chunks: List<FloatArray>, pauseSamples: Int): FloatArray {
    if (chunks.size == 1) return chunks.first()
    val total = chunks.sumOf { it.size } + pauseSamples * (chunks.size - 1)
    val out = FloatArray(total)
    var pos = 0
    for ((idx, c) in chunks.withIndex()) {
      System.arraycopy(c, 0, out, pos, c.size)
      pos += c.size
      if (idx < chunks.lastIndex) pos += pauseSamples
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
    private const val MAX_PHONEMES_PER_CHUNK = 400
    private const val EDGE_MAX_DUR = 2
    private const val PITCH_SHIFT_ST = 0.6
    private const val SENTENCE_PAUSE_S = 0.15

    val TOP_PICKS = listOf("charvi", "satvik", "vaidehi", "anirban")
    private val DEFAULT_VOICE_ORDER = listOf(
      "satvik", "charvi", "ahana", "vaidehi", "malini",
      "jahnavi", "anirban", "nakul", "vasant", "siddhant",
    )
    private val DEFAULT_LANG_ORDER = listOf("hi", "en")
    private val DEFAULT_WRITER_LANGS = mapOf("hi" to 0L, "en" to 1L)

    fun listVoices(dir: File): List<String> {
      val vf = File(dir, "voices.json")
      val rawKeys = if (vf.isFile && vf.length() > 0L) {
        runCatching {
          val obj = JSONObject(vf.readText(Charsets.UTF_8))
          obj.keys().asSequence().toList()
        }.getOrDefault(DEFAULT_VOICE_ORDER)
      } else {
        DEFAULT_VOICE_ORDER
      }
      // Put top picks first while keeping all 10 voices selectable.
      val top = TOP_PICKS.filter { it in rawKeys }
      val rest = rawKeys.filter { it !in TOP_PICKS }
      return top + rest
    }

    private fun parseVoicesJson(file: File): Map<String, FloatArray> {
      val root = JSONObject(file.readText(Charsets.UTF_8))
      val out = LinkedHashMap<String, FloatArray>()
      val keys = root.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        val arr = root.optJSONArray(k) ?: continue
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
        if (flat.isNotEmpty()) out[k] = flat.toFloatArray()
      }
      return out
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
