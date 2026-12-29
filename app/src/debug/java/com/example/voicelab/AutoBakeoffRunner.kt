package com.example.voicelab

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import ai.onnxruntime.OrtEnvironment
import com.example.BuildConfig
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
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class AutoVoiceOption(
  val engineId: String,
  val voiceKey: String,
  val label: String,
  val categoryFilter: Set<String>? = null,
  val selected: Boolean = true,
) {
  val uniqueId: String get() = "$engineId::$voiceKey"
}

data class DeviceSnapshot(
  val deviceModel: String,
  val apiLevel: Int,
  val androidRelease: String,
  val cpuCores: Int,
  val totalRamMb: Long,
  val availRamMb: Long,
  val isLowRam: Boolean,
  val batteryPct: Int,
  val isCharging: Boolean,
  val thermalStatus: String,
  val timestampUtc: String,
  val ortVersion: String,
)

data class EngineRunRecord(
  val engineId: String,
  val displayName: String,
  val status: String, // COMPLETED, SKIPPED_NOT_INSTALLED, SKIPPED_NO_VOICES, FAILED, CANCELLED_PARTIAL
  val voicesRun: List<String> = emptyList(),
  val okCount: Int = 0,
  val errorCount: Int = 0,
  val coldLoadMs: Long = 0L,
  val warmupMs: Long = 0L,
  val cooldownWaitedMs: Long = 0L,
  val rssBeforeLoadMb: Float = 0f,
  val rssAfterLoadMb: Float = 0f,
  val rssAfterCloseMb: Float = 0f,
  val detDurationDiffMs: Long? = null,
  val detRmsDiffDb: Float? = null,
  val errorDetail: String? = null,
) {
  val leakDeltaMb: Float
    get() = (rssAfterCloseMb - rssBeforeLoadMb).coerceAtLeast(0f)
}

data class AutoBakeoffSummary(
  val zipFile: File?,
  val results: List<BakeoffResult>,
  val engineRecords: List<EngineRunRecord>,
  val eventsLog: List<String>,
  val reportMarkdown: String,
  val totalElapsedMs: Long,
  val clipCount: Int,
  val errorCount: Int,
  val cancelled: Boolean,
  val startSnapshot: DeviceSnapshot,
  val endSnapshot: DeviceSnapshot,
)

/**
 * Manual, zero-touch debug-only sequential bake-off orchestrator (`src/debug/`).
 * Runs ONLY when explicitly invoked by the user, enforces 1-engine-in-RAM with GC/thermal
 * cooldowns, records warmup/determinism/memory-leak telemetry, and packages an opaque
 * blind + executive report ZIP (`auto_bakeoff_report_<timestamp>.zip`) in `cacheDir/`.
 */
object AutoBakeoffRunner {

  val ENGINE_ORDER: List<String> = listOf(
    "kokoro",
    "mesm_tts",
    "indic_tiny_en",
    "indic_tiny_hi",
    "mithi_edge",
    "phonon_en",
  )
  const val DEFAULT_BETWEEN_ENGINE_COOLDOWN_MS = 20_000L
  private const val THERMAL_COOLDOWN_MAX_MS = 30_000L
  private const val THERMAL_COOLDOWN_POLL_MS = 2000L
  private const val PAUSE_RED_FLAG_MS = 700L
  private const val LEAK_RED_FLAG_MB = 25f

