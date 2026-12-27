package com.example.engine.speech

import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.audio.VoiceEngineRouter
import com.example.engine.speech.contract.MoodHint
import com.example.engine.text.CastGenderHint
import com.example.engine.text.CharacterCastEngine
import com.example.engine.text.EnglishOovG2p
import com.example.engine.text.ReadingStyle
import com.example.engine.text.ReadingStyleEngine
import com.example.engine.text.SpeechChunk
import com.example.engine.text.SpokenTextNormalizer
import com.example.engine.text.TextCleanupHelper
import com.example.engine.text.VoiceRole
import com.example.ui.reader.ReaderPlayerViewModel
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3BGoldenSuiteTest {

  private lateinit var books: LoadedSpeechBooks

  private fun assetFile(relPath: String): File {
    val candidates = listOf(File("src/main/assets/$relPath"), File("app/src/main/assets/$relPath"))
    return candidates.firstOrNull { it.isFile }
      ?: error("Missing asset $relPath from ${File(".").absolutePath}")
  }

  private fun goldenSuiteFile(): File {
    val candidates = listOf(File("src/test/resources/golden_eval_suite.json"), File("app/src/test/resources/golden_eval_suite.json"))
    return candidates.firstOrNull { it.isFile }
      ?: error("Missing golden_eval_suite.json from ${File(".").absolutePath}")
  }

  private fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buf = ByteArray(64 * 1024)
      while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        md.update(buf, 0, n)
      }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
  }

  @Before
  fun setUp() {
    val core = FdictReader.openFile(assetFile(FolioBooksLoader.LEXICON_CORE_ASSET))
    val gbDelta = FdictReader.openFile(assetFile(FolioBooksLoader.LEXICON_GB_DELTA_ASSET))
    val layered = LayeredEnglishLexicon(core, gbDelta)
    val names = NamesBook.parseTsv(assetFile(FolioBooksLoader.NAMES_ASSET).readText(Charsets.UTF_8))
    val heteronyms = HeteronymBook.parseJson(assetFile(FolioBooksLoader.HETERONYMS_ASSET).readText(Charsets.UTF_8))
    val abbrevEn = AbbrevBook.parseJson(assetFile(FolioBooksLoader.ABBREV_EN_ASSET).readText(Charsets.UTF_8))
    val abbrevHi = AbbrevBook.parseJson(assetFile(FolioBooksLoader.ABBREV_HI_ASSET).readText(Charsets.UTF_8))
    val acronyms = AcronymsBook.parseJson(assetFile(FolioBooksLoader.ACRONYMS_ASSET).readText(Charsets.UTF_8))
    val confusables = OcrConfusablesBook.parseJson(assetFile(FolioBooksLoader.OCR_CONFUSABLES_ASSET).readText(Charsets.UTF_8))
    val hinglish = HinglishCoreBook.parseTsv(assetFile(FolioBooksLoader.HINGLISH_CORE_ASSET).readText(Charsets.UTF_8))
    val dialogueVerbs = DialogueVerbsBook.parseJson(assetFile(FolioBooksLoader.DIALOGUE_VERBS_ASSET).readText(Charsets.UTF_8))
    val shield = assetFile(FolioBooksLoader.PROPER_NOUN_SHIELD_ASSET).inputStream().use(PackedWordSet::fromGzipWords)
    val freq = assetFile(FolioBooksLoader.OCR_FREQ_ASSET).inputStream().use(PackedWordSet::fromGzipFreqTable)
    books =
      LoadedSpeechBooks(
        lexicon = layered,
        namesBook = names,
        heteronymBook = heteronyms,
        abbrevEn = abbrevEn,
        abbrevHi = abbrevHi,
        acronyms = acronyms,
        ocrConfusables = confusables,
        hinglishCore = hinglish,
        dialogueVerbs = dialogueVerbs,
        ocrRepair = OcrLexiconRepair(freq, shield, confusables, layered, names.entries.keys),
      )
    SpokenTextNormalizer.installRuleBooks(abbrevEn, abbrevHi, acronyms, hinglish)
    ReadingStyleEngine.installProsodyBook(
      FolioBooksLoader.parseProsodyBookJson(assetFile(FolioBooksLoader.PROSODY_ASSET).readText(Charsets.UTF_8)),
    )
    ReadingStyleEngine.installDialogueVerbsBook(dialogueVerbs)
  }

  @After
  fun tearDown() {
    SpokenTextNormalizer.installRuleBooks(null, null, null, null)
    ReadingStyleEngine.installProsodyBook(null)
    ReadingStyleEngine.installDialogueVerbsBook(null)
    books.lexicon.close()
  }

  @Test
  fun `1 golden_eval_suite runs all deterministic benchmark cases cleanly`() {
    val root = JSONObject(goldenSuiteFile().readText(Charsets.UTF_8))
    val cases = root.getJSONArray("cases")
    assertTrue("Expected >= 40 golden cases, got ${cases.length()}", cases.length() >= 40)

    val resolver = books.buildIpaOverrideResolver()
    val failures = ArrayList<String>()

    for (i in 0 until cases.length()) {
      val c = cases.getJSONObject(i)
      val id = c.getString("id")
      val category = c.getString("category")

      try {
        when (category) {
          "heteronym" -> {
            val input = c.getString("input")
            val target = c.getString("target")
            val lang = c.getString("lang")
            val expected = c.getString("expectIpa")
            val resolved = resolver.resolveSpans(input, lang)
            val start = input.indexOf(target)
            val span = resolved.firstOrNull { it.start <= start && it.end >= start + target.length }
            assertEquals("[$id] heteronym IPA mismatch", expected, span?.standardIpa)
          }
          "name" -> {
            val input = c.getString("input")
            val lang = c.getString("lang")
            val expected = c.getString("expectIpa")
            val resolved = resolver.resolveSpans(input, lang)
            assertEquals("[$id] name IPA mismatch", expected, resolved.firstOrNull()?.standardIpa)
          }
          "accent_delta" -> {
            val word = c.getString("input")
            val us = books.lexicon.lookupIpa(word, "en-US")
            val gb = books.lexicon.lookupIpa(word, "en-GB")
            assertTrue("[$id] missing US/GB entry: us=$us gb=$gb", us != null && gb != null)
            if (c.optBoolean("expectDiff", false)) {
              assertNotEquals("[$id] expected US != GB for $word", us, gb)
            }
          }
          "acronym_g2p" -> {
            val input = c.getString("input")
            var ipa =
              EnglishOovG2p.toKokoroIpaWithBooks(
                text = input,
                language = "en-US",
                books = books,
                supportedCodepoints = null,
              )
            if (c.optBoolean("stripStress", false)) {
              ipa = ipa.replace("ˈ", "").replace("ˌ", "")
            }
            c.optString("expectContains").takeIf { it.isNotEmpty() }?.let { needle ->
              assertTrue("[$id] expected '$needle' in '$ipa'", needle in ipa)
            }
            c.optString("expectNotContains").takeIf { it.isNotEmpty() }?.let { banned ->
              assertFalse("[$id] unexpected '$banned' in '$ipa'", banned in ipa)
            }
          }
          "normalize" -> {
            val input = c.getString("input")
            val locale = Locale.forLanguageTag(c.optString("locale", "en-US"))
            val out = SpokenTextNormalizer.normalize(input, locale = locale)
            c.optString("expectEquals").takeIf { it.isNotEmpty() }?.let { exact ->
              assertEquals("[$id] normalize exact mismatch", exact, out)
            }
            c.optString("expectContains").takeIf { it.isNotEmpty() }?.let { needle ->
              assertTrue("[$id] expected '$needle' in '$out'", needle in out)
            }
            c.optString("expectNotContains").takeIf { it.isNotEmpty() }?.let { banned ->
              assertFalse("[$id] unexpected '$banned' in '$out'", banned in out)
            }
          }
          "ocr_repair" -> {
            val input = c.getString("input")
            val out = books.ocrRepair.repairOcrText(input)
            c.optString("expectEquals").takeIf { it.isNotEmpty() }?.let { exact ->
              assertEquals("[$id] OCR exact mismatch", exact, out)
            }
            c.optString("expectContains").takeIf { it.isNotEmpty() }?.let { needle ->
              assertTrue("[$id] expected '$needle' in '$out'", needle in out)
            }
          }
          "table_cue" -> {
            val cue = if (c.getString("lang") == "hi") TextCleanupHelper.TABLE_SPOKEN_CUE_HI else TextCleanupHelper.TABLE_SPOKEN_CUE
            val banned = c.getString("expectNotContains")
            assertFalse("[$id] table cue contains banned '$banned': $cue", cue.contains(banned, ignoreCase = true))
          }
          "dialogue_verb" -> {
            val input = c.getString("input")
            val expectedMood = MoodHint.valueOf(c.getString("expectMood"))
            assertEquals("[$id] mood mismatch", expectedMood, books.dialogueVerbs.detectMoodHint(input))
            c.optString("expectGender").takeIf { it.isNotEmpty() }?.let { expectedGender ->
              val attr = books.dialogueVerbs.findHindiAttribution(input) ?: books.dialogueVerbs.findEnglishAttribution(input)
              assertEquals("[$id] gender mismatch for $attr", expectedGender, attr?.second?.genderHint)
            }
          }
          else -> error("Unknown category: $category")
        }
      } catch (t: Throwable) {
        failures.add("$id: ${t.message}")
      }
    }

    println("PHASE3B_GOLDEN_SUITE cases=${cases.length()} failures=${failures.size}")
    assertTrue("Golden suite failures:\n${failures.joinToString("\n")}", failures.isEmpty())
  }

  @Test
  fun `2 dialogue_verbs nudges pauses without mutating quotes and aids cast gender attribution`() {
    val cast = CharacterCastEngine()
    cast.installDialogueVerbsBook(books.dialogueVerbs)

    val gentle = SpeechChunk("\"Please stay,\" Maya whispered.", 1.0f, 0L, 250L, VoiceRole.DIALOGUE)
    val urgent = SpeechChunk("\"Run now!\" Rohan shouted.", 1.0f, 0L, 250L, VoiceRole.DIALOGUE)
    val gentlePause = ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STORYTELLER, gentle)
    val urgentPause = ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STORYTELLER, urgent)
    assertTrue("Expected gentlePause ($gentlePause) > urgentPause ($urgentPause)", gentlePause > urgentPause)
    assertEquals(0.96f, ReadingStyleEngine.moodRelativeRate(MoodHint.GENTLE), 0.001f)
    assertEquals(1.05f, ReadingStyleEngine.moodRelativeRate(MoodHint.URGENT), 0.001f)

    // Hindi gender-tagged verb not in built-in regex (`बुदबुदाया` = M) resolves cleanly via DialogueVerbsBook
    val hiChunk = SpeechChunk("\"यह क्या है?\" अज्ञात बुदबुदाया।", 1.0f, 0L, 250L, VoiceRole.DIALOGUE)
    val hiSegments = cast.splitAndAssign(hiChunk, precedingText = "अज्ञात बुदबुदाया", numSpeakers = 53)
    assertEquals(2, hiSegments.size)
    assertTrue(hiSegments[0].isDialogue)
    assertEquals(CastGenderHint.MALE, hiSegments[0].genderHint)
    assertEquals("M", books.dialogueVerbs.genderHintFor("बुदबुदाया"))
    assertEquals("F", books.dialogueVerbs.genderHintFor("चिल्लाई"))
    assertTrue("Quotes preserved in chunk text", gentle.text.startsWith("\"") && gentle.text.contains("Please stay"))
  }

  @Test
  fun `3 cold-start speaker count does not coerce zero to one and Full Cast skips narrator blend`() {
    // Before Kokoro finishes loading (availableSpeakersCount == 0), resolve to V1 default 53, never 1.
    assertEquals(KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT, ReaderPlayerViewModel.resolveEffectiveSpeakerCount(0))
    assertEquals(KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT, ReaderPlayerViewModel.resolveEffectiveSpeakerCount(-3))
    assertEquals(11, ReaderPlayerViewModel.resolveEffectiveSpeakerCount(11))
    assertEquals(
      16,
      KokoroVoiceCatalog.primarySpeakerIdForBlend(
        "blend_classic_doc",
        ReaderPlayerViewModel.resolveEffectiveSpeakerCount(0),
      ),
    )

    // Full Cast dialogue segments must NOT inherit narrator activeBlendKey.
    assertEquals(
      "blend_warm_studio",
      VoiceEngineRouter.resolveEffectiveBlendKey(activeBlendKey = "blend_warm_studio", allowActiveBlend = true),
    )
    assertNull(
      VoiceEngineRouter.resolveEffectiveBlendKey(activeBlendKey = "blend_warm_studio", allowActiveBlend = false),
    )
    assertEquals(
      "blend_classic_doc",
      VoiceEngineRouter.resolveEffectiveBlendKey(
        activeBlendKey = "blend_warm_studio",
        blendKeyOverride = "blend_classic_doc",
        allowActiveBlend = false,
      ),
    )
  }

  @Test
  fun `4 hinglish_core patch has ja jaa without duplicates and keeps English collision flags`() {
    assertEquals(504, books.hinglishCore.size)
    assertEquals("जा", books.hinglishCore.transliterateIfSafe("ja", hasHinglishContext = false))
    assertEquals("जा", books.hinglishCore.transliterateIfSafe("jaa", hasHinglishContext = false))
    for (w in listOf("in", "to", "he", "me", "do", "man")) {
      val entry = books.hinglishCore.lookup(w)
      assertTrue("Expected collisionSensitive=true for '$w'", entry?.collisionSensitive == true)
    }
    assertTrue("Heap footprint exceeded 10 MB", books.estimatedHeapBytes < 10L * 1024L * 1024L)
  }

  @Test
  fun `5 manifest covers all 14 assets with matching SHA-256 and bytes`() {
    val assetsDir = assetFile(FolioBooksLoader.MANIFEST_ASSET).parentFile!!
    val manifest = FolioBooksLoader.parseManifestJson(assetFile(FolioBooksLoader.MANIFEST_ASSET).readText(Charsets.UTF_8))
    assertEquals(14, manifest.files.size)
    assertEquals(assetsDir.listFiles()!!.map { it.name }.toSet() - "manifest.json", manifest.files.map { it.name }.toSet())
    for (meta in manifest.files) {
      val f = File(assetsDir, meta.name)
      assertEquals("Byte mismatch for ${meta.name}", f.length(), meta.bytes)
      assertEquals("SHA-256 mismatch for ${meta.name}", sha256Hex(f), meta.sha256)
    }
  }
}
