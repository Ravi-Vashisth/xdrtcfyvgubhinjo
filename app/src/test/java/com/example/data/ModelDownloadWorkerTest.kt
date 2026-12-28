package com.example.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadWorkerTest {

  @Test
  fun `computeSha256 and verifyExpectedSha256 validate digests and fail closed on blank pin in release`() {
    val temp = Files.createTempFile("sha_test", ".bin").toFile()
    try {
      val payload = "folio-voice-model-bytes".toByteArray()
      temp.writeBytes(payload)
      val expected =
        MessageDigest.getInstance("SHA-256")
          .digest(payload)
          .joinToString("") { "%02x".format(it) }
      assertEquals(expected, ModelDownloadWorker.computeSha256(temp))
      assertTrue(ModelDownloadWorker.verifyExpectedSha256(temp, expected, isDebugBuild = false))
      assertTrue(ModelDownloadWorker.verifyExpectedSha256(temp, "", isDebugBuild = true))
      assertFalse(ModelDownloadWorker.verifyExpectedSha256(temp, "", isDebugBuild = false))
      assertFalse(ModelDownloadWorker.verifyExpectedSha256(temp, "0".repeat(64), isDebugBuild = true))
    } finally {
      temp.delete()
    }
  }

  @Test
  fun `extractKokoroZipFlattened strips top-level folder and normalizes model int8`() {
    val zipBytes = ByteArrayOutputStream().apply {
      ZipOutputStream(this).use { zip ->
        for ((name, body) in listOf(
          "kokoro-pack/model.int8.onnx" to "onnx-bytes",
          "kokoro-pack/voices.bin" to "voice-bytes",
          "kokoro-pack/tokens.txt" to "token-bytes",
          "kokoro-pack/lexicon-us-en.txt" to "lex-bytes",
        )) {
          zip.putNextEntry(ZipEntry(name))
          zip.write(body.toByteArray())
          zip.closeEntry()
        }
      }
    }.toByteArray()

    val destDir = Files.createTempDirectory("kokoro_flat_out").toFile()
    try {
      ModelDownloadWorker.extractKokoroZipFlattened(ByteArrayInputStream(zipBytes), destDir)
      ModelDownloadWorker.normalizeKokoroModelFile(destDir)
      assertTrue(ModelDownloadWorker.areKokoroFilesValid(destDir))
      assertEquals("onnx-bytes", File(destDir, "model.onnx").readText())
      assertEquals("lex-bytes", File(destDir, "lexicon-us-en.txt").readText())
    } finally {
      destDir.deleteRecursively()
    }
  }

  @Test(expected = SecurityException::class)
  fun `extractKokoroZipFlattened blocks zip slip before flattening`() {
    val zipBytes = ByteArrayOutputStream().apply {
      ZipOutputStream(this).use { zip ->
        zip.putNextEntry(ZipEntry("top/../../evil.txt"))
        zip.write("bad".toByteArray())
        zip.closeEntry()
      }
    }.toByteArray()

    val destDir = Files.createTempDirectory("kokoro_slip_out").toFile()
    try {
      ModelDownloadWorker.extractKokoroZipFlattened(ByteArrayInputStream(zipBytes), destDir)
    } finally {
      destDir.deleteRecursively()
    }
  }

  @Test(expected = SecurityException::class)
  fun `extractKokoroZipFlattened blocks executable artifacts`() {
    val zipBytes = ByteArrayOutputStream().apply {
      ZipOutputStream(this).use { zip ->
        zip.putNextEntry(ZipEntry("top/native.so"))
        zip.write("elf".toByteArray())
        zip.closeEntry()
      }
    }.toByteArray()

    val destDir = Files.createTempDirectory("kokoro_dcl_out").toFile()
    try {
      ModelDownloadWorker.extractKokoroZipFlattened(ByteArrayInputStream(zipBytes), destDir)
    } finally {
      destDir.deleteRecursively()
    }
  }

  @Test
  fun `parseContentRange and resolveDownloadResponseAction handle 206 200 and 416 resume states`() {
    val parsed = ModelDownloadWorker.parseContentRange("bytes 512-1023/2048")
    assertEquals(ModelDownloadWorker.ContentRangeInfo(512L, 1023L, 2048L), parsed)
    assertEquals(
      ModelDownloadWorker.ContentRangeInfo(0L, 99L, null),
      ModelDownloadWorker.parseContentRange("bytes 0-99/*"),
    )

    val partialAppend =
      ModelDownloadWorker.resolveDownloadResponseAction(
        statusCode = 206,
        existingBytes = 512L,
        contentLength = 1536L,
        contentRangeHeader = "bytes 512-2047/2048",
        hasRetried416 = false,
      )
    assertEquals(
      ModelDownloadWorker.DownloadResponseAction.WriteStream(
        append = true,
        startOffset = 512L,
        totalBytes = 2048L,
      ),
      partialAppend,
    )

    val fullOverwrite =
      ModelDownloadWorker.resolveDownloadResponseAction(
        statusCode = 200,
        existingBytes = 512L,
        contentLength = 2048L,
        contentRangeHeader = null,
        hasRetried416 = false,
      )
    assertEquals(
      ModelDownloadWorker.DownloadResponseAction.WriteStream(
        append = false,
        startOffset = 0L,
        totalBytes = 2048L,
      ),
      fullOverwrite,
    )

    val retry416 =
      ModelDownloadWorker.resolveDownloadResponseAction(
        statusCode = 416,
        existingBytes = 512L,
        contentLength = 0L,
        contentRangeHeader = null,
        hasRetried416 = false,
      )
    assertEquals(ModelDownloadWorker.DownloadResponseAction.RetryFromZero, retry416)

    val failSecond416 =
      ModelDownloadWorker.resolveDownloadResponseAction(
        statusCode = 416,
        existingBytes = 0L,
        contentLength = 0L,
        contentRangeHeader = null,
        hasRetried416 = true,
      )
    assertTrue(failSecond416 is ModelDownloadWorker.DownloadResponseAction.Fail)
  }

  @Test
  fun `validatePublicHttpsUrl blocks http private loopback link-local IPs and allows public HTTPS IPs`() {
    fun assertBlocked(url: String, resolvedIpBytes: ByteArray? = null) {
      val failed =
        try {
          ModelDownloadWorker.validatePublicHttpsUrl(URL(url)) {
            if (resolvedIpBytes != null) {
              arrayOf(InetAddress.getByAddress(resolvedIpBytes))
            } else {
              emptyArray()
            }
          }
          false
        } catch (_: Throwable) {
          true
        }
      assertTrue("Expected blocked URL: $url", failed)
    }

    assertBlocked("http://example.com/model.zip", byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))
    assertBlocked("https://localhost/model.zip", byteArrayOf(127, 0, 0, 1))
    assertBlocked("https://internal.local/model.zip", byteArrayOf(10, 0, 0, 1))
    assertBlocked("https://redirect.example/model.zip", byteArrayOf(127, 0, 0, 1))
    assertBlocked("https://redirect.example/model.zip", byteArrayOf(10, 0, 0, 5))
    assertBlocked("https://redirect.example/model.zip", byteArrayOf(172.toByte(), 16, 0, 1))
    assertBlocked("https://redirect.example/model.zip", byteArrayOf(192.toByte(), 168.toByte(), 1, 10))
    assertBlocked("https://redirect.example/model.zip", byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()))
    assertBlocked("https://redirect.example/model.zip", ByteArray(16).apply { this[15] = 1 }) // ::1

    // Public IP over HTTPS passes cleanly
    ModelDownloadWorker.validatePublicHttpsUrl(URL("https://github.com/folio/pack.zip")) {
      arrayOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
    }
  }
}