  fun defaultVoicePreset(context: Context, harness: VoiceLabHarness): List<AutoVoiceOption> {
    val options = mutableListOf<AutoVoiceOption>()

    // 1. Kokoro curated VOICES.md category-matched voices (all 8 selected)
    options += AutoVoiceOption(
      engineId = "kokoro",
      voiceKey = "af_heart",
      label = "af_heart (US EN F • Hero)",
      categoryFilter = setOf(BakeoffBenchmarkSuite.BUCKET_US_EN),
      selected = true,
    )
    options += AutoVoiceOption(
      engineId = "kokoro",
      voiceKey = "af_bella",
      label = "af_bella (US EN F • Clear)",
      categoryFilter = setOf(BakeoffBenchmarkSuite.BUCKET_US_EN),
      selected = true,
    )
    options += AutoVoiceOption(
      engineId = "kokoro",
      voiceKey = "am_fenrir",
      label = "am_fenrir (US EN M • Calm)",
      categoryFilter = setOf(BakeoffBenchmarkSuite.BUCKET_US_EN),
      selected = true,
    )
    options += AutoVoiceOption(
      engineId = "kokoro",
      voiceKey = "bf_emma",
      label = "bf_emma (UK EN F • Hero)",
      categoryFilter = setOf(BakeoffBenchmarkSuite.BUCKET_UK_EN),
      selected = true,
    )
    options += AutoVoiceOption(
      engineId = "kokoro",
      voiceKey = "bm_george",
      label = "bm_george (UK EN M • Rich)",
      categoryFilter = setOf(BakeoffBenchmarkSuite.BUCKET_UK_EN),
      selected = true,
    )
    options += AutoVoiceOption(
      engineId = "kokoro",
      voiceKey = "hf_beta",
      label = "hf_beta (HI F • Sweet)",
      categoryFilter = setOf(BakeoffBenchmarkSuite.BUCKET_PURE_HI),
      selected = true,
    )
    options += AutoVoiceOption(
      engineId = "kokoro",
      voiceKey = "hf_alpha",
      label = "hf_alpha (HI F • Crisp)",
      categoryFilter = setOf(BakeoffBenchmarkSuite.BUCKET_PURE_HI),
      selected = true,
    )
    options += AutoVoiceOption(
      engineId = "kokoro",
      voiceKey = "blend_hinglish_smooth",
      label = "blend_hinglish_smooth (Hinglish)",
      categoryFilter = setOf(BakeoffBenchmarkSuite.BUCKET_HINGLISH),
      selected = true,
    )

    // 2. Phonon EN (US/UK EN only)
    val phononVoices = harness.listPhononVoices()
    if (phononVoices.isEmpty()) {
      options += AutoVoiceOption("phonon_en", "LMDIYE0Oa377Qh6Z.bin", "Easton (US M)", selected = true)
      options += AutoVoiceOption("phonon_en", "NbpkqMVS3CJeq2j8.bin", "Zoey (US F)", selected = true)
      options += AutoVoiceOption("phonon_en", "default.bin", "Default", selected = true)
    } else {
      val preferredStems = setOf("LMDIYE0Oa377Qh6Z", "NbpkqMVS3CJeq2j8", "default")
      var anyChecked = false
      phononVoices.forEach { pv ->
        val stem = pv.fileName.removeSuffix(".bin")
        val combinedTag = "${pv.displayName} ${pv.fileName}".lowercase(Locale.ROOT)
        val isUk = combinedTag.contains("uk") ||
          combinedTag.contains("british") ||
          combinedTag.contains("en-gb") ||
          combinedTag.contains("en_gb")
        val shouldCheck = stem in preferredStems || isUk
        if (shouldCheck) anyChecked = true
        options += AutoVoiceOption(
          engineId = "phonon_en",
          voiceKey = pv.fileName,
          label = "${pv.displayName} (${pv.fileName.removeSuffix(".bin")})",
          selected = shouldCheck,
        )
      }
      if (!anyChecked && options.any { it.engineId == "phonon_en" }) {
        val firstIdx = options.indexOfFirst { it.engineId == "phonon_en" }
        options[firstIdx] = options[firstIdx].copy(selected = true)
      }
    }

    // 3. Indic Tiny Hindi (HI + Hinglish only)
    val indicVoices = harness.listIndicVoices().ifEmpty { listOf("hi_F", "hi_M") }
    indicVoices.forEach { vk ->
      val lbl = when (vk) {
        "hi_F" -> "hi_F (Female)"
        "hi_M" -> "hi_M (Male)"
        else -> vk
      }
      options += AutoVoiceOption("indic_tiny_hi", vk, lbl, selected = true)
    }

    // 4. Mithi Edge (All 4 categories)
    val mithiVoices = harness.listMithiVoices().ifEmpty { listOf("charvi", "satvik", "vaidehi", "anirban") }
    val defaultMithi = setOf("charvi", "satvik")
    val optionalMithi = listOf("vaidehi", "anirban")
    val orderedMithi = (defaultMithi.filter { it in mithiVoices } +
      optionalMithi.filter { it in mithiVoices } +
      mithiVoices.filter { it !in defaultMithi && it !in optionalMithi })
    orderedMithi.forEach { vk ->
      options += AutoVoiceOption(
        engineId = "mithi_edge",
        voiceKey = vk,
        label = if (vk in MithiEdgeEngine.TOP_PICKS) "★ $vk" else vk,
        selected = vk in defaultMithi,
      )
    }

    // 5. Mesm-TTS (US/UK EN category-matched)
    val mesmDefaultChecked = setOf("wren", "hadley", "miles", "bryony", "edwin")
    val mesmVoices = harness.listMesmVoices().ifEmpty { MesmTtsEngine.ALL_KNOWN_VOICES }
    mesmVoices.forEach { vk ->
      val isUk = vk in MesmTtsEngine.UK_VOICES
      val catFilter = setOf(
        if (isUk) BakeoffBenchmarkSuite.BUCKET_UK_EN else BakeoffBenchmarkSuite.BUCKET_US_EN,
      )
      val accent = if (isUk) "UK EN" else "US EN"
      options += AutoVoiceOption(
        engineId = "mesm_tts",
        voiceKey = vk,
        label = "$vk ($accent)",
        categoryFilter = catFilter,
        selected = vk in mesmDefaultChecked,
      )
    }

    // 6. Indic Tiny English (Indian English, US/UK EN sentences)
    val indicEnVoices = harness.listIndicEnVoices().ifEmpty { listOf("en_lim_F", "en_lim_M") }
    indicEnVoices.forEach { vk ->
      options += AutoVoiceOption(
        engineId = "indic_tiny_en",
        voiceKey = vk,
        label = "$vk (IN EN)",
        selected = true,
      )
    }

    return options
  }

  fun detectInstalledEngines(context: Context, harness: VoiceLabHarness): Map<String, Boolean> {
    val statuses = harness.scanEngineStatuses().associateBy { it.spec.id }
    return ENGINE_ORDER.associateWith { id ->
      isEngineInstalled(context, harness.engineDir(id), statuses[id])
    }
  }

  internal fun isEngineInstalled(
    context: Context,
    dir: File,
    status: EngineFolderStatus? = null,
  ): Boolean {
    return when (dir.name) {
      "kokoro" -> {
        val localReady = File(dir, "model.onnx").let { it.isFile && it.length() > 0L } &&
          File(dir, "tokens.txt").let { it.isFile && it.length() > 0L } &&
          File(dir, "voices.bin").let { it.isFile && it.length() > 0L }
        localReady || status?.usingAppKokoroFallback == true || ModelDownloadWorker.isKokoroInstalled(context)
      }
      "phonon_en" -> {
        val hasBins = dir.listFiles()?.any { it.isFile && it.name.endsWith(".bin", ignoreCase = true) && it.length() > 0L } == true
        File(dir, "model_int8.onnx").let { it.isFile && it.length() > 0L } &&
          File(dir, "mimi_decoder_int8.onnx").let { it.isFile && it.length() > 0L } &&
          File(dir, "tokenizer.json").let { it.isFile && it.length() > 0L } &&
          hasBins
      }
      "indic_tiny_hi", "indic_tiny_en" -> {
        File(dir, "text_encoder.onnx").let { it.isFile && it.length() > 0L } &&
          File(dir, "flow_decoder.onnx").let { it.isFile && it.length() > 0L } &&
          File(dir, "vocoder.onnx").let { it.isFile && it.length() > 0L } &&
          File(dir, "config.json").let { it.isFile && it.length() > 0L }
      }
      "mesm_tts" -> {
        val hasVoiceOnnx = dir.listFiles()?.any {
          it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 0L
        } == true
        File(dir, "tokenizer.json").let { it.isFile && it.length() > 0L } && hasVoiceOnnx
      }
      "mithi_edge" -> {
        File(dir, "config.json").let { it.isFile && it.length() > 0L } &&
          File(dir, "mithi.json").let { it.isFile && it.length() > 0L } &&
          File(dir, "voices.json").let { it.isFile && it.length() > 0L } &&
          File(dir, "decoder.onnx.gz").let { it.isFile && it.length() > 0L }
      }
      else -> false
    }
  }

  /**
   * Filters sentences strictly to the engine's supported languages and, if specified, the voice's
   * matched category (e.g., Kokoro US/UK/HI/Hinglish pairing so irrelevant combos are skipped).
   */
  internal fun planTasksForEngine(
    engineId: String,
    mode: BenchmarkMode,
    selectedVoices: List<AutoVoiceOption>,
  ): List<Pair<AutoVoiceOption, BenchmarkSentence>> {
    val engineSentences = BakeoffBenchmarkSuite.sentencesForEngine(mode, engineId)
    val pairs = mutableListOf<Pair<AutoVoiceOption, BenchmarkSentence>>()
    for (voiceOpt in selectedVoices) {
      val catFilter = voiceOpt.categoryFilter
      val matching = if (catFilter.isNullOrEmpty()) {
        engineSentences
      } else {
        engineSentences.filter { it.bucket in catFilter }
      }
      for (sent in matching) {
        pairs += voiceOpt to sent
      }
    }
    return pairs
  }

