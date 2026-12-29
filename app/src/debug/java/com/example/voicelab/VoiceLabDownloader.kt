package com.example.voicelab

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

data class DownloadProgress(
  val downloadedBytes: Long,
  val totalBytes: Long,
  val phase: String,
) {
  val fraction: Float?
    get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null

  fun formatLabel(): String {
    val downMb = downloadedBytes / (1024f * 1024f)
    return if (totalBytes > 0L) {
      val totalMb = totalBytes / (1024f * 1024f)
      String.format(Locale.ROOT, "%s %.1f / %.1f MB", phase, downMb, totalMb)
    } else {
      String.format(Locale.ROOT, "%s %.1f MB", phase, downMb)
    }
  }
}

object VoiceLabDownloader {
  const val PREFS_NAME = "voice_lab_urls"
  const val KOKORO_ZIP_URL =
    "https://github.com/Ravi-Vashisth/appengine/releases/download/v1.0.0/kok.1.zip"
  const val INDIC_TINY_ZIP_URL =
    "https://github.com/Ravi-Vashisth/appengine/releases/download/1.0.1/in.ti.1.zip"
  const val PHONON_EN_ZIP_URL =
    "https://github.com/Ravi-Vashisth/appengine/releases/download/1.0.2/pho1.zip"
  const val MITHI_EDGE_ZIP_URL =
    "https://github.com/Ravi-Vashisth/appengine/releases/download/1.0.3/Mit1.zip"

  private val LEGACY_DEFAULT_URLS = mapOf(
    "kokoro" to setOf(
      "https://github.com/Ravi-Vashisth/appengine/releases/download/v1.0.0/appengine.zip",
    ),
  )

  private const val MAX_REDIRECTS = 8
  private const val CONNECT_TIMEOUT_MS = 20_000
  private const val READ_TIMEOUT_MS = 30_000
  private const val BUFFER_BYTES = 32 * 1024

  fun defaultUrlFor(engineId: String): String? =
    when (engineId) {
      "kokoro" -> KOKORO_ZIP_URL
      "indic_tiny_hi" -> INDIC_TINY_ZIP_URL
      "phonon_en" -> PHONON_EN_ZIP_URL
      "mithi_edge" -> MITHI_EDGE_ZIP_URL
      else -> null
    }

  fun loadUrl(context: Context, engineId: String): String {
    val defaultUrl = defaultUrlFor(engineId) ?: return ""
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val saved = prefs.getString("url_$engineId", null)?.trim().orEmpty()
    val legacyDefaults = LEGACY_DEFAULT_URLS[engineId].orEmpty()
    if (saved.isEmpty() || saved in legacyDefaults) {
      if (saved != defaultUrl) {
        prefs.edit().putString("url_$engineId", defaultUrl).apply()
      }
      return defaultUrl
    }
    return saved
  }

  fun saveUrl(context: Context, engineId: String, url: String) {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().putString("url_$engineId", url.trim()).apply()
  }

  suspend fun downloadAndExtract(
    engineId: String,
    urlString: String,
    targetDir: File,
    tmpDir: File,
    unpackedDir: File,
    onProgress: (DownloadProgress) -> Unit,
  ): Result<Int> = withContext(Dispatchers.IO) {
    if (!tmpDir.exists()) tmpDir.mkdirs()
    val partFile = File(tmpDir, "$engineId.zip.part")
    try {
      val trimmedUrl = urlString.trim()
      validatePublicHttpsUrl(trimmedUrl)
      if (partFile.exists()) partFile.delete()

      onProgress(DownloadProgress(0L, -1L, "Connecting…"))
      downloadHttpsWithRedirects(trimmedUrl, partFile, onProgress)

      coroutineContext.ensureActive()
      onProgress(DownloadProgress(partFile.length(), partFile.length(), "Extracting…"))

      if (!targetDir.exists()) targetDir.mkdirs()
      // Extract only after full download succeeds so cancelling a re-download preserves existing pack.
      // Clear both targetDir and stale _unpacked/<engine>/ so updated archives on the same URL refresh cleanly.
      targetDir.listFiles()?.forEach { child -> child.deleteRecursively() }
      if (unpackedDir.exists()) {
        unpackedDir.listFiles()?.forEach { child -> child.deleteRecursively() }
      }

      val extractedCount = extractFlattenedZip(partFile, targetDir)
      if (extractedCount <= 0) {
        error("ZIP contained no extractable model files.")
      }
      Result.success(extractedCount)
    } catch (ce: kotlinx.coroutines.CancellationException) {
      throw ce
    } catch (t: Throwable) {
      Result.failure(t)
    } finally {
      runCatching { if (partFile.exists()) partFile.delete() }
    }
  }

