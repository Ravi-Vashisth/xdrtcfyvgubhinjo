package com.example.data

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import com.example.BuildConfig
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.engine.text.EpubAndWebExtractor
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Downloads the Kokoro-82M Studio AI voice pack into app-internal storage (`filesDir/kokoro/`),
 * supports HTTP Range pause/resume, follows HTTPS redirects safely, optionally verifies
 * [EXPECTED_KOKORO_SHA256], and extracts ZIP archives via streaming I/O with Zip-Slip and
 * executable extension checks.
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
    val tempSizeFile = File(applicationContext.cacheDir, KOKORO_ZIP_SIZE_NAME)
    val stagingDir = File(applicationContext.filesDir, KOKORO_TMP_DIR_NAME)
    val targetDir = kokoroDir(applicationContext)
    var deleteTempZipOnExit = false

    try {
      if (stagingDir.exists()) runCatching { stagingDir.deleteRecursively() }

      val knownTotalBytes = readKnownTotalBytes(tempSizeFile)
      if (tempZip.isFile && knownTotalBytes != null && tempZip.length() > knownTotalBytes) {
        deleteTempArtifacts(tempZip, tempSizeFile)
      }

      setProgress(
        workDataOf(
          KEY_PACK_ID to KOKORO_PACK_ID,
          KEY_PROGRESS to 0,
          KEY_STAGE to STAGE_DOWNLOADING,
        ),
      )

      val alreadyComplete =
        tempZip.isFile && knownTotalBytes != null && tempZip.length() == knownTotalBytes
      if (!alreadyComplete) {
        downloadFileWithRedirects(
          url = URL(KOKORO_PACK_URL),
          destination = tempZip,
          sizeFile = tempSizeFile,
          knownTotalBytes = knownTotalBytes,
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
      }

      if (isStopped) {
        if (userCancelRequested.get()) {
          deleteTempZipOnExit = true
        }
        return Result.failure(
          workDataOf(KEY_PACK_ID to KOKORO_PACK_ID, KEY_ERROR to "Download cancelled"),
        )
      }

      if (!verifyExpectedSha256(tempZip, EXPECTED_KOKORO_SHA256)) {
        deleteTempZipOnExit = true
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

      try {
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
      } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
      } catch (extractError: Throwable) {
        // Corrupted or invalid archive: discard partial/corrupt tempZip so next attempt starts fresh.
        deleteTempZipOnExit = true
        runCatching { stagingDir.deleteRecursively() }
        return Result.failure(
          workDataOf(
            KEY_PACK_ID to KOKORO_PACK_ID,
            KEY_ERROR to (extractError.message ?: "Voice pack archive is invalid"),
          ),
        )
      }

      deleteTempZipOnExit = true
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
      if (userCancelRequested.get()) {
        deleteTempZipOnExit = true
      }
      runCatching { stagingDir.deleteRecursively() }
      throw e
    } catch (t: Throwable) {
      runCatching { stagingDir.deleteRecursively() }
      return if (!isStopped && runAttemptCount < MAX_RETRIES && t is IOException) {
        // Preserve tempZip across transient network retries for HTTP Range resume.
        Result.retry()
      } else {
        if (userCancelRequested.get()) {
          deleteTempZipOnExit = true
        }
        Result.failure(
          workDataOf(
            KEY_PACK_ID to KOKORO_PACK_ID,
            KEY_ERROR to (t.message ?: "Studio AI Voice download failed"),
          ),
        )
      }
    } finally {
      if (deleteTempZipOnExit || userCancelRequested.get()) {
        deleteTempArtifacts(tempZip, tempSizeFile)
      }
      if (stagingDir.exists()) runCatching { stagingDir.deleteRecursively() }
    }
  }

  private suspend fun downloadFileWithRedirects(
    url: URL,
    destination: File,
    sizeFile: File,
    knownTotalBytes: Long?,
    bufferSize: Int,
    maxPercent: Int,
    onProgress: suspend (Int) -> Unit,
  ) {
    var currentUrl = url
    var redirectCount = 0
    var hasRetried416 = false
    var existingBytes =
      if (destination.isFile) {
        val len = destination.length().coerceAtLeast(0L)
        if (knownTotalBytes != null && len >= knownTotalBytes) 0L else len
      } else {
        0L
      }
    var connection: HttpURLConnection? = null

    try {
      while (true) {
        validatePublicHttpsUrl(currentUrl)
        val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
          connectTimeout = CONNECT_TIMEOUT_MS
          readTimeout = READ_TIMEOUT_MS
          instanceFollowRedirects = false
          requestMethod = "GET"
          setRequestProperty("Accept-Encoding", "identity")
          setRequestProperty("User-Agent", "FolioVoice/1.0")
          if (existingBytes > 0L) {
            setRequestProperty("Range", "bytes=$existingBytes-")
          }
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

        val action =
          resolveDownloadResponseAction(
            statusCode = code,
            existingBytes = existingBytes,
            contentLength = conn.contentLengthLong,
            contentRangeHeader = conn.getHeaderField("Content-Range"),
            hasRetried416 = hasRetried416,
          )

        when (action) {
          DownloadResponseAction.RetryFromZero -> {
            conn.disconnect()
            deleteTempArtifacts(destination, sizeFile)
            existingBytes = 0L
            redirectCount = 0
            currentUrl = url
            hasRetried416 = true
            continue
          }

          is DownloadResponseAction.Fail -> {
            if (action.isTransient) {
              throw IOException(action.message)
            } else {
              error(action.message)
            }
          }

          is DownloadResponseAction.WriteStream -> {
            val totalBytes = action.totalBytes ?: -1L
            if (totalBytes > 0L) {
              writeKnownTotalBytes(sizeFile, totalBytes)
            }
            val buffer = ByteArray(bufferSize)
            var downloaded = action.startOffset
            var lastReportedPercent = -1
            var lastReportMs = 0L

            if (downloaded > 0L && totalBytes > 0L) {
              val initialPct =
                ((downloaded * maxPercent.toLong()) / totalBytes).toInt().coerceIn(0, maxPercent)
              lastReportedPercent = initialPct
              lastReportMs = System.currentTimeMillis()
              onProgress(initialPct)
            }

            conn.inputStream.use { input ->
              FileOutputStream(destination, action.append).use { output ->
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
        }
      }
    } finally {
      connection?.disconnect()
    }
  }

  private fun readKnownTotalBytes(sizeFile: File): Long? =
    runCatching {
        if (sizeFile.isFile) sizeFile.readText().trim().toLongOrNull()?.takeIf { it > 0L } else null
      }
      .getOrNull()

  private fun writeKnownTotalBytes(sizeFile: File, totalBytes: Long) {
    runCatching { sizeFile.writeText(totalBytes.toString()) }
  }

  private fun deleteTempArtifacts(tempZip: File, sizeFile: File) {
    if (tempZip.exists()) runCatching { tempZip.delete() }
    if (sizeFile.exists()) runCatching { sizeFile.delete() }
  }

  internal data class ContentRangeInfo(
    val start: Long,
    val end: Long,
    val total: Long?,
  )

  internal sealed interface DownloadResponseAction {
    data class WriteStream(
      val append: Boolean,
      val startOffset: Long,
      val totalBytes: Long?,
    ) : DownloadResponseAction

    data object RetryFromZero : DownloadResponseAction

    data class Fail(
      val message: String,
      val isTransient: Boolean,
    ) : DownloadResponseAction
  }

  companion object {
    const val KEY_PACK_ID = "pack_id"
    const val KEY_PROGRESS = "progress"
    const val KEY_STAGE = "stage"
    const val KEY_ERROR = "error"

    const val STAGE_DOWNLOADING = "downloading"
    const val STAGE_EXTRACTING = "extracting"
    const val STAGE_READY = "ready"

    private const val TAG = "ModelDownloadWorker"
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
    private const val KOKORO_ZIP_SIZE_NAME = "appengine.zip.tmp.size"
    private const val KOKORO_BUFFER_SIZE = 32 * 1024
    private const val MAX_REDIRECTS = 5

    private const val VOICES_DIR_NAME = "voices"
    private const val IO_BUFFER_SIZE = 16 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_RETRIES = 2
    private const val MAX_EXTRACTED_BYTES = 1_500_000_000L

    private val PROHIBITED_CODE_EXTENSIONS = setOf("dex", "jar", "apk", "so")
    private val CONTENT_RANGE_REGEX = Regex("""(?i)^bytes\s+(\d+)-(\d+)/(\d+|\*)$""")
    private val userCancelRequested = AtomicBoolean(false)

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
      userCancelRequested.set(false)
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
      userCancelRequested.set(true)
      WorkManager.getInstance(context).cancelUniqueWork(KOKORO_WORK_NAME)
      runCatching { File(context.cacheDir, KOKORO_ZIP_TMP_NAME).delete() }
      runCatching { File(context.cacheDir, KOKORO_ZIP_SIZE_NAME).delete() }
    }

    fun totalVoicesSizeBytes(context: Context): Long {
      val root = voicesRootDir(context)
      if (!root.isDirectory) return 0L
      return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    internal fun parseContentRange(header: String?): ContentRangeInfo? {
      val match = CONTENT_RANGE_REGEX.matchEntire(header?.trim().orEmpty()) ?: return null
      val start = match.groupValues[1].toLongOrNull() ?: return null
      val end = match.groupValues[2].toLongOrNull() ?: return null
      if (end < start) return null
      val total = match.groupValues[3].takeIf { it != "*" }?.toLongOrNull()
      return ContentRangeInfo(start = start, end = end, total = total)
    }

    internal fun resolveDownloadResponseAction(
      statusCode: Int,
      existingBytes: Long,
      contentLength: Long,
      contentRangeHeader: String?,
      hasRetried416: Boolean,
    ): DownloadResponseAction {
      val cleanContentLength = contentLength.takeIf { it > 0L }
      return when (statusCode) {
        HttpURLConnection.HTTP_PARTIAL -> {
          val range = parseContentRange(contentRangeHeader)
          when {
            existingBytes <= 0L -> {
              DownloadResponseAction.WriteStream(
                append = false,
                startOffset = 0L,
                totalBytes = range?.total ?: cleanContentLength,
              )
            }
            range != null && range.start == 0L && existingBytes > 0L -> {
              DownloadResponseAction.WriteStream(
                append = false,
                startOffset = 0L,
                totalBytes = range.total ?: cleanContentLength,
              )
            }
            range != null && range.start != existingBytes -> {
              if (!hasRetried416) {
                DownloadResponseAction.RetryFromZero
              } else {
                DownloadResponseAction.Fail(
                  message = "Mismatched partial content range while downloading voice pack",
                  isTransient = false,
                )
              }
            }
            else -> {
              DownloadResponseAction.WriteStream(
                append = true,
                startOffset = existingBytes,
                totalBytes = range?.total ?: cleanContentLength?.let { existingBytes + it },
              )
            }
          }
        }
        in 200..299 -> {
          DownloadResponseAction.WriteStream(
            append = false,
            startOffset = 0L,
            totalBytes = cleanContentLength,
          )
        }
        416 -> {
          if (!hasRetried416) {
            DownloadResponseAction.RetryFromZero
          } else {
            DownloadResponseAction.Fail(
              message = "HTTP 416 while downloading voice pack",
              isTransient = false,
            )
          }
        }
        in 500..599 -> {
          DownloadResponseAction.Fail(
            message = "HTTP $statusCode while downloading voice pack",
            isTransient = true,
          )
        }
        else -> {
          DownloadResponseAction.Fail(
            message = "HTTP $statusCode while downloading voice pack",
            isTransient = false,
          )
        }
      }
    }

    internal fun validatePublicHttpsUrl(
      url: URL,
      hostResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
    ) {
      if (!url.protocol.equals("https", ignoreCase = true)) {
        error("Only HTTPS URLs are permitted")
      }
      val host = url.host
      if (EpubAndWebExtractor.isBlockedHostLiteral(host)) {
        throw SecurityException("Blocked private or local download host: $host")
      }
      val addresses = hostResolver(host)
      if (addresses.isEmpty() || addresses.any { EpubAndWebExtractor.isBlockedIpAddress(it) }) {
        throw SecurityException("Blocked private or non-routable download IP for host: $host")
      }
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

    internal fun verifyExpectedSha256(
      file: File,
      expectedSha256: String,
      isDebugBuild: Boolean = BuildConfig.DEBUG,
    ): Boolean {
      val trimmed = expectedSha256.trim()
      if (trimmed.isEmpty()) {
        if (!isDebugBuild) {
          runCatching {
            Log.e(TAG, "SHA-256 integrity pin is blank in release build; rejecting archive")
          }
          return false
        }
        runCatching {
          Log.w(TAG, "EXPECTED_KOKORO_SHA256 is blank; skipping SHA-256 verification in debug build only")
        }
        return true
      }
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
      val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
      if (ext in PROHIBITED_CODE_EXTENSIONS) {
        throw SecurityException("Blocked executable artifact inside voice archive: $fileName")
      }
    }

    private fun ByteArray.toHexString(): String =
      joinToString(separator = "") { byte -> "%02x".format(Locale.ROOT, byte) }
  }
}