  suspend fun runFullAutoBakeoff(
    context: Context,
    harness: VoiceLabHarness,
    mode: BenchmarkMode,
    voiceSelection: List<AutoVoiceOption>,
    monitorAudio: Boolean,
    onAcquireKeepScreenOn: () -> Unit,
    onReleaseKeepScreenOn: () -> Unit,
    onProgress: (String) -> Unit,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    betweenEngineCooldownMs: Long = DEFAULT_BETWEEN_ENGINE_COOLDOWN_MS,
  ): AutoBakeoffSummary = withContext(Dispatchers.IO) {
    val appContext = context.applicationContext
    val runStartNs = System.nanoTime()
    val startSnap = captureDeviceSnapshot(appContext)
    val events = mutableListOf<String>()
    val allResults = mutableListOf<BakeoffResult>()
    val engineRecords = mutableListOf<EngineRunRecord>()
    var wasCancelled = false

    fun logEvent(msg: String) {
      val line = "[${utcNowIso()}] $msg"
      events += line
    }

    logEvent("START mode=${mode.name} device=\"${startSnap.deviceModel}\" api=${startSnap.apiLevel} cores=${startSnap.cpuCores} ram=${startSnap.availRamMb}/${startSnap.totalRamMb}MB bat=${startSnap.batteryPct}% charging=${startSnap.isCharging} thermal=${startSnap.thermalStatus} ort=${startSnap.ortVersion}")

    // Install speech rule books for authentic SpokenTextNormalizer normalization
    runCatching {
      val books = FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(appContext)
      SpokenTextNormalizer.installRuleBooks(
        abbrevEn = books.abbrevEn,
        abbrevHi = books.abbrevHi,
        acronyms = books.acronyms,
        hinglish = books.hinglishCore,
      )
    }.onFailure { err ->
      logEvent("WARN speechBooks install failed: ${formatThrowableShort(err)}")
    }

    // Release any live reader/debug engines so we begin cleanly with 0 ONNX sessions in RAM
    runCatching { DebugVoiceLabBridge.getInstance(appContext).releaseActiveExperimentalEngine() }
    harness.close()

    withContext(mainDispatcher) { onAcquireKeepScreenOn() }

    val installedMap = detectInstalledEngines(appContext, harness)
    val specsById = VoiceLabCatalog.ENGINE_SPECS.associateBy { it.id }
    val enginesToRun = ENGINE_ORDER.filter { installedMap[it] == true }
    var ranPreviousEngine = false
    var engineOrdinal = 0

    try {
      for (engineId in ENGINE_ORDER) {
        coroutineContext.ensureActive()
        val spec = specsById[engineId]
        val displayName = spec?.displayName ?: engineId
        if (installedMap[engineId] != true) {
          logEvent("SKIP engine=$engineId reason=NOT_INSTALLED")
          engineRecords += EngineRunRecord(
            engineId = engineId,
            displayName = displayName,
            status = "SKIPPED_NOT_INSTALLED",
          )
          continue
        }

        val chosenVoices = voiceSelection.filter { it.engineId == engineId && it.selected }
        if (chosenVoices.isEmpty()) {
          logEvent("SKIP engine=$engineId reason=NO_VOICES_SELECTED")
          engineRecords += EngineRunRecord(
            engineId = engineId,
            displayName = displayName,
            status = "SKIPPED_NO_VOICES",
          )
          continue
        }

        val taskPairs = planTasksForEngine(engineId, mode, chosenVoices)
        if (taskPairs.isEmpty()) {
          logEvent("SKIP engine=$engineId reason=NO_MATCHING_SENTENCES")
          engineRecords += EngineRunRecord(
            engineId = engineId,
            displayName = displayName,
            status = "SKIPPED_NO_VOICES",
          )
          continue
        }

        engineOrdinal++
        var cooldownWaitedMs = 0L
        if (ranPreviousEngine) {
          onProgress("Settling RAM & cooling down before $engineId…")
          System.gc()
          if (betweenEngineCooldownMs > 0L) {
            var remainingMs = betweenEngineCooldownMs
            while (remainingMs > 0L) {
              coroutineContext.ensureActive()
              val remSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
              onProgress("Cooling down (${remSec}s) before $engineId…")
              val slice = minOf(1000L, remainingMs)
              delay(slice)
              remainingMs -= slice
            }
            logEvent("COOLDOWN engine=$engineId waitedMs=$betweenEngineCooldownMs")
          }
          coroutineContext.ensureActive()
          cooldownWaitedMs = betweenEngineCooldownMs + waitForThermalCooldownIfNeeded(
            context = appContext,
            engineId = engineId,
            onLog = ::logEvent,
            onProgress = onProgress,
          )
        }
        ranPreviousEngine = true

        val rssBeforeLoad = sampleRssMb()
        var candidate: BakeoffEngine? = null
        var coldLoadMs = 0L
        var rssAfterLoad = rssBeforeLoad
        var warmupMs = 0L
        var detDurationDiffMs: Long? = null
        var detRmsDiffDb: Float? = null
        var engineOk = 0
        var engineErr = 0
        var engineFatalErr: String? = null
        val engineResults = mutableListOf<BakeoffResult>()

        try {
          onProgress("Engine $engineOrdinal/${enginesToRun.size}: Loading $engineId…")
          val engine = createEngineInstance(appContext, harness, engineId)
          candidate = engine
          val loadT0 = System.nanoTime()
          val loadRes = engine.load(harness.engineDir(engineId))
          coldLoadMs = (System.nanoTime() - loadT0) / 1_000_000L
          rssAfterLoad = sampleRssMb()

          if (loadRes.isFailure) {
            val err = loadRes.exceptionOrNull() ?: IllegalStateException("Load returned failure")
            val msg = formatThrowableShort(err)
            engineFatalErr = msg
            engineErr++
            logEvent("LOAD_FAIL engine=$engineId coldLoadMs=$coldLoadMs rss=${fmt1(rssAfterLoad)}MB err=$msg")
            engineResults += BakeoffResult(
              engine = engineId,
              sentenceId = 0,
              bucket = "LOAD",
              voice = chosenVoices.first().voiceKey,
              synthMs = 0L,
              ttfaMs = 0L,
              audioMs = 0L,
              rtf = 0f,
              peakBeforeDsp = 0f,
              clippedRaw = 0,
              peakAfterDsp = 0f,
              rssMemMb = rssAfterLoad,
              droppedTokens = emptyList(),
              wavPath = "",
              rawText = "",
              normalizedText = "",
              metrics = ObjectiveSentenceMetrics(coldLoadMs = coldLoadMs, peakRssMb = rssAfterLoad),
              error = msg,
            )
          } else {
            logEvent(
              "LOAD_OK engine=$engineId coldLoadMs=$coldLoadMs rssBefore=${fmt1(rssBeforeLoad)}MB rssAfter=${fmt1(rssAfterLoad)}MB info=\"${loadRes.getOrNull().orEmpty()}\"",
            )

            // 1. Discarded warm-up sentence (excluded from metrics & clips)
            coroutineContext.ensureActive()
            val (warmVoice, warmSent) = taskPairs.first()
            onProgress("Engine $engineOrdinal/${enginesToRun.size}: $engineId — warm-up…")
            val warmNorm = BakeoffBenchmarkSuite.normalizeSentence(warmSent, engine.id)
            val warmT0 = System.nanoTime()
            runCatching {
              engine.synthesize(text = warmNorm, voice = warmVoice.voiceKey, lang = warmSent.lang)
            }.onFailure { err ->
              if (err is CancellationException) throw err
              logEvent("WARMUP_ERR engine=$engineId err=${formatThrowableShort(err)}")
            }
            warmupMs = (System.nanoTime() - warmT0) / 1_000_000L
            logEvent("WARMUP engine=$engineId voice=${warmVoice.voiceKey} sId=${warmSent.id} warmupMs=$warmupMs")
            engine.diagnosticsSummary().takeIf { it.isNotBlank() }?.let { diag ->
              logEvent("DIAG engine=$engineId phase=WARMUP $diag")
            }

            // 2. Measured sentence loop (+ Determinism Check on task #0)
            val outBase = File(harness.rootDir(), "auto_out")
            val totalPairs = taskPairs.size
            for ((idx, pair) in taskPairs.withIndex()) {
              coroutineContext.ensureActive()
              val (voiceOpt, sent) = pair
              val thermalNow = VoiceMetricsAnalyzer.readThermalStatus(appContext)
              val elapsedNowMs = (System.nanoTime() - runStartNs) / 1_000_000L
              onProgress(
                "Engine $engineOrdinal/${enginesToRun.size}: ${shortEngineName(engineId)} — ${voiceOpt.voiceKey.removeSuffix(".bin")} — Sent ${idx + 1}/$totalPairs — Elapsed ${formatMmSs(elapsedNowMs)} — Thermal: $thermalNow",
              )

              val outDir = File(outBase, "${engineId}_${sanitizeSlug(voiceOpt.voiceKey)}").apply { mkdirs() }
              val res = try {
                synthesizeMeasuredSentence(
                  context = appContext,
                  engine = engine,
                  outDir = outDir,
                  sentence = sent,
                  voiceKey = voiceOpt.voiceKey,
                  coldLoadMs = coldLoadMs,
                  baselineRssMb = rssBeforeLoad,
                )
              } catch (ce: CancellationException) {
                throw ce
              } catch (t: Throwable) {
                val msg = formatThrowableShort(t)
                logEvent("SYNTH_ERR engine=$engineId voice=${voiceOpt.voiceKey} sId=${sent.id} err=$msg")
                BakeoffResult(
                  engine = engineId,
                  sentenceId = sent.id,
                  bucket = sent.bucket,
                  voice = voiceOpt.voiceKey,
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
                  rawText = sent.rawText,
                  normalizedText = BakeoffBenchmarkSuite.normalizeSentence(sent, engine.id),
                  metrics = ObjectiveSentenceMetrics(coldLoadMs = coldLoadMs, thermalStatus = thermalNow),
                  error = msg,
                )
              }

              engineResults += res
              if (idx == 0) {
                engine.diagnosticsSummary().takeIf { it.isNotBlank() }?.let { diag ->
                  logEvent("DIAG engine=$engineId phase=S0 $diag")
                }
              }
              if (res.error == null) {
                engineOk++
                if (monitorAudio && res.wavPath.isNotEmpty()) {
                  runCatching { harness.playWav(res.wavPath) }
                }
              } else {
                engineErr++
                logEvent("SENT_FAIL engine=$engineId voice=${voiceOpt.voiceKey} sId=${sent.id} err=${res.error}")
              }

              // Determinism Check on the first applicable sentence (run back-to-back)
              if (idx == 0 && res.error == null) {
                coroutineContext.ensureActive()
                onProgress("Engine $engineOrdinal/${enginesToRun.size}: $engineId — determinism repeat S#${sent.id}…")
                val repeatRes = try {
                  synthesizeMeasuredSentence(
                    context = appContext,
                    engine = engine,
                    outDir = outDir,
                    sentence = sent,
                    voiceKey = voiceOpt.voiceKey,
                    coldLoadMs = coldLoadMs,
                    baselineRssMb = rssBeforeLoad,
                    fileSuffix = "_det",
                  )
                } catch (ce: CancellationException) {
                  throw ce
                } catch (t: Throwable) {
                  logEvent("DET_ERR engine=$engineId err=${formatThrowableShort(t)}")
                  null
                } finally {
                  runCatching {
                    File(outDir, "s${sent.id}_${sent.bucket.lowercase(Locale.ROOT)}_det.wav").delete()
                  }
                }
                if (repeatRes != null && repeatRes.error == null && repeatRes.metrics.audioMs > 0L) {
                  detDurationDiffMs = abs(res.metrics.audioMs - repeatRes.metrics.audioMs)
                  detRmsDiffDb = abs(res.metrics.activeRmsDb - repeatRes.metrics.activeRmsDb)
                  logEvent(
                    String.format(
                      Locale.ROOT,
                      "DETERMINISM engine=%s voice=%s sId=%d durDiffMs=%d rmsDiffDb=%.3f",
                      engineId,
                      voiceOpt.voiceKey,
                      sent.id,
                      detDurationDiffMs,
                      detRmsDiffDb,
                    ),
                  )
                }
              }
            }
          }
        } catch (ce: CancellationException) {
          allResults += engineResults
          val rssAfterClose = closeEngineAndSampleRss(candidate)
          candidate = null
          logEvent("CANCEL_ENGINE engine=$engineId ok=$engineOk err=$engineErr rssAfterClose=${fmt1(rssAfterClose)}MB")
          engineRecords += EngineRunRecord(
            engineId = engineId,
            displayName = displayName,
            status = "CANCELLED_PARTIAL",
            voicesRun = chosenVoices.map { it.voiceKey },
            okCount = engineOk,
            errorCount = engineErr,
            coldLoadMs = coldLoadMs,
            warmupMs = warmupMs,
            cooldownWaitedMs = cooldownWaitedMs,
            rssBeforeLoadMb = rssBeforeLoad,
            rssAfterLoadMb = rssAfterLoad,
            rssAfterCloseMb = rssAfterClose,
            detDurationDiffMs = detDurationDiffMs,
            detRmsDiffDb = detRmsDiffDb,
            errorDetail = "Cancelled mid-engine",
          )
          throw ce
        } finally {
          if (candidate != null) {
            withContext(NonCancellable) {
              val rssAfterClose = closeEngineAndSampleRss(candidate)
              logEvent(
                "CLOSE engine=$engineId rssBefore=${fmt1(rssBeforeLoad)}MB rssAfterLoad=${fmt1(rssAfterLoad)}MB rssAfterClose=${fmt1(rssAfterClose)}MB leakDelta=${fmt1((rssAfterClose - rssBeforeLoad).coerceAtLeast(0f))}MB",
              )
              if (engineRecords.none { it.engineId == engineId }) {
                val finalStatus = when {
                  engineFatalErr != null && engineOk == 0 -> "FAILED"
                  else -> "COMPLETED"
                }
                engineRecords += EngineRunRecord(
                  engineId = engineId,
                  displayName = displayName,
                  status = finalStatus,
                  voicesRun = chosenVoices.map { it.voiceKey },
                  okCount = engineOk,
                  errorCount = engineErr,
                  coldLoadMs = coldLoadMs,
                  warmupMs = warmupMs,
                  cooldownWaitedMs = cooldownWaitedMs,
                  rssBeforeLoadMb = rssBeforeLoad,
                  rssAfterLoadMb = rssAfterLoad,
                  rssAfterCloseMb = rssAfterClose,
                  detDurationDiffMs = detDurationDiffMs,
                  detRmsDiffDb = detRmsDiffDb,
                  errorDetail = engineFatalErr,
                )
              }
            }
          }
        }
        allResults += engineResults
      }
    } catch (ce: CancellationException) {
      wasCancelled = true
      logEvent("RUN_CANCELLED partialResults=${allResults.size}")
    } finally {
      withContext(NonCancellable) {
        withContext(mainDispatcher) { onReleaseKeepScreenOn() }
        if (monitorAudio) runCatching { harness.stopPlayback() }
      }
    }

    withContext(NonCancellable) {
      val totalElapsedMs = (System.nanoTime() - runStartNs) / 1_000_000L
      val endSnap = captureDeviceSnapshot(appContext)
      logEvent(
        "FINISH cancelled=$wasCancelled elapsedMs=$totalElapsedMs totalRows=${allResults.size} ok=${allResults.count { it.error == null }} batEnd=${endSnap.batteryPct}% thermalEnd=${endSnap.thermalStatus}",
      )

      onProgress("Packaging auto_bakeoff_report (.zip)…")
      val exportRes = exportAutoReportZip(
        context = appContext,
        results = allResults,
        engineRecords = engineRecords,
        eventsLog = events,
        mode = mode,
        cancelled = wasCancelled,
        totalElapsedMs = totalElapsedMs,
        startSnapshot = startSnap,
        endSnapshot = endSnap,
      )

      if (!wasCancelled) {
        playGentleCompletionChime(appContext)
      }

      val (zipFile, mdReport, clipsWritten) = exportRes
      AutoBakeoffSummary(
        zipFile = zipFile,
        results = allResults,
        engineRecords = engineRecords,
        eventsLog = events,
        reportMarkdown = mdReport,
        totalElapsedMs = totalElapsedMs,
        clipCount = clipsWritten,
        errorCount = allResults.count { it.error != null },
        cancelled = wasCancelled,
        startSnapshot = startSnap,
        endSnapshot = endSnap,
      )
    }
  }

