package com.example.voicelab

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.core.content.FileProvider
import com.example.data.ModelDownloadWorker
import com.example.engine.audio.AudioDspProcessor
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.speech.FolioBooksLoader
import com.example.engine.text.SpokenTextNormalizer
import com.example.voicelab.engines.IndicTinyHindiEngine
import com.example.voicelab.engines.KokoroBakeoffEngine
import com.example.voicelab.engines.MesmTtsEngine
import com.example.voicelab.engines.MithiEdgeEngine
import com.example.voicelab.engines.PhononEnEngine
import com.example.voicelab.engines.PhononVoiceOption
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class EngineFolderStatus(
  val spec: VoiceLabEngineSpec,
  val dir: File,
  val foundFiles: List<String>,
  val totalBytes: Long,
  val usingAppKokoroFallback: Boolean = false,
)

data class SuiteRunOutput(
  val results: List<BakeoffResult>,
  val summary: SuiteObjectiveSummary,
)

class VoiceLabHarness(
  context: Context,
) : AutoCloseable {
  private val appContext = context.applicationContext
  private var activeEngine: BakeoffEngine? = null
  private var mediaPlayer: MediaPlayer? = null

  fun rootDir(): File {
    val ext = appContext.getExternalFilesDir("voice_lab")
    val dir = ext ?: File(appContext.filesDir, "voice_lab")
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  fun engineDir(engineId: String): File = File(rootDir(), engineId).also { if (!it.exists()) it.mkdirs() }

  internal fun tmpDir(): File = File(rootDir(), "_tmp").also { if (!it.exists()) it.mkdirs() }

  internal fun unpackedDir(engineId: String): File =
    File(File(rootDir(), "_unpacked"), engineId).also { if (!it.exists()) it.mkdirs() }

  private fun outputDir(engineId: String): File =
    File(File(rootDir(), "out"), engineId).also { if (!it.exists()) it.mkdirs() }

  fun deleteEnginePack(engineId: String): Int {
    if (activeEngine?.id == engineId) {
      activeEngine?.close()
      activeEngine = null
    }
    var removed = 0
    engineDir(engineId).listFiles()?.forEach { child ->
      if (child.deleteRecursively()) removed++
    }
    unpackedDir(engineId).listFiles()?.forEach { child ->
      child.deleteRecursively()
    }
    return removed
  }

  fun scanEngineStatuses(): List<EngineFolderStatus> =
    VoiceLabCatalog.ENGINE_SPECS.map { spec ->
      val dir = engineDir(spec.id)
      val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
      val totalBytes = files.sumOf { it.length() }
      val fallbackAppKokoro =
        spec.id == "kokoro" &&
          !spec.expectedFiles.all { File(dir, it).let { f -> f.isFile && f.length() > 0L } } &&
          ModelDownloadWorker.isKokoroInstalled(appContext)
      EngineFolderStatus(
        spec = spec,
        dir = dir,
        foundFiles = files.map { it.name },
        totalBytes = totalBytes,
        usingAppKokoroFallback = fallbackAppKokoro,
      )
    }

  suspend fun importFiles(engineId: String, uris: List<Uri>): Result<List<String>> =
    withContext(Dispatchers.IO) {
      runCatching {
        val targetDir = engineDir(engineId)
        val copied = mutableListOf<String>()
        for (uri in uris) {
          val rawName = resolveDisplayName(uri) ?: error("Could not resolve filename for $uri")
          val safeName = File(rawName).name.trim()
          require(safeName.isNotEmpty() && safeName != "." && safeName != "..") {
            "Rejected unsafe filename: $rawName"
          }
          val outFile = File(targetDir, safeName)
          appContext.contentResolver.openInputStream(uri)?.use { input ->
            BufferedOutputStream(FileOutputStream(outFile), 32 * 1024).use { output ->
              input.copyTo(output, bufferSize = 32 * 1024)
              output.flush()
            }
          } ?: error("Failed to open input stream for $safeName")
          copied += safeName
        }
        copied
      }
    }

  @Volatile var lastPhononDiagnostics: String = ""
    private set

  @Volatile var lastIndicDiagnostics: String = ""
    private set

  @Volatile var lastMithiDiagnostics: String = ""
    private set

  @Volatile var lastMesmDiagnostics: String = ""
    private set

  @Volatile var lastIndicEnDiagnostics: String = ""
    private set

  fun listPhononVoices(): List<PhononVoiceOption> = PhononEnEngine.listVoices(engineDir("phonon_en"))

  fun dumpPhononTokenizerHeader(): String = PhononEnEngine.dumpTokenizerHeader(engineDir("phonon_en"))

  fun listIndicVoices(): List<String> = IndicTinyHindiEngine.listVoices(engineDir("indic_tiny_hi"))

  fun dumpIndicConfigHeader(): String = IndicTinyHindiEngine.dumpConfigHeader(engineDir("indic_tiny_hi"))

  fun listIndicEnVoices(): List<String> =
    IndicTinyHindiEngine.listVoices(engineDir("indic_tiny_en"), isEnglishModel = true)

  fun dumpIndicEnConfigHeader(): String = IndicTinyHindiEngine.dumpConfigHeader(engineDir("indic_tiny_en"))

  fun listMesmVoices(): List<String> = MesmTtsEngine.listVoices(engineDir("mesm_tts"))

  fun listMithiVoices(): List<String> = MithiEdgeEngine.listVoices(engineDir("mithi_edge"))

  suspend fun runKokoroSuite(
    mode: BenchmarkMode = BenchmarkMode.QUICK,
    determinismCheck: Boolean = false,
    onProgress: (String) -> Unit = {},
  ): SuiteRunOutput =
    runSuiteForEngine(
      engineFactory = { KokoroBakeoffEngine(appContext) },
      engineId = "kokoro",
      sentences = BakeoffBenchmarkSuite.sentencesForEngine(mode, "kokoro"),
      voice = "",
      determinismCheck = determinismCheck,
      onProgress = onProgress,
    )

  suspend fun runMithiSuite(
    voiceKey: String,
    greedy: Boolean,
    mode: BenchmarkMode = BenchmarkMode.QUICK,
    determinismCheck: Boolean = false,
    onProgress: (String) -> Unit = {},
  ): SuiteRunOutput = withContext(Dispatchers.IO) {
    val temp = if (greedy) 0.0f else MithiEdgeEngine.DEFAULT_WRITER_TEMP
    val mithiEngine = MithiEdgeEngine(
      context = appContext,
      unpackedDir = unpackedDir("mithi_edge"),
      writerTemp = temp,
    )
    val perSentenceDiags = mutableListOf<String>()
    val out = runSuiteForEngine(
      engineFactory = { mithiEngine },
      engineId = "mithi_edge",
      sentences = BakeoffBenchmarkSuite.sentencesForEngine(mode, "mithi_edge"),
      voice = voiceKey,
      determinismCheck = determinismCheck,
      onProgress = onProgress,
      onAfterSentence = { sentence, result ->
        if (result.error == null && mithiEngine.lastDiagnostics.isNotBlank()) {
          perSentenceDiags += "S${sentence.id}: ${mithiEngine.lastDiagnostics}"
        } else if (result.error != null) {
          perSentenceDiags += "S${sentence.id}: ERROR ${result.error}"
        }
      },
    )
    lastMithiDiagnostics = if (perSentenceDiags.isNotEmpty()) {
      perSentenceDiags.joinToString("\n")
    } else {
      mithiEngine.lastDiagnostics
    }
    out
  }

  suspend fun runIndicTinySuite(
    voiceKey: String,
    temperature: Float,
    mode: BenchmarkMode = BenchmarkMode.QUICK,
    determinismCheck: Boolean = false,
    onProgress: (String) -> Unit = {},
  ): SuiteRunOutput = withContext(Dispatchers.IO) {
    val hiSentences = BakeoffBenchmarkSuite.sentencesForEngine(mode, "indic_tiny_hi")
    val indicEngine = IndicTinyHindiEngine(temperatureOverride = temperature)
    val perSentenceDiags = mutableListOf<String>()
    val out = runSuiteForEngine(
      engineFactory = { indicEngine },
      engineId = "indic_tiny_hi",
      sentences = hiSentences,
      voice = voiceKey,
      determinismCheck = determinismCheck,
      onProgress = onProgress,
      onAfterSentence = { sentence, result ->
        if (result.error == null && indicEngine.lastDiagnostics.isNotBlank()) {
          perSentenceDiags += "S${sentence.id}: ${indicEngine.lastDiagnostics}"
        } else if (result.error != null) {
          perSentenceDiags += "S${sentence.id}: ERROR ${result.error}"
        }
      },
    )
    lastIndicDiagnostics = if (perSentenceDiags.isNotEmpty()) {
      perSentenceDiags.joinToString("\n")
    } else {
      indicEngine.lastDiagnostics
    }
    out
  }

  suspend fun runIndicTinyEnSuite(
    voiceKey: String,
    temperature: Float,
    mode: BenchmarkMode = BenchmarkMode.QUICK,
    determinismCheck: Boolean = false,
    onProgress: (String) -> Unit = {},
  ): SuiteRunOutput = withContext(Dispatchers.IO) {
    val enSentences = BakeoffBenchmarkSuite.sentencesForEngine(mode, "indic_tiny_en")
    val indicEnEngine = IndicTinyHindiEngine(
      temperatureOverride = temperature,
      id = "indic_tiny_en",
      isEnglishModel = true,
    )
    val perSentenceDiags = mutableListOf<String>()
    val out = runSuiteForEngine(
      engineFactory = { indicEnEngine },
      engineId = "indic_tiny_en",
      sentences = enSentences,
      voice = voiceKey,
      determinismCheck = determinismCheck,
      onProgress = onProgress,
      onAfterSentence = { sentence, result ->
        if (result.error == null && indicEnEngine.lastDiagnostics.isNotBlank()) {
          perSentenceDiags += "S${sentence.id}: ${indicEnEngine.lastDiagnostics}"
        } else if (result.error != null) {
          perSentenceDiags += "S${sentence.id}: ERROR ${result.error}"
        }
      },
    )
    lastIndicEnDiagnostics = if (perSentenceDiags.isNotEmpty()) {
      perSentenceDiags.joinToString("\n")
    } else {
      indicEnEngine.lastDiagnostics
    }
    out
  }

  suspend fun runMesmTtsSuite(
    voiceKey: String,
    speed: Float = MesmTtsEngine.DEFAULT_SPEED,
    mode: BenchmarkMode = BenchmarkMode.QUICK,
    determinismCheck: Boolean = false,
    onProgress: (String) -> Unit = {},
  ): SuiteRunOutput = withContext(Dispatchers.IO) {
    val enSentences = BakeoffBenchmarkSuite.sentencesForEngine(mode, "mesm_tts")
    val mesmEngine = MesmTtsEngine(context = appContext, speed = speed)
    val perSentenceDiags = mutableListOf<String>()
    val out = runSuiteForEngine(
      engineFactory = { mesmEngine },
      engineId = "mesm_tts",
      sentences = enSentences,
      voice = voiceKey,
      determinismCheck = determinismCheck,
      onProgress = onProgress,
      onAfterSentence = { sentence, result ->
        if (result.error == null && mesmEngine.lastDiagnostics.isNotBlank()) {
          perSentenceDiags += "S${sentence.id}: ${mesmEngine.lastDiagnostics}"
        } else if (result.error != null) {
          perSentenceDiags += "S${sentence.id}: ERROR ${result.error}"
        }
      },
    )
    lastMesmDiagnostics = if (perSentenceDiags.isNotEmpty()) {
      perSentenceDiags.joinToString("\n")
    } else {
      mesmEngine.lastDiagnostics
    }
    out
  }

  suspend fun runPhononEnSuite(
    voiceFileName: String,
    useGaussianNoise: Boolean,
    mode: BenchmarkMode = BenchmarkMode.QUICK,
    determinismCheck: Boolean = false,
    onProgress: (String) -> Unit = {},
  ): SuiteRunOutput = withContext(Dispatchers.IO) {
    val enSentences = BakeoffBenchmarkSuite.sentencesForEngine(mode, "phonon_en")
    val phononEngine = PhononEnEngine(
      temperature = if (useGaussianNoise) PhononEnEngine.DEFAULT_TEMPERATURE else 0.0f,
    )
    val out = runSuiteForEngine(
      engineFactory = { phononEngine },
      engineId = "phonon_en",
      sentences = enSentences,
      voice = voiceFileName,
      determinismCheck = determinismCheck,
      onProgress = onProgress,
    )
    if (phononEngine.lastDiagnostics.isNotBlank()) {
      lastPhononDiagnostics = phononEngine.lastDiagnostics
    }
    out
  }

  private suspend fun runSuiteForEngine(
    engineFactory: () -> BakeoffEngine,
    engineId: String,
    sentences: List<BenchmarkSentence>,
    voice: String,
    determinismCheck: Boolean,
    onProgress: (String) -> Unit,
    onAfterSentence: (BenchmarkSentence, BakeoffResult) -> Unit = { _, _ -> },
  ): SuiteRunOutput = withContext(Dispatchers.IO) {
    // Release any live shipping or debug reader engine before loading candidate (1-engine-in-RAM).
    runCatching { DebugVoiceLabBridge.getInstance(appContext).releaseActiveExperimentalEngine() }

    runCatching {
      val books = FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(appContext)
      SpokenTextNormalizer.installRuleBooks(
        abbrevEn = books.abbrevEn,
        abbrevHi = books.abbrevHi,
        acronyms = books.acronyms,
        hinglish = books.hinglishCore,
      )
    }

    val baselineRssMb = sampleRssMb()
    val candidate = engineFactory()
    val loadStartNs = System.nanoTime()
    val loadRes = switchToEngine(candidate, engineDir(engineId)) { msg -> onProgress(msg) }
    val coldLoadMs = (System.nanoTime() - loadStartNs) / 1_000_000L

    if (loadRes.isFailure) {
      val errMsg = loadRes.exceptionOrNull()?.message ?: "Load failed"
      val failRow = BakeoffResult(
        engine = engineId,
        sentenceId = 0,
        bucket = "LOAD",
        voice = voice.ifBlank { "-" },
        synthMs = 0L,
        ttfaMs = 0L,
        audioMs = 0L,
        rtf = 0f,
        peakBeforeDsp = 0f,
        clippedRaw = 0,
        peakAfterDsp = 0f,
        rssMemMb = sampleRssMb(),
        droppedTokens = emptyList(),
        wavPath = "",
        rawText = "",
        normalizedText = "",
        metrics = ObjectiveSentenceMetrics(coldLoadMs = coldLoadMs),
        error = errMsg,
      )
      return@withContext SuiteRunOutput(
        results = listOf(failRow),
        summary = VoiceMetricsAnalyzer.summarizeSuite(engineId, voice.ifBlank { "-" }, listOf(failRow)),
      )
    }

    val engine = activeEngine ?: return@withContext SuiteRunOutput(
      results = emptyList(),
      summary = VoiceMetricsAnalyzer.summarizeSuite(engineId, voice.ifBlank { "-" }, emptyList()),
    )
    val outDir = outputDir(engine.id)
    val results = mutableListOf<BakeoffResult>()

    for ((idx, sentence) in sentences.withIndex()) {
      onProgress("${engine.id}: synthesizing ${idx + 1}/${sentences.size} (S${sentence.id} ${sentence.bucket})…")
      val result = synthesizeAndAnalyzeSentence(
        engine = engine,
        outDir = outDir,
        sentence = sentence,
        requestedVoice = voice,
        coldLoadMs = coldLoadMs,
        baselineRssMb = baselineRssMb,
      )
      results += result
      onAfterSentence(sentence, result)
    }

    var detDurationDiffMs: Long? = null
    var detRmsDiffDb: Float? = null
    if (determinismCheck && sentences.isNotEmpty() && results.firstOrNull()?.error == null) {
      val firstSentence = sentences.first()
      val firstResult = results.first()
      onProgress("${engine.id}: running Determinism Check on S${firstSentence.id}…")
      val repeatRes = synthesizeAndAnalyzeSentence(
        engine = engine,
        outDir = outDir,
        sentence = firstSentence,
        requestedVoice = voice,
        coldLoadMs = coldLoadMs,
        baselineRssMb = baselineRssMb,
        fileSuffix = "_det",
      )
      if (repeatRes.error == null && repeatRes.metrics.audioMs > 0L) {
        detDurationDiffMs = abs(firstResult.metrics.audioMs - repeatRes.metrics.audioMs)
        detRmsDiffDb = abs(firstResult.metrics.activeRmsDb - repeatRes.metrics.activeRmsDb)
      }
    }

    val resolvedVoice = results.firstOrNull { it.error == null }?.voice ?: voice.ifBlank { "-" }
    val summary = VoiceMetricsAnalyzer.summarizeSuite(
      engineId = engine.id,
      voiceId = resolvedVoice,
      results = results,
      detDurationDiffMs = detDurationDiffMs,
      detRmsDiffDb = detRmsDiffDb,
    )

    onProgress(
      String.format(
        Locale.ROOT,
        "%s complete (%d/%d OK, Obj %.1f/100, RTF %.2f).",
        engine.id,
        summary.okCount,
        summary.totalCount,
        summary.meanObjectiveScore,
        summary.meanRtf,
      ),
    )
    SuiteRunOutput(results = results, summary = summary)
  }

  private suspend fun synthesizeAndAnalyzeSentence(
    engine: BakeoffEngine,
    outDir: File,
    sentence: BenchmarkSentence,
    requestedVoice: String,
    coldLoadMs: Long,
    baselineRssMb: Float,
    fileSuffix: String = "",
  ): BakeoffResult {
    val normalized = BakeoffBenchmarkSuite.normalizeSentence(sentence, engine.id)
    val t0 = System.nanoTime()
    return runCatching {
      val audio = engine.synthesize(
        text = normalized,
        voice = requestedVoice,
        lang = sentence.lang,
      )
      val synthMs = (System.nanoTime() - t0) / 1_000_000L
      val centeredForWav = VoiceMetricsAnalyzer.removeExactClipMean(audio.samples)
      val pcmResult = KokoroOrtEngine.convertFloatSamplesToPcmWithStats(
        floatSamples = centeredForWav,
        maxPeak = AudioDspProcessor.MAX_PEAK,
      ) ?: error("Audio rejected by DSP (>5% non-finite or empty)")

      val wavFile = File(outDir, "s${sentence.id}_${sentence.bucket.lowercase(Locale.ROOT)}$fileSuffix.wav")
      AudioDspProcessor.writeNormalizedFadedWav(
        target = wavFile,
        pcm = pcmResult.pcm,
        sampleRate = engine.sampleRateHz,
        targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO,
        fadeDurationMs = 5,
      )
      val finalWavPcm = AudioDspProcessor.readPcmFromWav(wavFile)?.pcm ?: pcmResult.pcm
      val rssAfterMb = sampleRssMb()
      val wordCount = BakeoffBenchmarkSuite.countWords(normalized)
      val thermal = VoiceMetricsAnalyzer.readThermalStatus(appContext)

      val metrics = withContext(Dispatchers.Default) {
        VoiceMetricsAnalyzer.analyze(
          rawFloatSamples = audio.samples,
          finalPcm = finalWavPcm,
          sampleRateHz = engine.sampleRateHz,
          wordCount = wordCount,
          droppedTokens = audio.droppedTokens,
          coldLoadMs = coldLoadMs,
          synthMs = synthMs,
          ttfaMs = audio.ttfaMs,
          peakRssMb = rssAfterMb,
          deltaRssMb = (rssAfterMb - baselineRssMb).coerceAtLeast(0f),
          thermalStatus = thermal,
        )
      }

      BakeoffResult(
        engine = engine.id,
        sentenceId = sentence.id,
        bucket = sentence.bucket,
        voice = audio.voice,
        synthMs = synthMs,
        ttfaMs = audio.ttfaMs,
        audioMs = metrics.audioMs,
        rtf = metrics.rtf,
        peakBeforeDsp = metrics.peakBeforeDsp,
        clippedRaw = metrics.clippedRawCount,
        peakAfterDsp = metrics.peakAfterDsp,
        rssMemMb = rssAfterMb,
        droppedTokens = audio.droppedTokens,
        wavPath = wavFile.absolutePath,
        rawText = sentence.rawText,
        normalizedText = normalized,
        metrics = metrics,
      )
    }.getOrElse { err ->
      val synthMs = (System.nanoTime() - t0) / 1_000_000L
      BakeoffResult(
        engine = engine.id,
        sentenceId = sentence.id,
        bucket = sentence.bucket,
        voice = requestedVoice.ifBlank { "-" },
        synthMs = synthMs,
        ttfaMs = 0L,
        audioMs = 0L,
        rtf = 0f,
        peakBeforeDsp = 0f,
        clippedRaw = 0,
        peakAfterDsp = 0f,
        rssMemMb = sampleRssMb(),
        droppedTokens = emptyList(),
        wavPath = "",
        rawText = sentence.rawText,
        normalizedText = normalized,
        metrics = ObjectiveSentenceMetrics(coldLoadMs = coldLoadMs, synthMs = synthMs),
        error = err.message ?: err.javaClass.simpleName,
      )
    }
  }

  suspend fun exportBlindTestPack(
    results: List<BakeoffResult>,
    suiteSummaries: Map<Pair<String, String>, SuiteObjectiveSummary>,
    rubrics: Map<Pair<String, String>, HumanRubricEntry>,
  ): Result<BlindPackExportResult> =
    BlindTestPackExporter.exportZip(
      context = appContext,
      results = results,
      suiteSummaries = suiteSummaries,
      rubrics = rubrics,
    )

  fun buildShareBlindPackIntent(zipFile: File): Intent =
    BlindTestPackExporter.buildShareZipIntent(appContext, zipFile)

  private fun deepInspector(): VoiceLabDeepInspector =
    VoiceLabDeepInspector(
      appContext = appContext,
      rootDir = rootDir(),
      engineDirProvider = ::engineDir,
      unpackedDirProvider = ::unpackedDir,
    )

  suspend fun inspectAllDeep(
    onProgress: (String) -> Unit = {},
  ): DeepInspectReport = withContext(Dispatchers.IO) {
    activeEngine?.close()
    activeEngine = null
    deepInspector().inspectAll(onProgress)
  }

  suspend fun inspectEngineDeep(
    engineId: String,
    onProgress: (String) -> Unit = {},
  ): DeepInspectReport = withContext(Dispatchers.IO) {
    activeEngine?.close()
    activeEngine = null
    deepInspector().inspectSingle(engineId, onProgress)
  }

  suspend fun buildShareReportIntent(sourceFile: File): Result<Intent> = withContext(Dispatchers.IO) {
    runCatching {
      require(sourceFile.isFile && sourceFile.length() > 0L) {
        "Report file missing or empty: ${sourceFile.absolutePath}"
      }
      val cacheCopy = File(appContext.cacheDir, sourceFile.name)
      sourceFile.copyTo(cacheCopy, overwrite = true)
      val authority = "${appContext.packageName}.fileprovider"
      val uri = FileProvider.getUriForFile(appContext, authority, cacheCopy)
      Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "Voice Lab Deep Report (${sourceFile.name})")
        clipData = ClipData.newRawUri(sourceFile.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    }
  }

  fun playWav(wavPath: String, onError: (String) -> Unit = {}) {
    stopPlayback()
    val file = File(wavPath)
    if (!file.isFile || file.length() == 0L) {
      onError("WAV file missing: $wavPath")
      return
    }
    try {
      mediaPlayer = MediaPlayer().apply {
        setDataSource(file.absolutePath)
        setOnCompletionListener { stopPlayback() }
        setOnErrorListener { _, what, extra ->
          onError("MediaPlayer error ($what/$extra)")
          stopPlayback()
          true
        }
        prepare()
        start()
      }
    } catch (t: Throwable) {
      onError(t.message ?: t.javaClass.simpleName)
      stopPlayback()
    }
  }

  fun stopPlayback() {
    mediaPlayer?.let { mp ->
      runCatching { if (mp.isPlaying) mp.stop() }
      runCatching { mp.release() }
    }
    mediaPlayer = null
  }

  override fun close() {
    stopPlayback()
    activeEngine?.close()
    activeEngine = null
  }

  private suspend fun switchToEngine(
    next: BakeoffEngine,
    dir: File,
    onProgress: (String) -> Unit,
  ): Result<String> {
    activeEngine?.close()
    activeEngine = null
    onProgress("Loading ${next.id}…")
    val res = next.load(dir)
    if (res.isSuccess) {
      activeEngine = next
      onProgress(res.getOrNull().orEmpty())
    } else {
      next.close()
      onProgress("Failed to load ${next.id}: ${res.exceptionOrNull()?.message}")
    }
    return res
  }

  private fun sampleRssMb(): Float =
    runCatching {
      val fields = File("/proc/self/statm").readText().trim().split(Regex("\\s+"))
      val residentPages = fields.getOrNull(1)?.toLongOrNull() ?: return 0f
      val pageSizeBytes = Os.sysconf(OsConstants._SC_PAGESIZE)
      (residentPages * pageSizeBytes) / (1024f * 1024f)
    }.getOrDefault(0f)

  private fun resolveDisplayName(uri: Uri): String? {
    appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
      if (c.moveToFirst()) {
        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0) return c.getString(idx)
      }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
  }
}
