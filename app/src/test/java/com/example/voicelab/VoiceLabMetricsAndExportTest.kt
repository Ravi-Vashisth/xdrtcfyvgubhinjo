package com.example.voicelab

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.audio.AudioDspProcessor
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceLabMetricsAndExportTest {

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    context.getSharedPreferences(HumanRubricStore.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
  }

  @Test
  fun analyzerDetectsF0SilencesInternalPausesAndRawClipping() {
    val sr = 24_000
    val f0Target = 180.0
    fun sineSegmentSamples(durationMs: Int, amp: Float): FloatArray {
      val count = (sr * durationMs) / 1000
      return FloatArray(count) { i ->
        (amp * sin(2.0 * PI * f0Target * i / sr)).toFloat()
      }
    }

    val leadZero = FloatArray((sr * 300) / 1000)
    val part1 = sineSegmentSamples(durationMs = 600, amp = 0.5f)
    val internalGap = FloatArray((sr * 250) / 1000)
    val part2 = sineSegmentSamples(durationMs = 600, amp = 0.5f)
    val trailZero = FloatArray((sr * 400) / 1000)

    val combined = FloatArray(leadZero.size + part1.size + internalGap.size + part2.size + trailZero.size)
    var offset = 0
    leadZero.copyInto(combined, offset); offset += leadZero.size
    part1.copyInto(combined, offset); offset += part1.size
    internalGap.copyInto(combined, offset); offset += internalGap.size
    part2.copyInto(combined, offset); offset += part2.size
    trailZero.copyInto(combined, offset)

    // Inject 12 deliberate raw clipping overflows into raw pre-DSP buffer
    val rawWithClips = combined.copyOf()
    for (k in 0 until 12) {
      val idx = leadZero.size + 50 + k * 20
      rawWithClips[idx] = if (k % 2 == 0) 1.35f else -1.25f
    }

    val finalPcm = ShortArray(combined.size) { i ->
      (combined[i].coerceIn(-1f, 1f) * 20000f).roundToInt().toShort()
    }

    val m = VoiceMetricsAnalyzer.analyze(
      rawFloatSamples = rawWithClips,
      finalPcm = finalPcm,
      sampleRateHz = sr,
      wordCount = 6,
      droppedTokens = emptyList(),
      coldLoadMs = 120L,
      synthMs = 200L,
      ttfaMs = 180L,
    )

    assertEquals(12, m.clippedRawCount)
    assertEquals(MetricHealth.RED, m.clippingHealth)
    assertTrue("Expected pitch near 180 Hz, got ${m.pitchMedianHz}", abs(m.pitchMedianHz - 180f) <= 3.5f)
    assertTrue("Expected voiced ratio > 0.75, got ${m.voicedFrameRatio}", m.voicedFrameRatio > 0.75f)
    assertTrue("Expected steady F0 stdev < 0.5 st, got ${m.pitchStdevSemitones}", m.pitchStdevSemitones < 0.5f)
    assertTrue("Expected ~300ms leading silence, got ${m.leadingSilenceMs}", m.leadingSilenceMs in 280L..320L)
    assertTrue("Expected ~400ms trailing silence, got ${m.trailingSilenceMs}", m.trailingSilenceMs in 380L..420L)
    assertEquals(1, m.internalPauseCount)
    assertTrue("Expected ~250ms internal pause, got ${m.longestInternalPauseMs}", m.longestInternalPauseMs in 230L..270L)
    assertTrue("Expected SNR > 30 dB, got ${m.snrEstimateDb}", m.snrEstimateDb > 30f)
    assertTrue("Health score should be in 0..100", m.objectiveHealthScore in 0f..100f)
  }

  @Test
  fun humanRubricWeightsSumTo100AndPersistCleanly() {
    assertEquals(100, HumanRubricStore.CRITERIA.sumOf { it.weightPercent })

    val maxScores = HumanRubricStore.CRITERIA.associate { it.key to 5 }
    assertEquals(100.0f, HumanRubricStore.computeWeightedScore(maxScores), 0.01f)

    val minScores = HumanRubricStore.CRITERIA.associate { it.key to 1 }
    assertEquals(20.0f, HumanRubricStore.computeWeightedScore(minScores), 0.01f)

    val custom = mapOf(
      "naturalness" to 5,     // 20 * 5/5 = 20
      "pronunciation" to 4,   // 15 * 4/5 = 12
      "accent" to 4,          // 12 * 4/5 = 9.6
      "hinglish" to 5,        // 10 * 5/5 = 10
      "numbers_abbrev" to 3,  // 10 * 3/5 = 6
      "comfort" to 5,         // 10 * 5/5 = 10
      "pacing" to 4,          //  8 * 4/5 = 6.4
      "expressiveness" to 3,  //  5 * 3/5 = 3
      "cleanliness" to 5,     //  5 * 5/5 = 5
      "reliability" to 4,     //  5 * 4/5 = 4
    )
    // Sum = 20 + 12 + 9.6 + 10 + 6 + 10 + 6.4 + 3 + 5 + 4 = 86.0
    assertEquals(86.0f, HumanRubricStore.computeWeightedScore(custom), 0.01f)

    val entry = HumanRubricEntry(
      engineId = "mithi_edge",
      voiceId = "charvi",
      scores = custom,
      needsNativeEar = true,
      notes = "Great Hinglish rhythm",
      hasUserRatings = true,
    )
    HumanRubricStore.save(context, entry)

    val reloaded = HumanRubricStore.load(context, "mithi_edge", "charvi")
    assertTrue(reloaded.hasUserRatings)
    assertTrue(reloaded.needsNativeEar)
    assertEquals("Great Hinglish rhythm", reloaded.notes)
    assertEquals(86.0f, reloaded.weightedScore(), 0.01f)
  }

  @Test
  fun rfc4180CsvEscapingHandlesCommasQuotesAndNewlines() {
    assertEquals("plain", BakeoffResult.escapeCsv("plain"))
    assertEquals("\"hello, world\"", BakeoffResult.escapeCsv("hello, world"))
    assertEquals("\"say \"\"hi\"\"\"", BakeoffResult.escapeCsv("say \"hi\""))
    assertEquals("\"line1\nline2\"", BakeoffResult.escapeCsv("line1\nline2"))

    val sampleRow = BakeoffResult(
      engine = "kokoro",
      sentenceId = 1,
      bucket = BakeoffBenchmarkSuite.BUCKET_US_EN,
      voice = "af_heart",
      synthMs = 140L,
      ttfaMs = 140L,
      audioMs = 1200L,
      rtf = 0.117f,
      peakBeforeDsp = 0.55f,
      clippedRaw = 0,
      peakAfterDsp = 0.62f,
      rssMemMb = 180f,
      droppedTokens = listOf("?", "#"),
      wavPath = "/tmp/fake.wav",
      rawText = "Hello, \"world\"!",
      normalizedText = "Hello, world!",
      metrics = ObjectiveSentenceMetrics(audioMs = 1200L, objectiveHealthScore = 88.5f),
    )

    val headerCols = BakeoffResult.CSV_HEADER.split(',')
    assertEquals(37, headerCols.size)
    assertTrue(sampleRow.toCsvRow().contains("\"Hello, \"\"world\"\"!\""))

    val fullCsv = BlindTestPackExporter.buildScorecardCsv(
      results = listOf(sampleRow),
      rubrics = mapOf(
        ("kokoro" to "af_heart") to HumanRubricEntry(
          engineId = "kokoro",
          voiceId = "af_heart",
          notes = "Warm, crisp \"studio\" tone",
          hasUserRatings = true,
        ),
      ),
    )
    val lines = fullCsv.trim().lines()
    assertEquals(2, lines.size)
    assertTrue(lines[0].endsWith(",humanWeightedScore,needsNativeEar,humanNotes"))
    assertTrue(lines[1].contains("\"Warm, crisp \"\"studio\"\" tone\""))
  }

  @Test
  fun blindTestPackShufflesOpaqueLabelsAndZeroLeakageZipContainsAllArtifacts() = runTest {
    val candidates = listOf(
      "kokoro" to "af_heart",
      "mithi_edge" to "charvi",
      "indic_tiny_hi" to "hi_F",
      "phonon_en" to "default.bin",
    )
    val mapped = BlindTestPackExporter.createOpaqueLabelMap(candidates, Random(42))
    assertEquals(4, mapped.size)
    assertEquals(listOf("Voice_A", "Voice_B", "Voice_C", "Voice_D"), mapped.map { it.opaqueLabel })
    mapped.forEach { m ->
      assertFalse(m.opaqueLabel.contains("kokoro"))
      assertFalse(m.opaqueLabel.contains("mithi"))
      assertFalse(m.opaqueLabel.contains("charvi"))
      assertFalse(m.opaqueLabel.contains("phonon"))
    }

    // Write two real WAV files and export Blind Test Pack ZIP
    val wav1 = File(context.cacheDir, "test_blind_src_1.wav")
    val wav2 = File(context.cacheDir, "test_blind_src_2.wav")
    val pcm1 = ShortArray(4800) { i -> (8000.0 * sin(2.0 * PI * 190.0 * i / 24000)).roundToInt().toShort() }
    val pcm2 = ShortArray(4800) { i -> (4000.0 * sin(2.0 * PI * 210.0 * i / 24000)).roundToInt().toShort() }
    AudioDspProcessor.writeNormalizedFadedWav(wav1, pcm1, 24000)
    AudioDspProcessor.writeNormalizedFadedWav(wav2, pcm2, 24000)

    try {
      val results = listOf(
        BakeoffResult(
          engine = "kokoro",
          sentenceId = 1,
          bucket = BakeoffBenchmarkSuite.BUCKET_US_EN,
          voice = "af_heart",
          synthMs = 100L,
          ttfaMs = 100L,
          audioMs = 200L,
          rtf = 0.5f,
          peakBeforeDsp = 0.5f,
          clippedRaw = 0,
          peakAfterDsp = 0.6f,
          rssMemMb = 150f,
          droppedTokens = emptyList(),
          wavPath = wav1.absolutePath,
          rawText = "Sample sentence one.",
          normalizedText = "Sample sentence one.",
          metrics = ObjectiveSentenceMetrics(audioMs = 200L, rtf = 0.5f, objectiveHealthScore = 82f),
        ),
        BakeoffResult(
          engine = "mithi_edge",
          sentenceId = 1,
          bucket = BakeoffBenchmarkSuite.BUCKET_US_EN,
          voice = "charvi",
          synthMs = 150L,
          ttfaMs = 150L,
          audioMs = 200L,
          rtf = 0.75f,
          peakBeforeDsp = 0.4f,
          clippedRaw = 0,
          peakAfterDsp = 0.55f,
          rssMemMb = 210f,
          droppedTokens = emptyList(),
          wavPath = wav2.absolutePath,
          rawText = "Sample sentence one.",
          normalizedText = "Sample sentence one.",
          metrics = ObjectiveSentenceMetrics(audioMs = 200L, rtf = 0.75f, objectiveHealthScore = 79f),
        ),
      )

      val summaries = mapOf(
        ("kokoro" to "af_heart") to VoiceMetricsAnalyzer.summarizeSuite("kokoro", "af_heart", listOf(results[0])),
        ("mithi_edge" to "charvi") to VoiceMetricsAnalyzer.summarizeSuite("mithi_edge", "charvi", listOf(results[1])),
      )
      val rubrics = emptyMap<Pair<String, String>, HumanRubricEntry>()

      val exportRes = BlindTestPackExporter.exportZip(
        context = context,
        results = results,
        suiteSummaries = summaries,
        rubrics = rubrics,
        random = Random(7),
      ).getOrThrow()

      assertTrue(exportRes.zipFile.isFile)
      assertEquals(2, exportRes.clipCount)

      val entries = mutableMapOf<String, ByteArray>()
      ZipInputStream(exportRes.zipFile.inputStream()).use { zis ->
        while (true) {
          val e = zis.nextEntry ?: break
          entries[e.name] = zis.readBytes()
          zis.closeEntry()
        }
      }

      val requiredDocs = listOf(
        "native_rater_sheet.txt",
        "ground_truth.json",
        "scorecard_full.csv",
        "summary_leaderboard.md",
        "whisper_eval.py",
        "ANSWER_KEY_DO_NOT_SHARE.txt",
      )
      requiredDocs.forEach { doc ->
        assertTrue("Missing ZIP entry: $doc", entries.containsKey(doc))
      }

      val clipNames = entries.keys.filter { it.startsWith("clips/") }
      assertEquals(2, clipNames.size)
      clipNames.forEach { clipPath ->
        assertTrue(clipPath.matches(Regex("""clips/Voice_[A-Z]_us_en_1\.wav""")))
        assertFalse(clipPath.contains("kokoro"))
        assertFalse(clipPath.contains("mithi"))
        assertFalse(clipPath.contains("af_heart"))
        assertFalse(clipPath.contains("charvi"))
      }

      val raterSheet = entries.getValue("native_rater_sheet.txt").toString(Charsets.UTF_8)
      assertFalse(raterSheet.contains("kokoro"))
      assertFalse(raterSheet.contains("mithi_edge"))
      assertFalse(raterSheet.contains("af_heart"))
      assertFalse(raterSheet.contains("charvi"))

      val gtJson = JSONObject(entries.getValue("ground_truth.json").toString(Charsets.UTF_8))
      assertEquals(2, gtJson.getJSONArray("clips").length())

      val answerKey = entries.getValue("ANSWER_KEY_DO_NOT_SHARE.txt").toString(Charsets.UTF_8)
      assertTrue(answerKey.contains("kokoro"))
      assertTrue(answerKey.contains("mithi_edge"))

      exportRes.zipFile.delete()
    } finally {
      wav1.delete()
      wav2.delete()
    }
  }
}
