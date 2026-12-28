package com.example.engine.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspProcessorTest {

  @Test
  fun `applyBoundaryFade ramps edges from and to zero`() {
    val pcm = ShortArray(1000) { 10000 }
    AudioDspProcessor.applyBoundaryFade(pcm, sampleRate = 24000, fadeDurationMs = 5)

    assertEquals(0.toShort(), pcm.first())
    assertEquals(0.toShort(), pcm.last())
    assertTrue("Midpoint should stay unattenuated", pcm[500] == 10000.toShort())
    assertTrue("Fade-in should rise monotonically", pcm[60] > pcm[10])
    assertTrue("Fade-out should fall monotonically", pcm[pcm.size - 61] > pcm[pcm.size - 11])
    // Raised-cosine S-curve at 25% of fade length: 0.5 * (1 - cos(PI * 0.25)) ≈ 0.146 (linear would be 0.25).
    assertTrue("Expected raised-cosine curve at 25% (~1464), got ${pcm[30]}", pcm[30] in 1350..1600)
  }

  @Test
  fun `normalizeLoudness boosts quiet audio without clipping`() {
    val pcm = ShortArray(500) { idx -> if (idx % 2 == 0) 1500 else -1500 }
    AudioDspProcessor.normalizeLoudness(pcm, targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO)

    val maxPeak = pcm.maxOf { abs(it.toInt()) }
    assertTrue("Expected louder peak, got $maxPeak", maxPeak in 4000..AudioDspProcessor.MAX_PEAK_SHORT)

    // Verify bright peaks don't clip above Short.MAX_VALUE
    val hot = ShortArray(200) { idx -> if (idx == 0) 32000 else 1000 }
    AudioDspProcessor.normalizeLoudness(hot, targetRmsRatio = 0.5f)
    assertTrue(hot[0] <= Short.MAX_VALUE)
  }

  @Test
  fun `generateSilenceWav builds valid RIFF header and expected byte length`() {
    val wav = AudioDspProcessor.generateSilenceWav(durationMs = 500, sampleRate = 24000)
    // 24000 Hz * 0.5s * 2 bytes = 24000 data bytes + 44 header bytes
    assertEquals(24044, wav.size)
    assertEquals("RIFF", String(wav, 0, 4))
    assertEquals("WAVE", String(wav, 8, 4))
    assertEquals("fmt ", String(wav, 12, 4))
    assertEquals("data", String(wav, 36, 4))

    val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
    assertEquals(24036, buf.getInt(4))
    assertEquals(16, buf.getInt(16))
    assertEquals(1.toShort(), buf.getShort(20))
    assertEquals(1.toShort(), buf.getShort(22))
    assertEquals(24000, buf.getInt(24))
    assertEquals(24000, buf.getInt(40))
    assertTrue("Payload bytes should all be zero", wav.drop(44).all { it == 0.toByte() })
  }

  @Test
  fun `writeWavWithPauses and readPcmFromWav round-trip correctly`() {
    val tempFile = java.io.File.createTempFile("test_roundtrip", ".wav")
    try {
      val originalPcm = ShortArray(240) { (it * 50).toShort() }
      AudioDspProcessor.writeWavWithPauses(
        target = tempFile,
        pcm = originalPcm,
        sampleRate = 24000,
        prePauseMs = 10L, // 240 samples silence
        postPauseMs = 10L, // 240 samples silence
      )

      val parsed = AudioDspProcessor.readPcmFromWav(tempFile)
      org.junit.Assert.assertNotNull(parsed)
      assertEquals(24000, parsed!!.sampleRate)
      assertEquals(1, parsed.numChannels)
      // 240 pre + 240 audio + 240 post = 720 samples total
      assertEquals(720, parsed.pcm.size)

      // Verify pre-pause silence
      assertEquals(0.toShort(), parsed.pcm[0])
      assertEquals(0.toShort(), parsed.pcm[239])

      // Verify audio content in the middle
      assertEquals(originalPcm[100], parsed.pcm[240 + 100])
    } finally {
      tempFile.delete()
    }
  }

  @Test
  fun `applyBoundaryFadeToWavFile modifies file in place with faded endpoints`() {
    val tempFile = java.io.File.createTempFile("test_fade", ".wav")
    try {
      val originalPcm = ShortArray(1000) { 15000 }
      AudioDspProcessor.writeWavWithPauses(
        target = tempFile,
        pcm = originalPcm,
        sampleRate = 24000,
      )

      val success = AudioDspProcessor.applyBoundaryFadeToWavFile(tempFile, fadeDurationMs = 5)
      assertTrue("Expected boundary fade to succeed", success)

      val parsed = AudioDspProcessor.readPcmFromWav(tempFile)
      org.junit.Assert.assertNotNull(parsed)
      assertEquals(0.toShort(), parsed!!.pcm.first())
      assertEquals(0.toShort(), parsed.pcm.last())
      assertTrue(parsed.pcm[500] == 15000.toShort())
    } finally {
      tempFile.delete()
    }
  }

  @Test
  fun `resamplePcm aligns sample rates cleanly and keeps same rate untouched`() {
    val source = ShortArray(160) { idx -> (idx * 100).toShort() }
    val same = AudioDspProcessor.resamplePcm(source, sourceSampleRate = 24000, targetSampleRate = 24000)
    assertTrue(same === source)

    val upsampled = AudioDspProcessor.resamplePcm(source, sourceSampleRate = 16000, targetSampleRate = 24000)
    assertEquals(240, upsampled.size)
    assertEquals(source.first(), upsampled.first())
    assertEquals(source.last(), upsampled.last())
  }

  @Test
  fun `writeNormalizedFadedWav writes valid WAV with inline normalization and fade without mutating input`() {
    val tempFile = java.io.File.createTempFile("test_single_pass", ".wav")
    try {
      val source = ShortArray(2400) { idx -> if (idx % 2 == 0) 1500 else -1500 }
      val snapshot = source.copyOf()

      AudioDspProcessor.writeNormalizedFadedWav(
        target = tempFile,
        pcm = source,
        sampleRate = 24000,
        prePauseMs = 10L,
        postPauseMs = 10L,
        targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO,
        fadeDurationMs = 5,
      )

      // Source array must remain untouched (zero in-place mutation)
      assertTrue("Source PCM array should not be mutated", source.contentEquals(snapshot))

      val parsed = AudioDspProcessor.readPcmFromWav(tempFile)
      org.junit.Assert.assertNotNull(parsed)
      assertEquals(24000, parsed!!.sampleRate)
      // 240 pre-pause + 2400 audio + 240 post-pause
      assertEquals(2880, parsed.pcm.size)
      // Faded endpoints at audio boundaries must be zero
      assertEquals(0.toShort(), parsed.pcm[240])
      assertEquals(0.toShort(), parsed.pcm[240 + 2399])
      // Middle sample should be boosted without clipping
      val peak = parsed.pcm.maxOf { abs(it.toInt()) }
      assertTrue("Expected normalized peak in 4000..${AudioDspProcessor.MAX_PEAK_SHORT}, got $peak", peak in 4000..AudioDspProcessor.MAX_PEAK_SHORT)
    } finally {
      tempFile.delete()
    }
  }

  @Test
  fun `writeMultiSegmentWav with applyInlineDsp normalizes and fades combined sentence once without mutation`() {
    val tempFile = java.io.File.createTempFile("test_multi_inline", ".wav")
    try {
      val seg1 = ShortArray(1200) { idx -> if (idx % 2 == 0) 2000 else -2000 }
      val seg2 = ShortArray(1200) { idx -> if (idx % 2 == 0) 1200 else -1200 }
      val seg1Copy = seg1.copyOf()
      val seg2Copy = seg2.copyOf()

      AudioDspProcessor.writeMultiSegmentWav(
        target = tempFile,
        segments =
          listOf(
            AudioDspProcessor.PcmSegment(pcm = seg1),
            AudioDspProcessor.PcmSegment(pcm = seg2, pauseBeforeMs = 10L),
          ),
        sampleRate = 24000,
        applyInlineDsp = true,
      )

      assertTrue(seg1.contentEquals(seg1Copy))
      assertTrue(seg2.contentEquals(seg2Copy))

      val parsed = AudioDspProcessor.readPcmFromWav(tempFile)
      org.junit.Assert.assertNotNull(parsed)
      assertEquals(2640, parsed!!.pcm.size)
      // Outer combined sentence boundaries are faded to zero
      assertEquals(0.toShort(), parsed.pcm[0])
      assertEquals(0.toShort(), parsed.pcm[2639])
      // Interior segment boundaries remain un-faded (normalized once across the whole sentence)
      assertTrue("Interior end of seg1 should not fade to 0", abs(parsed.pcm[1199].toInt()) > 1000)
      assertTrue("Interior start of seg2 should not fade to 0", abs(parsed.pcm[1440].toInt()) > 1000)
    } finally {
      tempFile.delete()
    }
  }

  @Test
  fun `peak-safe limiter caps loud transient linearly at -4_0 dBFS headroom without clipping or distortion`() {
    val pcm = ShortArray(400) { idx -> if (idx == 10) 32000 else if (idx % 2 == 0) 1200 else -1200 }
    AudioDspProcessor.normalizeLoudness(pcm, targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO)

    // Linear peak-safe gain caps the 32000 spike to MAX_PEAK_SHORT (20643, ~0.63f) and scales body linearly.
    val maxSample = pcm.maxOf { abs(it.toInt()) }
    assertTrue(
      "Expected max peak <= ${AudioDspProcessor.MAX_PEAK_SHORT} (0.63f), got $maxSample",
      maxSample <= AudioDspProcessor.MAX_PEAK_SHORT,
    )
    assertTrue("Expected spike attenuated cleanly <= 20643, got ${pcm[10]}", pcm[10] in 20500..AudioDspProcessor.MAX_PEAK_SHORT)
    // Ratio between spike and body is preserved linearly (32000 / 1200 = 26.67).
    val ratio = pcm[10].toDouble() / abs(pcm[100].toInt()).toDouble()
    assertTrue("Expected linear dynamic ratio ~26.7, got $ratio", ratio in 25.5..27.8)
  }
}
