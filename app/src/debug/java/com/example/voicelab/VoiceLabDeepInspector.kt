package com.example.voicelab

import ai.onnxruntime.MapInfo
import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.SequenceInfo
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import com.example.data.ModelDownloadWorker
import com.example.engine.audio.KokoroOrtEngine
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

data class DeepInspectReport(
  val file: File,
  val perEngineFiles: Map<String, File>,
  val bytes: Long,
  val lines: Int,
  val preview: String,
  val label: String,
)

/**
 * Generates 100% untruncated UTF-8 deep inspection reports for VoiceLab models directly to disk
 * (`voice_lab/deep_inspect_report.txt` + per-engine `inspect_<engineId>.txt`).
 */
internal class VoiceLabDeepInspector(
  private val appContext: Context,
  private val rootDir: File,
  private val engineDirProvider: (String) -> File,
  private val unpackedDirProvider: (String) -> File,
) {
  fun inspectAll(onProgress: (String) -> Unit): DeepInspectReport {
    val combinedFile = File(rootDir, COMBINED_REPORT_NAME)
    val perEngineFiles = LinkedHashMap<String, File>()
    val targets = mutableListOf("mesm_tts", "indic_tiny_en", "indic_tiny_hi", "mithi_edge", "phonon_en")
    if (isKokoroAvailable()) {
      targets += "kokoro"
    }

    val header = buildDeviceHeader()
    BufferedWriter(OutputStreamWriter(FileOutputStream(combinedFile), Charsets.UTF_8), 32 * 1024).use { combined ->
      combined.write(header)
      combined.appendLine()

      for (engineId in targets) {
        onProgress("Deep-inspecting $engineId…")
        val singleFile = File(rootDir, "inspect_$engineId.txt")
        try {
          val section = buildEngineSection(engineId, onProgress)
          BufferedWriter(OutputStreamWriter(FileOutputStream(singleFile), Charsets.UTF_8), 32 * 1024).use { single ->
            single.write(header)
            single.appendLine()
            single.write(section)
            single.flush()
          }
          perEngineFiles[engineId] = singleFile
          combined.write(section)
          combined.appendLine()
          combined.flush()
        } catch (t: Throwable) {
          VoiceLabBinaryParsers.writeThrowable(combined, "engine=$engineId", t, indent = "")
          combined.appendLine()
          combined.flush()
        }
      }
      combined.appendLine("=== END DEEP INSPECT REPORT ===")
      combined.flush()
    }

    onProgress("Deep report saved: ${combinedFile.name} (${combinedFile.length()} B).")
    return buildReportSummary(combinedFile, perEngineFiles, label = "All Models")
  }

  fun inspectSingle(engineId: String, onProgress: (String) -> Unit): DeepInspectReport {
    onProgress("Deep-inspecting $engineId…")
    val singleFile = File(rootDir, "inspect_$engineId.txt")
    val header = buildDeviceHeader()
    BufferedWriter(OutputStreamWriter(FileOutputStream(singleFile), Charsets.UTF_8), 32 * 1024).use { out ->
      out.write(header)
      out.appendLine()
      try {
        out.write(buildEngineSection(engineId, onProgress))
      } catch (t: Throwable) {
        VoiceLabBinaryParsers.writeThrowable(out, "engine=$engineId", t, indent = "")
      }
      out.appendLine()
      out.appendLine("=== END ENGINE REPORT ($engineId) ===")
      out.flush()
    }
    onProgress("Saved ${singleFile.name} (${singleFile.length()} B).")
    return buildReportSummary(singleFile, mapOf(engineId to singleFile), label = engineId)
  }

  private fun buildDeviceHeader(): String {
    val sb = StringBuilder()
    val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
    val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memInfo = ActivityManager.MemoryInfo()
    am?.getMemoryInfo(memInfo)
    val totalRamMb = memInfo.totalMem / (1024f * 1024f)
    val availRamMb = memInfo.availMem / (1024f * 1024f)
    val ortVersion = runCatching { OrtEnvironment.getEnvironment().version }.getOrElse { "ERROR: ${it.message}" }
    val ortProviders = runCatching { OrtEnvironment.getAvailableProviders().joinToString(",") }.getOrElse { "?" }

    sb.appendLine("=== VOICE LAB DEEP INSPECT REPORT ===")
    sb.appendLine("timestampUtc: $utc")
    sb.appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
    sb.appendLine("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    sb.appendLine("abis: ${Build.SUPPORTED_ABIS.joinToString(",")}")
    sb.appendLine("cpuCores: ${Runtime.getRuntime().availableProcessors()}")
    sb.appendLine(
      String.format(
        Locale.ROOT,
        "ramMb: total=%.1f avail=%.1f rssMb=%.1f",
        totalRamMb,
        availRamMb,
        sampleRssMb(),
      ),
    )
    sb.appendLine("ortVersion: $ortVersion")
    sb.appendLine("ortProviders: $ortProviders")
    sb.appendLine("rootDir: ${rootDir.absolutePath}")
    return sb.toString()
  }

  private fun buildEngineSection(engineId: String, onProgress: (String) -> Unit): String {
    val sb = StringBuilder(8 * 1024)
    val rssStart = sampleRssMb()
    val (dir, sourceNote) = resolveEngineDir(engineId)
    val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()

    sb.appendLine("================================================================")
    sb.appendLine("ENGINE: $engineId ($sourceNote)")
    sb.appendLine("dir: ${dir.absolutePath}")
    sb.appendLine("fileCount: ${files.size}, totalBytes: ${files.sumOf { it.length() }}")
    sb.appendLine(String.format(Locale.ROOT, "rssBeforeEngineMb: %.1f", rssStart))
    sb.appendLine("================================================================")

    if (files.isEmpty()) {
      sb.appendLine("  (empty folder — push, download, or import files)")
      return sb.toString()
    }

    sb.appendLine("  [INVENTORY]")
    for (f in files) {
      val sha12 = try {
        sha256Prefix12(f)
      } catch (t: Throwable) {
        "ERR:${t.javaClass.simpleName}"
      }
      sb.appendLine("    - ${f.name} | ${f.length()} B | sha256=$sha12")
    }

    val graphFiles = mutableListOf<File>()
    for (f in files) {
      when {
        f.name.endsWith(".onnx", ignoreCase = true) -> graphFiles += f
        f.name.endsWith(".onnx.gz", ignoreCase = true) -> {
          onProgress("Unpacking $engineId/${f.name}…")
          try {
            val unpacked = gunzipIfNeeded(f, engineId)
            sb.appendLine("  [UNPACK] ${f.name} -> ${unpacked.name} (${unpacked.length()} B)")
            graphFiles += unpacked
          } catch (t: Throwable) {
            VoiceLabBinaryParsers.writeThrowable(sb, "unpack ${f.name}", t, "  ")
          }
        }
      }
    }

    val env = runCatching { OrtEnvironment.getEnvironment() }.getOrElse { t ->
      VoiceLabBinaryParsers.writeThrowable(sb, "OrtEnvironment", t, "  ")
      null
    }

    if (env != null) {
      for (graph in graphFiles) {
        onProgress("Inspecting graph $engineId/${graph.name}…")
        inspectOnnxGraph(sb, env, graph)
      }
    }

    val pyFiles = files.filter { it.name.endsWith(".py", ignoreCase = true) }
    if (pyFiles.isNotEmpty()) {
      sb.appendLine("  [SCRIPTS] .py files (${pyFiles.size}): ${pyFiles.joinToString(", ") { "${it.name} (${it.length()} B)" }}")
    }

    val handledJsonNames = mutableSetOf("voices.json", "tokenizer.json")
    when (engineId) {
      "mesm_tts" -> {
        val tokFile = File(dir, "tokenizer.json")
        if (tokFile.isFile) {
          VoiceLabBinaryParsers.dumpRawFileFull(sb, tokFile)
        }
      }
      "indic_tiny_hi", "indic_tiny_en" -> {
        VoiceLabBinaryParsers.dumpRawFileFull(sb, File(dir, "onnx_manifest.json"))
        handledJsonNames += "onnx_manifest.json"
        VoiceLabBinaryParsers.dumpIndicExtraChecks(sb, dir)
        handledJsonNames += "config.json"
      }
      "mithi_edge" -> {
        VoiceLabBinaryParsers.dumpRawFileFull(sb, File(dir, "mithi.json"))
        handledJsonNames += "mithi.json"
        VoiceLabBinaryParsers.dumpRawFileFull(sb, File(dir, "depth.json"))
        handledJsonNames += "depth.json"
        val mithiCfg = File(dir, "config.json")
        if (mithiCfg.isFile) {
          VoiceLabBinaryParsers.dumpRawFileFull(sb, mithiCfg)
          handledJsonNames += "config.json"
        }
        VoiceLabBinaryParsers.dumpMithiVoicesJson(sb, File(dir, "voices.json"))
        VoiceLabBinaryParsers.dumpMithiDepthBinCheck(sb, File(dir, "depth.bin.gz"), File(dir, "depth.json"))
        VoiceLabBinaryParsers.dumpNumpyNpyGz(sb, File(dir, "old2new.npy.gz"))
        VoiceLabBinaryParsers.dumpSentencePieceProtoGz(sb, File(dir, "spiece.model.gz"))
      }
      "phonon_en" -> {
        VoiceLabBinaryParsers.dumpRawFileFull(sb, File(dir, "config.json"))
        handledJsonNames += "config.json"
        VoiceLabBinaryParsers.dumpRawFileFull(sb, File(dir, "tokenizer_config.json"))
        handledJsonNames += "tokenizer_config.json"
        VoiceLabBinaryParsers.dumpPhononTokenizerJson(sb, File(dir, "tokenizer.json"))
        VoiceLabBinaryParsers.dumpPhononVoicesJsonlAndBins(sb, dir, File(dir, "voices.jsonl"))
      }
      "kokoro" -> {
        dumpKokoroExtras(sb, dir)
      }
    }

    // Dump any extra *config*.json or *manifest*.json files (e.g. indic_encoder_config.json) in full.
    val extraConfigs = files.filter { f ->
      val lower = f.name.lowercase(Locale.ROOT)
      lower.endsWith(".json") &&
        f.name !in handledJsonNames &&
        (lower.contains("config") || lower.contains("manifest"))
    }
    for (extra in extraConfigs) {
      VoiceLabBinaryParsers.dumpRawFileFull(sb, extra)
    }

    val rssEnd = sampleRssMb()
    sb.appendLine(
      String.format(
        Locale.ROOT,
        "  [ENGINE_RSS] before=%.1fMB after=%.1fMB delta=%+.1fMB",
        rssStart,
        rssEnd,
        rssEnd - rssStart,
      ),
    )
    return sb.toString()
  }

  private fun inspectOnnxGraph(sb: StringBuilder, env: OrtEnvironment, graph: File) {
    sb.appendLine("  [GRAPH] ${graph.name} (${graph.length()} B, path=${graph.absolutePath})")
    val rssBefore = sampleRssMb()
    val t0 = System.nanoTime()
    try {
      OrtSession.SessionOptions().use { opts ->
        opts.setIntraOpNumThreads(1)
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        opts.setCPUArenaAllocator(false)
        opts.setMemoryPatternOptimization(false)
        env.createSession(graph.absolutePath, opts).use { session ->
          val openMs = (System.nanoTime() - t0) / 1_000_000L
          val rssAfter = sampleRssMb()
          sb.appendLine(
            String.format(
              Locale.ROOT,
              "    openMs=%d rssBefore=%.1fMB rssAfter=%.1fMB deltaRssMb=%+.1f",
              openMs,
              rssBefore,
              rssAfter,
              rssAfter - rssBefore,
            ),
          )

          try {
            val meta = session.metadata
            sb.appendLine("    metadata:")
            sb.appendLine("      producerName: ${meta.producerName}")
            sb.appendLine("      graphName: ${meta.graphName}")
            sb.appendLine("      domain: ${meta.domain}")
            sb.appendLine("      version: ${meta.version}")
            sb.appendLine("      description: ${meta.description}")
            sb.appendLine("      graphDescription: ${meta.graphDescription}")
            val custom = meta.customMetadata
            sb.appendLine("      customMetadata (${custom.size}):")
            for ((k, v) in custom.toSortedMap()) {
              sb.appendLine("        $k = $v")
            }
          } catch (t: Throwable) {
            VoiceLabBinaryParsers.writeThrowable(sb, "metadata ${graph.name}", t, "    ")
          }

          sb.appendLine("    inputs (${session.inputInfo.size}):")
          for ((name, nodeInfo) in session.inputInfo) {
            sb.appendLine("      - $name : ${formatNodeInfo(nodeInfo)}")
          }
          sb.appendLine("    outputs (${session.outputInfo.size}):")
          for ((name, nodeInfo) in session.outputInfo) {
            sb.appendLine("      - $name : ${formatNodeInfo(nodeInfo)}")
          }
        }
      }
    } catch (t: Throwable) {
      val openMs = (System.nanoTime() - t0) / 1_000_000L
      sb.appendLine("    openMsBeforeError=$openMs")
      VoiceLabBinaryParsers.writeThrowable(sb, "graph ${graph.name}", t, "    ")
    }
  }

  private fun formatNodeInfo(nodeInfo: NodeInfo): String =
    when (val info = nodeInfo.info) {
      is TensorInfo -> {
        val dims = info.shape.contentToString()
        val dimNames = runCatching { info.dimensionNames?.contentToString() }.getOrNull()
        val extra = buildString {
          if (dimNames != null && dimNames != "[]") append(" dimNames=$dimNames")
          if (info.isScalar) append(" scalar=true")
        }
        "Tensor type=${info.type} onnxType=${info.onnxType} shape=$dims$extra"
      }
      is SequenceInfo -> {
        val mapPart = info.mapInfo?.let { " map(size=${it.size}, key=${it.keyType}, val=${it.valueType})" }.orEmpty()
        "Sequence length=${info.length} sequenceOfMaps=${info.sequenceOfMaps} seqType=${info.sequenceType}$mapPart"
      }
      is MapInfo -> "Map size=${info.size} keyType=${info.keyType} valueType=${info.valueType}"
      else -> info.toString()
    }

  private fun dumpKokoroExtras(sb: StringBuilder, dir: File) {
    sb.appendLine("  [KOKORO_BASELINE] (read-only)")
    val voicesBin = File(dir, "voices.bin")
    if (voicesBin.isFile) {
      val bytes = voicesBin.length()
      val perSpeaker = KokoroOrtEngine.BYTES_PER_SPEAKER
      val numSpeakers = if (perSpeaker > 0L) bytes / perSpeaker else 0L
      val exactMultiple = bytes % perSpeaker == 0L
      sb.appendLine("    voices.bin: bytes=$bytes numSpeakers=$numSpeakers exactMultiple=$exactMultiple (bytesPerSpeaker=$perSpeaker)")
    } else {
      sb.appendLine("    voices.bin: NOT PRESENT")
    }
    val tokens = File(dir, "tokens.txt")
    if (tokens.isFile) {
      val lineCount = runCatching {
        var c = 0
        tokens.forEachLine(Charsets.UTF_8) { c++ }
        c
      }.getOrElse { -1 }
      sb.appendLine("    tokens.txt: bytes=${tokens.length()} lineCount=$lineCount")
    }
  }

  private fun resolveEngineDir(engineId: String): Pair<File, String> {
    if (engineId == "kokoro") {
      val labDir = engineDirProvider("kokoro")
      val labHasFiles = labDir.listFiles()?.any { it.isFile && it.length() > 0L } == true
      if (labHasFiles) return labDir to "voice_lab/kokoro"
      val appKokoro = File(appContext.filesDir, "kokoro")
      if (appKokoro.isDirectory && appKokoro.listFiles()?.any { it.isFile && it.length() > 0L } == true) {
        return appKokoro to "app filesDir/kokoro (read-only fallback)"
      }
    }
    return engineDirProvider(engineId) to "voice_lab/$engineId"
  }

  private fun isKokoroAvailable(): Boolean {
    val labDir = engineDirProvider("kokoro")
    if (labDir.listFiles()?.any { it.isFile && it.length() > 0L } == true) return true
    return ModelDownloadWorker.isKokoroInstalled(appContext)
  }

  private fun gunzipIfNeeded(gzFile: File, engineId: String): File {
    val outName = gzFile.name.removeSuffix(".gz")
    val outFile = File(unpackedDirProvider(engineId), outName)
    if (outFile.isFile && outFile.length() > 0L && outFile.lastModified() >= gzFile.lastModified()) {
      return outFile
    }
    val tmp = File(outFile.parentFile, "$outName.tmp")
    GZIPInputStream(BufferedInputStream(FileInputStream(gzFile), 32 * 1024)).use { input ->
      BufferedOutputStream(FileOutputStream(tmp), 32 * 1024).use { output ->
        input.copyTo(output, bufferSize = 32 * 1024)
        output.flush()
      }
    }
    if (outFile.exists()) outFile.delete()
    check(tmp.renameTo(outFile)) { "Could not rename unpacked file $outName" }
    return outFile
  }

  private fun sha256Prefix12(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(32 * 1024)
    BufferedInputStream(FileInputStream(file), 32 * 1024).use { input ->
      while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        md.update(buf, 0, n)
      }
    }
    val digest = md.digest()
    return (0 until 6).joinToString("") { String.format(Locale.ROOT, "%02x", digest[it]) }
  }

  private fun buildReportSummary(
    file: File,
    perEngineFiles: Map<String, File>,
    label: String,
  ): DeepInspectReport {
    var lineCount = 0
    val previewBuilder = StringBuilder()
    var truncatedPreview = false
    file.forEachLine(Charsets.UTF_8) { line ->
      lineCount++
      if (previewBuilder.length < PREVIEW_MAX_CHARS) {
        val remaining = PREVIEW_MAX_CHARS - previewBuilder.length
        if (line.length + 1 <= remaining) {
          previewBuilder.appendLine(line)
        } else {
          previewBuilder.append(line.take(remaining))
          truncatedPreview = true
        }
      } else {
        truncatedPreview = true
      }
    }
    if (truncatedPreview) {
      previewBuilder.append("\n... (on-screen preview capped at $PREVIEW_MAX_CHARS chars; full untruncated file is saved & shared via .txt)")
    }
    return DeepInspectReport(
      file = file,
      perEngineFiles = perEngineFiles,
      bytes = file.length(),
      lines = lineCount,
      preview = previewBuilder.toString(),
      label = label,
    )
  }

  private fun sampleRssMb(): Float =
    runCatching {
      val fields = File("/proc/self/statm").readText().trim().split(Regex("\\s+"))
      val residentPages = fields.getOrNull(1)?.toLongOrNull() ?: return 0f
      val pageSizeBytes = Os.sysconf(OsConstants._SC_PAGESIZE)
      (residentPages * pageSizeBytes) / (1024f * 1024f)
    }.getOrDefault(0f)

  companion object {
    const val COMBINED_REPORT_NAME = "deep_inspect_report.txt"
    private const val PREVIEW_MAX_CHARS = 8_000
  }
}
