package com.example.engine.text

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.audio.VoiceEngineRouter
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
class Prompt3ATextPipelineTest {

  private val hiLocale: Locale = Locale.Builder().setLanguage("hi").setRegion("IN").build()

  @Test
  fun preservesQuotesThroughRoutingAndFullCastThenUnwrapsAtSynthesis() {
    val raw = """Elena said, "We leave at dawn." Marco replied, ‘I’m ready.’"""
    val normalized = SpokenTextNormalizer.normalize(raw, Locale.US, preserveQuotes = true)
    assertTrue("Expected double quotes preserved: $normalized", normalized.contains("\"We leave at dawn.\""))
    assertTrue("Expected curly single quotes preserved: $normalized", normalized.contains("‘I’m ready.’"))

    val chunks = LanguageAndProsodyRouter.route(normalized)
    assertTrue("Expected dialogue chunk for double-quoted line: $chunks", chunks.any { it.voiceRole == VoiceRole.DIALOGUE && it.text.contains("We leave at dawn.") })
    assertTrue("Expected dialogue chunk for curly single-quoted line: $chunks", chunks.any { it.voiceRole == VoiceRole.DIALOGUE && it.text.contains("I’m ready.") })

    val cast = CharacterCastEngine()
    val segments =
      chunks.flatMapIndexed { idx, chunk ->
        cast.splitAndAssign(
          chunk = chunk,
          precedingText = chunks.getOrNull(idx - 1)?.text,
          followingText = chunks.getOrNull(idx + 1)?.text,
          numSpeakers = 53,
          manualNarratorSid = 3,
        )
      }
    assertTrue("Expected Full Cast dialogue segments: $segments", segments.any { it.isDialogue })
    assertTrue("Expected recurring character detection: ${cast.exportCharacterVoices()}", cast.assignedCharacterCount() >= 1)

    val context = ApplicationProvider.getApplicationContext<Context>()
    val router = VoiceEngineRouter(context, KokoroOrtEngine(context))
    try {
      val synthDouble = router.prepareForSynthesis("\"We leave at dawn.\"", padShortStandalone = false)
      val synthSingle = router.prepareForSynthesis("‘I’m ready.’", padShortStandalone = false)
      assertFalse("Quotes must be stripped before Kokoro: $synthDouble", synthDouble.contains('"'))
      assertFalse("Curly single quotes must be stripped before Kokoro: $synthSingle", synthSingle.contains('‘'))
      assertTrue("Contraction apostrophe must remain intact: $synthSingle", synthSingle.contains("I'm ready."))
    } finally {
      router.close()
    }
  }

  @Test
  fun unicodeBoundariesProtectDevanagariSubstringsAndReDoSBudgetStopsRunawayRegex() {
    val rules =
      listOf(
        SpokenTextNormalizer.PronunciationRule(pattern = "कर", replacement = "टैक्स", isRegex = false),
      )
    val result = SpokenTextNormalizer.applyPronunciationRules("जाकर करना सरकार कर।", rules)
    assertEquals("जाकर करना सरकार टैक्स।", result)

    // Catastrophic backtracking regex must terminate cleanly without hanging or altering input.
    val evilRule =
      listOf(
        SpokenTextNormalizer.PronunciationRule(pattern = "(a+)+b", replacement = "X", isRegex = true),
      )
    val evilInput = "a".repeat(32) + "c"
    val startMs = System.currentTimeMillis()
    val safeOutput = SpokenTextNormalizer.applyPronunciationRules(evilInput, evilRule)
    val elapsedMs = System.currentTimeMillis() - startMs
    assertEquals(evilInput, safeOutput)
    assertTrue("ReDoS guard should bail quickly, took ${elapsedMs}ms", elapsedMs < 2_000L)
  }

  @Test
  fun fixesRuleOrderingForPercentRangesAbbreviationsPluralsAndEmptyUrlWrappers() {
    val input =
      "Growth stayed 10–15% across pp. 12–18, e.g., figs. 1 and 2, eqs. 3 and 4 (PDF URL: https://rbi.org.in/a/b) at ₹100/kg."
    val result = SpokenTextNormalizer.normalize(input, Locale.US)

    assertTrue("Expected 'ten to fifteen percent': $result", result.contains("ten to fifteen percent"))
    assertTrue("Expected 'pages twelve to eighteen': $result", result.contains("pages twelve to eighteen"))
    assertTrue("Expected preserved comma after 'for example,': $result", result.contains("for example,"))
    assertTrue("Expected plural 'Figures': $result", result.contains("Figures"))
    assertTrue("Expected plural 'Equations': $result", result.contains("Equations"))
    assertFalse("Dangling empty URL wrapper must be removed: $result", result.contains("PDF URL"))
    assertFalse("Empty parentheses must be removed: $result", result.contains("()"))
    assertTrue("Expected 'rupees per kilogram': $result", result.contains("rupees per kilogram"))
    assertFalse("Raw digits must not leak: $result", result.any { it.isDigit() })

    val singular = SpokenTextNormalizer.normalize("See fig. 1 and eq. 2 (link: https://example.com).", Locale.US)
    assertTrue(singular, singular.contains("Figure one"))
    assertTrue(singular, singular.contains("Equation two"))
    assertFalse(singular, singular.contains("link"))
  }

