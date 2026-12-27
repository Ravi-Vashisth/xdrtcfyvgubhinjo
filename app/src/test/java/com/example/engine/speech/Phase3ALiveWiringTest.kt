package com.example.engine.speech

import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.speech.contract.IpaOverrideSource
import com.example.engine.speech.kokoro.KokoroIpaMapper
import com.example.engine.text.EnglishOovG2p
import com.example.engine.text.KokoroTokenizer
import com.example.engine.text.OcrPageExtractor
import com.example.engine.text.SpokenTextNormalizer
import com.example.engine.text.TextCleanupHelper
import java.io.File
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3ALiveWiringTest {

  private var openBooks: LoadedSpeechBooks? = null

  @After
  fun tearDown() {
    SpokenTextNormalizer.resetRuleBooksForTest()
    OcrPageExtractor.installOcrRepair(null)
    openBooks?.lexicon?.close()
    openBooks = null
  }

  private fun assetFile(relPath: String): File {
    val direct = File("src/main/assets/$relPath")
    if (direct.isFile) return direct
    val fromRoot = File("app/src/main/assets/$relPath")
    if (fromRoot.isFile) return fromRoot
    error("Cannot locate asset file: $relPath (cwd=${File(".").absolutePath})")
  }

  private fun loadRealBooks(): Pair<LoadedSpeechBooks, Long> {
    val startNs = System.nanoTime()
    val core = FdictReader.openFile(assetFile(FolioBooksLoader.LEXICON_CORE_ASSET))!!
    val gbDelta = FdictReader.openFile(assetFile(FolioBooksLoader.LEXICON_GB_DELTA_ASSET))!!
    val layered = LayeredEnglishLexicon(core, gbDelta)
    val names = NamesBook.parseTsv(assetFile(FolioBooksLoader.NAMES_ASSET).readText(Charsets.UTF_8))
    val heteronyms = HeteronymBook.parseJson(assetFile(FolioBooksLoader.HETERONYMS_ASSET).readText(Charsets.UTF_8))
    val abbrevEn = AbbrevBook.parseJson(assetFile(FolioBooksLoader.ABBREV_EN_ASSET).readText(Charsets.UTF_8))
    val abbrevHi = AbbrevBook.parseJson(assetFile(FolioBooksLoader.ABBREV_HI_ASSET).readText(Charsets.UTF_8))
    val acronyms = AcronymsBook.parseJson(assetFile(FolioBooksLoader.ACRONYMS_ASSET).readText(Charsets.UTF_8))
    val confusables = OcrConfusablesBook.parseJson(assetFile(FolioBooksLoader.OCR_CONFUSABLES_ASSET).readText(Charsets.UTF_8))
    val hinglish = HinglishCoreBook.parseTsv(assetFile(FolioBooksLoader.HINGLISH_CORE_ASSET).readText(Charsets.UTF_8))
    val shield = assetFile(FolioBooksLoader.PROPER_NOUN_SHIELD_ASSET).inputStream().use(PackedWordSet::fromGzipWords)
    val freq = assetFile(FolioBooksLoader.OCR_FREQ_ASSET).inputStream().use(PackedWordSet::fromGzipFreqTable)
    val books = LoadedSpeechBooks(
      lexicon = layered,
      namesBook = names,
      heteronymBook = heteronyms,
      abbrevEn = abbrevEn,
      abbrevHi = abbrevHi,
      acronyms = acronyms,
      ocrConfusables = confusables,
      hinglishCore = hinglish,
      ocrRepair = OcrLexiconRepair(freq, shield, confusables, layered, names.entries.keys),
    )
    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
    openBooks = books
    return books to elapsedMs
  }

  private fun misakiStyleTokenToId(): Map<Int, Long> {
    val chars =
      " !',.:;?abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ" +
        "ɑɐɒæβɔɕçðɖdzʤəɘɚɛɜʩɡɢɣɤɦɧħɥʜɨɪʝɭɬɫɮʟɱɯɰŋɳɲɴøɵɸθœɶピーɹɻɾʁɽʂʃʈʧʉʊʋⱱʌɣʎʏʑʐʒʔʡʕʢǀǁǂǃ" +
        "ˈˌːˑʼʴʰʲˠˤ˞↓↑→↗↘'̩'ᵻ"
    val map = LinkedHashMap<Int, Long>()
    var id = 1L
    chars.codePoints().forEach { cp -> map.putIfAbsent(cp, id++) }
    return map
  }

  private fun pureStandardIpaTokenToId(): Map<Int, Long> {
    val chars =
      " !',.:;?abcdefghijklmnopqrstuvwxyz" +
        "ɑɐɒæβɔɕçðɖəɘɚɛɜɡɢɣɤɦɧħɥʜɨɪʝɭɬɫɮʟɱɯɰŋɳɲɴøɵɸθœɶɹɻɾʁɽʂʃʈʉʊʋⱱʌʎʏʑʐʒʔʡʕʢ" +
        "ˈˌːˑʼʴʰʲˠˤ˞"
    val map = LinkedHashMap<Int, Long>()
    var id = 1L
    chars.codePoints().forEach { cp -> map.putIfAbsent(cp, id++) }
    return map
  }

  @Test
  fun `1 live English resolution handles heteronyms names US vs GB and User Custom Rules highest priority`() {
    val (books, loadMs) = loadRealBooks()
    val heapMb = books.estimatedHeapBytes / (1024.0 * 1024.0)
    assertTrue("Expected Java heap < 10 MB, got $heapMb MB", books.estimatedHeapBytes < 10L * 1024L * 1024L)
    assertTrue(books.hasAnyLoadedData)

    val pureCodepoints = pureStandardIpaTokenToId().keys
    val readPresent = EnglishOovG2p.toKokoroIpaWithBooks("I read books", "en-US", books, supportedCodepoints = pureCodepoints)
    val readPast = EnglishOovG2p.toKokoroIpaWithBooks("I have read it", "en-US", books, supportedCodepoints = pureCodepoints)
    assertNotEquals("Heteronym 'read' must differ between present and past", readPresent, readPast)
    assertTrue("Present 'read' should contain /i/ vowel: $readPresent", readPresent.contains("i"))
    assertTrue("Past 'read' should contain /ɛ/ vowel: $readPast", readPast.contains("ɛ"))

    val bengaluru = EnglishOovG2p.toKokoroIpaWithBooks("Bengaluru", "en-US", books, supportedCodepoints = pureCodepoints)
    assertEquals("ˈbɛŋɡəluːruː", bengaluru)

    // Verify US vs GB accent selection matches speaker IDs (af_heart=3 -> en-US, bf_emma=20 -> en-GB)
    assertEquals("en-US", KokoroOrtEngine.resolveEnglishLanguageTag(speakerId = 3, numSpeakers = 54))
    assertEquals("en-GB", KokoroOrtEngine.resolveEnglishLanguageTag(speakerId = 20, numSpeakers = 54))
    val schedUs = EnglishOovG2p.toKokoroIpaWithBooks("schedule", "en-US", books, supportedCodepoints = pureCodepoints)
    val schedGb = EnglishOovG2p.toKokoroIpaWithBooks("schedule", "en-GB", books, supportedCodepoints = pureCodepoints)
    assertNotEquals("Expected distinct US vs GB IPA for 'schedule'", schedUs, schedGb)

    // User Custom Rule (slash-delimited IPA) beats Names, Heteronym, and .fdict
    val userRules =
      listOf(
        SpokenTextNormalizer.PronunciationRule("Bengaluru", "/ˈjuːzər/"),
        SpokenTextNormalizer.PronunciationRule("read", "/ˈkʌstəm/"),
        SpokenTextNormalizer.PronunciationRule("schedule", "/ˈmɑɪrʊl/"),
      )
    val userLayer = EnglishOovG2p.buildUserCustomIpaLayer(userRules)
    assertTrue(EnglishOovG2p.isSlashIpaRule(userRules[0]))
    val resolver = books.buildIpaOverrideResolver(userCustomLayer = userLayer)
    val resolvedB = resolver.resolve("Bengaluru", "en-US").first()
    val resolvedR = resolver.resolve("I have read it", "en-US").first { it.span.start == 7 }
    val resolvedS = resolver.resolve("schedule", "en-GB").first()
    assertEquals(IpaOverrideSource.USER_CUSTOM, resolvedB.source)
    assertEquals(IpaOverrideSource.USER_CUSTOM, resolvedR.source)
    assertEquals(IpaOverrideSource.USER_CUSTOM, resolvedS.source)

    val customB =
      EnglishOovG2p.toKokoroIpaWithBooks(
        "Bengaluru",
        "en-US",
        books,
        supportedCodepoints = pureCodepoints,
        userCustomLayer = userLayer,
      )
    assertEquals("ˈjuːzər", customB)

    // Plain-text custom rule still beats built-in text normalization cleanly
    val plainCustom =
      SpokenTextNormalizer.applyPronunciationRules(
        "Welcome to Bengaluru",
        listOf(SpokenTextNormalizer.PronunciationRule("Bengaluru", "ben ga loo roo")),
      )
    assertEquals("Welcome to ben ga loo roo", plainCustom)

    println(
      "PHASE3A_METRICS loadMs=$loadMs heapBytes=${books.estimatedHeapBytes} " +
        "heapMB=${"%.2f".format(Locale.US, heapMb)} " +
        "names=${books.namesBook.size} heteronyms=${books.heteronymBook.size} " +
        "abbrevEn=${books.abbrevEn.size} abbrevHi=${books.abbrevHi.size} " +
        "hinglish=${books.hinglishCore.size}",
    )
    println("PHASE3A_SAMPLE readPresent=$readPresent | readPast=$readPast")
    println("PHASE3A_SAMPLE bengaluru=$bengaluru | customBengaluru=$customB")
    println("PHASE3A_SAMPLE schedule_US=$schedUs | schedule_GB=$schedGb")
  }

  @Test
  fun `2 live SpokenTextNormalizer handles acronyms currency Hindi abbrev and Hinglish collision guard`() {
    val (books, _) = loadRealBooks()
    SpokenTextNormalizer.installRuleBooks(
      abbrevEn = books.abbrevEn,
      abbrevHi = books.abbrevHi,
      acronyms = books.acronyms,
      hinglish = books.hinglishCore,
    )

    val bizRaw = "NASA and RBI in the US told us about PDFs worth ₹12.5 Cr."
    val bizNorm = SpokenTextNormalizer.normalize(bizRaw, locale = Locale.US)
    assertTrue("Expected NASA kept intact: $bizNorm", bizNorm.contains("NASA"))
    assertTrue("Expected RBI kept intact: $bizNorm", bizNorm.contains("RBI"))
    assertTrue("Expected US kept intact: $bizNorm", bizNorm.contains("US"))
    assertTrue("Expected lowercase 'us' kept intact: $bizNorm", bizNorm.contains(" us "))
    assertTrue("Expected PDFs kept intact: $bizNorm", bizNorm.contains("PDFs"))
    assertTrue("Expected spoken crore rupees: $bizNorm", bizNorm.contains("twelve point five crore rupees"))

    // Verify acronym layer differentiates NASA (speak as word), RBI/US/PDFs (spell), lowercase 'us' (.fdict)
    val pureCodepoints = pureStandardIpaTokenToId().keys
    val bizIpa = EnglishOovG2p.toKokoroIpaWithBooks(bizNorm, "en-US", books, supportedCodepoints = pureCodepoints)
    val bizIpaNoStress = bizIpa.replace("ˈ", "").replace("ˌ", "")
    assertTrue("Expected NASA spoken as word /næsə/: $bizIpa", bizIpaNoStress.contains("næsə"))
    assertTrue("Expected RBI spelled out: $bizIpa", bizIpaNoStress.contains("ɑɹ bi aɪ"))
    assertTrue("Expected US spelled out: $bizIpa", bizIpaNoStress.contains("ju ɛs"))
    assertTrue("Expected lowercase 'us' as word /ʌs/: $bizIpa", bizIpaNoStress.contains(" ʌs "))
    assertTrue("Expected PDFs spelled out: $bizIpa", bizIpaNoStress.contains("pi di ɛfs"))

    val hiRaw = "डॉ. शर्मा ने पृ.सं. 4 पर श्रीमती. वर्मा का नाम लिखा।"
    val hiNorm = SpokenTextNormalizer.normalize(hiRaw, locale = Locale.forLanguageTag("hi-IN"))
    assertTrue("Expected डॉ. expanded: $hiNorm", hiNorm.contains("डॉक्टर शर्मा"))
    assertTrue("Expected पृ.सं. expanded before पृ.: $hiNorm", hiNorm.contains("पृष्ठ संख्या"))
    assertTrue("Expected श्रीमती. expanded: $hiNorm", hiNorm.contains("श्रीमती वर्मा"))

    val enAbbrevRaw = "See Sec. 2, Fig. 3, cf. ibid. for details."
    val enAbbrevNorm = SpokenTextNormalizer.normalize(enAbbrevRaw, locale = Locale.US)
    assertTrue("Expected Sec. expanded: $enAbbrevNorm", enAbbrevNorm.contains("Section two"))
    assertTrue("Expected Fig. expanded: $enAbbrevNorm", enAbbrevNorm.contains("Figure three"))
    assertTrue("Expected cf. expanded from abbrev_en.json: $enAbbrevNorm", enAbbrevNorm.contains("compare"))
    assertTrue("Expected ibid. expanded from abbrev_en.json: $enAbbrevNorm", enAbbrevNorm.contains("in the same source"))

    // Hinglish sentence converts cleanly while pure English + single-loanword English stay untouched
    val hinglishRaw = "main ghar ja raha hoon"
    val hinglishNorm = SpokenTextNormalizer.normalize(hinglishRaw, locale = Locale.US)
    assertTrue("Expected Devanagari conversion for Hinglish: $hinglishNorm", hinglishNorm.contains("मैं") && hinglishNorm.contains("घर"))

    val pureEnglishRaw = "He said to me in the man cave or so."
    val pureEnglishNorm = SpokenTextNormalizer.normalize(pureEnglishRaw, locale = Locale.US)
    assertEquals(pureEnglishRaw, pureEnglishNorm)
    assertFalse(SpokenTextNormalizer.hasStrongHinglishContext(pureEnglishRaw))

    val singleLoanwordRaw = "He said namaste to me in the man cave."
    val singleLoanwordNorm = SpokenTextNormalizer.normalize(singleLoanwordRaw, locale = Locale.US)
    assertEquals(singleLoanwordRaw, singleLoanwordNorm)
    assertFalse(SpokenTextNormalizer.hasStrongHinglishContext(singleLoanwordRaw))

    println("PHASE3A_SAMPLE bizRaw=$bizRaw -> bizNorm=$bizNorm")
    println("PHASE3A_SAMPLE bizIpa=$bizIpa")
    println("PHASE3A_SAMPLE hiRaw=$hiRaw -> hiNorm=$hiNorm")
    println("PHASE3A_SAMPLE hinglishRaw=$hinglishRaw -> hinglishNorm=$hinglishNorm")
    println("PHASE3A_SAMPLE pureEnglishNorm=$pureEnglishNorm")
  }

  @Test
  fun `3 live OcrPageExtractor repairs OCR tokens protects nouns and digital text bypass stays untouched`() {
    val (books, _) = loadRealBooks()
    OcrPageExtractor.installOcrRepair(books.ocrRepair)

    val ocrRaw = "Join Z00m for H20 report worth र1,25,000 in bengaluru, hyderabad, and worcester."
    val repaired = OcrPageExtractor.cleanOcrText(ocrRaw)
    assertTrue("Expected Z00m -> Zoom: $repaired", repaired.contains("Zoom"))
    assertTrue("Expected H20 -> H2O: $repaired", repaired.contains("H2O"))
    assertTrue("Expected र1,25,000 -> ₹1,25,000: $repaired", repaired.contains("₹1,25,000"))
    assertTrue("Expected bengaluru untouched: $repaired", repaired.contains("bengaluru"))
    assertTrue("Expected hyderabad untouched: $repaired", repaired.contains("hyderabad"))
    assertTrue("Expected worcester untouched: $repaired", repaired.contains("worcester"))

    // Clean digital text bypass (no OcrLexiconRepair invoked) preserves text verbatim
    val digitalBypass = TextCleanupHelper.joinLines(listOf(ocrRaw))
    assertTrue("Digital bypass must not alter Z00m: $digitalBypass", digitalBypass.contains("Z00m"))
    assertTrue("Digital bypass must not alter H20: $digitalBypass", digitalBypass.contains("H20"))
    assertTrue("Digital bypass must not alter र1,25,000: $digitalBypass", digitalBypass.contains("र1,25,000"))

    val noRepairInstalled = OcrPageExtractor.cleanOcrText(ocrRaw, ocrRepair = null)
    assertEquals(ocrRaw, noRepairInstalled)

    println("PHASE3A_SAMPLE ocrRaw=$ocrRaw")
    println("PHASE3A_SAMPLE ocrRepaired=$repaired")
  }

  @Test
  fun `4 KokoroIpaMapper maps both Misaki and pure Standard-IPA token sets without drops or double-phonemizing`() {
    val misakiMap = misakiStyleTokenToId()
    val pureMap = pureStandardIpaTokenToId()
    val standardInput = "ˈʃɛdʒuːl eɪ aɪ aʊ ɔɪ oʊ əʊ tʃ dʒ ɾ ˈbɛŋɡəluːruː"

    val misakiDropped = StringBuilder()
    val misakiChunks =
      KokoroIpaMapper.mapStandardIpaToTokenChunks(
        standardIpa = standardInput,
        tokenToId = misakiMap,
        onDroppedChars = { misakiDropped.append(it) },
      )
    assertTrue("Expected non-empty Misaki token chunks", misakiChunks.isNotEmpty())
    assertEquals("Expected zero dropped chars on Misaki tokens.txt", "", misakiDropped.toString())

    val misakiMapped = KokoroIpaMapper.standardIpaToKokoroEn(standardInput, misakiMap.keys)
    assertTrue("Expected Misaki shorthand A/I/W/Y/O/Q/ʧ/ʤ/T: $misakiMapped", misakiMapped.contains('A') && misakiMapped.contains('ʧ') && misakiMapped.contains('ʤ') && misakiMapped.contains('T'))
    // Idempotence: running mapper a second time produces identical output (no double-phonemizing)
    assertEquals(misakiMapped, KokoroIpaMapper.standardIpaToKokoroEn(misakiMapped, misakiMap.keys))

    val pureDropped = StringBuilder()
    val pureChunks =
      KokoroIpaMapper.mapStandardIpaToTokenChunks(
        standardIpa = standardInput,
        tokenToId = pureMap,
        onDroppedChars = { pureDropped.append(it) },
      )
    assertTrue("Expected non-empty pure Standard-IPA token chunks", pureChunks.isNotEmpty())
    assertEquals("Expected zero dropped chars on pure Standard-IPA tokens.txt", "", pureDropped.toString())

    val pureMapped = KokoroIpaMapper.standardIpaToKokoroEn(standardInput, pureMap.keys)
    assertEquals("Pure Standard-IPA tokens.txt must not inject Misaki shorthand", standardInput, pureMapped)
    assertEquals(pureMapped, KokoroIpaMapper.standardIpaToKokoroEn(pureMapped, pureMap.keys))

    // Verify KokoroTokenizer handles pre-mapped IPA without extra dropped chars
    val directDropped = StringBuilder()
    val directChunks = KokoroTokenizer.tokenizeIpaToChunks(misakiMapped, misakiMap, onDroppedChars = { directDropped.append(it) })
    assertTrue(directChunks.isNotEmpty())
    assertEquals("", directDropped.toString())

    println("PHASE3A_SAMPLE misakiMapped=$misakiMapped | pureMapped=$pureMapped")
  }
}
