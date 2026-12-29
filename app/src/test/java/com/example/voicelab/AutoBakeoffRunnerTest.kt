package com.example.voicelab

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.example.engine.audio.AudioDspProcessor
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutoBakeoffRunnerTest {

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    context.cacheDir.listFiles()
      ?.filter { it.name.startsWith("auto_bakeoff_report_") || it.name.startsWith("auto_test_wav_") }
      ?.forEach { it.delete() }
  }

  @Test
  fun defaultVoicePresetAndTaskPlanningAvoidIrrelevantCombos() {
    val harness = VoiceLabHarness(context)
    try {
      val preset = AutoBakeoffRunner.defaultVoicePreset(context, harness)

      assertEquals(8, BakeoffBenchmarkSuite.sentencesFor(BenchmarkMode.QUICK).size)
      assertEquals(30, BakeoffBenchmarkSuite.sentencesFor(BenchmarkMode.DEEP).size)
      assertTrue(BakeoffBenchmarkSuite.isEnduranceSentence(8))
      assertTrue(BakeoffBenchmarkSuite.isEnduranceSentence(14))
      assertTrue(BakeoffBenchmarkSuite.isEnduranceSentence(22))
      assertFalse(BakeoffBenchmarkSuite.isEnduranceSentence(1))

      val kokoroSelected = preset.filter { it.engineId == "kokoro" && it.selected }
      assertEquals(
        listOf(
          "af_heart",
          "af_bella",
          "am_fenrir",
          "bf_emma",
          "bm_george",
          "hf_beta",
          "hf_alpha",
          "blend_hinglish_smooth",
        ),
        kokoroSelected.map { it.voiceKey },
      )
      val kokoroQuick = AutoBakeoffRunner.planTasksForEngine("kokoro", BenchmarkMode.QUICK, kokoroSelected)
      assertEquals(16, kokoroQuick.size) // (3 US + 2 UK + 2 HI + 1 Hinglish) * 2
      assertTrue(kokoroQuick.all { (v, s) -> v.categoryFilter?.contains(s.bucket) == true })
      val kokoroDeep = AutoBakeoffRunner.planTasksForEngine("kokoro", BenchmarkMode.DEEP, kokoroSelected)
      assertEquals(60, kokoroDeep.size) // 3*8 + 2*6 + 2*8 + 1*8

      val phononAll = preset.filter { it.engineId == "phonon_en" }
      assertEquals(
        listOf("LMDIYE0Oa377Qh6Z.bin", "NbpkqMVS3CJeq2j8.bin", "default.bin"),
        phononAll.map { it.voiceKey },
      )
      val phononSelected = phononAll.filter { it.selected }.take(1)
      val phononQuick = AutoBakeoffRunner.planTasksForEngine("phonon_en", BenchmarkMode.QUICK, phononSelected)
      assertEquals(4, phononQuick.size)
      assertTrue(
        phononQuick.all { (_, s) ->
          s.bucket == BakeoffBenchmarkSuite.BUCKET_US_EN || s.bucket == BakeoffBenchmarkSuite.BUCKET_UK_EN
        },
      )

      val indicSelected = preset.filter { it.engineId == "indic_tiny_hi" && it.selected }
      assertEquals(listOf("hi_F", "hi_M"), indicSelected.map { it.voiceKey })
      val indicQuick = AutoBakeoffRunner.planTasksForEngine("indic_tiny_hi", BenchmarkMode.QUICK, indicSelected)
      assertEquals(8, indicQuick.size) // 2 voices * (2 PURE_HI + 2 HINGLISH)
      assertEquals(32, AutoBakeoffRunner.planTasksForEngine("indic_tiny_hi", BenchmarkMode.DEEP, indicSelected).size)
      assertTrue(
        indicQuick.all { (_, s) ->
          s.bucket == BakeoffBenchmarkSuite.BUCKET_PURE_HI || s.bucket == BakeoffBenchmarkSuite.BUCKET_HINGLISH
        },
      )

      val mithiSelected = preset.filter { it.engineId == "mithi_edge" && it.selected }
      assertEquals(listOf("charvi", "satvik"), mithiSelected.map { it.voiceKey })
      val mithiQuick = AutoBakeoffRunner.planTasksForEngine("mithi_edge", BenchmarkMode.QUICK, mithiSelected)
      assertEquals(16, mithiQuick.size) // 2 voices * 8 sentences across all 4 categories
      assertEquals(60, AutoBakeoffRunner.planTasksForEngine("mithi_edge", BenchmarkMode.DEEP, mithiSelected).size)
    } finally {
      harness.close()
    }
  }

  @Test
  fun autoReportMarkdownIncludesWinnersMetricsAndAllRedFlags() {
    val wavA = writeSineWav("auto_test_wav_a.wav", freqHz = 190.0)
    val wavB = writeSineWav("auto_test_wav_b.wav", freqHz = 140.0)

    val rowOk = makeSampleResult(
      engine = "kokoro",
      voice = "af_heart",
      sentenceId = 1,
      bucket = BakeoffBenchmarkSuite.BUCKET_US_EN,
      wavFile = wavA,
      clippedRaw = 0,
      longestPauseMs = 150L,
      droppedTokens = emptyList(),
      durationOutlier = false,
      snrDb = 32f,
      score = 92f,
      rtf = 0.25f,
    )
    val rowFlagged = makeSampleResult(
      engine = "mithi_edge",
      voice = "charvi",
      sentenceId = 7,
      bucket = BakeoffBenchmarkSuite.BUCKET_UK_EN,
      wavFile = wavB,
      clippedRaw = 4,
      longestPauseMs = 820L,
      droppedTokens = listOf("₹"),
      durationOutlier = true,
      snrDb = 24f,
      score = 68f,
      rtf = 0.65f,
    )
    val rowErr = rowOk.copy(
      engine = "indic_tiny_hi",
      voice = "hi_F",
      sentenceId = 13,
      bucket = BakeoffBenchmarkSuite.BUCKET_PURE_HI,
      audioMs = 0L,
      wavPath = "",
      error = "IllegalStateException: test failure",
    )

    val engineRecords = listOf(
      EngineRunRecord(
        engineId = "kokoro",
        displayName = "Kokoro-82M",
        status = "COMPLETED",
        voicesRun = listOf("af_heart"),
        okCount = 1,
        coldLoadMs = 310L,
        warmupMs = 420L,
        cooldownWaitedMs = 0L,
        rssBeforeLoadMb = 120f,
        rssAfterLoadMb = 340f,
        rssAfterCloseMb = 135f,
        detDurationDiffMs = 0L,
        detRmsDiffDb = 0.0f,
      ),
      EngineRunRecord(
        engineId = "phonon_en",
        displayName = "Phonon 31M EN",
        status = "SKIPPED_NOT_INSTALLED",
      ),
      EngineRunRecord(
        engineId = "mithi_edge",
        displayName = "Mithi Edge",
        status = "COMPLETED",
        voicesRun = listOf("charvi"),
        okCount = 1,
        coldLoadMs = 640L,
        warmupMs = 700L,
        cooldownWaitedMs = 4000L,
        rssBeforeLoadMb = 130f,
        rssAfterLoadMb = 290f,
        rssAfterCloseMb = 165f, // 35 MB delta > 25 MB red flag
      ),
    )

    val snap = DeviceSnapshot(
      deviceModel = "Pixel Test",
      apiLevel = 34,
      androidRelease = "14",
      cpuCores = 8,
      totalRamMb = 4096,
      availRamMb = 2048,
      isLowRam = false,
      batteryPct = 88,
      isCharging = true,
      thermalStatus = "NONE",
      timestampUtc = "2026-12-28 20:00:00 UTC",
      ortVersion = "1.32.0",
    )

    val rowEndurance = makeSampleResult(
      engine = "kokoro",
      voice = "af_heart",
      sentenceId = 8,
      bucket = BakeoffBenchmarkSuite.BUCKET_US_EN,
      wavFile = wavA,
      clippedRaw = 0,
      longestPauseMs = 240L,
      droppedTokens = emptyList(),
      durationOutlier = false,
      snrDb = 33f,
      score = 94f,
      rtf = 0.22f,
    )
    val md = AutoBakeoffRunner.buildAutoReportMarkdown(
      results = listOf(rowOk, rowEndurance, rowFlagged, rowErr),
      engineRecords = engineRecords,
      mode = BenchmarkMode.DEEP,
      cancelled = false,
      totalElapsedMs = 95_000L,
      startSnapshot = snap,
      endSnapshot = snap.copy(batteryPct = 85),
      clipPathByKey = mapOf(Triple("kokoro", "af_heart", 8) to "clips/Voice_A_us_en_8_endurance.wav"),
    )

    assertTrue(md.contains("Automated acoustic metrics — pair with blind clips / Whisper WER"))
    assertTrue(md.contains("| US EN | kokoro (af_heart) |"))
    assertTrue(md.contains("| Fastest | kokoro (af_heart) | RTF"))
    assertTrue(md.contains("| Lightest RAM | mithi_edge | 290.0 MB RSS after load |"))
    assertTrue(md.contains("| Cleanest Signal | kokoro (af_heart) |"))
    assertTrue(md.contains("## Endurance Paragraphs (Listen First — Long-Form Comfort)"))
    assertTrue(md.contains("| [US_EN] | S8 | kokoro (af_heart) | `clips/Voice_A_us_en_8_endurance.wav` |"))
    assertTrue(md.contains("CLIPPING: [UK_EN] mithi_edge (charvi) S7 clippedRaw=4"))
    assertTrue(md.contains("LONG_PAUSE: [UK_EN] mithi_edge (charvi) S7"))
    assertTrue(md.contains("DROPPED_TOKENS: [UK_EN] mithi_edge (charvi) S7 count=1 [₹]"))
    assertTrue(md.contains("DURATION_OUTLIER: [UK_EN] mithi_edge (charvi) S7"))
    assertTrue(md.contains("ERROR: [PURE_HI] indic_tiny_hi (hi_F) S13"))
    assertTrue(md.contains("MEMORY_LEAK_RISK: mithi_edge retained 35.0 MB after close()"))
    assertTrue(md.contains("MISSING_ENGINE: phonon_en not installed on device"))
  }

  @Test
  fun exportAutoReportZipPackagesBlindClipsAndReportsWithoutModelLeakage() {
    val wavA = writeSineWav("auto_test_wav_zip_a.wav", freqHz = 185.0)
    val wavB = writeSineWav("auto_test_wav_zip_b.wav", freqHz = 215.0)
    val wavC = writeSineWav("auto_test_wav_zip_c.wav", freqHz = 165.0)
    val r1 = makeSampleResult("kokoro", "af_heart", 1, BakeoffBenchmarkSuite.BUCKET_US_EN, wavA)
    val r2 = makeSampleResult("mithi_edge", "charvi", 22, BakeoffBenchmarkSuite.BUCKET_PURE_HI, wavB)
    val r3 = makeSampleResult("phonon_en", "LMDIYE0Oa377Qh6Z.bin", 10, BakeoffBenchmarkSuite.BUCKET_UK_EN, wavC)
    val snap = DeviceSnapshot("Pixel Test", Build.VERSION.SDK_INT, "14", 8, 4096, 2048, false, 90, false, "NONE", "2026-12-28 UTC", "1.32.0")

    val (zipFile, _, clipCount) = AutoBakeoffRunner.exportAutoReportZip(
      context = context,
      results = listOf(r1, r2, r3),
      engineRecords = listOf(
        EngineRunRecord("kokoro", "Kokoro-82M", "COMPLETED", okCount = 1, rssAfterLoadMb = 310f),
        EngineRunRecord("mithi_edge", "Mithi Edge", "COMPLETED", okCount = 1, rssAfterLoadMb = 260f),
        EngineRunRecord("phonon_en", "Phonon 31M EN", "COMPLETED", okCount = 1, rssAfterLoadMb = 330f),
      ),
      eventsLog = listOf("[2026-12-28 UTC] START mode=DEEP", "[2026-12-28 UTC] FINISH"),
      mode = BenchmarkMode.DEEP,
      cancelled = false,
      totalElapsedMs = 12_345L,
      startSnapshot = snap,
      endSnapshot = snap,
      random = Random(42),
    )

    assertTrue(zipFile.isFile && zipFile.name.startsWith("auto_bakeoff_report_"))
    assertEquals(3, clipCount)

    val entries = linkedMapOf<String, ByteArray>()
    ZipInputStream(zipFile.inputStream()).use { zis ->
      var e = zis.nextEntry
      while (e != null) {
        entries[e.name] = zis.readBytes()
        zis.closeEntry()
        e = zis.nextEntry
      }
    }

    assertTrue(entries.containsKey("CLIP_INDEX.txt"))
    assertTrue(entries.containsKey("AUTO_REPORT.md"))
    assertTrue(entries.containsKey("scorecard_full.csv"))
    assertTrue(entries.containsKey("events_log.txt"))
    assertTrue(entries.containsKey("native_rater_sheet.txt"))
    assertTrue(entries.containsKey("ground_truth.json"))
    assertTrue(entries.containsKey("whisper_eval.py"))
    assertTrue(entries.containsKey("ANSWER_KEY_DO_NOT_SHARE.txt"))

    val clipNames = entries.keys.filter { it.startsWith("clips/") && it.endsWith(".wav") }
    assertEquals(3, clipNames.size)
    assertTrue(clipNames.any { it.endsWith("_pure_hi_22_endurance.wav") })
    clipNames.forEach { clipName ->
      assertFalse(clipName.contains("kokoro"))
      assertFalse(clipName.contains("mithi"))
      assertFalse(clipName.contains("phonon"))
      assertFalse(clipName.contains("af_heart"))
      assertFalse(clipName.contains("charvi"))
      assertFalse(clipName.contains("LMDIYE0Oa377Qh6Z"))
      val wavBytes = entries.getValue(clipName)
      assertEquals("RIFF", String(wavBytes, 0, 4, Charsets.US_ASCII))
    }

    val labeledClipNames = entries.keys.filter { it.startsWith("labeled_clips/") && it.endsWith(".wav") }.sorted()
    assertEquals(
      listOf(
        "labeled_clips/kokoro__af_heart__US_EN__S1.wav",
        "labeled_clips/mithi_edge__charvi__PURE_HI__S22.wav",
        "labeled_clips/phonon_en__LMDIYE0Oa377Qh6Z__UK_EN__S10.wav",
      ),
      labeledClipNames,
    )
    labeledClipNames.forEach { labeledName ->
      assertEquals("RIFF", String(entries.getValue(labeledName), 0, 4, Charsets.US_ASCII))
    }

    val clipIndexTxt = String(entries.getValue("CLIP_INDEX.txt"), Charsets.UTF_8)
    assertTrue(clipIndexTxt.contains("kokoro | af_heart | US_EN | S1 | labeled_clips/kokoro__af_heart__US_EN__S1.wav"))
    assertTrue(clipIndexTxt.contains("mithi_edge | charvi | PURE_HI | S22 [ENDURANCE] | labeled_clips/mithi_edge__charvi__PURE_HI__S22.wav"))
    assertTrue(clipIndexTxt.contains("phonon_en | LMDIYE0Oa377Qh6Z.bin | UK_EN | S10 | labeled_clips/phonon_en__LMDIYE0Oa377Qh6Z__UK_EN__S10.wav"))

    val autoMd = String(entries.getValue("AUTO_REPORT.md"), Charsets.UTF_8)
    assertTrue(autoMd.contains("## Endurance Paragraphs (Listen First — Long-Form Comfort)"))
    assertTrue(autoMd.contains("| [PURE_HI] | S22 | mithi_edge (charvi) |"))

    val raterSheet = String(entries.getValue("native_rater_sheet.txt"), Charsets.UTF_8)
    assertTrue(raterSheet.contains("S22 [PURE_HI] [ENDURANCE PARAGRAPH - Listen First]"))
    assertFalse(raterSheet.contains("kokoro"))
    assertFalse(raterSheet.contains("mithi_edge"))
    assertFalse(raterSheet.contains("phonon_en"))
    assertFalse(raterSheet.contains("af_heart"))

    val gtJson = JSONObject(String(entries.getValue("ground_truth.json"), Charsets.UTF_8))
    val clipsArr = gtJson.getJSONArray("clips")
    assertEquals(3, clipsArr.length())
    val enduranceClip = (0 until clipsArr.length()).map { clipsArr.getJSONObject(it) }.first { it.getInt("sentenceId") == 22 }
    assertTrue(enduranceClip.getBoolean("endurance"))

    val keyTxt = String(entries.getValue("ANSWER_KEY_DO_NOT_SHARE.txt"), Charsets.UTF_8)
    assertTrue(keyTxt.contains("engine=kokoro"))
    assertTrue(keyTxt.contains("engine=mithi_edge"))
    assertTrue(keyTxt.contains("engine=phonon_en"))
  }

  @Test
  fun runFullAutoBakeoffHandlesAllEnginesMissingAndBalancesKeepScreenOn() = runTest {
    val harness = VoiceLabHarness(context)
    // Ensure clean folders (none of the 6 engines installed in Robolectric test env)
    AutoBakeoffRunner.ENGINE_ORDER.forEach { harness.deleteEnginePack(it) }

    var acquireCount = 0
    var releaseCount = 0
    val summary = AutoBakeoffRunner.runFullAutoBakeoff(
      context = context,
      harness = harness,
      mode = BenchmarkMode.QUICK,
      voiceSelection = AutoBakeoffRunner.defaultVoicePreset(context, harness),
      monitorAudio = false,
      betweenEngineCooldownMs = 0L,
      onAcquireKeepScreenOn = { acquireCount++ },
      onReleaseKeepScreenOn = { releaseCount++ },
      onProgress = {},
      mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
    )

    assertEquals(1, acquireCount)
    assertEquals(1, releaseCount)
    assertFalse(summary.cancelled)
    assertEquals(0, summary.clipCount)
    assertEquals(AutoBakeoffRunner.ENGINE_ORDER.size, summary.engineRecords.size)
    assertTrue(summary.engineRecords.all { it.status == "SKIPPED_NOT_INSTALLED" })
    assertNotNull(summary.zipFile)
    assertTrue(summary.zipFile!!.isFile)
    assertTrue(summary.reportMarkdown.contains("MISSING_ENGINE:"))
    harness.close()
  }

  @Test
  fun phase1bEnginesRegisteredAndPlannedProperly() {
    val specIds = VoiceLabCatalog.ENGINE_SPECS.map { it.id }
    assertTrue("mesm_tts must be in VoiceLabCatalog", "mesm_tts" in specIds)
    assertTrue("indic_tiny_en must be in VoiceLabCatalog", "indic_tiny_en" in specIds)
    assertTrue("mesm_tts must be in ENGINE_ORDER", "mesm_tts" in AutoBakeoffRunner.ENGINE_ORDER)
    assertTrue("indic_tiny_en must be in ENGINE_ORDER", "indic_tiny_en" in AutoBakeoffRunner.ENGINE_ORDER)
    assertEquals(VoiceLabDownloader.MESM_TTS_MANIFEST_URL, VoiceLabDownloader.defaultUrlFor("mesm_tts"))
    assertEquals(VoiceLabDownloader.INDIC_TINY_EN_MANIFEST_URL, VoiceLabDownloader.defaultUrlFor("indic_tiny_en"))

    val harness = VoiceLabHarness(context)
    val preset = AutoBakeoffRunner.defaultVoicePreset(context, harness)
    val mesmPreset = preset.filter { it.engineId == "mesm_tts" }
    assertEquals(9, mesmPreset.size)
    assertEquals(
      setOf("wren", "hadley", "miles", "bryony", "edwin"),
      mesmPreset.filter { it.selected }.map { it.voiceKey }.toSet(),
    )
    val mesmPairs = AutoBakeoffRunner.planTasksForEngine("mesm_tts", BenchmarkMode.DEEP, mesmPreset.filter { it.selected })
    assertTrue("US voices must only get US_EN", mesmPairs.filter { it.first.voiceKey == "wren" }.all { it.second.bucket == BakeoffBenchmarkSuite.BUCKET_US_EN })
    assertTrue("UK voices must only get UK_EN", mesmPairs.filter { it.first.voiceKey == "bryony" }.all { it.second.bucket == BakeoffBenchmarkSuite.BUCKET_UK_EN })

    val indicEnPreset = preset.filter { it.engineId == "indic_tiny_en" }
    assertEquals(setOf("en_lim_F", "en_lim_M"), indicEnPreset.map { it.voiceKey }.toSet())
    val indicEnPairs = AutoBakeoffRunner.planTasksForEngine("indic_tiny_en", BenchmarkMode.DEEP, indicEnPreset)
    assertTrue("indic_tiny_en must only receive English sentences", indicEnPairs.all { it.second.lang.startsWith("en") })
    harness.close()
  }

  private fun writeSineWav(fileName: String, freqHz: Double): File {
    val sr = 24_000
    val pcm = ShortArray(sr / 2) { i ->
      (0.35 * sin(2.0 * PI * freqHz * i / sr) * 32767.0).roundToInt().toShort()
    }
    val f = File(context.cacheDir, fileName)
    AudioDspProcessor.writeNormalizedFadedWav(f, pcm, sampleRate = sr)
    return f
  }

  private fun makeSampleResult(
    engine: String,
    voice: String,
    sentenceId: Int,
    bucket: String,
    wavFile: File,
    clippedRaw: Int = 0,
    longestPauseMs: Long = 100L,
    droppedTokens: List<String> = emptyList(),
    durationOutlier: Boolean = false,
    snrDb: Float = 30f,
    score: Float = 88f,
    rtf: Float = 0.4f,
  ): BakeoffResult =
    BakeoffResult(
      engine = engine,
      sentenceId = sentenceId,
      bucket = bucket,
      voice = voice,
      synthMs = 200L,
      ttfaMs = 150L,
      audioMs = 500L,
      rtf = rtf,
      peakBeforeDsp = 0.5f,
      clippedRaw = clippedRaw,
      peakAfterDsp = 0.55f,
      rssMemMb = 250f,
      droppedTokens = droppedTokens,
      wavPath = wavFile.absolutePath,
      rawText = "Sample raw text for sentence $sentenceId.",
      normalizedText = "Sample raw text for sentence $sentenceId.",
      metrics = ObjectiveSentenceMetrics(
        coldLoadMs = 300L,
        synthMs = 200L,
        ttfaMs = 150L,
        audioMs = 500L,
        rtf = rtf,
        peakRssMb = 250f,
        deltaRssMb = 40f,
        thermalStatus = "NONE",
        peakBeforeDsp = 0.5f,
        clippedRawCount = clippedRaw,
        peakAfterDsp = 0.55f,
        dcOffset = 0.0005f,
        activeRmsDb = -17f,
        noiseFloorDb = -47f,
        snrEstimateDb = snrDb,
        zcrBrightness = 0.08f,
        leadingSilenceMs = 40L,
        trailingSilenceMs = 60L,
        internalPauseCount = if (longestPauseMs >= 120L) 1 else 0,
        longestInternalPauseMs = longestPauseMs,
        speechRatio = 0.8f,
        wordsPerMinute = 150f,
        energyDynamicRangeDb = 10f,
        pitchMedianHz = 180f,
        voicedFrameRatio = 0.7f,
        pitchStdevSemitones = 1.5f,
        droppedTokenCount = droppedTokens.size,
        durationOutlier = durationOutlier,
        objectiveHealthScore = score,
      ),
    )
}