  @Test
  fun handlesPluralPossessiveKnownAndContextSafeAcronyms() {
    val lex =
      mapOf(
        "n" to "ɛn",
        "r" to "ɑːr",
        "i" to "aɪ",
        "b" to "biː",
        "p" to "piː",
        "d" to "diː",
        "f" to "ɛf",
        "a" to "eɪ",
        "t" to "tiː",
        "m" to "ɛm",
        "u" to "juː",
        "s" to "ɛs",
        "w" to "dʌbəljuː",
        "h" to "eɪtʃ",
        "o" to "oʊ",
        "us" to "ʌs",
        "who" to "huː",
        "in" to "ɪn",
        "no" to "noʊ",
        "the" to "ðə",
        "beginning" to "bɪɡɪnɪŋ",
        "mercy" to "mɜːrsi",
      )

    val nris = EnglishOovG2p.toIpa("NRIs PDFs ATMs UPI's RBI's", lex)
    assertTrue("NRIs should end in aɪz: $nris", nris.contains("ɛn ɑːr aɪz"))
    assertTrue("PDFs should end in ɛfs: $nris", nris.contains("piː diː ɛfs"))
    assertTrue("ATMs should end in ɛmz: $nris", nris.contains("eɪ tiː ɛmz"))
    assertTrue("UPI's should end in aɪz: $nris", nris.contains("juː piː aɪz"))
    assertTrue("RBI's should end in aɪz: $nris", nris.contains("ɑːr biː aɪz"))

    val known = EnglishOovG2p.toIpa("UNESCO UNICEF COVID AADHAAR NASA SEBI", lex)
    assertTrue("UNESCO: $known", known.contains("juːˈnɛskoʊ"))
    assertTrue("UNICEF: $known", known.contains("ˈjuːnɪsɛf"))
    assertTrue("COVID: $known", known.contains("ˈkoʊvɪd"))
    assertTrue("AADHAAR: $known", known.contains("ˈɑːdɑːr"))
    assertTrue("NASA: $known", known.contains("næsə"))
    assertTrue("SEBI: $known", known.contains("ˈseɪbi"))

    val mixed = EnglishOovG2p.toIpa("The US and WHO met in Portland, OR.", lex)
    assertTrue("US should spell in mixed-case: $mixed", mixed.contains("juː ɛs"))
    assertTrue("WHO should spell in mixed-case: $mixed", mixed.contains("dʌbəljuː eɪtʃ oʊ"))
    assertTrue("OR after comma should spell: $mixed", mixed.contains("oʊ ɑːr"))

    val heading1 = EnglishOovG2p.toIpa("IN THE BEGINNING", lex)
    assertEquals("ɪn ðə bɪɡɪnɪŋ", heading1)

    val heading2 = EnglishOovG2p.toIpa("NO MERCY", lex)
    assertEquals("noʊ mɜːrsi", heading2)
  }

  @Test
  fun protectsMissingEnglishAndHindiAbbreviationsFromSentenceSplitting() {
    val enChunks = LanguageAndProsodyRouter.route("Acme Pvt. Ltd. raised Rs. 5 Cr. w.r.t. the ref. order.")
    assertEquals("Expected single EN sentence: $enChunks", 1, enChunks.size)

    val hiChunks = LanguageAndProsodyRouter.route("क्र. सं. एक उदा. स्व. पं. शर्मा का ई.पू. में उल्लेख है।")
    assertEquals("Expected single HI sentence: $hiChunks", 1, hiChunks.size)
  }