  private suspend fun downloadHttpsWithRedirects(
    initialUrl: String,
    destFile: File,
    onProgress: (DownloadProgress) -> Unit,
  ) {
    var currentUrl = initialUrl
    var redirects = 0
    while (true) {
      coroutineContext.ensureActive()
      validatePublicHttpsUrl(currentUrl)
      val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        requestMethod = "GET"
        setRequestProperty("Accept", "application/octet-stream, application/zip, */*")
        setRequestProperty("User-Agent", "FolioVoice-VoiceLab-Debug")
      }
      try {
        val code = conn.responseCode
        if (code in listOf(301, 302, 303, 307, 308)) {
          val location = conn.getHeaderField("Location")?.trim()
            ?: error("Redirect HTTP $code missing Location header")
          if (++redirects > MAX_REDIRECTS) {
            error("Too many redirects (>$MAX_REDIRECTS)")
          }
          currentUrl = URI(currentUrl).resolve(location).toString()
          continue
        }
        if (code != HttpURLConnection.HTTP_OK) {
          error("HTTP $code error while downloading pack")
        }
        val contentType = conn.contentType?.lowercase(Locale.ROOT).orEmpty()
        if (contentType.contains("text/html")) {
          error("Server returned an HTML error page instead of a ZIP file.")
        }
        val totalBytes = conn.contentLengthLong
        var downloaded = 0L
        var lastEmitNs = 0L
        var sniffChecked = false
        val buffer = ByteArray(BUFFER_BYTES)

        BufferedInputStream(conn.inputStream, BUFFER_BYTES).use { input ->
          BufferedOutputStream(FileOutputStream(destFile), BUFFER_BYTES).use { output ->
            while (true) {
              coroutineContext.ensureActive()
              val read = input.read(buffer)
              if (read < 0) break
              if (!sniffChecked && read > 0) {
                sniffChecked = true
                val head = String(buffer, 0, minOf(read, 64), Charsets.US_ASCII).trimStart().lowercase(Locale.ROOT)
                if (head.startsWith("<!doctype html") || head.startsWith("<html")) {
                  error("Downloaded content is an HTML error page, not a ZIP archive.")
                }
              }
              output.write(buffer, 0, read)
              downloaded += read
              val nowNs = System.nanoTime()
              if (nowNs - lastEmitNs >= 100_000_000L) {
                lastEmitNs = nowNs
                onProgress(DownloadProgress(downloaded, totalBytes, "Downloading"))
              }
            }
            output.flush()
          }
        }
        onProgress(DownloadProgress(downloaded, if (totalBytes > 0L) totalBytes else downloaded, "Downloaded"))
        return
      } finally {
        conn.disconnect()
      }
    }
  }

  private suspend fun extractFlattenedZip(zipFile: File, targetDir: File): Int {
    val targetCanonical = targetDir.canonicalPath + File.separator
    var count = 0
    val buffer = ByteArray(BUFFER_BYTES)

    ZipInputStream(BufferedInputStream(FileInputStream(zipFile), BUFFER_BYTES)).use { zis ->
      while (true) {
        coroutineContext.ensureActive()
        val entry = zis.nextEntry ?: break
        try {
          if (entry.isDirectory) continue
          val normalizedPath = entry.name.replace('\\', '/')
          val segments = normalizedPath.split('/').filter { it.isNotEmpty() }
          if (segments.isEmpty()) continue
          if (segments.any { it == ".." }) {
            error("Rejected unsafe zip entry path: ${entry.name}")
          }
          // Skip macOS junk and any Dakshina CC-BY-SA romanised/ directory.
          val lowerSegments = segments.map { it.lowercase(Locale.ROOT) }
          if (lowerSegments.contains("__macosx") ||
            lowerSegments.contains("romanised") ||
            lowerSegments.contains("romanized")
          ) {
            continue
          }
          val leafName = segments.last()
          if (leafName.equals(".DS_Store", ignoreCase = true) || leafName.startsWith("._")) {
            continue
          }

          val outFile = File(targetDir, leafName)
          if (!outFile.canonicalPath.startsWith(targetCanonical)) {
            error("Zip-slip path rejected: ${entry.name}")
          }

          BufferedOutputStream(FileOutputStream(outFile), BUFFER_BYTES).use { out ->
            while (true) {
              coroutineContext.ensureActive()
              val read = zis.read(buffer)
              if (read < 0) break
              out.write(buffer, 0, read)
            }
            out.flush()
          }
          count++
        } finally {
          zis.closeEntry()
        }
      }
    }
    return count
  }

  internal fun validatePublicHttpsUrl(urlString: String) {
    val uri = runCatching { URI(urlString) }.getOrElse {
      error("Invalid URL: $urlString")
    }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    require(scheme == "https") { "Only https:// URLs are allowed (got ${scheme ?: "none"})." }
    val host = uri.host?.trim()?.lowercase(Locale.ROOT)
    require(!host.isNullOrEmpty()) { "URL host is empty." }
    require(host != "localhost" && !host.endsWith(".localhost") && !host.endsWith(".local")) {
      "Private/local host rejected: $host"
    }
    val addresses = InetAddress.getAllByName(host)
    require(addresses.isNotEmpty()) { "Could not resolve host: $host" }
    for (addr in addresses) {
      if (isBlockedAddress(addr)) {
        error("Private/loopback/link-local address rejected for host: $host")
      }
    }
  }

  private fun isBlockedAddress(addr: InetAddress): Boolean {
    if (addr.isLoopbackAddress ||
      addr.isAnyLocalAddress ||
      addr.isLinkLocalAddress ||
      addr.isSiteLocalAddress ||
      addr.isMulticastAddress
    ) {
      return true
    }
    if (addr is Inet4Address) {
      val b = addr.address
      val first = b[0].toInt() and 0xFF
      val second = b[1].toInt() and 0xFF
      // Carrier-grade NAT 100.64.0.0/10
      if (first == 100 && second in 64..127) return true
    }
    return false
  }
}
