package com.example

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

object LocalCrashLogger {
  const val CRASH_LOG_FILE_NAME = "last_crash.txt"
  const val MAX_CRASH_LOG_BYTES = 50 * 1024

  private val installed = AtomicBoolean(false)

  fun install(context: Context) {
    if (!installed.compareAndSet(false, true)) return
    val appContext = context.applicationContext
    val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      try {
        writeCrashReport(appContext, thread, throwable)
      } catch (_: Throwable) {
        // Never block standard Android crash reporting.
      } finally {
        previousHandler?.uncaughtException(thread, throwable)
      }
    }
  }

  fun readSummary(context: Context): String? =
    runCatching {
        val file = File(context.applicationContext.filesDir, CRASH_LOG_FILE_NAME)
        if (!file.isFile) return null
        file.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
      }
      .getOrNull()

  internal fun writeCrashReport(context: Context, thread: Thread, throwable: Throwable) {
    val stack = StringWriter().also { sw -> PrintWriter(sw).use { throwable.printStackTrace(it) } }.toString()
    val report =
      buildString {
        appendLine("timestamp=${Instant.now()}")
        appendLine("version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("androidSdk=${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE ?: "unknown"})")
        appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("abi=${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
        appendLine("thread=${thread.name}")
        append(stack)
      }
    File(context.applicationContext.filesDir, CRASH_LOG_FILE_NAME)
      .writeBytes(truncateUtf8ToMaxBytes(report, MAX_CRASH_LOG_BYTES))
  }

  internal fun truncateUtf8ToMaxBytes(text: String, maxBytes: Int = MAX_CRASH_LOG_BYTES): ByteArray {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return bytes
    val suffix = "\n...[truncated]".toByteArray(Charsets.UTF_8)
    var end = (maxBytes - suffix.size).coerceAtLeast(0)
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    return bytes.copyOf(end) + suffix.copyOf((maxBytes - end).coerceAtMost(suffix.size))
  }
}
