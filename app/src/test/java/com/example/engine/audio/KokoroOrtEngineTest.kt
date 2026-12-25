package com.example.engine.audio

import ai.onnxruntime.OrtSession.SessionOptions.OptLevel
import com.example.data.ModelDownloadWorker
import com.example.engine.text.KokoroTokenizer
import com.example.engine.text.ReadingStyleEngine
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KokoroOrtEngineTest {

  private fun createTempDir(): File =
    Files.createTempDirectory("kokoro_ort_test_").toFile().apply { deleteOnExit() }

  @Test
  fun `parseTokensText preserves literal space token, CRLF, and multi-byte IPA codepoints`() {
    val tokensText =
      listOf(
        "$ 0",
        "; 1",
        ". 4",
        ", 3",
        "  16",
        "h 50",
        "ə 83",
        "l 54",
        "o 57",
        "ʊ 135",
        "ʃ 131",
        "ː 158",
        "bad -1",
        "ab 99",
      ).joinToString("\r\n")

    val map = KokoroTokenizer.parseTokensText(tokensText)
    assertEquals(0L, map['$'.code])
    assertEquals(16L, map[' '.code])
    assertEquals(50L, map['h'.code])
    assertEquals(83L, map['ə'.code])
    assertEquals(131L, map['ʃ'.code])
    assertEquals(158L, map['ː'.code])
    assertNull(map['b'.code])
    assertFalse(map.values.contains(-1L))

    val tabSpace = KokoroTokenizer.parseTokensText(" \t17\na\t43\n")
    assertEquals(17L, tabSpace[' '.code])
    assertEquals(43L, tabSpace['a'.code])
  }

  @Test
  fun `voices bin offset clamping and streaming little-endian FileChannel read are exact`() {
    val dir = createTempDir()
    val voicesFile = File(dir, "voices.bin")
    val speakerCount = 2
    val totalBytes = speakerCount.toLong() * KokoroOrtEngine.BYTES_PER_SPEAKER

    RandomAccessFile(voicesFile, "rw").use { raf ->
      raf.setLength(totalBytes)

      // Write speaker 1, row 5, vector values [1.25f, 2.5f, ... 255.0f]
      val targetRow = 5
      val targetOffset = (1L * KokoroOrtEngine.STYLE_ROWS.toLong() + targetRow.toLong()) * KokoroOrtEngine.STYLE_VECTOR_BYTES
      val writeBuf = ByteBuffer.allocate(KokoroOrtEngine.STYLE_VECTOR_BYTES.toInt()).order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until KokoroOrtEngine.STYLE_DIM) {
        writeBuf.putFloat(1000f + i * 0.5f)
      }
      writeBuf.flip()
      raf.channel.write(writeBuf, targetOffset)

      // Write speaker 1, row 509 (clamped upper bound)
      val lastRowOffset = (1L * KokoroOrtEngine.STYLE_ROWS.toLong() + 509L) * KokoroOrtEngine.STYLE_VECTOR_BYTES
      val lastBuf = ByteBuffer.allocate(KokoroOrtEngine.STYLE_VECTOR_BYTES.toInt()).order(ByteOrder.LITTLE_ENDIAN)
      lastBuf.putFloat(42.75f)
      while (lastBuf.hasRemaining()) lastBuf.putFloat(0f)
      lastBuf.flip()
      raf.channel.write(lastBuf, lastRowOffset)

      // Verify exact offset calculation and bounds clamping
      assertEquals(targetOffset, KokoroOrtEngine.computeStyleByteOffset(1, targetRow, totalBytes))
      assertEquals(0L, KokoroOrtEngine.computeStyleByteOffset(-3, -10, totalBytes))
      assertEquals(lastRowOffset, KokoroOrtEngine.computeStyleByteOffset(99, 999, totalBytes))
      assertNull(KokoroOrtEngine.computeStyleByteOffset(0, 0, KokoroOrtEngine.BYTES_PER_SPEAKER - 1L))

      // Verify little-endian float values read back accurately
      val style = KokoroOrtEngine.readStyleVector(raf.channel, totalBytes, speakerId = 1, innerTokenCount = targetRow)
      assertNotNull(style)
      assertEquals(KokoroOrtEngine.STYLE_DIM, style!!.size)
      assertEquals(1000f, style[0], 1e-6f)
      assertEquals(1000.5f, style[1], 1e-6f)
      assertEquals(1000f + 255 * 0.5f, style[255], 1e-6f)

      val clampedStyle = KokoroOrtEngine.readStyleVector(raf.channel, totalBytes, speakerId = 5, innerTokenCount = 600)
      assertNotNull(clampedStyle)
      assertEquals(42.75f, clampedStyle!![0], 1e-6f)
    }
    dir.deleteRecursively()
  }

  @Test
  fun `tokenizer chunks at boundaries up to 508 inner tokens and pads to at most 510`() {
    val tokenToId =
      mapOf(
        'a'.code to 43L,
        'b'.code to 44L,
        ' '.code to 16L,
        '.'.code to 4L,
        ','.code to 3L,
      )

    // Build a long IPA sequence (> 1100 tokens) with spaces and punctuation
    val sentence = ("ab ".repeat(10) + ". ").repeat(36)
    val chunks = KokoroTokenizer.tokenizeIpaToChunks(sentence, tokenToId)
    assertTrue("Expected multiple chunks for long input", chunks.size >= 3)

    for (inner in chunks) {
      assertTrue("Inner chunk must be <= 508, got ${inner.size}", inner.size in 1..KokoroTokenizer.MAX_INNER_TOKENS)
      val padded = KokoroTokenizer.wrapWithPad(inner)
      assertEquals(inner.size + 2, padded.size)
      assertTrue("Padded tensor must be <= 510, got ${padded.size}", padded.size <= KokoroTokenizer.MAX_PADDED_TOKENS)
      assertEquals(0L, padded.first())
      assertEquals(0L, padded.last())
    }

    // Direct wrapWithPad safely guards oversized input <= 510
    val oversized = LongArray(700) { 43L }
    val safePadded = KokoroTokenizer.wrapWithPad(oversized)
    assertEquals(KokoroTokenizer.MAX_PADDED_TOKENS, safePadded.size)
    assertEquals(0L, safePadded.first())
    assertEquals(0L, safePadded.last())

    // Unknown codepoints are skipped cleanly and curly quotes/dashes normalized
    val norm = KokoroTokenizer.normalizeForTokenization("“Hello—world’s…\u00A0ok”")
    assertEquals("\"Hello-world's... ok\"", norm)
    val filtered = KokoroTokenizer.tokenizeIpaToChunks("a★b  a", tokenToId)
    assertEquals(1, filtered.size)
    assertArrayEquals(longArrayOf(43L, 44L, 16L, 43L), filtered[0])
  }

  @Test
  fun `english and hindi sample tokenization produce padded valid token tensors`() {
    val tokensText =
      buildString {
        appendLine("  16")
        appendLine(". 4")
        appendLine(", 3")
        var id = 20
        val chars = "abcdefghijklmnopqrstuvwxyzəɪiːuʊeɛæaɑɔoʌʃʒθðŋt̪d̪kɡbpvfsmnrljhɽqɣxɲɳʈɖ"
        for (ch in chars.toSet()) {
          if (ch != ' ') {
            appendLine("$ch $id")
            id++
          }
        }
      }
    val tokenToId = KokoroTokenizer.parseTokensText(tokensText)
    val lexicon = mapOf("hello" to "həlo", "world" to "wərld")

    val enChunks = KokoroTokenizer.tokenizeEnglishToChunks("Hello, world.", lexicon, tokenToId)
    assertTrue("English chunks must not be empty", enChunks.isNotEmpty())
    val enPadded = KokoroTokenizer.wrapWithPad(enChunks[0])
    assertTrue(enPadded.size in 4..KokoroTokenizer.MAX_PADDED_TOKENS)
    assertEquals(0L, enPadded.first())
    assertEquals(0L, enPadded.last())

    val hiChunks = KokoroTokenizer.tokenizeHindiToChunks("नमस्ते भारत।", tokenToId, lexicon)
    assertTrue("Hindi chunks must not be empty", hiChunks.isNotEmpty())
    val hiPadded = KokoroTokenizer.wrapWithPad(hiChunks[0])
    assertTrue(hiPadded.size in 4..KokoroTokenizer.MAX_PADDED_TOKENS)
    assertEquals(0L, hiPadded.first())
    assertEquals(0L, hiPadded.last())
  }

  @Test
  fun `Locale ROOT keeps tokenization, voice key lookup, and RTF formatting safe under tr_TR and ar_EG`() {
    val originalLocale = Locale.getDefault()
    try {
      for (testLocale in listOf(Locale.forLanguageTag("tr-TR"), Locale.forLanguageTag("ar-EG"))) {
        Locale.setDefault(testLocale)

        // Turkish dotted/dotless I bug guard
        assertEquals("am_michael", ReadingStyleEngine.voiceOptionForKey("AM_ADAM").key)
        assertEquals("istanbul", KokoroTokenizer.lowerRoot("ISTANBUL"))
        assertEquals("af_heart", ReadingStyleEngine.voiceOptionForKey("AF_HEART").key)
        assertEquals("i", KokoroTokenizer.lowerRoot("I"))

        // Arabic-Indic digit / comma-decimal guard
        val rtfFormatted = String.format(Locale.ROOT, "%.2f", 0.428)
        assertEquals("0.43", rtfFormatted)
        assertFalse(rtfFormatted.contains(','))
      }
    } finally {
      Locale.setDefault(originalLocale)
    }
  }

  @Test
  fun `sha256 verification helper and path confinement checks reject tampering and traversal`() {
    val rootDir = createTempDir()
    val insideFile = File(rootDir, "kokoro/model.onnx").apply {
      parentFile?.mkdirs()
      writeText("kokoro-bytes", Charsets.UTF_8)
    }
    val siblingDir = File(rootDir.parentFile, "${rootDir.name}_evil").apply { mkdirs() }
    val outsideFile = File(siblingDir, "model.onnx").apply { writeText("evil", Charsets.UTF_8) }

    // Canonical path confinement blocks sibling prefix trick and .. traversal
    assertTrue(KokoroOrtEngine.isPathInsideDirectory(insideFile, rootDir))
    assertFalse(KokoroOrtEngine.isPathInsideDirectory(outsideFile, rootDir))
    assertFalse(KokoroOrtEngine.isPathInsideDirectory(File(rootDir, "../${siblingDir.name}/model.onnx"), rootDir))

    // SHA-256 verification (matches case-insensitively, empty pin passes, mismatch fails)
    val expectedHex = ModelDownloadWorker.computeSha256(insideFile)
    assertTrue(ModelDownloadWorker.verifyExpectedSha256(insideFile, expectedHex))
    assertTrue(ModelDownloadWorker.verifyExpectedSha256(insideFile, expectedHex.uppercase(Locale.ROOT)))
    assertTrue(ModelDownloadWorker.verifyExpectedSha256(insideFile, ""))
    assertFalse(ModelDownloadWorker.verifyExpectedSha256(insideFile, "0".repeat(64)))

    rootDir.deleteRecursively()
    siblingDir.deleteRecursively()
  }

  @Test
  fun `RAM-tiered SessionOptions and dynamic input-output bindings select safe configs`() {
    val lowRam =
      KokoroOrtEngine.resolveSessionConfig(
        isLowRamDevice = true,
        totalRamBytes = 2L * 1024 * 1024 * 1024,
        availableCores = 8,
        threadOverride = null,
      )
    assertEquals(KokoroOrtEngine.MemoryTier.LOW_RAM, lowRam.tier)
    assertEquals(1, lowRam.intraOpThreads)
    assertFalse(lowRam.useArena)
    assertFalse(lowRam.useMemoryPattern)
    assertEquals(OptLevel.BASIC_OPT, lowRam.optLevel)

    val fourGb =
      KokoroOrtEngine.resolveSessionConfig(
        isLowRamDevice = false,
        totalRamBytes = 3_800_000_000L,
        availableCores = 8,
        threadOverride = null,
      )
    assertEquals(KokoroOrtEngine.MemoryTier.LOW_RAM, fourGb.tier)
    assertEquals(2, fourGb.intraOpThreads)
    assertFalse(fourGb.useArena)
    assertFalse(fourGb.useMemoryPattern)
    assertEquals(OptLevel.BASIC_OPT, fourGb.optLevel)

    val normalRam =
      KokoroOrtEngine.resolveSessionConfig(
        isLowRamDevice = false,
        totalRamBytes = 8L * 1024 * 1024 * 1024,
        availableCores = 8,
        threadOverride = null,
      )
    assertEquals(KokoroOrtEngine.MemoryTier.NORMAL_RAM, normalRam.tier)
    assertEquals(3, normalRam.intraOpThreads)
    assertTrue(normalRam.useArena)
    assertTrue(normalRam.useMemoryPattern)
    assertEquals(OptLevel.ALL_OPT, normalRam.optLevel)

    val override =
      KokoroOrtEngine.resolveSessionConfig(
        isLowRamDevice = false,
        totalRamBytes = 8L * 1024 * 1024 * 1024,
        availableCores = 8,
        threadOverride = 99,
      )
    assertEquals(4, override.intraOpThreads)

    val requestedLower =
      KokoroOrtEngine.resolveSessionConfig(
        isLowRamDevice = false,
        totalRamBytes = 8L * 1024 * 1024 * 1024,
        availableCores = 8,
        threadOverride = null,
        requestedThreads = 2,
      )
    assertEquals(2, requestedLower.intraOpThreads)

    val requestedHigher =
      KokoroOrtEngine.resolveSessionConfig(
        isLowRamDevice = false,
        totalRamBytes = 3_800_000_000L,
        availableCores = 8,
        threadOverride = null,
        requestedThreads = 8,
      )
    assertEquals(2, requestedHigher.intraOpThreads)

    val v1Bindings = KokoroOrtEngine.resolveBindings(setOf("tokens", "style", "speed"), setOf("audio", "duration"))
    assertEquals("tokens", v1Bindings.tokensInput)
    assertEquals("speed", v1Bindings.speedInput)
    assertEquals("audio", v1Bindings.audioOutput)

    val v019Bindings = KokoroOrtEngine.resolveBindings(setOf("input_ids", "style"), setOf("waveform"))
    assertEquals("input_ids", v019Bindings.tokensInput)
    assertNull(v019Bindings.speedInput)
    assertEquals("waveform", v019Bindings.audioOutput)
  }

  @Test
  fun `stitchPhonemeAudioChunks inserts 25ms silence gap and 5ms linear boundary fades`() {
    val sampleRate = 24000
    val part1 = FloatArray(1000) { 0.8f }
    val part2 = FloatArray(1000) { 0.8f }

    val stitched = KokoroOrtEngine.stitchPhonemeAudioChunks(listOf(part1, part2), sampleRate)
    assertNotNull(stitched)
    val merged = stitched!!

    val expectedGap = 600
    assertEquals(2600, merged.size)
    assertEquals(0f, merged[0], 1e-5f)
    assertEquals(0f, merged[999], 1e-5f)
    assertEquals(0f, merged[1000 + expectedGap], 1e-5f)
    assertEquals(0f, merged[2599], 1e-5f)
    assertEquals(0.8f, merged[500], 1e-5f)
    assertEquals(0.8f, merged[1000 + expectedGap + 500], 1e-5f)
    for (i in 1000 until 1000 + expectedGap) {
      assertTrue("Expected zero gap sample at $i, got ${merged[i]}", merged[i] == 0f)
    }
  }
}
