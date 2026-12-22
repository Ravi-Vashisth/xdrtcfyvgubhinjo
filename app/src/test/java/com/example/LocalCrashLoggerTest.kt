package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalCrashLoggerTest {

  @Test
  fun `truncateUtf8ToMaxBytes caps output strictly at 50 KB`() {
    val hugeAscii = "stack-frame-line\n".repeat(10_000)
    val truncatedAscii = LocalCrashLogger.truncateUtf8ToMaxBytes(hugeAscii)
    assertTrue(truncatedAscii.size <= LocalCrashLogger.MAX_CRASH_LOG_BYTES)
    assertEquals(LocalCrashLogger.MAX_CRASH_LOG_BYTES, truncatedAscii.size)

    val hugeUtf8 = "अभिषेक-crash-trace-\n".repeat(6_000)
    val truncatedUtf8 = LocalCrashLogger.truncateUtf8ToMaxBytes(hugeUtf8)
    assertTrue(truncatedUtf8.size <= LocalCrashLogger.MAX_CRASH_LOG_BYTES)
  }

  @Test
  fun `writeCrashReport persists capped summary and readSummary returns null when absent`() {
    val context: Context = ApplicationProvider.getApplicationContext()
    val crashFile = File(context.filesDir, LocalCrashLogger.CRASH_LOG_FILE_NAME)
    crashFile.delete()
    assertNull(LocalCrashLogger.readSummary(context))

    val massiveCause = IllegalStateException("X".repeat(80_000))
    LocalCrashLogger.writeCrashReport(context, Thread.currentThread(), massiveCause)

    assertTrue(crashFile.isFile)
    assertTrue(crashFile.length() <= LocalCrashLogger.MAX_CRASH_LOG_BYTES.toLong())
    val summary = LocalCrashLogger.readSummary(context)
    assertNotNull(summary)
    assertTrue(summary!!.contains("androidSdk="))
    assertTrue(summary.contains("IllegalStateException"))
  }
}
