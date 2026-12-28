package com.example.voicelab

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import com.example.data.ModelDownloadWorker
import com.example.engine.audio.AudioDspProcessor
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.text.SpokenTextNormalizer
import com.example.voicelab.engines.KokoroBakeoffEngine
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class EngineFolderStatus(
  val spec: VoiceLabEngineSpec,
  val dir: File,
  val foundFiles: List<String>,
  val totalBytes: Long,
  val usingAppKokoroFallback: Boolean = false,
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

  suspend fun runKokoroSuite(
    onProgress: (String) -> Unit = {},
  ): List<BakeoffResult> = withContext(Dispatchers.IO) {
    // Enforce strict 1-loaded-engine-in-RAM rule before loading Kokoro.
    switchToEngine(KokoroBakeoffEngine(appContext), engineDir("kokoro")) { msg ->
      onProgress(msg)
    }.getOrElse { err ->
      return@withContext listOf(
        BakeoffResult(
          engine = "kokoro",
          sentenceId = 0,
          bucket = "LOAD",
          voice = "-",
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
          normalizedText = "",
          error = err.message ?: err.javaClass.simpleName,
        ),
      )
    }

    val engine = activeEngine ?: return@withContext emptyList()
    val outDir = outputDir(engine.id)
    val results = mutableListOf<BakeoffResult>()

    for (sentence in VoiceLabCatalog.BENCHMARK_SUITE) {
      onProgress("Kokoro: synthesizing ${sentence.id}/${VoiceLabCatalog.BENCHMARK_SUITE.size} (${sentence.bucket})…")
      val locale = localeForSentence(sentence.lang)
      val normalized = SpokenTextNormalizer.stripLeadingListHyphens(
        SpokenTextNormalizer.normalize(
          rawText = sentence.rawText,
          locale = locale,
          preserveQuotes = false,
        ),
      )
      val t0 = System.nanoTime()
      val result = runCatching {
        val audio = engine.synthesize(
          text = normalized,
          voice = "",
          lang = sentence.lang,
        )
        val synthMs = (System.nanoTime() - t0) / 1_000_000L
        val rawStats = measureRawFloatStats(audio.samples)
        val pcmResult = KokoroOrtEngine.convertFloatSamplesToPcmWithStats(
          floatSamples = audio.samples,
          maxPeak = AudioDspProcessor.MAX_PEAK,
        ) ?: error("Audio rejected by DSP (>5% non-finite or empty)")
        val wavFile = File(outDir, "s${sentence.id}_${sentence.bucket.lowercase(Locale.ROOT)}.wav")
        AudioDspProcessor.writeNormalizedFadedWav(
          target = wavFile,
          pcm = pcmResult.pcm,
          sampleRate = engine.sampleRateHz,
          targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO,
          fadeDurationMs = 5,
        )
        val peakAfterDsp = measureWavPeak(wavFile)
        val audioMs = ((pcmResult.pcm.size.toLong() * 1000L) / engine.sampleRateHz.coerceAtLeast(8000))
        val rtf = if (audioMs > 0L) synthMs.toFloat() / audioMs.toFloat() else 0f

        BakeoffResult(
          engine = engine.id,
          sentenceId = sentence.id,
          bucket = sentence.bucket,
          voice = audio.voice,
          synthMs = synthMs,
          ttfaMs = audio.ttfaMs,
          audioMs = audioMs,
          rtf = rtf,
          peakBeforeDsp = rawStats.first,
          clippedRaw = rawStats.second,
          peakAfterDsp = peakAfterDsp,
          rssMemMb = sampleRssMb(),
          droppedTokens = audio.droppedTokens,
          wavPath = wavFile.absolutePath,
          normalizedText = normalized,
        )
      }.getOrElse { err ->
        val synthMs = (System.nanoTime() - t0) / 1_000_000L
        BakeoffResult(
          engine = engine.id,
          sentenceId = sentence.id,
          bucket = sentence.bucket,
          voice = "-",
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
          normalizedText = normalized,
          error = err.message ?: err.javaClass.simpleName,
        )
      }
      results += result
    }

    onProgress("Kokoro suite complete (${results.count { it.error == null }}/${results.size} OK).")
    results
  }

  /**
   * Lazily gunzips any `.onnx.gz` into `voice_lab/_unpacked/<engineId>/` (keeping originals intact),
   * opens each ONNX graph briefly with 1 thread and NO_OPT to dump exact tensor names/shapes/types,
   * closes immediately, and appends JSON manifest/config summaries.
   */
  suspend fun inspectAllGraphs(
    onProgress: (String) -> Unit = {},
  ): String = withContext(Dispatchers.IO) {
    // Release any loaded synthesis model first to keep RAM strictly bounded.
    activeEngine?.close()
    activeEngine = null

    val sb = StringBuilder()
    sb.appendLine("=== VOICE LAB GRAPH INSPECTOR ===")
    sb.appendLine("root=${rootDir().absolutePath}")
    sb.appendLine("rssMb=${String.format(Locale.ROOT, "%.1f", sampleRssMb())}")

    val env = OrtEnvironment.getEnvironment()
    val targets = listOf("indic_tiny_hi", "mithi_edge", "phonon_en")
    for (engineId in targets) {
      val dir = engineDir(engineId)
      val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
      sb.appendLine()
      sb.appendLine("--- ENGINE: $engineId (${files.size} files) ---")
      if (files.isEmpty()) {
        sb.appendLine("  (empty folder — push or import files)")
        continue
      }
      for (f in files) {
        sb.appendLine("  file: ${f.name} (${f.length()} B)")
      }

      val graphFiles = mutableListOf<File>()
      for (f in files) {
        when {
          f.name.endsWith(".onnx", ignoreCase = true) -> graphFiles += f
          f.name.endsWith(".onnx.gz", ignoreCase = true) -> {
            onProgress("Unpacking ${engineId}/${f.name}…")
            val unpacked = gunzipIfNeeded(f, engineId)
            if (unpacked != null) {
              graphFiles += unpacked
            } else {
              sb.appendLine("  ERROR unpacking ${f.name}")
            }
          }
        }
      }

      for (graph in graphFiles) {
        onProgress("Inspecting ${engineId}/${graph.name}…")
        sb.appendLine("  [GRAPH] ${graph.name} (${graph.length()} B)")
        try {
          OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(1)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
            opts.setCPUArenaAllocator(false)
            opts.setMemoryPatternOptimization(false)
            env.createSession(graph.absolutePath, opts).use { session ->
              sb.appendLine("    inputs (${session.inputInfo.size}):")
              for ((name, nodeInfo) in session.inputInfo) {
                val ti = nodeInfo.info as? TensorInfo
                val desc = if (ti != null) "${ti.type} shape=${ti.shape.contentToString()}" else nodeInfo.info.toString()
                sb.appendLine("      - $name : $desc")
              }
              sb.appendLine("    outputs (${session.outputInfo.size}):")
              for ((name, nodeInfo) in session.outputInfo) {
                val ti = nodeInfo.info as? TensorInfo
                val desc = if (ti != null) "${ti.type} shape=${ti.shape.contentToString()}" else nodeInfo.info.toString()
                sb.appendLine("      - $name : $desc")
              }
            }
          }
        } catch (t: Throwable) {
          sb.appendLine("    ERROR opening graph: ${t.javaClass.simpleName}: ${t.message}")
        }
      }

      appendJsonDump(sb, File(dir, "onnx_manifest.json"))
      appendJsonDump(sb, File(dir, "mithi.json"))
      appendJsonDump(sb, File(dir, "depth.json"))
      appendConfigTopLevelKeys(sb, File(dir, "config.json"))
      appendVoicesJsonSummary(sb, File(dir, "voices.json"))
      appendVoicesJsonlSummary(sb, File(dir, "voices.jsonl"))
    }

    onProgress("Graph inspection complete (rss=${String.format(Locale.ROOT, "%.1f", sampleRssMb())} MB).")
    sb.toString()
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

  private fun gunzipIfNeeded(gzFile: File, engineId: String): File? {
    val outName = gzFile.name.removeSuffix(".gz")
    val outFile = File(unpackedDir(engineId), outName)
    if (outFile.isFile && outFile.length() > 0L && outFile.lastModified() >= gzFile.lastModified()) {
      return outFile
    }
    return runCatching {
      val tmp = File(outFile.parentFile, "$outName.tmp")
      GZIPInputStream(BufferedInputStream(FileInputStream(gzFile), 32 * 1024)).use { input ->
        BufferedOutputStream(FileOutputStream(tmp), 32 * 1024).use { output ->
          input.copyTo(output, bufferSize = 32 * 1024)
          output.flush()
        }
      }
      if (outFile.exists()) outFile.delete()
      check(tmp.renameTo(outFile)) { "Could not rename unpacked file $outName" }
      outFile
    }.getOrNull()
  }

  private fun appendJsonDump(sb: StringBuilder, file: File) {
    if (!file.isFile || file.length() == 0L) return
    sb.appendLine("  [JSON] ${file.name} (${file.length()} B):")
    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrElse {
      sb.appendLine("    ERROR reading: ${it.message}")
      return
    }
    val capped = if (text.length > MAX_JSON_DUMP_CHARS) {
      text.take(MAX_JSON_DUMP_CHARS) + "\n    ... (truncated)"
    } else {
      text
    }
    capped.lines().forEach { line -> sb.appendLine("    $line") }
  }

  private fun appendConfigTopLevelKeys(sb: StringBuilder, file: File) {
    if (!file.isFile || file.length() == 0L) return
    sb.appendLine("  [CONFIG] ${file.name} top-level keys:")
    runCatching {
      val obj = JSONObject(file.readText(Charsets.UTF_8))
      val keys = obj.keys().asSequence().toList().sorted()
      for (k in keys) {
        val raw = obj.opt(k)?.toString().orEmpty()
        val preview = if (raw.length > 120) raw.take(120) + "…" else raw
        sb.appendLine("    - $k = $preview")
      }
    }.onFailure {
      sb.appendLine("    ERROR parsing config.json: ${it.message}")
    }
  }

  private fun appendVoicesJsonSummary(sb: StringBuilder, file: File) {
    if (!file.isFile || file.length() == 0L) return
    runCatching {
      val obj = JSONObject(file.readText(Charsets.UTF_8))
      val keys = obj.keys().asSequence().toList().sorted()
      sb.appendLine("  [VOICES] voices.json keys (${keys.size}): ${keys.take(12).joinToString(", ")}")
    }.onFailure {
      sb.appendLine("  [VOICES] voices.json present (${file.length()} B), parse error: ${it.message}")
    }
  }

  private fun appendVoicesJsonlSummary(sb: StringBuilder, file: File) {
    if (!file.isFile || file.length() == 0L) return
    runCatching {
      var count = 0
      val samples = mutableListOf<String>()
      file.forEachLine(Charsets.UTF_8) { line ->
        val trimmed = line.trim()
        if (trimmed.isNotEmpty()) {
          count++
          if (samples.size < 3) {
            val preview = if (trimmed.length > 100) trimmed.take(100) + "…" else trimmed
            samples += preview
          }
        }
      }
      sb.appendLine("  [VOICES] voices.jsonl entries=$count")
      samples.forEach { sb.appendLine("    sample: $it") }
    }.onFailure {
      sb.appendLine("  [VOICES] voices.jsonl parse error: ${it.message}")
    }
  }

  private fun measureRawFloatStats(samples: FloatArray): Pair<Float, Int> {
    if (samples.isEmpty()) return 0f to 0
    var sum = 0.0
    var finite = 0
    for (s in samples) {
      if (s.isFinite()) {
        sum += s.toDouble()
        finite++
      }
    }
    if (finite == 0) return 0f to 0
    val mean = (sum / finite).toFloat()
    val removeDc = abs(mean) >= AudioDspProcessor.DC_OFFSET_THRESHOLD
    var peak = 0f
    var clipped = 0
    for (s in samples) {
      if (!s.isFinite()) continue
      val centered = if (removeDc) s - mean else s
      val a = abs(centered)
      if (a > peak) peak = a
      if (a > 1.0f) clipped++
    }
    return peak to clipped
  }

  private fun measureWavPeak(wavFile: File): Float {
    val pcm = AudioDspProcessor.readPcmFromWav(wavFile)?.pcm ?: return 0f
    var maxAbs = 0
    for (s in pcm) {
      val a = abs(s.toInt())
      if (a > maxAbs) maxAbs = a
    }
    return maxAbs / 32767f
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

  private fun localeForSentence(lang: String): Locale =
    when (lang) {
      "en-GB" -> Locale.UK
      "hi", "hinglish" -> Locale.forLanguageTag("hi-IN")
      else -> Locale.US
    }

  companion object {
    private const val MAX_JSON_DUMP_CHARS = 16_384
  }
}