  private fun createEngineInstance(
    context: Context,
    harness: VoiceLabHarness,
    engineId: String,
  ): BakeoffEngine =
    when (engineId) {
      "kokoro" -> KokoroBakeoffEngine(context)
      "mesm_tts" -> MesmTtsEngine(context = context)
      "indic_tiny_en" -> IndicTinyHindiEngine(id = "indic_tiny_en", isEnglishModel = true)
      "phonon_en" -> PhononEnEngine(temperature = PhononEnEngine.DEFAULT_TEMPERATURE)
      "indic_tiny_hi" -> IndicTinyHindiEngine()
      "mithi_edge" -> MithiEdgeEngine(context = context, unpackedDir = harness.unpackedDir("mithi_edge"))
      else -> error("Unknown engineId: $engineId")
    }

  private suspend fun closeEngineAndSampleRss(engine: BakeoffEngine?): Float {
    runCatching { engine?.close() }
    System.gc()
    delay(300)
    return sampleRssMb()
  }

  private suspend fun waitForThermalCooldownIfNeeded(
    context: Context,
    engineId: String,
    onLog: (String) -> Unit,
    onProgress: (String) -> Unit,
  ): Long {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0L
    val pm = context.getSystemService(PowerManager::class.java) ?: return 0L
    val initialStatus = runCatching { pm.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
    if (initialStatus < PowerManager.THERMAL_STATUS_LIGHT) return 0L

    val startNs = System.nanoTime()
    onLog("THERMAL_COOLDOWN_START before=$engineId status=${VoiceMetricsAnalyzer.readThermalStatus(context)}")
    while (true) {
      coroutineContext.ensureActive()
      val waitedMs = (System.nanoTime() - startNs) / 1_000_000L
      val cur = runCatching { pm.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
      if (cur < PowerManager.THERMAL_STATUS_LIGHT || waitedMs >= THERMAL_COOLDOWN_MAX_MS) {
        onLog("THERMAL_COOLDOWN_END before=$engineId waitedMs=$waitedMs status=${VoiceMetricsAnalyzer.readThermalStatus(context)}")
        return waitedMs
      }
      val remSec = ((THERMAL_COOLDOWN_MAX_MS - waitedMs) / 1000L).coerceAtLeast(1L)
      onProgress("Thermal=${VoiceMetricsAnalyzer.readThermalStatus(context)} — cooling down (${remSec}s) before $engineId…")
      delay(THERMAL_COOLDOWN_POLL_MS)
    }
  }

  private suspend fun synthesizeMeasuredSentence(
    context: Context,
    engine: BakeoffEngine,
    outDir: File,
    sentence: BenchmarkSentence,
    voiceKey: String,
    coldLoadMs: Long,
    baselineRssMb: Float,
    fileSuffix: String = "",
  ): BakeoffResult {
    val normalized = BakeoffBenchmarkSuite.normalizeSentence(sentence, engine.id)
    val t0 = System.nanoTime()
    val audio = engine.synthesize(
      text = normalized,
      voice = voiceKey,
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
    val thermal = VoiceMetricsAnalyzer.readThermalStatus(context)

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

    return BakeoffResult(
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
  }

  internal fun exportAutoReportZip(
    context: Context,
    results: List<BakeoffResult>,
    engineRecords: List<EngineRunRecord>,
    eventsLog: List<String>,
    mode: BenchmarkMode,
    cancelled: Boolean,
    totalElapsedMs: Long,
    startSnapshot: DeviceSnapshot,
    endSnapshot: DeviceSnapshot,
    random: Random = Random.Default,
  ): Triple<File, String, Int> {
    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
    val zipFile = File(context.cacheDir, "auto_bakeoff_report_$ts.zip")
    val tmpWav = File(context.cacheDir, "auto_norm_tmp_$ts.wav")

    val validResults = results.filter { it.error == null && it.wavPath.isNotBlank() && File(it.wavPath).isFile }
    val candidates = validResults.map { it.engine to it.voice }.distinct()
    val mappings = BlindTestPackExporter.createOpaqueLabelMap(candidates, random)
    val labelByCandidate = mappings.associate { (it.engineId to it.voiceId) to it.opaqueLabel }

    val sortedValid = validResults.sortedWith(
      compareBy<BakeoffResult>({ labelByCandidate[it.engine to it.voice].orEmpty() }, { it.sentenceId }),
    )
    val clipPathByKey = buildMap {
      for (r in sortedValid) {
        val opaque = labelByCandidate[r.engine to r.voice] ?: continue
        put(Triple(r.engine, r.voice, r.sentenceId), BlindTestPackExporter.buildBlindClipPath(r, opaque))
      }
    }

    val reportMd = buildAutoReportMarkdown(
      results = results,
      engineRecords = engineRecords,
      mode = mode,
      cancelled = cancelled,
      totalElapsedMs = totalElapsedMs,
      startSnapshot = startSnapshot,
      endSnapshot = endSnapshot,
      clipPathByKey = clipPathByKey,
    )

    val groundTruthArr = JSONArray()
    val clipIndexRows = mutableListOf<ClipIndexEntry>()
    val seenZipPaths = HashSet<String>()
    var clipCount = 0

    try {
      ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile), 32 * 1024)).use { zos ->
        // 1. Shuffled loudness-matched blind WAV clips (`clips/...`) + browsable (`labeled_clips/<engine>__<voice>__<bucket>__S<id>.wav`)
        for (r in sortedValid) {
          val opaque = labelByCandidate[r.engine to r.voice] ?: continue
          val pcmData = AudioDspProcessor.readPcmFromWav(File(r.wavPath)) ?: continue
          AudioDspProcessor.writeNormalizedFadedWav(
            target = tmpWav,
            pcm = pcmData.pcm,
            sampleRate = pcmData.sampleRate,
            prePauseMs = 0L,
            postPauseMs = 0L,
            targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO,
            fadeDurationMs = 5,
          )
          val isEndurance = BakeoffBenchmarkSuite.isEnduranceSentence(r.sentenceId)
          val clipRelPath = BlindTestPackExporter.buildBlindClipPath(r, opaque)
          if (seenZipPaths.add(clipRelPath)) {
            zos.putNextEntry(ZipEntry(clipRelPath))
            tmpWav.inputStream().use { input -> input.copyTo(zos) }
            zos.closeEntry()
          }

          val labeledRelPath = BlindTestPackExporter.buildLabeledClipPath(r, seenZipPaths)
          zos.putNextEntry(ZipEntry(labeledRelPath))
          tmpWav.inputStream().use { input -> input.copyTo(zos) }
          zos.closeEntry()

          clipCount++
          clipIndexRows += ClipIndexEntry(
            blindClip = clipRelPath,
            labeledClip = labeledRelPath,
            result = r,
          )

          groundTruthArr.put(
            JSONObject().apply {
              put("clip", clipRelPath)
              put("voiceLabel", opaque)
              put("sentenceId", r.sentenceId)
              put("category", r.bucket)
              put("endurance", isEndurance)
              put("rawText", r.rawText)
              put("normalizedText", r.normalizedText)
            },
          )
        }

        // 2. CLIP_INDEX.txt (clear PC browsing index: model | voice | accent/bucket | sentence)
        writeZipText(zos, "CLIP_INDEX.txt", BlindTestPackExporter.buildClipIndexText(clipIndexRows))

        // 3. Executive AUTO_REPORT.md
        writeZipText(zos, "AUTO_REPORT.md", reportMd)

        // 4. RFC-4180 scorecard_full.csv
        writeZipText(zos, "scorecard_full.csv", BlindTestPackExporter.buildScorecardCsv(results, emptyMap()))

        // 5. events_log.txt
        writeZipText(zos, "events_log.txt", eventsLog.joinToString("\n"))

        // 6. Blind native rater sheet (zero model names)
        writeZipText(
          zos,
          "native_rater_sheet.txt",
          BlindTestPackExporter.buildNativeRaterSheet(mappings, sortedValid, labelByCandidate),
        )

        // 7. ground_truth.json
        val gtRoot = JSONObject().apply {
          put("generatedAtUtc", ts)
          put("mode", mode.name)
          put("cancelled", cancelled)
          put("clips", groundTruthArr)
        }
        writeZipText(zos, "ground_truth.json", gtRoot.toString(2))

        // 8. whisper_eval.py
        writeZipText(zos, "whisper_eval.py", BlindTestPackExporter.WHISPER_EVAL_SCRIPT)

        // 9. ANSWER_KEY_DO_NOT_SHARE.txt
        val keyTxt = buildString {
          appendLine("ANSWER_KEY_DO_NOT_SHARE — Auto Bake-Off ($ts UTC)")
          appendLine("App: ${BuildConfig.APPLICATION_ID} (${BuildConfig.VERSION_NAME})")
          appendLine("WARNING: Keep this file out of blind listener folders.")
          appendLine()
          mappings.forEach { m ->
            appendLine("${m.opaqueLabel} => engine=${m.engineId}  voice=${m.voiceId.ifBlank { "default" }}")
          }
        }
        writeZipText(zos, "ANSWER_KEY_DO_NOT_SHARE.txt", keyTxt)
      }
    } finally {
      runCatching { if (tmpWav.exists()) tmpWav.delete() }
    }

    return Triple(zipFile, reportMd, clipCount)
  }

  internal fun buildAutoReportMarkdown(
    results: List<BakeoffResult>,
    engineRecords: List<EngineRunRecord>,
    mode: BenchmarkMode,
    cancelled: Boolean,
    totalElapsedMs: Long,
    startSnapshot: DeviceSnapshot,
    endSnapshot: DeviceSnapshot,
    clipPathByKey: Map<Triple<String, String, Int>, String> = emptyMap(),
  ): String = buildString {
    val valid = results.filter { it.error == null && it.metrics.audioMs > 0L }
    val errorRows = results.filter { it.error != null }

    appendLine("# Folio Voice — Auto Bake-Off Executive Report")
    appendLine()
    appendLine("> **Disclaimer:** Automated acoustic metrics — pair with blind clips / Whisper WER for native accent & pronunciation!")
    appendLine()
    appendLine("## Run & Device Summary")
    appendLine("- **Status**: ${if (cancelled) "CANCELLED (Partial Report)" else "COMPLETED"}")
    appendLine("- **Mode**: ${mode.label}")
    appendLine("- **Total Elapsed**: ${formatMmSs(totalElapsedMs)} (${totalElapsedMs} ms)")
    appendLine("- **Device**: ${startSnapshot.deviceModel} (API ${startSnapshot.apiLevel} / Android ${startSnapshot.androidRelease}, ${startSnapshot.cpuCores} cores)")
    appendLine("- **RAM**: ${startSnapshot.availRamMb} MB free / ${startSnapshot.totalRamMb} MB total (lowRam=${startSnapshot.isLowRam})")
    appendLine("- **ONNX Runtime**: ${startSnapshot.ortVersion}")
    appendLine("- **Battery**: ${startSnapshot.batteryPct}% -> ${endSnapshot.batteryPct}% (charging=${startSnapshot.isCharging} -> ${endSnapshot.isCharging})")
    appendLine("- **Thermal**: ${startSnapshot.thermalStatus} -> ${endSnapshot.thermalStatus}")
    appendLine("- **Timestamps**: ${startSnapshot.timestampUtc} -> ${endSnapshot.timestampUtc}")
    appendLine()

    appendLine("## Per-Engine Load, Memory & Leak Table")
    appendLine("| Engine | Status | OK / Err | Cold Load | Warm-up | Cooldown | RSS Before | RSS Load | RSS Close | Leak Δ | Det Δ |")
    appendLine("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|")
    engineRecords.forEach { rec ->
      val detStr = if (rec.detDurationDiffMs != null && rec.detRmsDiffDb != null) {
        String.format(Locale.ROOT, "%d ms / %.2f dB", rec.detDurationDiffMs, rec.detRmsDiffDb)
      } else {
        "-"
      }
      appendLine(
        String.format(
          Locale.ROOT,
          "| %s | %s | %d / %d | %d ms | %d ms | %d ms | %.1f MB | %.1f MB | %.1f MB | %.1f MB | %s |",
          rec.engineId,
          rec.status,
          rec.okCount,
          rec.errorCount,
          rec.coldLoadMs,
          rec.warmupMs,
          rec.cooldownWaitedMs,
          rec.rssBeforeLoadMb,
          rec.rssAfterLoadMb,
          rec.rssAfterCloseMb,
          rec.leakDeltaMb,
          detStr,
        ),
      )
    }
    appendLine()

    appendLine("## Category Winners (Objective Telemetry)")
    appendLine("| Category | Winner | Score / Metric | Samples |")
    appendLine("|---|---|---|---:|")

    fun categoryBest(bucket: String): Triple<String, String, Int>? {
      val byCand = valid.filter { it.bucket == bucket }.groupBy { it.engine to it.voice }
      val best = byCand.maxByOrNull { (_, rows) -> rows.map { it.metrics.objectiveHealthScore }.average() }
        ?: return null
      val avgScore = best.value.map { it.metrics.objectiveHealthScore }.average()
      return Triple(
        "${best.key.first} (${best.key.second})",
        String.format(Locale.ROOT, "Obj %.1f/100", avgScore),
        best.value.size,
      )
    }

    listOf(
      "US EN" to BakeoffBenchmarkSuite.BUCKET_US_EN,
      "UK EN" to BakeoffBenchmarkSuite.BUCKET_UK_EN,
      "Pure HI" to BakeoffBenchmarkSuite.BUCKET_PURE_HI,
      "Hinglish" to BakeoffBenchmarkSuite.BUCKET_HINGLISH,
    ).forEach { (title, bucket) ->
      val w = categoryBest(bucket)
      if (w != null) {
        appendLine("| $title | ${w.first} | ${w.second} | ${w.third} |")
      } else {
        appendLine("| $title | N/A | - | 0 |")
      }
    }

    val byAllCand = valid.groupBy { it.engine to it.voice }
    val fastest = byAllCand.minByOrNull { (_, rows) -> rows.map { it.rtf }.average() }
    if (fastest != null) {
      val meanRtf = fastest.value.map { it.rtf }.average()
      appendLine(String.format(Locale.ROOT, "| Fastest | %s (%s) | RTF %.2f | %d |", fastest.key.first, fastest.key.second, meanRtf, fastest.value.size))
    } else {
      appendLine("| Fastest | N/A | - | 0 |")
    }

    val lightest = engineRecords
      .filter { it.okCount > 0 && it.rssAfterLoadMb > 0f }
      .minByOrNull { it.rssAfterLoadMb }
    if (lightest != null) {
      appendLine(String.format(Locale.ROOT, "| Lightest RAM | %s | %.1f MB RSS after load | %d |", lightest.engineId, lightest.rssAfterLoadMb, lightest.okCount))
    } else {
      appendLine("| Lightest RAM | N/A | - | 0 |")
    }

    val cleanest = byAllCand.maxByOrNull { (_, rows) ->
      val totalClips = rows.sumOf { it.clippedRaw }
      val meanSnr = rows.map { it.metrics.snrEstimateDb }.average()
      meanSnr - (totalClips * 5.0)
    }
    if (cleanest != null) {
      val clips = cleanest.value.sumOf { it.clippedRaw }
      val snr = cleanest.value.map { it.metrics.snrEstimateDb }.average()
      appendLine(String.format(Locale.ROOT, "| Cleanest Signal | %s (%s) | Clip=%d, SNR %.1f dB | %d |", cleanest.key.first, cleanest.key.second, clips, snr, cleanest.value.size))
    } else {
      appendLine("| Cleanest Signal | N/A | - | 0 |")
    }
    appendLine()

    // Endurance Paragraphs (Listen First — Long-Form Comfort)
    val enduranceRows = valid
      .filter { BakeoffBenchmarkSuite.isEnduranceSentence(it.sentenceId) }
      .sortedWith(compareBy({ it.sentenceId }, { -it.metrics.objectiveHealthScore }))
    appendLine("## Endurance Paragraphs (Listen First — Long-Form Comfort)")
    if (enduranceRows.isEmpty()) {
      appendLine("- None in ${mode.label}; select **Deep (30 sentences)** to run endurance paragraphs (S8 [US_EN], S14 [UK_EN], S22 [PURE_HI]).")
    } else {
      appendLine("| Category | Sent | Candidate | Blind Clip | Audio / WPM | Pauses (cnt / max) | Pitch SD | Obj |")
      appendLine("|---|---|---|---|---|---:|---:|---:|")
      enduranceRows.forEach { r ->
        val clip = clipPathByKey[Triple(r.engine, r.voice, r.sentenceId)] ?: "-"
        appendLine(
          String.format(
            Locale.ROOT,
            "| [%s] | S%d | %s (%s) | `%s` | %d ms / %.0f wpm | %d / %d ms | %.2f st | %.1f |",
            r.bucket,
            r.sentenceId,
            r.engine,
            r.voice,
            clip,
            r.audioMs,
            r.metrics.wordsPerMinute,
            r.metrics.internalPauseCount,
            r.metrics.longestInternalPauseMs,
            r.metrics.pitchStdevSemitones,
            r.metrics.objectiveHealthScore,
          ),
        )
      }
    }
    appendLine()

    // Red-Flag Warnings
    fun rowTag(r: BakeoffResult): String {
      val end = if (BakeoffBenchmarkSuite.isEnduranceSentence(r.sentenceId)) " [ENDURANCE]" else ""
      return "[${r.bucket}]$end ${r.engine} (${r.voice}) S${r.sentenceId}"
    }

    val flags = mutableListOf<String>()
    valid.filter { it.clippedRaw > 0 }.forEach {
      flags += "CLIPPING: ${rowTag(it)} clippedRaw=${it.clippedRaw} peakBefore=${fmt3(it.peakBeforeDsp)}"
    }
    valid.filter { it.metrics.longestInternalPauseMs > PAUSE_RED_FLAG_MS || it.metrics.leadingSilenceMs > PAUSE_RED_FLAG_MS || it.metrics.trailingSilenceMs > PAUSE_RED_FLAG_MS }.forEach {
      flags += "LONG_PAUSE: ${rowTag(it)} lead=${it.metrics.leadingSilenceMs}ms intMax=${it.metrics.longestInternalPauseMs}ms trail=${it.metrics.trailingSilenceMs}ms"
    }
    valid.filter { it.droppedTokens.isNotEmpty() }.forEach {
      flags += "DROPPED_TOKENS: ${rowTag(it)} count=${it.droppedTokens.size} [${it.droppedTokens.joinToString(" ")}]"
    }
    valid.filter { it.metrics.durationOutlier }.forEach {
      flags += "DURATION_OUTLIER: ${rowTag(it)} audioMs=${it.audioMs} wpm=${fmt1(it.metrics.wordsPerMinute)}"
    }
    errorRows.forEach {
      flags += "ERROR: ${rowTag(it)}: ${it.error}"
    }
    engineRecords.filter { it.leakDeltaMb > LEAK_RED_FLAG_MB }.forEach {
      flags += "MEMORY_LEAK_RISK: ${it.engineId} retained ${fmt1(it.leakDeltaMb)} MB after close()"
    }
    engineRecords.filter { it.status == "SKIPPED_NOT_INSTALLED" }.forEach {
      flags += "MISSING_ENGINE: ${it.engineId} not installed on device — skipped"
    }

    appendLine("## Red-Flag Warnings (${flags.size})")
    if (flags.isEmpty()) {
      appendLine("- None detected.")
    } else {
      flags.forEach { appendLine("- $it") }
    }
  }

  private fun captureDeviceSnapshot(context: Context): DeviceSnapshot {
    val am = context.getSystemService(ActivityManager::class.java)
    val mi = ActivityManager.MemoryInfo()
    am?.getMemoryInfo(mi)
    val totalMb = mi.totalMem / (1024L * 1024L)
    val availMb = mi.availMem / (1024L * 1024L)

    val batIntent = runCatching {
      context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()
    val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val batPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
    val batStatus = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val charging = batStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
      batStatus == BatteryManager.BATTERY_STATUS_FULL

    return DeviceSnapshot(
      deviceModel = "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().ifBlank { "Android" },
      apiLevel = Build.VERSION.SDK_INT,
      androidRelease = Build.VERSION.RELEASE.orEmpty(),
      cpuCores = Runtime.getRuntime().availableProcessors(),
      totalRamMb = totalMb,
      availRamMb = availMb,
      isLowRam = am?.isLowRamDevice == true,
      batteryPct = batPct,
      isCharging = charging,
      thermalStatus = VoiceMetricsAnalyzer.readThermalStatus(context),
      timestampUtc = utcNowIso(),
      ortVersion = runCatching { OrtEnvironment.getEnvironment().version }.getOrDefault("unknown"),
    )
  }

  private suspend fun playGentleCompletionChime(context: Context) {
    runCatching {
      val am = context.getSystemService(AudioManager::class.java)
      if (am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
      val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 40)
      try {
        tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 180)
        delay(200)
      } finally {
        runCatching { tg.release() }
      }
    }
  }

  private fun writeZipText(zos: ZipOutputStream, name: String, content: String) {
    zos.putNextEntry(ZipEntry(name))
    zos.write(content.toByteArray(Charsets.UTF_8))
    zos.closeEntry()
  }

  private fun formatThrowableShort(t: Throwable): String {
    val frames = t.stackTrace.take(3).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    return "${t.javaClass.simpleName}: ${t.message.orEmpty()}" + if (frames.isNotEmpty()) " [$frames]" else ""
  }

  private fun shortEngineName(id: String): String =
    when (id) {
      "kokoro" -> "Kokoro"
      "mesm_tts" -> "Mesm"
      "indic_tiny_en" -> "Indic EN"
      "phonon_en" -> "Phonon"
      "indic_tiny_hi" -> "Indic Tiny"
      "mithi_edge" -> "Mithi"
      else -> id
    }

  private fun sanitizeSlug(raw: String): String =
    raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "default" }

  internal fun formatMmSs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.ROOT, "%d:%02d", min, sec)
  }

  private fun utcNowIso(): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())

  private fun sampleRssMb(): Float =
    runCatching {
      val fields = File("/proc/self/statm").readText().trim().split(Regex("\\s+"))
      val residentPages = fields.getOrNull(1)?.toLongOrNull() ?: return 0f
      val pageSizeBytes = Os.sysconf(OsConstants._SC_PAGESIZE)
      (residentPages * pageSizeBytes) / (1024f * 1024f)
    }.getOrDefault(0f)

  private fun fmt1(v: Float): String = String.format(Locale.ROOT, "%.1f", v)
  private fun fmt3(v: Float): String = String.format(Locale.ROOT, "%.3f", v)
}
