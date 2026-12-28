package com.example.engine.audio

import com.example.data.MixedVoiceMode
import com.example.engine.speech.OcrConfusablesBook
import com.example.engine.speech.OcrLexiconRepair
import com.example.engine.speech.PackedWordSet
import com.example.engine.text.EnglishOovG2p
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.KokoroTokenizer
import com.example.engine.text.SpokenTextNormalizer
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceAuditFixesTest {

  private fun assetFile(relPath: String): File {
    val direct = File("src/main/assets/$relPath")
    if (direct.isFile) return direct
    val fromRoot = File("app/src/main/assets/$relPath")
    if (fromRoot.isFile) return fromRoot
    error("Cannot locate asset file: $relPath (cwd=${File(".").absolutePath})")
  }

  @Test
  fun activeHinglishBlend_routesMixedChunkToActiveBlendInsteadOfSeparateFallback() {
    val runs =
      listOf(
        HindiDevanagariG2p.LanguageRun("Supreme Court order", isDevanagari = false),
        HindiDevanagariG2p.LanguageRun("है", isDevanagari = true),
        HindiDevanagariG2p.LanguageRun("and final decree", isDevanagari = false),
      )
    val decision =
      VoiceEngineRouter.resolveMixedRoutingDecision(
        useSystemHindi = false,
        hasBothScripts = true,
        effectiveBlendKey = "blend_hinglish_smooth",
        mixedVoiceMode = MixedVoiceMode.SEPARATE,
        runs = runs,
      )
    assertEquals(VoiceEngineRouter.MixedRoutingDecision.ACTIVE_BLEND, decision)
    assertEquals(1.0f, VoiceEngineRouter.KOKORO_HINDI_PAIRED_SPEED, 0.0001f)
  }

  @Test
  fun shortDevanagariConnectors_collapseIntoSingleUnifiedCallInSeparateMode() {
    for (connector in listOf("है", "और", "पर")) {
      val runs =
        listOf(
          HindiDevanagariG2p.LanguageRun("final payment done", isDevanagari = false),
          HindiDevanagariG2p.LanguageRun(connector, isDevanagari = true),
          HindiDevanagariG2p.LanguageRun("next hearing tomorrow", isDevanagari = false),
        )
      assertTrue(
        "Expected connector '$connector' to be detected",
        VoiceEngineRouter.hasShortDevanagariConnector(runs),
      )
      val decision =
        VoiceEngineRouter.resolveMixedRoutingDecision(
          useSystemHindi = false,
          hasBothScripts = true,
          effectiveBlendKey = null,
          mixedVoiceMode = MixedVoiceMode.SEPARATE,
          runs = runs,
        )
      assertEquals(
        "Connector '$connector' must not synthesize alone",
        VoiceEngineRouter.MixedRoutingDecision.SEPARATE_COLLAPSED,
        decision,
      )
    }
  }

  @Test
  fun leadingHyphen_stripsCleanlyWithoutDroppingDashOrBreakingCompoundsAndNegatives() {
    val sanitized = SpokenTextNormalizer.sanitizeForKokoro("-PDF report")
    assertFalse("Leading hyphen must be stripped: '$sanitized'", sanitized.startsWith("-"))
    assertTrue("Expected PDF report in '$sanitized'", sanitized.contains("PDF report"))

    val tokenToId =
      (" !',.:;?abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ" +
        "ɑɐɒæɔəɚɛɜɡɪŋɹɾʃθʊʌʒˈˌː")
        .mapIndexed { idx, ch -> ch.code to (idx + 1).toLong() }
        .toMap()
    val ipa =
      EnglishOovG2p.toKokoroIpaWithBooks(
        text = "-PDF report",
        language = "en-US",
        books = com.example.engine.speech.LoadedSpeechBooks(
          lexicon = com.example.engine.speech.LayeredEnglishLexicon(null, null),
        ),
        supportedCodepoints = tokenToId.keys,
      )
    assertFalse("ASCII hyphen must not pass through into IPA: '$ipa'", ipa.contains('-'))
    val dropped = StringBuilder()
    KokoroTokenizer.tokenizeIpaToChunks(ipa, tokenToId, onDroppedChars = { dropped.append(it) })
    assertFalse("Tokenizer must report zero dropped '-': '$dropped'", dropped.contains('-'))

    val keptCompound = SpokenTextNormalizer.sanitizeForKokoro("twenty-five items")
    assertTrue("Intra-word hyphen preserved: '$keptCompound'", keptCompound.contains("twenty-five"))

    val spacedDash = SpokenTextNormalizer.sanitizeForKokoro("Section one - summary")
    assertFalse("Spaced dash converted to pause: '$spacedDash'", spacedDash.contains(" - "))
    assertTrue("Expected comma pause in '$spacedDash'", spacedDash.contains(", "))

    val negNorm = SpokenTextNormalizer.normalize("temperature is -5 degrees", Locale.US)
    assertTrue("Negative number must still expand as minus five: '$negNorm'", negNorm.contains("minus five"))
  }

  @Test
  fun liquidUnitL_expandsNearFinanceWordsWhileCurrencyLakhStaysUnchanged() {
    val milk = SpokenTextNormalizer.normalize("He paid 120 rupees for 2 L of milk", Locale.US)
    assertTrue("Expected 'liters' in '$milk'", milk.contains("two liters of milk"))

    val milkSanitized = SpokenTextNormalizer.sanitizeForKokoro("He paid 120 rupees for 2 L of milk", Locale.US)
    assertTrue("Expected 'liters' in sanitized '$milkSanitized'", milkSanitized.contains("two liters of milk"))

    val lakh = SpokenTextNormalizer.normalize("₹12 L", Locale.forLanguageTag("en-IN"))
    assertFalse("Currency-prefixed ₹12 L must NOT become liters: '$lakh'", lakh.contains("liter"))
    assertTrue("Currency-prefixed ₹12 L should expand as lakh: '$lakh'", lakh.contains("lakh"))

    val lakhSpace = SpokenTextNormalizer.normalize("Rs. 5 L grant", Locale.forLanguageTag("en-IN"))
    assertFalse("Rs. 5 L must NOT become liters: '$lakhSpace'", lakhSpace.contains("liter"))
  }

  @Test
  fun ocrConfusables_repairsRupeeGrAndCommaGroupedGrToCr() {
    val json = assetFile("folio_books/v1/ocr_confusables.json").readText(Charsets.UTF_8)
    val book = OcrConfusablesBook.parseJson(json)
    val repair = OcrLexiconRepair(PackedWordSet.EMPTY, PackedWordSet.EMPTY, book)

    assertEquals("₹12.5 Cr", repair.applyConfusables("₹12.5 Gr"))
    assertEquals("₹  12.5 Cr", repair.applyConfusables("₹  12.5 Gr"))
    assertEquals("₹1,250 Cr", repair.applyConfusables("₹1,250 Gr"))
    assertEquals("₹1,25,000.50 Cr", repair.applyConfusables("₹1,25,000.50 Gr"))
    assertEquals("Rs. 12.5 Cr", repair.applyConfusables("Rs. 12.5 Gr"))
    assertEquals("12 Gr", repair.applyConfusables("12 Gr"))
    assertEquals("Zoom", repair.applyConfusables("Z00m"))

    val normComma = SpokenTextNormalizer.normalize("₹1,250 Gr revenue", Locale.forLanguageTag("en-IN"))
    assertTrue("Expected crore expansion in '$normComma'", normComma.contains("crore"))
  }
}
