package com.example.engine.audio

import com.example.data.ReaderPrefs
import com.example.engine.speech.FdictReader
import com.example.engine.speech.FolioBooksLoader
import com.example.engine.speech.LayeredEnglishLexicon
import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.speech.NamesBook
import com.example.engine.speech.contract.IpaLookupLayer
import com.example.engine.speech.contract.IpaSpan
import com.example.engine.text.CharacterCastEngine
import com.example.engine.text.EnglishOovG2p
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.ReadingStyleEngine
import com.example.ui.theme.VoiceEqPreset
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EarbudHeadroomAndSettingsBlendsTest {

  private fun sourceFile(relPath: String): File {
    val direct = File(relPath)
    if (direct.isFile) return direct
    val fromParent = File("../$relPath")
    if (fromParent.isFile) return fromParent
    error("Cannot locate source file: $relPath (cwd=${File(".").absolutePath})")
  }

  private fun assetFile(relPath: String): File {
    val direct = File("src/main/assets/$relPath")
    if (direct.isFile) return direct
    val fromRoot = File("app/src/main/assets/$relPath")
    if (fromRoot.isFile) return fromRoot
    error("Cannot locate asset file: $relPath (cwd=${File(".").absolutePath})")
  }

  @Test
  fun `1 worst case speech plus max EQ plus max ambience stays below 0_90 linear headroom`() {
    val maxEqMb =
      listOf(VoiceEqPreset.NATURAL, VoiceEqPreset.WARM, VoiceEqPreset.CLEAR_VOICE)
        .flatMap { preset ->
          listOf(60, 120, 230, 500, 910, 1800, 3000, 3600, 8000, 14000).map { f ->
            preset.targetBandLevelMb(f, minMb = -1500, maxMb = 1500).toDouble()
          }
        }
        .maxOrNull() ?: 0.0
    val eqLinear = 10.0.pow((maxEqMb / 100.0) / 20.0) // +150 mB = +1.5 dB => ~1.1885
    val ambienceMaxLinear = ReaderPrefs.MAX_AMBIENCE_VOLUME * 0.55 // 0.25 * 0.55 = 0.1375
    val worstCaseSum = AudioDspProcessor.MAX_PEAK * eqLinear + ambienceMaxLinear

    assertEquals(0.63f, AudioDspProcessor.MAX_PEAK, 0.0001f)
    assertEquals(20643, AudioDspProcessor.MAX_PEAK_SHORT)
    assertTrue("Expected max EQ <= +150 mB, got $maxEqMb", maxEqMb <= 150.0)
    assertTrue(
      "Expected worst-case BT sum < 0.90f (got $worstCaseSum, eqLinear=$eqLinear, amb=$ambienceMaxLinear)",
      worstCaseSum < 0.90,
    )
  }

  @Test
  fun `2 dsp uses 0_14 target rms 4x max upward gain raised cosine fades zero tanh and no double normalize`() {
    assertEquals(0.14f, AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO, 0.0001f)
    assertEquals(4.0, AudioDspProcessor.MAX_UPWARD_GAIN, 0.0001)

    // Verify raised-cosine fade shape at midpoint of 5ms fade (120 samples at 24 kHz)
    val pcm = ShortArray(1000) { 10_000 }
    AudioDspProcessor.applyBoundaryFade(pcm, sampleRate = 24_000, fadeDurationMs = 5)
    val expected25 = (10_000 * 0.5 * (1.0 - cos(PI * (30.0 / 120.0)))).toInt()
    assertTrue("Expected raised-cosine sample ~$expected25 at index 30, got ${pcm[30]}", abs(pcm[30] - expected25) <= 2)

    // Zero tanh() anywhere in DSP/Kokoro audio path
    val dspSrc = sourceFile("app/src/main/java/com/example/engine/audio/AudioDspProcessor.kt").readText()
    val ortSrc = sourceFile("app/src/main/java/com/example/engine/audio/KokoroOrtEngine.kt").readText()
    assertFalse("AudioDspProcessor must not use tanh()", dspSrc.contains("tanh("))
    assertFalse("KokoroOrtEngine must not use tanh()", ortSrc.contains("tanh("))

    // VoiceEngineRouter disables inline DSP on stitched multi-segment writes
    val routerSrc = sourceFile("app/src/main/java/com/example/engine/audio/VoiceEngineRouter.kt").readText()
    assertTrue(routerSrc.contains("applyInlineDsp = false"))
    assertTrue(routerSrc.contains("applyInlineDsp = !isMultiSegment"))
  }

  @Test
  fun `3 ambience sample rate matches Kokoro 24000 Hz and ExoPlayer uses CONTENT_TYPE_MUSIC`() {
    assertEquals(24_000, FocusAmbienceEngine.SAMPLE_RATE_HZ)
    val serviceSrc = sourceFile("app/src/main/java/com/example/engine/audio/PlaybackForegroundService.kt").readText()
    assertTrue(serviceSrc.contains("C.AUDIO_CONTENT_TYPE_MUSIC"))
    assertFalse(serviceSrc.contains("C.AUDIO_CONTENT_TYPE_SPEECH"))
  }

  @Test
  fun `4 Kokoro clippedCount reports raw pre gain overflows while PCM stays capped at 0_63f`() {
    val samples = FloatArray(120) { i ->
      when (i) {
        0 -> 1.35f
        1 -> -1.35f
        2 -> 1.05f
        3 -> -0.99f
        4 -> -0.06f
        else -> 0.0f
      }
    }
    val stats = KokoroOrtEngine.computeFloatPeakStats(samples)
    val conv = KokoroOrtEngine.convertFloatSamplesToPcmWithStats(samples)!!

    assertEquals(3, stats.clippedCount)
    assertEquals(3, conv.clippedCount)
    assertTrue("Expected stats peak <= 0.635f, got ${stats.peak}", stats.peak <= 0.635f)
    assertTrue("Expected conv peak <= 0.635f, got ${conv.peak}", conv.peak <= 0.635f)
    val maxShort = conv.pcm.maxOf { abs(it.toInt()) }
    assertTrue("Expected PCM16 <= ${AudioDspProcessor.MAX_PEAK_SHORT}, got $maxShort", maxShort <= AudioDspProcessor.MAX_PEAK_SHORT)
  }

  @Test
  fun `5 fdict installation keeps heap lexicon empty and routes Hindi embedded English through unified books`() {
    val core = FdictReader.openFile(assetFile(FolioBooksLoader.LEXICON_CORE_ASSET))!!
    val gbDelta = FdictReader.openFile(assetFile(FolioBooksLoader.LEXICON_GB_DELTA_ASSET))!!
    val names = NamesBook.parseTsv(assetFile(FolioBooksLoader.NAMES_ASSET).readText(Charsets.UTF_8))
    val books = LoadedSpeechBooks(lexicon = LayeredEnglishLexicon(core, gbDelta), namesBook = names)
    try {
      val engine = KokoroOrtEngine()
      engine.setSpeechBooks(books)
      assertEquals(0, engine.englishLexiconSize)

      // Custom USER_CUSTOM rule must win inside Hindi-embedded English via unified resolver!
      val customLayer =
        IpaLookupLayer { text, _ ->
          if (text.equals("Bengaluru", ignoreCase = true)) {
            listOf(IpaSpan(0, text.length, "ˈjuːzər"))
          } else {
            emptyList()
          }
        }
      val embeddedResolver =
        KokoroOrtEngine.buildEmbeddedEnglishResolver(
          books = books,
          englishLanguageTag = "en-US",
          supportedCodepoints = null,
          userCustomLayer = customLayer,
        )
      val ipa =
        HindiDevanagariG2p.toIpa(
          text = "मैं Bengaluru जा रहा हूँ",
          supportedCodepoints = null,
          englishLexicon = emptyMap(),
          englishWordToIpa = embeddedResolver,
        )
      assertTrue("Expected unified USER_CUSTOM IPA in Hindi-embedded English, got: $ipa", ipa.contains("ˈjuːzər"))

      // Single IPA fallback source: EnglishOovG2p delegates to KokoroIpaMapper (no duplicate table)
      val oovSrc = sourceFile("app/src/main/java/com/example/engine/text/EnglishOovG2p.kt").readText()
      assertFalse(oovSrc.contains("private val ipaFallbacks"))
      assertTrue(oovSrc.contains("KokoroIpaMapper.sanitizeIpa"))
    } finally {
      books.lexicon.close()
    }
  }

  @Test
  fun `6 settings blends card curated counts 21 not 53 and single source of truth voice lists`() {
    val curatedWithBlends = KokoroVoiceCatalog.curatedTotalCount(53, includeBlends = true)
    val curatedNoBlends = KokoroVoiceCatalog.curatedTotalCount(53, includeBlends = false)
    assertEquals(21, curatedWithBlends) // 12 EN + 4 HI + 5 Signature Blends
    assertEquals(16, curatedNoBlends) // 12 EN + 4 HI
    assertEquals(5, KokoroVoiceCatalog.availableSignatureBlends(53).size)

    val visibleKeys = KokoroVoiceCatalog.groupedVoices(53).flatMap { it.second }.map { it.key }.toSet()
    assertFalse("am_adam" in visibleKeys)
    assertFalse("am_santa" in visibleKeys)
    assertFalse("ff_siwis" in visibleKeys)
    assertFalse("zf_xiaobei" in visibleKeys)

    // Single source of truth: ReadingStyleEngine.VOICE_OPTIONS == CharacterCastEngine.CAST_VOICE_PRESETS == 12 curated EN
    val expectedEnKeys = (KokoroVoiceCatalog.CURATED_FEATURED_KEYS + KokoroVoiceCatalog.CURATED_SECONDARY_KEYS).toSet()
    assertEquals(12, expectedEnKeys.size)
    assertEquals(expectedEnKeys, ReadingStyleEngine.VOICE_OPTIONS.map { it.key }.toSet())
    assertEquals(expectedEnKeys, CharacterCastEngine.CAST_VOICE_PRESETS.map { it.key }.toSet())

    // Settings exposes Narration Voice & Signature Blends card wired directly to AllStudioVoicesSheet
    val settingsSrc = sourceFile("app/src/main/java/com/example/ui/settings/SettingsPaywallScreen.kt").readText()
    assertTrue(settingsSrc.contains("NarrationVoiceAndBlendsCard"))
    assertTrue(settingsSrc.contains("AllStudioVoicesSheet"))
    assertTrue(settingsSrc.contains("settings_open_voices_blends_button"))

    // Browse button wording uses honest curated wording, never "View all"
    val stringsXml = sourceFile("app/src/main/res/values/strings.xml").readText()
    assertTrue(stringsXml.contains("Narration Voice &amp; Signature Blends"))
    assertTrue(stringsXml.contains("Browse %1\$d curated voices"))
    assertFalse(stringsXml.contains("View all %1\$d voices"))
    assertEquals(
      "Browse 21 curated voices",
      "Browse %1\$d curated voices".replace("%1\$d", curatedWithBlends.toString()),
    )
  }
}
