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
      engine = "mesm_tts",
      sentenceId = 1,
      bucket = BakeoffBenchmarkSuite.BUCKET_US_EN,
      voice = "wren",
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
        ("mesm_tts" to "wren") to HumanRubricEntry(
          engineId = "mesm_tts",
          voiceId = "wren",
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
      "mesm_tts" to "wren",
      "mithi_edge" to "charvi",
      "mesm_tts" to "bryony",
    )
    val mapped = BlindTestPackExporter.createOpaqueLabelMap(candidates, Random(42))
    assertEquals(3, mapped.size)
    assertEquals(listOf("Voice_A", "Voice_B", "Voice_C"), mapped.map { it.opaqueLabel })
    mapped.forEach { m ->
      assertFalse(m.opaqueLabel.contains("mesm"))
      assertFalse(m.opaqueLabel.contains("mithi"))
      assertFalse(m.opaqueLabel.contains("charvi"))
      assertFalse(m.opaqueLabel.contains("wren"))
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
          engine = "mesm_tts",
          sentenceId = 1,
          bucket = BakeoffBenchmarkSuite.BUCKET_US_EN,
          voice = "wren",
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
        ("mesm_tts" to "wren") to VoiceMetricsAnalyzer.summarizeSuite("mesm_tts", "wren", listOf(results[0])),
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
        "CLIP_INDEX.txt",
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
        assertFalse(clipPath.contains("mesm"))
        assertFalse(clipPath.contains("mithi"))
        assertFalse(clipPath.contains("wren"))
        assertFalse(clipPath.contains("charvi"))
      }

      val labeledClipNames = entries.keys.filter { it.startsWith("labeled_clips/") }.sorted()
      assertEquals(
        listOf(
          "labeled_clips/mesm_tts__wren__US_EN__S1.wav",
          "labeled_clips/mithi_edge__charvi__US_EN__S1.wav",
        ),
        labeledClipNames,
      )
      labeledClipNames.forEach { labeledPath ->
        val wavBytes = entries.getValue(labeledPath)
        assertEquals("RIFF", String(wavBytes, 0, 4, Charsets.US_ASCII))
      }

      val clipIndex = entries.getValue("CLIP_INDEX.txt").toString(Charsets.UTF_8)
      assertTrue(clipIndex.contains("model | voice | accent/bucket | sentence"))
      assertTrue(clipIndex.contains("mesm_tts | wren | US_EN | S1 | labeled_clips/mesm_tts__wren__US_EN__S1.wav"))
      assertTrue(clipIndex.contains("mithi_edge | charvi | US_EN | S1 | labeled_clips/mithi_edge__charvi__US_EN__S1.wav"))

      val raterSheet = entries.getValue("native_rater_sheet.txt").toString(Charsets.UTF_8)
      assertFalse(raterSheet.contains("mesm_tts"))
      assertFalse(raterSheet.contains("mithi_edge"))
      assertFalse(raterSheet.contains("wren"))
      assertFalse(raterSheet.contains("charvi"))

      val gtJsonStr = entries.getValue("ground_truth.json").toString(Charsets.UTF_8)
      assertFalse(gtJsonStr.contains("mesm_tts"))
      assertFalse(gtJsonStr.contains("mithi_edge"))
      val gtJson = JSONObject(gtJsonStr)
      assertEquals(2, gtJson.getJSONArray("clips").length())

      val answerKey = entries.getValue("ANSWER_KEY_DO_NOT_SHARE.txt").toString(Charsets.UTF_8)
      assertTrue(answerKey.contains("mesm_tts"))
      assertTrue(answerKey.contains("mithi_edge"))

      exportRes.zipFile.delete()
    } finally {
      wav1.delete()
      wav2.delete()
    }
  }

  @Test
  fun catalogContainsAllFiveVoiceLabEnginesAndNormalizationStripsQuotes() {
    assertEquals(
      listOf("mesm_tts", "ninada", "vachik_spanda_hi", "vachik_spanda_en", "mithi_edge"),
      VoiceLabCatalog.ENGINE_SPECS.map { it.id },
    )
    val s1 = BakeoffBenchmarkSuite.ALL_SENTENCES.first { it.id == 1 }
    val normalized = BakeoffBenchmarkSuite.normalizeSentence(s1, "mesm_tts")
    assertFalse("Normalization should strip quotes: $normalized", normalized.contains("\""))
  }

  @Test
  fun mithiFrontendMatrasNuktaTitleCaseAndTopP() {
    assertEquals(
      "आज ओले ो ौ ॉ",
      com.example.voicelab.engines.MithiFrontend.fixMatras("अाज अोले ाे ाै ाॉ"),
    )
    assertEquals(
      "ज़रूर और काग़ज़ लेकिन ज़रूरत",
      com.example.voicelab.engines.MithiFrontend.restoreNukta("जरूर और कागज लेकिन ज़रूरत"),
    )
    assertEquals(
      "Nasa and Nato vs RBI and BRICS and KYC",
      com.example.voicelab.engines.MithiFrontend.applyMayaTitleCase("NASA and NATO vs RBI and BRICS and KYC"),
    )
    val picked = com.example.voicelab.engines.MithiDepthMlp.sampleLogits(
      logits = floatArrayOf(10f, 0f, -10f),
      temp = 0.7f,
      topP = 0.5f,
      rng = java.util.Random(0L),
    )
    assertEquals(0, picked)
  }

  @Test
  fun exactClipMeanRemovesDcBias() {
    val biased = floatArrayOf(0.25f, -0.15f, 0.35f, 0.15f) // mean = +0.15f
    val zeroMean = VoiceMetricsAnalyzer.removeExactClipMean(biased)
    assertEquals(0.0, zeroMean.map { it.toDouble() }.average(), 1e-5)
  }

  @Test
  fun mithiEdgeCapsToAllowedEightVoicesAndRejectsSiddhant() = runTest {
    val allowed = com.example.voicelab.engines.MithiEdgeEngine.ALLOWED_VOICES
    assertEquals(8, allowed.size)
    assertFalse("siddhant" in allowed)
    assertFalse("jahnavi" in allowed)
    assertEquals(
      com.example.voicelab.engines.MithiEdgeEngine.TOP_PICKS,
      allowed.take(com.example.voicelab.engines.MithiEdgeEngine.TOP_PICKS.size),
    )

    val tempDir = File(context.cacheDir, "mithi_voice_cap_test")
    tempDir.mkdirs()
    val allTen = listOf(
      "siddhant",
      "jahnavi",
      "vasant",
      "nakul",
      "malini",
      "ahana",
      "anirban",
      "vaidehi",
      "satvik",
      "charvi",
    )
    val voicesJson = JSONObject().apply {
      allTen.forEachIndexed { idx, name ->
        put(name, org.json.JSONArray(listOf(idx.toDouble(), 0.1, 0.2)))
      }
    }
    val voicesFile = File(tempDir, "voices.json")
    voicesFile.writeText(voicesJson.toString())

    val tmpUnpacked = File(tempDir, "unpacked")
    try {
      assertEquals(allowed, com.example.voicelab.engines.MithiEdgeEngine.listVoices(tempDir))
      assertEquals(allowed, com.example.voicelab.engines.MithiEdgeEngine.parseVoicesJson(voicesFile).keys.toList())

      val engine = com.example.voicelab.engines.MithiEdgeEngine(context, tmpUnpacked)
      var rejectedSiddhant = false
      try {
        engine.synthesize("hello", "siddhant", "en-US")
      } catch (_: IllegalArgumentException) {
        rejectedSiddhant = true
      }
      assertTrue("MithiEdgeEngine must reject siddhant with IllegalArgumentException", rejectedSiddhant)

      var rejectedJahnavi = false
      try {
        engine.synthesize("hello", "jahnavi", "en-US")
      } catch (_: IllegalArgumentException) {
        rejectedJahnavi = true
      }
      assertTrue("MithiEdgeEngine must reject jahnavi with IllegalArgumentException", rejectedJahnavi)
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun mithiClauseSplittingDcRemovalAndLinearHeadroomBehaveCorrectly() {
    val longSentence =
      "Every morning, the quiet lane echoed with footsteps past the bakery — while warm mist drifted gently over the canal and stone tower behind us."
    val chunks = com.example.voicelab.engines.MithiEdgeEngine.splitTextIntoChunks(longSentence, maxChars = 140, sampleRateHz = 24_000)
    assertTrue("Oversized sentence >120 chars should split at clause punctuation", chunks.size >= 2)
    assertEquals("Clause pause should be 60ms (1440 samples)", 1440, chunks.first().pauseAfterSamples)
    assertEquals("Final sentence pause should be 150ms (3600 samples)", 3600, chunks.last().pauseAfterSamples)

    // Verify DC removal strips Mithi's +0.028 floor cleanly
    val biased = FloatArray(1000) { i -> 0.028f + 0.3f * sin(2.0 * PI * 180.0 * i / 24_000.0).toFloat() }
    val centered = com.example.voicelab.engines.DebugAudioPolish.removeDcOffset(biased)
    assertEquals(0.0, centered.map { it.toDouble() }.average(), 1e-4)

    // Verify linear headroom scales only above 0.88f -> 0.85f (no 0.55f tanh compression)
    val hotLinear = FloatArray(2400) { i ->
      val env = if (i == 1200) 1.5f else if (i == 1100) 0.75f else 0.2f
      if (i % 2 == 0) env else -env
    }
    val polished = com.example.voicelab.engines.MithiEdgeEngine.postProcessCombinedAudio(hotLinear, sampleRateHz = 24_000)
    assertEquals(0.85f, polished.maxOf { abs(it) }, 1e-3f)
    assertEquals("0.75 vs 1.5 must scale linearly", 0.5f, abs(polished[1100]) / abs(polished[1200]), 1e-3f)
  }

  @Test
  fun mesmTokenizerJsonAndChunkingWorkCorrectly() {
    val hfStyleJson = """{"model":{"vocab":{"$":0," ":1,"a":2,"b":3,"ə":4}}}"""
    val vocab = com.example.voicelab.engines.MesmTtsEngine.parseTokenizerJson(hfStyleJson)
    assertEquals(5, vocab.size)
    assertEquals(0L, vocab["$"])
    assertEquals(4L, vocab["ə"])

    val flatStyleJson = """{"$":0,"h":10,"i":11}"""
    val flatVocab = com.example.voicelab.engines.MesmTtsEngine.parseTokenizerJson(flatStyleJson)
    assertEquals(10L, flatVocab["h"])

    val (ids, dropped) = com.example.voicelab.engines.MesmTtsEngine.encodeIpaToIds("abə?", vocab)
    assertEquals(listOf(2L, 3L, 4L), ids.toList())
    assertEquals(listOf("?"), dropped)

    val bigIds = LongArray(600) { (it % 4 + 1).toLong() }
    val chunks = com.example.voicelab.engines.MesmTtsEngine.chunkTokenIds(bigIds, padTokenId = 0L, maxPayloadTokens = 510)
    assertEquals(2, chunks.size)
    assertEquals(512, chunks[0].size)
    assertEquals(0L, chunks[0].first())
    assertEquals(0L, chunks[0].last())
    assertEquals(92, chunks[1].size)

    // Verify Mesm polishChunk removes DC offset and trims trailing silence > 200ms -> 140ms
    val sr = 1000
    val raw = FloatArray(700) { i ->
      val dc = 0.05f
      when {
        i < 100 -> dc // 100ms lead silence (>60ms -> 30ms)
        i in 100 until 300 -> dc + 0.4f * sin(2.0 * PI * 100.0 * i / sr).toFloat()
        else -> dc // 400ms trailing silence (>200ms -> 140ms)
      }
    }
    val polished = com.example.voicelab.engines.MesmTtsEngine.polishChunk(raw, sampleRateHz = sr)
    // Expect ~30ms lead + 200ms speech + 140ms trail = 370ms (allowing minor zero-crossing samples around sine)
    assertTrue("Expected lead+trail trim near 370ms, got ${polished.size}", polished.size in 355..385)
    assertEquals(0.0f, polished.first(), 1e-3f)
    assertEquals(0.0f, polished.last(), 1e-3f)
  }

  @Test
  fun debugHinglishHelperTransliteratesMixedHinglishWithZeroDroppedNinadaTokens() {
    val samples = listOf(
      "S23: आज client के साथ Zoom call है और GST तथा RBI की PDF report तैयार करनी है।",
      "S24: इस quarter का revenue और profit budget के हिसाब से सही है।",
      "S27: RBI's नई policy और GST दरों पर client की राय पढ़ें।",
      "S29: कृपया marketing deck और PDF upload कर दो।",
    )
    val asciiLetterRe = Regex("""[A-Za-z]""")

    val rbiPossessive = com.example.voicelab.engines.DebugHinglishDevanagariHelper
      .transliterateResidualLatinToDevanagari("RBI's", books = null)
    assertEquals("आर बी आईज़", rbiPossessive)

    val rbiCurlyPossessive = com.example.voicelab.engines.DebugHinglishDevanagariHelper
      .transliterateResidualLatinToDevanagari("RBI’s", books = null)
    assertEquals("आर बी आईज़", rbiCurlyPossessive)

    for (sample in samples) {
      val converted = com.example.voicelab.engines.DebugHinglishDevanagariHelper
        .transliterateResidualLatinToDevanagari(sample.substringAfter(": "), books = null)
      assertFalse("Expected zero ASCII letters in: $converted", asciiLetterRe.containsMatchIn(converted))

      val cleaned = com.example.voicelab.engines.NinadaEngine.cleanStudioText(converted, lang = "hi")
      val (_, dropped) = com.example.voicelab.engines.NinadaEngine.encodeCleanedText(
        cleaned = cleaned,
        charToId = com.example.voicelab.engines.NinadaEngine.HI_CHAR_TO_ID,
        padId = com.example.voicelab.engines.NinadaEngine.HI_PAD_ID,
      )
      assertEquals("Expected 0 dropped Ninada HI tokens for '$sample' -> '$cleaned'", emptyList<String>(), dropped)
    }
  }

  @Test
  fun ninadaSplitClausesPreservesInitialsAndCommonAbbreviations() {
    val doctorLine = "In the nineteen nineties, Doctor R. K. Sharma lived near Saint Joseph's Hospital."
    val doctorClauses = com.example.voicelab.engines.NinadaEngine.splitClauses(doctorLine)
    assertEquals(listOf(doctorLine), doctorClauses)

    val multiSentence = "A. P. J. Abdul Kalam visited St. Joseph's School. The lecture began."
    val split = com.example.voicelab.engines.NinadaEngine.splitClauses(multiSentence)
    assertEquals(
      listOf("A. P. J. Abdul Kalam visited St. Joseph's School.", "The lecture began."),
      split,
    )

    val collapsed = com.example.voicelab.engines.NinadaEngine.normalizeEnglishText("Dr. R. K. Sharma")
    assertFalse("Expected initial periods collapsed in: $collapsed", collapsed.contains("."))
  }

  @Test
  fun vachikEnglishIpaToTokensHandlesOEAWithoutDroppingTokens() {
    val (stdTokens, stdDropped) = com.example.voicelab.engines.VachikSpandaEngine.englishIpaToTokens(
      ipa = "o O e a",
      indian = false,
    )
    assertEquals(emptyList<String>(), stdDropped)
    assertTrue(stdTokens.contains("en_O"))
    assertTrue(stdTokens.contains("en_ɛ"))
    assertTrue(stdTokens.contains("en_ɑ"))

    val (inTokens, inDropped) = com.example.voicelab.engines.VachikSpandaEngine.englishIpaToTokens(
      ipa = "o O e a",
      indian = true,
    )
    assertEquals(emptyList<String>(), inDropped)
    assertTrue(inTokens.contains("oo"))
    assertTrue(inTokens.contains("en_ɛ"))
    assertTrue(inTokens.contains("aa"))
  }
}
