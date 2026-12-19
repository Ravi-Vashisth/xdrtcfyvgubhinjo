package com.example.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Downloads the Kokoro-82M Studio AI voice pack into app-internal storage (`filesDir/kokoro/`),
 * follows HTTPS redirects safely, optionally verifies [EXPECTED_KOKORO_SHA256], and extracts ZIP
 * archives via streaming I/O with Zip-Slip and executable extension checks.
 */
class ModelDownloadWorker(
  appContext: Context,
  params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

  override suspend fun doWork(): Result =
    withContext(Dispatchers.IO) {
      downloadAndInstallKokoroPack()
    }

  private suspend fun downloadAndInstallKokoroPack(): Result {
    val tempZip = File(applicationContext.cacheDir, KOKORO_ZIP_TMP_NAME)
    val stagingDir = File(applicationContext.filesDir, KOKORO_TMP_DIR_NAME)
    val targetDir = kokoroDir(applicationContext)

    try {
      if (tempZip.exists()) runCatching { tempZip.delete() }
      if (stagingDir.exists()) runCatching { stagingDir.deleteRecursively() }

      setProgress(
        workDataOf(
          KEY_PACK_ID to KOKORO_PACK_ID,
          KEY_PROGRESS to 0,
          KEY_STAGE to STAGE_DOWNLOADING,
        ),
      )

      downloadFileWithRedirects(
        url = URL(KOKORO_PACK_URL),
        destination = tempZip,
        bufferSize = KOKORO_BUFFER_SIZE,
        maxPercent = 90,
        onProgress = { percent ->
          setProgress(
            workDataOf(
              KEY_PACK_ID to KOKORO_PACK_ID,
              KEY_PROGRESS to percent,
              KEY_STAGE to STAGE_DOWNLOADING,
            ),
          )
        },
      )

      if (isStopped) {
        return Result.failure(
          workDataOf(KEY_PACK_ID to KOKORO_PACK_ID, KEY_ERROR to "Download cancelled"),
        )
      }

      if (!verifyExpectedSha256(tempZip, EXPECTED_KOKORO_SHA256)) {
        return Result.failure(
          workDataOf(KEY_PACK_ID to KOKORO_PACK_ID, KEY_ERROR to "Voice pack integrity check failed"),
        )
      }

      setProgress(
        workDataOf(
          KEY_PACK_ID to KOKORO_PACK_ID,
          KEY_PROGRESS to 90,
          KEY_STAGE to STAGE_EXTRACTING,
        ),
      )

      stagingDir.mkdirs()
      val totalZipBytes = tempZip.length().coerceAtLeast(1L)
      FileInputStream(tempZip).use { fileStream ->
        val countingStream =
          object : FilterInputStream(BufferedInputStream(fileStream, KOKORO_BUFFER_SIZE)) {
            @Volatile var bytesRead: Long = 0L
            override fun read(): Int {
              val b = super.read()
              if (b >= 0) bytesRead++
              return b
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
              val n = super.read(b, off, len)
              if (n > 0) bytesRead += n
              return n
            }
          }
        extractKokoroZipFlattened(countingStream, stagingDir) {
          val ratio = (countingStream.bytesRead.toFloat() / totalZipBytes.toFloat()).coerceIn(0f, 1f)
          val pct = (90 + (ratio * 9f).toInt()).coerceIn(90, 99)
          setProgressAsync(
            workDataOf(
              KEY_PACK_ID to KOKORO_PACK_ID,
              KEY_PROGRESS to pct,
              KEY_STAGE to STAGE_EXTRACTING,
            ),
          )
        }
      }

      normalizeKokoroModelFile(stagingDir)
      if (!areKokoroFilesValid(stagingDir)) {
        error("Voice pack is missing required files (model.onnx, voices.bin, tokens.txt)")
      }

      atomicReplaceDir(stagingDir, targetDir)

      setProgress(
        workDataOf(
          KEY_PACK_ID to KOKORO_PACK_ID,
          KEY_PROGRESS to 100,
          KEY_STAGE to STAGE_READY,
        ),
      )

      return Result.success(
        workDataOf(
          KEY_PACK_ID to KOKORO_PACK_ID,
          KEY_PROGRESS to 100,
          KEY_STAGE to STAGE_READY,
        ),
      )
    } catch (e: kotlinx.coroutines.CancellationException) {
      runCatching { stagingDir.deleteRecursively() }
      throw e
    } catch (t: Throwable) {
      runCatching { stagingDir.deleteRecursively() }
      return if (!isStopped && runAttemptCount < MAX_RETRIES && t is java.io.IOException) {
        Result.retry()
      } else {
        Result.failure(
          workDataOf(
            KEY_PACK_ID to KOKORO_PACK_ID,
            KEY_ERROR to (t.message ?: "Studio AI Voice download failed"),
          ),
        )
      }
    } finally {
      runCatching { tempZip.delete() }
      if (stagingDir.exists()) runCatching { stagingDir.deleteRecursively() }
    }
  }

  private suspend fun downloadFileWithRedirects(
    url: URL,
    destination: File,
    bufferSize: Int,
    maxPercent: Int,
    onProgress: suspend (Int) -> Unit,
  ) {
    var currentUrl = url
    var redirectCount = 0
    var connection: HttpURLConnection? = null

    try {
      while (true) {
        if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
          error("Only HTTPS redirects are permitted")
        }
        val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
          connectTimeout = CONNECT_TIMEOUT_MS
          readTimeout = READ_TIMEOUT_MS
          instanceFollowRedirects = false
          requestMethod = "GET"
          setRequestProperty("Accept-Encoding", "identity")
          setRequestProperty("User-Agent", "FolioVoice/1.0")
        }
        connection = conn

        val code = conn.responseCode
        if (code in setOf(HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, HttpURLConnection.HTTP_SEE_OTHER, 307, 308)) {
          val location = conn.getHeaderField("Location") ?: error("Redirect missing Location header")
          conn.disconnect()
          redirectCount++
          if (redirectCount > MAX_REDIRECTS) error("Too many redirects while downloading voice pack")
          currentUrl = URL(currentUrl, location)
          continue
        }

        if (code !in 200..299) {
          error("HTTP $code while downloading voice pack")
        }

        val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: -1L
        val buffer = ByteArray(bufferSize)
        var downloaded = 0L
        var lastReportedPercent = -1
        var lastReportMs = 0L

        conn.inputStream.use { input ->
          FileOutputStream(destination).use { output ->
            while (true) {
              if (isStopped) error("Download cancelled")
              val read = input.read(buffer)
              if (read <= 0) break

              output.write(buffer, 0, read)
              downloaded += read

              if (totalBytes > 0L) {
                val percent =
                  ((downloaded * maxPercent.toLong()) / totalBytes).toInt().coerceIn(0, maxPercent)
                val now = System.currentTimeMillis()
                if (percent - lastReportedPercent >= 1 || now - lastReportMs >= 200L) {
                  lastReportedPercent = percent
                  lastReportMs = now
                  onProgress(percent)
                }
              }
            }
            output.fd.sync()
          }
        }
        onProgress(maxPercent)
        break
      }
    } finally {
      connection?.disconnect()
    }
  }

  companion object {
    const val KEY_PACK_ID = "pack_id"
    const val KEY_PROGRESS = "progress"
    const val KEY_STAGE = "stage"
    const val KEY_ERROR = "error"

    const val STAGE_DOWNLOADING = "downloading"
    const val STAGE_EXTRACTING = "extracting"
    const val STAGE_READY = "ready"

    const val TAG_VOICE_DOWNLOAD = "voice_pack_download"

    const val KOKORO_PACK_ID = "kokoro"
    const val KOKORO_PACK_URL =
      "https://github.com/Ravi-Vashisth/appengine/releases/download/v1.0.0/appengine.zip"
    /** Optional SHA-256 hex pin for [KOKORO_PACK_URL]; verified automatically when non-blank. */
    const val EXPECTED_KOKORO_SHA256 = ""
    const val KOKORO_WORK_NAME = "voice_download_kokoro"
    const val KOKORO_DIR_NAME = "kokoro"
    private const val KOKORO_TMP_DIR_NAME = "kokoro_tmp"
    private const val KOKORO_ZIP_TMP_NAME = "appengine.zip.tmp"
    private const val KOKORO_BUFFER_SIZE = 32 * 1024
    private const val MAX_REDIRECTS = 5

    private const val VOICES_DIR_NAME = "voices"
    private const val IO_BUFFER_SIZE = 16 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_RETRIES = 2
    private const val MAX_EXTRACTED_BYTES = 1_500_000_000L

    private val PROHIBITED_CODE_EXTENSIONS = setOf("dex", "jar", "apk", "so")

    fun voicesRootDir(context: Context): File = File(context.filesDir, VOICES_DIR_NAME)

    fun kokoroDir(context: Context): File = File(context.filesDir, KOKORO_DIR_NAME)

    fun areKokoroFilesValid(dir: File): Boolean {
      if (!dir.isDirectory) return false
      val model = File(dir, "model.onnx")
      val voices = File(dir, "voices.bin")
      val tokens = File(dir, "tokens.txt")
      return model.isFile && model.length() > 0L &&
        voices.isFile && voices.length() > 0L &&
        tokens.isFile && tokens.length() > 0L
    }

    fun isKokoroInstalled(context: Context): Boolean = areKokoroFilesValid(kokoroDir(context))

    fun enqueueKokoroDownload(context: Context): UUID {
      val request =
        OneTimeWorkRequestBuilder<ModelDownloadWorker>()
          .setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
          )
          .addTag(TAG_VOICE_DOWNLOAD)
          .addTag(KOKORO_WORK_NAME)
          .setInputData(workDataOf(KEY_PACK_ID to KOKORO_PACK_ID))
          .build()

      WorkManager.getInstance(context)
        .enqueueUniqueWork(KOKORO_WORK_NAME, ExistingWorkPolicy.REPLACE, request)

      return request.id
    }

    fun cancelKokoroDownload(context: Context) {
      WorkManager.getInstance(context).cancelUniqueWork(KOKORO_WORK_NAME)
    }

    fun totalVoicesSizeBytes(context: Context): Long {
      val root = voicesRootDir(context)
      if (!root.isDirectory) return 0L
      return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    internal fun computeSha256(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(IO_BUFFER_SIZE)
      FileInputStream(file).use { input ->
        while (true) {
          val read = input.read(buffer)
          if (read <= 0) break
          digest.update(buffer, 0, read)
        }
      }
      return digest.digest().toHexString()
    }

    internal fun verifyExpectedSha256(file: File, expectedSha256: String): Boolean {
      val trimmed = expectedSha256.trim()
      if (trimmed.isEmpty()) return true
      return computeSha256(file).equals(trimmed, ignoreCase = true)
    }

    internal fun extractKokoroZipFlattened(
      input: InputStream,
      targetDir: File,
      onProgress: () -> Unit = {},
    ) {
      val canonicalRoot = targetDir.canonicalPath + File.separator
      var totalExtracted = 0L
      var lastReportMs = 0L
      val buffer = ByteArray(KOKORO_BUFFER_SIZE)

      ZipInputStream(input).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
          val rawName = entry.name.replace('\\', '/').trimStart('/')
          if (rawName.isNotEmpty() && !entry.isDirectory) {
            // Validate original entry against Zip-Slip before flattening
            safeArchiveTarget(targetDir, canonicalRoot, rawName)
            val flattened = flattenTopLevelEntry(rawName)
            if (flattened.isNotEmpty() && !flattened.startsWith("__MACOSX/")) {
              val outFile = safeArchiveTarget(targetDir, canonicalRoot, flattened)
              validateModelAssetExtension(outFile.name)
              outFile.parentFile?.mkdirs()
              FileOutputStream(outFile).use { output ->
                while (true) {
                  val read = zip.read(buffer)
                  if (read <= 0) break
                  totalExtracted += read
                  if (totalExtracted > MAX_EXTRACTED_BYTES) {
                    error("Archive exceeds maximum permitted extracted size")
                  }
                  output.write(buffer, 0, read)
                  val now = System.currentTimeMillis()
                  if (now - lastReportMs >= 200L) {
                    lastReportMs = now
                    onProgress()
                  }
                }
              }
            }
          }
          zip.closeEntry()
          entry = zip.nextEntry
        }
      }
      onProgress()
    }

    internal fun flattenTopLevelEntry(entryName: String): String {
      val normalized = entryName.replace('\\', '/').trimStart('/')
      if (normalized.isEmpty()) return ""
      val slashIdx = normalized.indexOf('/')
      // Keep root files as-is; strip single top-level wrapper folder (e.g., "kokoro-en/model.onnx" -> "model.onnx")
      return if (slashIdx > 0 && slashIdx < normalized.length - 1) {
        normalized.substring(slashIdx + 1)
      } else {
        normalized
      }
    }

    internal fun normalizeKokoroModelFile(dir: File) {
      val model = File(dir, "model.onnx")
      if (model.isFile && model.length() > 0L) return
      val int8 = File(dir, "model.int8.onnx")
      if (int8.isFile && int8.length() > 0L) {
        if (!int8.renameTo(model)) {
          int8.copyTo(model, overwrite = true)
          int8.delete()
        }
      }
    }

    internal fun atomicReplaceDir(stagingDir: File, targetDir: File) {
      val backupDir = File(targetDir.parentFile, "${targetDir.name}_bak_${System.nanoTime()}")
      try {
        if (targetDir.exists()) {
          if (!targetDir.renameTo(backupDir)) {
            targetDir.deleteRecursively()
          }
        }
        if (!stagingDir.renameTo(targetDir)) {
          stagingDir.copyRecursively(targetDir, overwrite = true)
          stagingDir.deleteRecursively()
        }
        if (backupDir.exists()) {
          runCatching { backupDir.deleteRecursively() }
        }
      } catch (t: Throwable) {
        if (!targetDir.exists() && backupDir.exists()) {
          runCatching { backupDir.renameTo(targetDir) }
        }
        throw t
      }
    }

    private fun safeArchiveTarget(targetDir: File, canonicalRoot: String, entryName: String): File {
      val cleanName = entryName.trimStart('/', '\\')
      val candidate = File(targetDir, cleanName)
      val canonicalPath = candidate.canonicalPath
      if (canonicalPath != targetDir.canonicalPath && !canonicalPath.startsWith(canonicalRoot)) {
        throw SecurityException("Blocked archive path traversal: $entryName")
      }
      return candidate
    }

    private fun validateModelAssetExtension(fileName: String) {
      val ext = fileName.substringAfterLast('.', "").lowercase()
      if (ext in PROHIBITED_CODE_EXTENSIONS) {
        throw SecurityException("Blocked executable artifact inside voice archive: $fileName")
      }
    }

    private fun ByteArray.toHexString(): String =
      joinToString(separator = "") { byte -> "%02x".format(byte) }
  }
}
