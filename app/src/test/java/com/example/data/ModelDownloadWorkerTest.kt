package com.example.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadWorkerTest {

  @Test
  fun `sanitizePackId rejects traversal and accepts safe identifiers`() {
    assertEquals("kokoro-en-v1", ModelDownloadWorker.sanitizePackId("kokoro-en-v1"))
    assertNull(ModelDownloadWorker.sanitizePackId("../evil"))
    assertNull(ModelDownloadWorker.sanitizePackId("a/b"))
    assertNull(ModelDownloadWorker.sanitizePackId(".."))
  }

  @Test
  fun `computeSha256 matches standard digest`() {
    val temp = Files.createTempFile("sha_test", ".bin").toFile()
    try {
      val payload = "folio-voice-model-bytes".toByteArray()
      temp.writeBytes(payload)
      val expected =
        MessageDigest.getInstance("SHA-256")
          .digest(payload)
          .joinToString("") { "%02x".format(it) }
      assertEquals(expected, ModelDownloadWorker.computeSha256(temp))
    } finally {
      temp.delete()
    }
  }

  @Test
  fun `extractTarBz2Stream unpacks model files cleanly`() {
    val tarBz2Bytes = ByteArrayOutputStream().apply {
      BZip2CompressorOutputStream(this).use { bz2 ->
        TarArchiveOutputStream(bz2).use { tar ->
          val content = "onnx-model-header".toByteArray()
          val entry = TarArchiveEntry("model.onnx").apply { size = content.size.toLong() }
          tar.putArchiveEntry(entry)
          tar.write(content)
          tar.closeArchiveEntry()
        }
      }
    }.toByteArray()

    val destDir = Files.createTempDirectory("tar_bz2_out").toFile()
    try {
      ModelDownloadWorker.extractTarBz2Stream(ByteArrayInputStream(tarBz2Bytes), destDir)
      val extracted = File(destDir, "model.onnx")
      assertTrue(extracted.isFile)
      assertEquals("onnx-model-header", extracted.readText())
    } finally {
      destDir.deleteRecursively()
    }
  }

  @Test(expected = SecurityException::class)
  fun `extractZipStream blocks path traversal entries`() {
    val zipBytes = ByteArrayOutputStream().apply {
      ZipOutputStream(this).use { zip ->
        zip.putNextEntry(ZipEntry("../../escape.txt"))
        zip.write("bad".toByteArray())
        zip.closeEntry()
      }
    }.toByteArray()

    val destDir = Files.createTempDirectory("zip_slip_out").toFile()
    try {
      ModelDownloadWorker.extractZipStream(ByteArrayInputStream(zipBytes), destDir)
    } finally {
      destDir.deleteRecursively()
    }
  }

  @Test(expected = SecurityException::class)
  fun `extractZipStream blocks executable artifacts`() {
    val zipBytes = ByteArrayOutputStream().apply {
      ZipOutputStream(this).use { zip ->
        zip.putNextEntry(ZipEntry("native.so"))
        zip.write("elf".toByteArray())
        zip.closeEntry()
      }
    }.toByteArray()

    val destDir = Files.createTempDirectory("zip_dcl_out").toFile()
    try {
      ModelDownloadWorker.extractZipStream(ByteArrayInputStream(zipBytes), destDir)
    } finally {
      destDir.deleteRecursively()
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
}
