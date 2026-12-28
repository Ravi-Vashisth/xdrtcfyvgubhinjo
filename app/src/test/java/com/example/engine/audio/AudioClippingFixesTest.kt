package com.example.engine.audio

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.SessionTraceLogger
import com.example.ui.theme.VoiceEqPreset
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioClippingFixesTest {

  private lateinit var app: Application
  private lateinit var logFile: File

  @Before
  fun setUp() {
    app = ApplicationProvider.getApplicationContext()
    logFile = File(app.cacheDir, "audio_clipping_trace_${System.nanoTime()}.txt")
    SessionTraceLogger.resetForTests()
    SessionTraceLogger.setTestLogFile(logFile)
  }

  @After
  fun tearDown() {
    SessionTraceLogger.resetForTests()
    runCatching { logFile.delete() }
  }

  @Test
  fun matchRmsAndCrossfade_capsPeakAtMinus1_5DbfsWithoutHardClipping() {
    val router = VoiceEngineRouter(app)
    try {
      val sampleRate = 24000
      // Quiet RMS clip with one tall consonant transient peak (~22000).
      // Pairing with a loud clip asks for >2.0x RMS boost, which previously hard-clipped past 32767.
      val quietWithPeak = ShortArray(4800) { i ->
        if (i == 2400) 22000 else if (i % 2 == 0) 1500 else -1500
      }
      val loudClip = ShortArray(4800) { i ->
        (20000.0 * sin(2.0 * PI * 440.0 * i / sampleRate)).roundToInt().toShort()
      }

      val matched =
        router.matchRmsAndCrossfade(
          listOf(
            AudioDspProcessor.PcmSegment(quietWithPeak),
            AudioDspProcessor.PcmSegment(loudClip, pauseBeforeMs = 40L),
          ),
          sampleRate = sampleRate,
        )

      assertEquals(2, matched.size)
      val maxAllowedShort = (0.635f * 32767f).roundToInt()
      for ((idx, seg) in matched.withIndex()) {
        val peakShort = seg.pcm.maxOf { abs(it.toInt()) }
        val peakNorm = peakShort / 32767f
        val clippedCount = seg.pcm.count { abs(it.toInt()) >= Short.MAX_VALUE.toInt() - 1 }
        assertTrue(
          "Segment $idx exceeded 0.635f ceiling: peak=$peakNorm ($peakShort > $maxAllowedShort)",
          peakShort <= maxAllowedShort,
        )
        assertEquals("Segment $idx must have 0 hard-clipped samples", 0, clippedCount)
        assertTrue("Segment $idx should fade cleanly near zero at start", abs(seg.pcm.first().toInt()) <= 16)
        assertTrue("Segment $idx should fade cleanly near zero at end", abs(seg.pcm.last().toInt()) <= 16)
      }
    } finally {
      router.close()
    }
  }

  @Test
  fun floatToPcm16_handlesOutOfRangeAndNonFiniteSafelyWithoutWraparound() {
    val samples = FloatArray(100) { i ->
      when (i) {
        0 -> 1.5f
        1 -> -1.5f
        2 -> Float.NaN
        3 -> Float.POSITIVE_INFINITY
        4 -> Float.NEGATIVE_INFINITY
        else -> 0.25f * sin(2.0 * PI * i / 20.0).toFloat()
      }
    }

    val result = KokoroOrtEngine.convertFloatSamplesToPcmWithStats(samples)
    assertNotNull(result)
    val conv = result!!

    // NaN / +/-Infinity must become exact 0 (never wrap around).
    assertEquals(0.toShort(), conv.pcm[2])
    assertEquals(0.toShort(), conv.pcm[3])
    assertEquals(0.toShort(), conv.pcm[4])

    // 1.5f and -1.5f must keep polarity and sit at <= 0.63f headroom (never wrap to opposite sign),
    // while clippedCount accurately reports the 2 raw pre-gain samples exceeding 1.0f.
    assertTrue("Expected positive peak for +1.5f, got ${conv.pcm[0]}", conv.pcm[0] > 0)
    assertTrue("Expected negative peak for -1.5f, got ${conv.pcm[1]}", conv.pcm[1] < 0)
    assertTrue("Expected peak <= 0.635f, got ${conv.peak}", conv.peak <= 0.635f)
    assertEquals(2, conv.clippedCount)

    val maxShort = conv.pcm.maxOf { abs(it.toInt()) }
    assertTrue("PCM16 peak $maxShort must stay <= ${AudioDspProcessor.MAX_PEAK_SHORT}", maxShort <= AudioDspProcessor.MAX_PEAK_SHORT)
  }

  @Test
  fun trimSubSpanSilence_preservesLowAmplitudeConsonantTailsAndFadesSmoothly() {
    val sampleRate = 24000
    val leadingSilence = 4800 // 200 ms
    val vowel = 2400 // 100 ms loud speech
    val consonantTail = 1200 // 50 ms quiet 's'/'sh'/'f' tail (~130 amplitude, below old 180 threshold!)
    val trailingSilence = 7200 // 300 ms
    val total = leadingSilence + vowel + consonantTail + trailingSilence
    val pcm = ShortArray(total)
    for (i in 0 until vowel) {
      pcm[leadingSilence + i] = 9000
    }
    for (i in 0 until consonantTail) {
      pcm[leadingSilence + vowel + i] = if (i % 2 == 0) 130 else -130
    }

    val trimmed = VoiceEngineRouter.trimSubSpanSilence(pcm, sampleRate)
    assertTrue("Trimmed audio should be shorter than heavily padded input", trimmed.size < pcm.size)
    // Expect ~50ms margin + 100ms vowel + 50ms consonant tail + ~50ms margin ≈ 6000 samples (250ms).
    assertTrue("Consonant tail must be preserved in trimmed length: ${trimmed.size}", trimmed.size >= 5900)
    // Boundary samples must taper smoothly near zero (no step click).
    assertEquals(0.toShort(), trimmed.first())
    assertEquals(0.toShort(), trimmed.last())
  }

  @Test
  fun dcOffsetRemoval_centersBothFloatAndPcmPipelinesAndLogsPeakMetrics() {
    // 1. Float pipeline DC removal: constant +0.20 DC offset around +-0.30 AC wave
    val floatWithDc = FloatArray(1000) { i ->
      0.20f + if (i % 2 == 0) 0.30f else -0.30f
    }
    val conv = KokoroOrtEngine.convertFloatSamplesToPcmWithStats(floatWithDc)!!
    assertTrue("Expected DC offset detected (~0.20f), got ${conv.dcOffset}", conv.dcOffset in 0.18f..0.22f)
    val floatPostMean = conv.pcm.map { it.toDouble() }.average()
    assertTrue("Post-removal PCM mean should be near 0, got $floatPostMean", abs(floatPostMean) < 20.0)
    assertEquals(0, conv.clippedCount)

    // 2. PCM pipeline DC removal: constant +6000 DC offset around +-2000 AC wave
    val pcmWithDc = ShortArray(1000) { i ->
      (6000 + if (i % 2 == 0) 2000 else -2000).toShort()
    }
    AudioDspProcessor.normalizeLoudness(pcmWithDc, targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO)
    val pcmPostMean = pcmWithDc.map { it.toDouble() }.average()
    assertTrue("Expected PCM DC mean centered near 0, got $pcmPostMean", abs(pcmPostMean) < 20.0)
    assertTrue(pcmWithDc.maxOf { abs(it.toInt()) } <= AudioDspProcessor.MAX_PEAK_SHORT)

    // 3. SessionTraceLogger emits peak= and clipped= fields cleanly on [TTS] synth
    SessionTraceLogger.setEnabled(true, app, voicePackSummary = "ready(speakers=53)")
    SessionTraceLogger.tts(
      chunkIndex = 1,
      voiceId = "sid:3",
      style = "NARRATOR",
      speed = 1.0f,
      lang = "en",
      rawText = "Hello",
      normalizedText = "Hello",
      droppedChars = "",
      tokenCount = 5,
      threads = 2,
      synthMs = 90L,
      audioMs = 800L,
      rtf = 0.11f,
      cacheStatus = "miss",
      peak = conv.peak,
      clipped = conv.clippedCount,
    )
    SessionTraceLogger.flush()

    val logText = logFile.readText(Charsets.UTF_8)
    assertTrue("Expected peak=0.30 in trace log: $logText", logText.contains("peak=0.30"))
    assertTrue("Expected clipped=0 in trace log: $logText", logText.contains("clipped=0"))
  }

  @Test
  fun voiceEqPreset_capsPositiveBoostInsideHeadroomBudget() {
    val minMb: Short = -1500
    val maxMb: Short = 1500
    val freqs = listOf(60, 120, 230, 500, 910, 1800, 3000, 3600, 8000, 14000)
    for (f in freqs) {
      assertEquals(0.toShort(), VoiceEqPreset.NATURAL.targetBandLevelMb(f, minMb, maxMb))
      assertTrue(
        "WARM boost at ${f}Hz must be <= +150 mB (+1.5 dB)",
        VoiceEqPreset.WARM.targetBandLevelMb(f, minMb, maxMb) <= 150,
      )
      assertTrue(
        "CLEAR_VOICE boost at ${f}Hz must be <= +150 mB (+1.5 dB)",
        VoiceEqPreset.CLEAR_VOICE.targetBandLevelMb(f, minMb, maxMb) <= 150,
      )
    }
  }
}
