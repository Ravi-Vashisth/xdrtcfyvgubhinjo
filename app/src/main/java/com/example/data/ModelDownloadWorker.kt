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
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/**
 * Downloads modular Kokoro / Kitten voice packs into app-internal storage (filesDir/voices/),
 * verifies SHA-256 digests, and safely extracts .tar.bz2 or .zip archives via streaming I/O.
 */
class ModelDownloadWorker(
  appContext: Context,
  params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

  override suspend fun doWork(): Result =
    withContext(Dispatchers.IO) {
      val rawPackId = inputData.getString(KEY_PACK_ID)?.trim().orEmpty()
      val downloadUrl = inputData.getString(KEY_DOWNLOAD_URL)?.trim().orEmpty()
      val expectedSha256 = inputData.getString(KEY_EXPECTED_SHA256)?.trim().orEmpty()
      val archiveType = inputData.getString(KEY_ARCHIVE_TYPE)?.trim().orEmpty()

      val safePackId = sanitizePackId(rawPackId)
      if (safePackId == null || downloadUrl.isEmpty() || expectedSha256.length != 64) {
        return@withContext Result.failure(
          workDataOf(KEY_ERROR to "Invalid download parameters for voice pack"),
        )
      }

      val parsedUrl = runCatching { URL(downloadUrl) }.getOrNull()
      val isAllowedScheme =
        parsedUrl != null &&
          (parsedUrl.protocol.equals("https", ignoreCase = true) ||
            (parsedUrl.protocol.equals("http", ignoreCase = true) &&
              parsedUrl.host in setOf("localhost", "127.0.0.1")))
      if (!isAllowedScheme) {
        return@withContext Result.failure(
          workDataOf(KEY_ERROR to "Only HTTPS voice pack URLs are permitted"),
        )
      }

      val voicesRoot = voicesRootDir(applicationContext).apply { mkdirs() }
      val targetDir = File(voicesRoot, safePackId)
      val stagingDir = File(voicesRoot, ".staging_${safePackId}_${UUID.randomUUID()}")
      val tempArchive = File(applicationContext.cacheDir, "voice_${safePackId}_${UUID.randomUUID()}.tmp")

      try {
        setProgress(
          workDataOf(
            KEY_PACK_ID to safePackId,
            KEY_PROGRESS to 0,
            KEY_STAGE to STAGE_DOWNLOADING,
          ),
        )

        val actualSha256 =
          downloadAndDigest(
            url = parsedUrl,
            destination = tempArchive,
            onProgress = { percent ->
              setProgress(
                workDataOf(
                  KEY_PACK_ID to safePackId,
                  KEY_PROGRESS to percent,
                  KEY_STAGE to STAGE_DOWNLOADING,
                ),
              )
            },
          )

        if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
          return@withContext Result.failure(
            workDataOf(
              KEY_PACK_ID to safePackId,
              KEY_ERROR to "SHA-256 verification failed",
            ),
          )
        }

        setProgress(
          workDataOf(
            KEY_PACK_ID to safePackId,
            KEY_PROGRESS to 100,
            KEY_STAGE to STAGE_VERIFYING,
          ),
        )

        stagingDir.mkdirs()
        val resolvedType = resolveArchiveType(archiveType, parsedUrl.path)
        FileInputStream(tempArchive).use { fileStream ->
          BufferedInputStream(fileStream, IO_BUFFER_SIZE).use { buffered ->
            when (resolvedType) {
              ARCHIVE_TAR_BZ2 -> extractTarBz2Stream(buffered, stagingDir)
              ARCHIVE_ZIP -> extractZipStream(buffered, stagingDir)
              else -> error("Unsupported archive format: $resolvedType")
            }
          }
        }

        if (targetDir.exists()) {
          targetDir.deleteRecursively()
        }
        if (!stagingDir.renameTo(targetDir)) {
          stagingDir.copyRecursively(targetDir, overwrite = true)
          stagingDir.deleteRecursively()
        }

        Result.success(
          workDataOf(
            KEY_PACK_ID to safePackId,
            KEY_PROGRESS to 100,
            KEY_STAGE to STAGE_READY,
          ),
        )
      } catch (t: Throwable) {
        stagingDir.deleteRecursively()
        if (runAttemptCount < MAX_RETRIES && t is java.io.IOException) {
          Result.retry()
        } else {
          Result.failure(
            workDataOf(
              KEY_PACK_ID to safePackId,
              KEY_ERROR to (t.message ?: "Voice pack download failed"),
            ),
          )
        }
      } finally {
        runCatching { tempArchive.delete() }
        if (stagingDir.exists()) {
          runCatching { stagingDir.deleteRecursively() }
        }
      }
    }

  private suspend fun downloadAndDigest(
    url: URL,
    destination: File,
    onProgress: suspend (Int) -> Unit,
  ): String {
    val connection = (url.openConnection() as HttpURLConnection).apply {
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      instanceFollowRedirects = true
      requestMethod = "GET"
    }

    return try {
      val code = connection.responseCode
      if (code !in 200..299) {
        error("HTTP $code while fetching voice pack")
      }

      val totalBytes = connection.contentLengthLong.takeIf { it > 0L } ?: -1L
      val digest = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(IO_BUFFER_SIZE)
      var downloaded = 0L
      var lastReportedPercent = -1
      var lastReportMs = 0L

      connection.inputStream.use { input ->
        FileOutputStream(destination).use { output ->
          while (true) {
            if (isStopped) error("Download cancelled")
            val read = input.read(buffer)
            if (read <= 0) break

            output.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            downloaded += read

            if (totalBytes > 0L) {
              val percent = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
              val now = System.currentTimeMillis()
              if (percent - lastReportedPercent >= 2 || now - lastReportMs >= 250L) {
                lastReportedPercent = percent
                lastReportMs = now
                onProgress(percent)
              }
            }
          }
          output.fd.sync()
        }
      }

      digest.digest().toHexString()
    } finally {
      connection.disconnect()
    }
  }

  companion object {
    const val KEY_PACK_ID = "pack_id"
    const val KEY_DOWNLOAD_URL = "download_url"
    const val KEY_EXPECTED_SHA256 = "expected_sha256"
    const val KEY_ARCHIVE_TYPE = "archive_type"
    const val KEY_PROGRESS = "progress"
    const val KEY_STAGE = "stage"
    const val KEY_ERROR = "error"

    const val STAGE_DOWNLOADING = "downloading"
    const val STAGE_VERIFYING = "verifying"
    const val STAGE_READY = "ready"

    const val ARCHIVE_TAR_BZ2 = "tar.bz2"
    const val ARCHIVE_ZIP = "zip"

    const val TAG_VOICE_DOWNLOAD = "voice_pack_download"

    private const val VOICES_DIR_NAME = "voices"
    private const val IO_BUFFER_SIZE = 16 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_RETRIES = 2
    private const val MAX_EXTRACTED_BYTES = 1_500_000_000L

    private val SAFE_PACK_ID_REGEX = Regex("^[a-zA-Z0-9._-]{1,64}$")
    private val PROHIBITED_CODE_EXTENSIONS = setOf("dex", "jar", "apk", "so")

    fun workNameForPack(packId: String): String = "voice_download_$packId"

    fun voicesRootDir(context: Context): File = File(context.filesDir, VOICES_DIR_NAME)

    fun packDir(context: Context, packId: String): File {
      val safe = sanitizePackId(packId) ?: error("Invalid packId: $packId")
      return File(voicesRootDir(context), safe)
    }

    fun isPackInstalled(context: Context, packId: String): Boolean {
      val dir = runCatching { packDir(context, packId) }.getOrNull() ?: return false
      if (!dir.isDirectory) return false
      return dir.walkTopDown().any { it.isFile && it.extension.equals("onnx", ignoreCase = true) }
    }

    fun packSizeBytes(context: Context, packId: String): Long {
      val dir = runCatching { packDir(context, packId) }.getOrNull() ?: return 0L
      if (!dir.isDirectory) return 0L
      return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun totalVoicesSizeBytes(context: Context): Long {
      val root = voicesRootDir(context)
      if (!root.isDirectory) return 0L
      return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun deletePack(context: Context, packId: String): Boolean {
      val dir = runCatching { packDir(context, packId) }.getOrNull() ?: return false
      return if (dir.exists()) dir.deleteRecursively() else true
    }

    fun enqueueDownload(
      context: Context,
      packId: String,
      downloadUrl: String,
      expectedSha256: String,
      archiveType: String = ARCHIVE_TAR_BZ2,
    ): UUID {
      val safePackId = sanitizePackId(packId) ?: error("Invalid packId: $packId")
      val request =
        OneTimeWorkRequestBuilder<ModelDownloadWorker>()
          .setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
          )
          .addTag(TAG_VOICE_DOWNLOAD)
          .addTag(workNameForPack(safePackId))
          .setInputData(
            workDataOf(
              KEY_PACK_ID to safePackId,
              KEY_DOWNLOAD_URL to downloadUrl,
              KEY_EXPECTED_SHA256 to expectedSha256,
              KEY_ARCHIVE_TYPE to archiveType,
            ),
          )
          .build()

      WorkManager.getInstance(context)
        .enqueueUniqueWork(workNameForPack(safePackId), ExistingWorkPolicy.REPLACE, request)

      return request.id
    }

    fun cancelDownload(context: Context, packId: String) {
      val safePackId = sanitizePackId(packId) ?: return
      WorkManager.getInstance(context).cancelUniqueWork(workNameForPack(safePackId))
    }

    internal fun sanitizePackId(raw: String): String? {
      if (raw == "." || raw == ".." || raw.contains("..")) return null
      return raw.takeIf { SAFE_PACK_ID_REGEX.matches(it) }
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

    internal fun extractZipStream(input: InputStream, targetDir: File) {
      val canonicalRoot = targetDir.canonicalPath + File.separator
      var totalExtracted = 0L
      val buffer = ByteArray(IO_BUFFER_SIZE)

      ZipInputStream(input).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
          val outFile = safeArchiveTarget(targetDir, canonicalRoot, entry.name)
          if (entry.isDirectory) {
            outFile.mkdirs()
          } else {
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
              }
            }
          }
          zip.closeEntry()
          entry = zip.nextEntry
        }
      }
    }

    internal fun extractTarBz2Stream(input: InputStream, targetDir: File) {
      val canonicalRoot = targetDir.canonicalPath + File.separator
      var totalExtracted = 0L
      val buffer = ByteArray(IO_BUFFER_SIZE)

      BZip2CompressorInputStream(input).use { bz2 ->
        TarArchiveInputStream(bz2).use { tar ->
          var entry = tar.nextEntry
          while (entry != null) {
            if (!entry.isSymbolicLink && !entry.isLink) {
              val outFile = safeArchiveTarget(targetDir, canonicalRoot, entry.name)
              if (entry.isDirectory) {
                outFile.mkdirs()
              } else {
                validateModelAssetExtension(outFile.name)
                outFile.parentFile?.mkdirs()
                FileOutputStream(outFile).use { output ->
                  while (true) {
                    val read = tar.read(buffer)
                    if (read <= 0) break
                    totalExtracted += read
                    if (totalExtracted > MAX_EXTRACTED_BYTES) {
                      error("Archive exceeds maximum permitted extracted size")
                    }
                    output.write(buffer, 0, read)
                  }
                }
              }
            }
            entry = tar.nextEntry
          }
        }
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

    private fun resolveArchiveType(explicitType: String, urlPath: String): String {
      if (explicitType.isNotEmpty()) return explicitType.lowercase()
      val lowerPath = urlPath.lowercase()
      return when {
        lowerPath.endsWith(".zip") -> ARCHIVE_ZIP
        else -> ARCHIVE_TAR_BZ2
      }
    }

    private fun ByteArray.toHexString(): String =
      joinToString(separator = "") { byte -> "%02x".format(byte) }
  }
}
