package com.example.engine.speech

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ReaderPreferences
import com.example.data.VoicePackManager
import com.example.engine.audio.AudioDspProcessor
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.audio.TtsEngineManager
import com.example.engine.speech.contract.IpaLookupLayer
import com.example.engine.speech.contract.IpaOverrideResolver
import com.example.engine.speech.contract.IpaOverrideSource
import com.example.engine.speech.contract.IpaSpan
import com.example.engine.speech.contract.MoodHint
import com.example.engine.speech.kokoro.KokoroIpaMapper
import com.example.engine.speech.kokoro.KokoroSpeechEngineAdapter
import com.example.engine.speech.kokoro.VoiceStyleBlender
import com.example.engine.speech.system.SystemTtsEngineAdapter
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.ReadingStyle
import com.example.engine.text.ReadingStyleEngine
import com.example.engine.text.ScriptType
import com.example.engine.text.SpeechChunk
import com.example.engine.text.VoiceRole
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase1SpeechLayerTest {

  private fun assetFile(relPath: String): File {
    val direct = File("src/main/assets/$relPath")
    if (direct.isFile) return direct
    val fromRoot = File("app/src/main/assets/$relPath")
    if (fromRoot.isFile) return fromRoot
    error("Cannot locate asset file: $relPath (cwd=${File(".").absolutePath})")
  }

  private fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update(file.readBytes())
    return md.digest().joinToString("") { "%02x".format(it) }
  }

  @Test
  fun `speech contract has zero ONNX or Kokoro imports and enforces NFC slash-free priority order`() {
    val contractDirCandidates =
      listOf(
        File("src/main/java/com/example/engine/speech/contract"),
        File("app/src/main/java/com/example/engine/speech/contract"),
      )
    val contractDir = contractDirCandidates.firstOrNull { it.isDirectory }
      ?: error("Cannot locate speech/contract directory")
    val ktFiles = contractDir.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty()
    assertTrue("Expected contract files", ktFiles.isNotEmpty())
    for (file in ktFiles) {
      val imports = file.readLines().filter { it.trimStart().startsWith("import ") }
      for (imp in imports) {
        assertFalse("${file.name} imports ONNX: $imp", imp.contains("onnx", ignoreCase = true))
        assertFalse("${file.name} imports Kokoro: $imp", imp.contains("kokoro", ignoreCase = true))
      }
    }

    // NFC + slash-free normalization check (decomposed e + combining acute -> NFC é)
    val decomposed = "e\u0301"
    val span = IpaSpan(0, 4, "/$decomposed/").normalized()
    assertEquals(Normalizer.normalize("e\u0301", Normalizer.Form.NFC), span.standardIpa)
    assertFalse(span.standardIpa.contains('/'))

    // Priority order: USER_CUSTOM > DOMAIN_PACK > NAMES_HETERONYMS > CORE_LEXICON > OOV_G2P
    val resolver =
      IpaOverrideResolver(
        userCustomLayer = IpaLookupLayer { _, _ -> listOf(IpaSpan(0, 4, "/juːzər/")) },
        domainPackLayer = IpaLookupLayer { _, _ -> listOf(IpaSpan(0, 4, "dɒk"), IpaSpan(5, 9, "/pæk/")) },
        namesHeteronymsLayer = IpaLookupLayer { _, _ -> listOf(IpaSpan(5, 9, "neɪm"), IpaSpan(10, 14, "hɛt")) },
        coreLexiconLayer = IpaLookupLayer { _, _ -> listOf(IpaSpan(10, 14, "kɔːr"), IpaSpan(15, 19, "lɛks")) },
        oovG2pLayer = IpaLookupLayer { _, _ -> listOf(IpaSpan(15, 19, "oʊv"), IpaSpan(20, 24, "ɡ2p")) },
      )
    val resolved = resolver.resolve("0123 5678 0123 5678 01234", "en-US")
    assertEquals(5, resolved.size)
    assertEquals(IpaOverrideSource.USER_CUSTOM, resolved[0].source)
    assertEquals("juːzər", resolved[0].span.standardIpa)
    assertEquals(IpaOverrideSource.DOMAIN_PACK, resolved[1].source)
    assertEquals("pæk", resolved[1].span.standardIpa)
    assertEquals(IpaOverrideSource.NAMES_HETERONYMS, resolved[2].source)
    assertEquals(IpaOverrideSource.CORE_LEXICON, resolved[3].source)
    assertEquals(IpaOverrideSource.OOV_G2P, resolved[4].source)
  }

  @Test
  fun `VoiceStyleBlender preserves L2 norm normalizes weights and rejects mismatch NaN and Inf`() {
    val v1 = floatArrayOf(3f, 4f, 0f) // norm = 5
    val v2 = floatArrayOf(0f, 0f, 10f) // norm = 10

    // Normal 60/40 blend
    val blended = VoiceStyleBlender.blend(listOf(v1 to 0.6f, v2 to 0.4f))
    assertNotNull(blended)
    val blendedNorm = sqrt(blended!!.sumOf { it.toDouble() * it.toDouble() })
    val expectedNorm = 0.6 * 5.0 + 0.4 * 10.0 // 7.0
    assertEquals(expectedNorm, blendedNorm, 1e-4)

    // Unnormalized weights (6.0 / 4.0) must match normalized 0.6 / 0.4 identically
    val unnorm = VoiceStyleBlender.blend(listOf(v1 to 6f, v2 to 4f))
    assertNotNull(unnorm)
    for (i in blended.indices) {
      assertEquals(blended[i], unnorm!![i], 1e-5f)
    }

    // Mismatched dimensions rejected
    assertNull(VoiceStyleBlender.blend(listOf(floatArrayOf(1f, 2f) to 0.5f, floatArrayOf(1f, 2f, 3f) to 0.5f)))

    // NaN / Infinity rejected
    assertNull(VoiceStyleBlender.blend(listOf(floatArrayOf(Float.NaN, 1f) to 0.5f, floatArrayOf(1f, 1f) to 0.5f)))
    assertNull(VoiceStyleBlender.blend(listOf(floatArrayOf(Float.POSITIVE_INFINITY, 1f) to 0.5f, floatArrayOf(1f, 1f) to 0.5f)))

    // Fallback returns primary vector safely when secondary is missing or invalid
    val fallback = VoiceStyleBlender.blendOrFallback(listOf(v1 to 0.6f, null to 0.4f), primaryFallback = v1)
    assertNotNull(fallback)
    assertTrue(v1.contentEquals(fallback!!))
  }

  @Test
  fun `voice catalog asset and KokoroVoiceCatalog curate exact voices hide low grades and verify manifest SHA256`() {
    val manifestFile = assetFile(FolioBooksLoader.MANIFEST_ASSET)
    val prosodyFile = assetFile(FolioBooksLoader.PROSODY_ASSET)
    val catalogFile = assetFile(FolioBooksLoader.VOICE_CATALOG_ASSET)

    val manifest = FolioBooksLoader.parseManifestJson(manifestFile.readText(Charsets.UTF_8))
    assertEquals(1, manifest.schemaVersion)
    assertEquals("folio-core-en-hi", manifest.packId)
    assertEquals("IPA-NFC-v1", manifest.phonemeAlphabet)
    assertTrue("Expected at least 2 manifest files", manifest.files.size >= 2)
    val names = manifest.files.map { it.name }.toSet()
    assertTrue("prosody_styles.json" in names)
    assertTrue("voice_catalog.json" in names)

    for (meta in manifest.files) {
      val actualFile = assetFile("${FolioBooksLoader.BASE_ASSET_PATH}/${meta.name}")
      assertEquals("Byte count mismatch for ${meta.name}", actualFile.length(), meta.bytes)
      assertEquals("SHA-256 mismatch for ${meta.name}", sha256Hex(actualFile), meta.sha256)
    }

    val catalog = FolioBooksLoader.parseVoiceCatalogJson(catalogFile.readText(Charsets.UTF_8))
    assertEquals("af_heart", catalog.defaultVoiceKey)
    assertEquals(6, catalog.featuredEnglish.size)
    assertEquals(6, catalog.secondaryEnglish.size)
    assertEquals(4, catalog.hindiVoices.size)
    assertEquals(5, catalog.signatureBlends.size)
    assertEquals(
      "Bedtime / Soft Whisper",
      catalog.secondaryEnglish.first { it.key == "af_nicole" }.subtitle,
    )
    assertTrue(catalog.signatureBlends.first { it.key == "blend_hinglish_smooth" }.isBeta)

    // Verify UI-visible KokoroVoiceCatalog excludes all hidden/low-grade/non-V1.0 voices
    val visibleKeys = KokoroVoiceCatalog.groupedVoices(53).flatMap { it.second }.map { it.key }.toSet()
    assertEquals(catalog.allVisibleSingleKeys, visibleKeys)
    assertFalse("am_adam" in visibleKeys)
    assertFalse("am_santa" in visibleKeys)
    assertFalse("af_alloy" in visibleKeys)
    assertFalse("ff_siwis" in visibleKeys)
    assertEquals("Bedtime / Soft Whisper", KokoroVoiceCatalog.voiceByKey("af_nicole", 53)?.subtitle)

    // Legacy saved IDs fall back safely without crashing
    assertEquals(16, KokoroVoiceCatalog.safeSelectableSpeakerId(11, 53)) // am_adam -> am_michael
    assertEquals(16, KokoroVoiceCatalog.safeSelectableSpeakerId(19, 53)) // am_santa -> am_michael
    assertEquals(3, KokoroVoiceCatalog.safeSelectableSpeakerId(30, 53)) // ff_siwis -> af_heart
    assertEquals("am_michael", KokoroVoiceCatalog.safeSelectableVoiceKey("am_santa", 53))
    assertEquals("blend_warm_studio", KokoroVoiceCatalog.safeSelectableVoiceKey("blend_warm_studio", 53))
  }

  @Test
  fun `prosody_styles asset parses all 6 styles respects ranges and falls back on malformed JSON`() {
    val prosodyFile = assetFile(FolioBooksLoader.PROSODY_ASSET)
    val book = FolioBooksLoader.parseProsodyBookJson(prosodyFile.readText(Charsets.UTF_8))

    for (style in ReadingStyle.entries) {
      val cfg = book.styleFor(style.name)
      assertTrue("${style.name} comma=${cfg.commaMs}", cfg.commaMs in 140L..190L)
      assertTrue("${style.name} clause=${cfg.clauseDashMs}", cfg.clauseDashMs in 220L..280L)
      assertTrue("${style.name} dialogue=${cfg.dialogueTagMs}", cfg.dialogueTagMs in 110L..160L)
      assertTrue("${style.name} sentence=${cfg.sentenceMs}", cfg.sentenceMs in 320L..420L)
      assertTrue("${style.name} ellipsis=${cfg.ellipsisMs}", cfg.ellipsisMs in 480L..600L)
      assertTrue("${style.name} paragraph=${cfg.paragraphMs}", cfg.paragraphMs in 550L..700L)
      assertTrue("${style.name} heading=${cfg.headingMs}", cfg.headingMs in 650L..850L)
      assertTrue("${style.name} scene=${cfg.sceneBreakMs}", cfg.sceneBreakMs in 900L..1200L)
      assertTrue("${style.name} rate=${cfg.relativeRate}", cfg.relativeRate in 0.90f..1.05f)
    }

    // Malformed JSON must safely return built-in defaults
    val fallback = FolioBooksLoader.parseProsodyBookJson("{not valid json")
    assertEquals(ProsodyBook.DEFAULT, fallback)

    // Sub-chunk clause pause (120 ms) and long scene break (1100 ms) preserved with mood nudge
    val clauseChunk =
      SpeechChunk(
        text = "Hello,",
        speedFactor = 1.0f,
        prePauseMs = 0L,
        postPauseMs = 120L,
        voiceRole = VoiceRole.NARRATION,
        script = ScriptType.LATIN,
      )
    assertEquals(120L, ReadingStyleEngine.resolveBookPostPauseMs(ReadingStyle.STORYTELLER, clauseChunk, MoodHint.CALM, book))

    val bodyChunk =
      SpeechChunk(
        text = "It was quiet.",
        speedFactor = 1.0f,
        prePauseMs = 0L,
        postPauseMs = 0L,
        voiceRole = VoiceRole.NARRATION,
        script = ScriptType.LATIN,
      )
    assertEquals(380L, ReadingStyleEngine.resolveBookPostPauseMs(ReadingStyle.STORYTELLER, bodyChunk, MoodHint.NEUTRAL, book))
    assertEquals(420L, ReadingStyleEngine.resolveBookPostPauseMs(ReadingStyle.STORYTELLER, bodyChunk, MoodHint.CALM, book))

    val sceneChunk =
      SpeechChunk(
        text = "Chapter two",
        speedFactor = 1.0f,
        prePauseMs = 0L,
        postPauseMs = 1100L,
        voiceRole = VoiceRole.HEADING,
        script = ScriptType.LATIN,
        isSceneOrChapterBreak = true,
      )
    assertEquals(1120L, ReadingStyleEngine.resolveBookPostPauseMs(ReadingStyle.STORYTELLER, sceneChunk, MoodHint.NEUTRAL, book))
  }

  @Test
  fun `KokoroIpaMapper keeps exact parity with HindiDevanagariG2p including missing U+0303 nasal fallback`() {
    val tokensWithoutTilde =
      setOf('a', 'm', 'n', 'v', 's', 'h', 'g', 'k', 'l', 'r', 't', 'd', ' ').map { it.code }.toSet()

    val samples =
      listOf(
        "a\u0303ʋa", // nasal before ʋ -> m
        "a\u0303ʃa", // nasal before ʃ -> n
        "a\u0303sa", // nasal before s -> n
        "a\u0303pa", // nasal before p -> m
        "ʂaɣa qa xa", // multi-hop fallback parity
      )
    for (s in samples) {
      assertEquals(
        "Parity mismatch for '$s'",
        HindiDevanagariG2p.sanitizeIpa(s, tokensWithoutTilde),
        KokoroIpaMapper.sanitizeIpa(s, tokensWithoutTilde),
      )
    }
    assertEquals("amva", KokoroIpaMapper.sanitizeIpa("a\u0303ʋa", tokensWithoutTilde))
    assertEquals("ansa", KokoroIpaMapper.sanitizeIpa("a\u0303ʃa", tokensWithoutTilde))
  }

  @Test
  fun `KokoroSpeechEngineAdapter preserves -1_5 dBFS peak headroom and SystemTtsEngineAdapter exposes accurate capabilities`() {
    val hotDcBuffer = floatArrayOf(1.6f, -1.2f, 0.9f, Float.NaN, Float.POSITIVE_INFINITY, 0.8f, 0.7f, 0.6f)
    val safe = KokoroSpeechEngineAdapter.limitFloatBufferPeakSafe(hotDcBuffer)
    var maxPeak = 0f
    var clipped = 0
    for (s in safe) {
      assertTrue("Non-finite output sample", s.isFinite())
      val a = abs(s)
      if (a > maxPeak) maxPeak = a
      if (a > 1.0f) clipped++
    }
    assertEquals(0, clipped)
    assertTrue("Expected peak <= ${AudioDspProcessor.MAX_PEAK}, got $maxPeak", maxPeak <= AudioDspProcessor.MAX_PEAK + 1e-4f)

    val sysCaps = SystemTtsEngineAdapter().capabilities
    assertEquals("android-system-tts", sysCaps.engineId)
    assertFalse(sysCaps.supportsStyleBlending)
    assertTrue("hi-IN" in sysCaps.supportedLanguages)
  }

  @Test
  fun `selecting Signature Blend sets activeBlendKey resolves blended vector and normal voice clears it`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = ReaderPreferences(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val voicePackManager = VoicePackManager(context)
    val manager = TtsEngineManager(context, voicePackManager, scope)
    try {
      // 1. Selecting a valid Signature Blend sets activeBlendKey on manager, router, and DataStore
      val selected = manager.setActiveBlendKey("blend_warm_studio", invalidateQueued = false)
      assertEquals("blend_warm_studio", selected)
      assertEquals("blend_warm_studio", manager.activeBlendKey.value)
      assertEquals("blend_warm_studio", manager.voiceRouter.activeBlendKey)
      prefs.setActiveBlendKey(selected)
      assertEquals("blend_warm_studio", prefs.prefsFlow.first().activeBlendKey)

      // 2. Blend resolves real speaker IDs and L2-norm-matched vector via VoiceStyleBlender
      val components = KokoroVoiceCatalog.resolveBlendComponents("blend_warm_studio", 53)
      assertNotNull(components)
      assertEquals(2, components!!.size)
      val vA = FloatArray(KokoroOrtEngine.STYLE_DIM) { if (it == 0) 3f else 0f } // norm = 3
      val vB = FloatArray(KokoroOrtEngine.STYLE_DIM) { if (it == 1) 5f else 0f } // norm = 5
      val blended = VoiceStyleBlender.blend(listOf(vA to components[0].second, vB to components[1].second))
      assertNotNull(blended)
      val blendedNorm = sqrt(blended!!.sumOf { it.toDouble() * it.toDouble() })
      val expectedNorm = components[0].second * 3.0 + components[1].second * 5.0
      assertEquals(expectedNorm, blendedNorm, 1e-4)

      // All 5 curated blends resolve cleanly on v1.0 (53 speakers)
      for (blend in KokoroVoiceCatalog.SIGNATURE_BLENDS) {
        assertNotNull("Expected ${blend.id} to resolve on v1.0", KokoroVoiceCatalog.resolveBlendComponents(blend.id, 53))
      }

      // 3. Selecting a normal single voice clears activeBlendKey everywhere
      val cleared = manager.setActiveBlendKey(null, invalidateQueued = false)
      assertNull(cleared)
      assertNull(manager.activeBlendKey.value)
      assertNull(manager.voiceRouter.activeBlendKey)
      prefs.setActiveBlendKey(null)
      assertNull(prefs.prefsFlow.first().activeBlendKey)

      // 4. Blended cache stays strictly below 10 KB RAM ceiling
      val cacheBytes = KokoroOrtEngine.MAX_BLENDED_CACHE_ENTRIES * KokoroOrtEngine.STYLE_VECTOR_BYTES
      assertTrue("Expected cache < 10 KB, got $cacheBytes bytes", cacheBytes < 10_240L)
    } finally {
      manager.close()
      scope.cancel()
    }
  }

  @Test
  fun `unknown or unavailable activeBlendKey falls back safely to primary voice without crashing`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val voicePackManager = VoicePackManager(context)
    val manager = TtsEngineManager(context, voicePackManager, scope)
    try {
      assertEquals("blend_classic_doc", manager.setActiveBlendKey("blend_classic_doc", invalidateQueued = false))

      // Unknown key and blank string safely clear to null
      assertNull(manager.setActiveBlendKey("blend_does_not_exist", invalidateQueued = false))
      assertNull(manager.activeBlendKey.value)
      assertNull(manager.voiceRouter.activeBlendKey)
      assertNull(manager.setActiveBlendKey("   ", invalidateQueued = false))

      // Component resolution returns null when blend is unknown or component missing on v0.19 (11 speakers)
      assertNull(KokoroVoiceCatalog.resolveBlendComponents("blend_does_not_exist", 53))
      assertNull(KokoroVoiceCatalog.resolveBlendComponents("blend_hinglish_smooth", 11))

      // Safe fallback speaker ID resolves to af_heart (3) on v1.0 and 0 on v0.19
      assertEquals(3, KokoroVoiceCatalog.primarySpeakerIdForBlend("blend_does_not_exist", 53))
      assertEquals(3, KokoroVoiceCatalog.primarySpeakerIdForBlend(null, 53))
      assertEquals(0, KokoroVoiceCatalog.primarySpeakerIdForBlend("blend_does_not_exist", 11))
    } finally {
      manager.close()
      scope.cancel()
    }
  }
}
