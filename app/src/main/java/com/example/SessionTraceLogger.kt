package com.example

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.example.data.ModelDownloadWorker
import com.example.data.VoicePackState
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Opt-in, 100% local-only diagnostic "Flight Recorder" writing concise timestamped lines to
 * `filesDir/test_session_log.txt` on a dedicated single-thread background daemon.
 *
 * OFF by default. Every tag helper performs a single volatile boolean check when disabled so normal
 * playback and UI paths incur zero allocations and zero disk I/O. Never logs API keys, purchase
 * tokens, passwords, or raw file bytes.
 */
object SessionTraceLogger {

  const val LOG_FILE_NAME = "test_session_log.txt"
  const val EXPORT_DIR_NAME = "trace_exports"
  const val EXPORT_FILE_NAME = "folio_test_session_log.txt"
  const val MAX_LOG_BYTES = 2 * 1024 * 1024
  const val MAX_OCR_PREVIEW_CHARS = 500
  const val MAX_TTS_TEXT_CHARS = 280
  private const val MAX_ERROR_MESSAGE_CHARS = 240
  private const val MAX_CRASH_APPENDIX_CHARS = 4_000
  private const val MAX_FALLBACK_TEXT_SHARE_BYTES = 120 * 1024

  private val timeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)

  private val writerExecutor =
    Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "folio-trace-log").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY + 1
      }
    }

  private val fileLock = Any()

  @Volatile var isEnabled: Boolean = false
    private set

  @Volatile private var appContext: Context? = null
  @Volatile private var testLogFileOverride: File? = null
  @Volatile private var activeVoicePackLabel: String = "unknown"
  @Volatile private var lastPlayStateValue: String? = null
  @Volatile private var lastIsPlayingValue: String? = null

  fun init(context: Context) {
    appContext = context.applicationContext
  }

  fun setActiveVoicePackInfo(state: VoicePackState, speakerCount: Int?) {
    val prevLabel = activeVoicePackLabel
    val newLabel =
      when (state) {
        is VoicePackState.Ready ->
          "ready(speakers=${speakerCount ?: 0})"
        is VoicePackState.Downloading ->
          "downloading(${state.percent}%)"
        is VoicePackState.Extracting ->
          "extracting"
        is VoicePackState.Error ->
          "error"
        VoicePackState.NotInstalled ->
          "not_installed"
      }
    activeVoicePackLabel = newLabel
    if (isEnabled && state is VoicePackState.Ready && prevLabel != newLabel) {
      enqueueLine("TTS", "voice_pack_ready", "speakers" to (speakerCount ?: 0))
    }
  }

  fun ttsEvent(event: String, vararg fields: Pair<String, Any?>) {
    if (!isEnabled) return
    enqueueLine("TTS", event, *fields)
  }

  fun setEnabled(
    enabled: Boolean,
    context: Context? = null,
    voicePackSummary: String? = null,
    isDebugBuild: Boolean = BuildConfig.DEBUG,
  ) {
    if (enabled && !isDebugBuild) {
      isEnabled = false
      return
    }
    if (context != null) {
      appContext = context.applicationContext
    }
    if (!voicePackSummary.isNullOrBlank()) {
      activeVoicePackLabel = voicePackSummary
    }
    val wasEnabled = isEnabled
    if (enabled == wasEnabled) return

    if (enabled) {
      isEnabled = true
      lastPlayStateValue = null
      lastIsPlayingValue = null
      val ctx = appContext
      enqueueTask {
        val resolvedLabel = resolveVoicePackLabelForHeader(ctx, activeVoicePackLabel)
        val header = buildSessionHeader(ctx, resolvedLabel)
        val targetFile = getLogFile(ctx) ?: return@enqueueTask
        synchronized(fileLock) {
          writeBytesLocked(targetFile, header)
        }
      }
    } else {
      val line = formatLogLine(System.currentTimeMillis(), "UI", "trace_session_stopped")
      enqueueWrite(line + "\n")
      isEnabled = false
    }
  }

  private fun resolveVoicePackLabelForHeader(context: Context?, currentLabel: String): String {
    if (context == null) return currentLabel
    if (currentLabel != "unknown" && currentLabel != "not_installed") return currentLabel
    return if (runCatching { ModelDownloadWorker.isKokoroInstalled(context) }.getOrDefault(false)) {
      "ready(disk_verified)".also { activeVoicePackLabel = it }
    } else {
      currentLabel
    }
  }

  fun getLogFile(context: Context? = appContext): File? {
    testLogFileOverride?.let { return it }
    val ctx = context?.applicationContext ?: return null
    return File(ctx.filesDir, LOG_FILE_NAME)
  }

  fun getLogSizeBytes(context: Context? = appContext): Long {
    val file = getLogFile(context) ?: return 0L
    return synchronized(fileLock) {
      runCatching { if (file.isFile) file.length() else 0L }.getOrDefault(0L)
    }
  }

  fun clear(context: Context? = appContext) {
    val file = getLogFile(context) ?: return
    enqueueTask {
      synchronized(fileLock) {
        runCatching {
          if (file.exists()) {
            file.delete()
          }
        }
      }
      if (isEnabled) {
        val resolvedLabel = resolveVoicePackLabelForHeader(context ?: appContext, activeVoicePackLabel)
        writeBytesLocked(file, buildSessionHeader(context ?: appContext, resolvedLabel))
      }
    }
  }

  fun ui(event: String, vararg fields: Pair<String, Any?>) {
    if (!isEnabled) return
    enqueueLine("UI", event, *fields)
  }

  fun importEvent(event: String, vararg fields: Pair<String, Any?>) {
    if (!isEnabled) return
    enqueueLine("IMPORT", event, *fields)
  }

  fun ocr(
    source: String,
    inputWidth: Int,
    inputHeight: Int,
    scaledWidth: Int,
    scaledHeight: Int,
    rotationDegrees: Int,
    recognizer: String,
    blockCount: Int,
    lineCount: Int,
    columnMode: String,
    elapsedMs: Long,
    textPreview: String,
    blockBoxes: String? = null,
    extra: String? = null,
  ) {
    if (!isEnabled) return
    val fields = buildList {
      add("source" to source)
      add("in" to String.format(Locale.ROOT, "%dx%d", inputWidth, inputHeight))
      add("scaled" to String.format(Locale.ROOT, "%dx%d", scaledWidth, scaledHeight))
      add("rot" to rotationDegrees)
      add("recognizer" to recognizer)
      add("blocks" to blockCount)
      add("lines" to lineCount)
      add("cols" to columnMode)
      add("elapsedMs" to elapsedMs)
      if (!blockBoxes.isNullOrBlank()) {
        add("boxes" to blockBoxes)
      }
      if (!extra.isNullOrBlank()) {
        add("extra" to extra)
      }
      add("preview" to preview(textPreview, MAX_OCR_PREVIEW_CHARS))
    }
    enqueueLine("OCR", "ocr_result", *fields.toTypedArray())
  }

  fun tts(
    chunkIndex: Int,
    voiceId: String?,
    style: String?,
    speed: Float?,
    lang: String,
    rawText: String,
    normalizedText: String,
    droppedChars: String,
    tokenCount: Int,
    threads: Int?,
    synthMs: Long,
    audioMs: Long,
    rtf: Float?,
    cacheStatus: String,
    event: String = "synth",
    peak: Float? = null,
    clipped: Int? = null,
  ) {
    if (!isEnabled) return
    enqueueLine(
      "TTS",
      event,
      "chunk" to chunkIndex,
      "voice" to (voiceId ?: "default"),
      "style" to (style ?: "AUTO"),
      "speed" to (speed?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "-"),
      "lang" to lang,
      "tokens" to tokenCount,
      "threads" to (threads ?: -1),
      "synthMs" to synthMs,
      "audioMs" to audioMs,
      "rtf" to (rtf?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "-"),
      "peak" to peak?.let { String.format(Locale.ROOT, "%.2f", it) },
      "clipped" to clipped,
      "cache" to cacheStatus,
      "dropped" to droppedChars.ifEmpty { "none" },
      "raw" to preview(rawText, MAX_TTS_TEXT_CHARS),
      "norm" to preview(normalizedText, MAX_TTS_TEXT_CHARS),
    )
  }

  fun play(event: String, vararg fields: Pair<String, Any?>) {
    if (!isEnabled) return
    if (event == "state") {
      val stateVal = fields.firstOrNull { it.first == "state" }?.second?.toString()
      if (stateVal != null && stateVal == lastPlayStateValue) return
      lastPlayStateValue = stateVal
    } else if (event == "is_playing") {
      val playingVal = fields.firstOrNull { it.first == "playing" }?.second?.toString()
      if (playingVal != null && playingVal == lastIsPlayingValue) return
      lastIsPlayingValue = playingVal
    }
    enqueueLine("PLAY", event, *fields)
  }

  fun error(
    area: String,
    throwable: Throwable,
    detail: String? = null,
    unexpectedCrash: Boolean = false,
  ) {
    if (!isEnabled) return
    val topFrames =
      if (unexpectedCrash) {
        throwable.stackTrace.take(3).joinToString(" | ") { frame ->
          "${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}"
        }
      } else {
        null
      }
    enqueueLine(
      "ERR",
      area,
      "class" to (throwable::class.java.simpleName.ifEmpty { throwable::class.java.name }),
      "msg" to preview(throwable.message.orEmpty(), MAX_ERROR_MESSAGE_CHARS),
      "detail" to detail?.let { preview(it, MAX_ERROR_MESSAGE_CHARS) },
      "frames" to topFrames,
    )
  }

  fun errorMessage(
    area: String,
    className: String,
    message: String?,
    detail: String? = null,
  ) {
    if (!isEnabled) return
    enqueueLine(
      "ERR",
      area,
      "class" to className,
      "msg" to preview(message.orEmpty(), MAX_ERROR_MESSAGE_CHARS),
      "detail" to detail?.let { preview(it, MAX_ERROR_MESSAGE_CHARS) },
    )
  }

  /**
   * Builds a shareable export copy inside `cacheDir/trace_exports/folio_test_session_log.txt`,
   * optionally appending a capped summary reference to `last_crash.txt` if present.
   */
  fun buildExportFile(context: Context): File? {
    val appCtx = context.applicationContext
    val sourceFile = getLogFile(appCtx) ?: return null
    val exportDir = File(appCtx.cacheDir, EXPORT_DIR_NAME)
    if (!exportDir.exists()) exportDir.mkdirs()
    val exportFile = File(exportDir, EXPORT_FILE_NAME)

    val crashSummary =
      LocalCrashLogger.readSummary(appCtx)?.take(MAX_CRASH_APPENDIX_CHARS)

    return synchronized(fileLock) {
      runCatching {
        FileOutputStream(exportFile, false).use { out ->
          if (sourceFile.isFile && sourceFile.length() > 0L) {
            sourceFile.inputStream().use { input -> input.copyTo(out) }
          } else {
            val emptyNotice =
              "=== Folio Voice Test Session Log ===\n(No entries recorded yet.)\n"
            out.write(emptyNotice.toByteArray(Charsets.UTF_8))
          }
          if (!crashSummary.isNullOrBlank()) {
            val appendix =
              "\n=== last_crash.txt (reference) ===\n$crashSummary\n"
            out.write(appendix.toByteArray(Charsets.UTF_8))
          }
        }
        exportFile.takeIf { it.isFile && it.length() > 0L }
      }.getOrNull()
    }
  }

  /** Shares the exported `.txt` log via `FileProvider` + `ACTION_SEND` (`text/plain`). */
  fun shareLog(context: Context): Boolean {
    flush()
    val exportFile = buildExportFile(context) ?: return false
    val authority = "${context.packageName}.fileprovider"
    val contentUri =
      runCatching { FileProvider.getUriForFile(context, authority, exportFile) }.getOrNull()

    val sendIntent =
      if (contentUri != null) {
        Intent(Intent.ACTION_SEND).apply {
          type = "text/plain"
          putExtra(Intent.EXTRA_STREAM, contentUri)
          putExtra(Intent.EXTRA_SUBJECT, "Folio Voice Test Session Log")
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
      } else {
        val text =
          runCatching {
            val bytes = exportFile.readBytes()
            if (bytes.size <= MAX_FALLBACK_TEXT_SHARE_BYTES) {
              String(bytes, Charsets.UTF_8)
            } else {
              String(
                bytes,
                bytes.size - MAX_FALLBACK_TEXT_SHARE_BYTES,
                MAX_FALLBACK_TEXT_SHARE_BYTES,
                Charsets.UTF_8,
              )
            }
          }.getOrNull() ?: return false
        Intent(Intent.ACTION_SEND).apply {
          type = "text/plain"
          putExtra(Intent.EXTRA_SUBJECT, "Folio Voice Test Session Log")
          putExtra(Intent.EXTRA_TEXT, text)
        }
      }

    val chooser =
      Intent.createChooser(sendIntent, "Export Test Log").apply {
        if (context !is Activity) {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      }
    return runCatching {
      context.startActivity(chooser)
      true
    }.getOrDefault(false)
  }

  fun formatSize(bytes: Long): String =
    when {
      bytes <= 0L -> "0 B"
      bytes < 1024L -> String.format(Locale.ROOT, "%d B", bytes)
      bytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
      else -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

  /** Blocks until previously queued log writes finish. Used for export and unit tests. */
  fun flush(timeoutMs: Long = 2_000L) {
    runCatching {
      writerExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
    }
  }

  internal fun setTestLogFile(file: File?) {
    flush()
    synchronized(fileLock) {
      testLogFileOverride = file
    }
  }

  internal fun resetForTests() {
    flush()
    isEnabled = false
    activeVoicePackLabel = "unknown"
    lastPlayStateValue = null
    lastIsPlayingValue = null
    synchronized(fileLock) {
      testLogFileOverride = null
    }
  }

  internal fun formatLogLine(
    timeMillis: Long,
    tag: String,
    event: String,
    vararg fields: Pair<String, Any?>,
    zoneId: ZoneId = ZoneId.systemDefault(),
  ): String {
    val ts = timeFormatter.format(Instant.ofEpochMilli(timeMillis).atZone(zoneId))
    return buildString {
      append(ts)
      append(" [")
      append(tag)
      append("] ")
      append(event)
      for ((key, value) in fields) {
        if (value == null) continue
        val rendered = formatFieldValue(value.toString())
        if (rendered.isEmpty()) continue
        append(' ')
        append(key)
        append('=')
        append(rendered)
      }
    }
  }

  internal fun buildSessionHeader(
    context: Context?,
    voicePackSummary: String,
    nowIso: String = Instant.now().toString(),
  ): String {
    val totalRamMb: String
    val lowRam: String
    if (context != null) {
      val memInfo = ActivityManager.MemoryInfo()
      val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
      if (am != null) {
        am.getMemoryInfo(memInfo)
        totalRamMb = String.format(Locale.ROOT, "%d", memInfo.totalMem / (1024L * 1024L))
        lowRam = am.isLowRamDevice.toString()
      } else {
        totalRamMb = "unknown"
        lowRam = "unknown"
      }
    } else {
      totalRamMb = "unknown"
      lowRam = "unknown"
    }

    val versionName = runCatching { BuildConfig.VERSION_NAME }.getOrDefault("unknown")
    val versionCode = runCatching { BuildConfig.VERSION_CODE }.getOrDefault(-1)
    val abis = runCatching { Build.SUPPORTED_ABIS?.joinToString(",").orEmpty() }.getOrDefault("")
    val cores = Runtime.getRuntime().availableProcessors()
    val manufacturer = Build.MANUFACTURER.orEmpty()
    val model = Build.MODEL.orEmpty()
    val release = Build.VERSION.RELEASE.orEmpty()
    val locale = Locale.getDefault().toLanguageTag()

    return buildString {
      appendLine("=== Folio Voice Test Session Log ===")
      appendLine("timestamp=$nowIso")
      appendLine(String.format(Locale.ROOT, "app=%s (%d)", versionName, versionCode))
      appendLine(String.format(Locale.ROOT, "android=API %d (%s)", Build.VERSION.SDK_INT, release))
      appendLine("device=$manufacturer $model".trim())
      appendLine("abis=${abis.ifEmpty { "unknown" }}")
      appendLine(String.format(Locale.ROOT, "cores=%d ramMb=%s isLowRam=%s", cores, totalRamMb, lowRam))
      appendLine("voicePack=$voicePackSummary")
      appendLine("locale=$locale")
      appendLine("===")
    }
  }

  internal fun preview(raw: String, maxChars: Int): String {
    if (raw.isEmpty()) return ""
    val normalized =
      raw
        .replace('\r', ' ')
        .replace('\n', ' ')
        .replace('\t', ' ')
        .replace(Regex("\\s+"), " ")
        .trim()
    return if (normalized.length <= maxChars) {
      normalized
    } else {
      normalized.take((maxChars - 1).coerceAtLeast(1)) + "…"
    }
  }

  private fun formatFieldValue(raw: String): String {
    val singleLine =
      raw
        .replace('\r', ' ')
        .replace('\n', ' ')
        .replace('\t', ' ')
        .trim()
    if (singleLine.isEmpty()) return ""
    val needsQuotes = singleLine.any { it == ' ' || it == '"' }
    return if (needsQuotes) {
      "\"${singleLine.replace('"', '\'')}\""
    } else {
      singleLine
    }
  }

  private fun enqueueLine(tag: String, event: String, vararg fields: Pair<String, Any?>) {
    val now = System.currentTimeMillis()
    val line = formatLogLine(now, tag, event, *fields) + "\n"
    enqueueWrite(line)
  }

  private fun enqueueWrite(content: String) {
    val targetFile = getLogFile() ?: return
    enqueueTask {
      synchronized(fileLock) {
        writeBytesLocked(targetFile, content)
      }
    }
  }

  private fun enqueueTask(task: () -> Unit) {
    runCatching {
      writerExecutor.execute {
        runCatching { task() }
      }
    }
  }

  internal fun writeBytesLocked(file: File, text: String, maxBytes: Int = MAX_LOG_BYTES) {
    val parent = file.parentFile
    if (parent != null && !parent.exists()) parent.mkdirs()

    val incoming = text.toByteArray(Charsets.UTF_8)
    val existingSize = if (file.isFile) file.length() else 0L

    if (existingSize + incoming.size <= maxBytes.toLong()) {
      FileOutputStream(file, true).use { out -> out.write(incoming) }
      return
    }

    // Rotate by keeping the newest half (bounded safely below maxBytes) on a newline boundary.
    val existing = if (file.isFile) runCatching { file.readBytes() }.getOrDefault(ByteArray(0)) else ByteArray(0)
    val targetKeep = ((maxBytes - incoming.size) / 2).coerceAtLeast(0)
    var cutIndex = (existing.size - targetKeep).coerceAtLeast(0)
    if (cutIndex > 0 && cutIndex < existing.size) {
      val nextNewline = indexOfByte(existing, '\n'.code.toByte(), cutIndex)
      cutIndex = if (nextNewline in cutIndex until existing.size) nextNewline + 1 else existing.size
    }

    val marker =
      (formatLogLine(
        System.currentTimeMillis(),
        "LOG_ROTATED",
        "trimmed",
        "trimmedBytes" to cutIndex,
        "maxBytes" to maxBytes,
      ) + "\n").toByteArray(Charsets.UTF_8)

    val keepLength = (existing.size - cutIndex).coerceAtLeast(0)
    val availableForIncoming = (maxBytes - marker.size).coerceAtLeast(0)
    val safeIncoming =
      if (incoming.size <= availableForIncoming) {
        incoming
      } else {
        truncateUtf8Bytes(incoming, availableForIncoming)
      }
    val maxKeepAllowed = (maxBytes - marker.size - safeIncoming.size).coerceAtLeast(0)
    val finalStart =
      if (keepLength > maxKeepAllowed) {
        var adjusted = existing.size - maxKeepAllowed
        val nl = indexOfByte(existing, '\n'.code.toByte(), adjusted.coerceAtLeast(0))
        if (nl in adjusted until existing.size) adjusted = nl + 1 else adjusted = existing.size
        adjusted
      } else {
        cutIndex
      }

    FileOutputStream(file, false).use { out ->
      out.write(marker)
      if (finalStart < existing.size) {
        out.write(existing, finalStart, existing.size - finalStart)
      }
      out.write(safeIncoming)
    }
  }

  private fun indexOfByte(bytes: ByteArray, target: Byte, startIndex: Int): Int {
    for (i in startIndex until bytes.size) {
      if (bytes[i] == target) return i
    }
    return -1
  }

  private fun truncateUtf8Bytes(bytes: ByteArray, maxBytes: Int): ByteArray {
    if (bytes.size <= maxBytes) return bytes
    var end = maxBytes.coerceAtLeast(0)
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    return bytes.copyOf(end)
  }
}