  @Test
  fun guardsVolumeLitersSupportsNumericSuffixesAndFormatsHindiTimesAndCodes() {
    val liquid = SpokenTextNormalizer.normalize("Add 2 L water and 1.5 L milk with 500 ml oil.", Locale.US)
    assertFalse("Liquid 2 L must never say lakh: $liquid", liquid.contains("lakh"))

    val bareNoCue = SpokenTextNormalizer.normalize("Total 2 L.", Locale.US)
    assertFalse("Bare 2 L without finance cue must not say lakh: $bareNoCue", bareNoCue.contains("lakh"))

    val finance = SpokenTextNormalizer.normalize("Budget ₹2 L, Rs. 3 L, 10k users, $5m grant, 5M views, 2B reach.", Locale.US)
    assertTrue(finance, finance.contains("two lakh rupees"))
    assertTrue(finance, finance.contains("three lakh"))
    assertTrue(finance, finance.contains("ten thousand"))
    assertTrue(finance, finance.contains("five million dollars"))
    assertTrue(finance, finance.contains("five million views"))
    assertTrue(finance, finance.contains("two billion reach"))

    val hiTime = SpokenTextNormalizer.normalize("बैठक 5:30 PM, 9:00 AM और 8:00 पर है।", hiLocale)
    assertFalse("Hindi time must not contain English AM/PM: $hiTime", hiTime.contains("A M") || hiTime.contains("P M") || hiTime.contains("o'clock"))
    assertTrue("Expected शाम for 5:30 PM: $hiTime", hiTime.contains("शाम") && hiTime.contains("बजकर"))
    assertTrue("Expected सुबह/बजे for 9:00 AM: $hiTime", hiTime.contains("सुबह") && hiTime.contains("बजे"))

    val codes = SpokenTextNormalizer.normalize("CO2 H2O MP3 MP4 B12 3D 4G 5G A4 N95 COVID-19", Locale.US)
    assertFalse("Codes must leave zero raw digits for Kokoro: $codes", codes.any { it.isDigit() })
    assertTrue(codes, codes.contains("C O two"))
    assertTrue(codes, codes.contains("H two O"))
    assertTrue(codes, codes.contains("M P three"))
    assertTrue(codes, codes.contains("M P four"))
    assertTrue(codes, codes.contains("four G"))
    assertTrue(codes, codes.contains("five G"))
    assertTrue(codes, codes.contains("COVID nineteen"))
  }

  @Test
  fun phonemizeToChunksUsesEnglishLexiconAndRetainsHindiAnusvaraNasal() {
    val supportedWithoutTilde =
      (" .,:;!?" + "abcdefghijklmnopqrstuvwxyzəɪɛæɒʌʊɔɑɡʃʒθðŋʰːˈˌʋɦɲɳʈɖɽ").map { it.code }.toSet()
    val customLex = mapOf("zoom" to "zuːm", "bank" to "bæŋk")

    val chunks =
      HindiDevanagariG2p.phonemizeToChunks(
        text = "आज Zoom और bank की बैठक",
        supportedCodepoints = supportedWithoutTilde,
        englishLexicon = customLex,
      )
    val decoded = chunks.joinToString(" ") { arr -> buildString { arr.forEach { appendCodePoint(it) } } }
    assertTrue("Expected lexicon IPA for zoom: $decoded", decoded.contains("zuːm"))
    assertTrue("Expected lexicon IPA for bank: $decoded", decoded.contains("bæŋk"))

    val samvad = HindiDevanagariG2p.toIpa("संवाद", supportedCodepoints = supportedWithoutTilde)
    assertTrue("संवाद should preserve nasal 'm' before ʋ: $samvad", samvad.contains("mʋ") || samvad.contains("mv"))

    val sansar = HindiDevanagariG2p.toIpa("संसार", supportedCodepoints = supportedWithoutTilde)
    assertTrue("संसार should preserve nasal 'n' before s: $sansar", sansar.contains("ns"))

    val singh = HindiDevanagariG2p.toIpa("सिंह", supportedCodepoints = supportedWithoutTilde)
    assertTrue("सिंह should preserve nasal 'n' before ɦ: $singh", singh.contains("nɦ") || singh.contains("nh"))
  }

  @Test
  fun readingStylePreservesShortClauseAndLongSceneBreakPauses() {
    val clauseChunk = SpeechChunk("First clause,", 1.0f, 0L, 120L, VoiceRole.NARRATION, ScriptType.LATIN)
    val sceneBreak = SpeechChunk("End of scene.", 1.0f, 0L, 1100L, VoiceRole.NARRATION, ScriptType.LATIN, isParagraphEnd = true, isSceneOrChapterBreak = true)

    assertEquals(120L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STORYTELLER, clauseChunk))
    assertEquals(120L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STUDY_TUTOR, clauseChunk))
    assertEquals(120L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.BEDTIME_CALM, clauseChunk))
    assertEquals(120L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.REPORTER, clauseChunk))

    assertEquals(1100L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STORYTELLER, sceneBreak))
    assertEquals(1100L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.REPORTER, sceneBreak))
  }
}
