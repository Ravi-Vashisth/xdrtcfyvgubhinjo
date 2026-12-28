package com.example.engine.speech

import com.example.engine.speech.contract.IpaLookupLayer
import com.example.engine.speech.contract.IpaOverrideSource
import com.example.engine.speech.contract.IpaSpan
import com.example.engine.speech.kokoro.KokoroIpaMapper
import com.example.engine.text.SpokenTextNormalizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase2BBooksTest {

  private fun assetFile(relPath: String): File {
    val direct = File("src/main/assets/$relPath")
    if (direct.isFile) return direct
    val fromRoot = File("app/src/main/assets/$relPath")
    if (fromRoot.isFile) return fromRoot
    error("Cannot locate asset file: $relPath (cwd=${File(".").absolutePath})")
  }

  private fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buf = ByteArray(65_536)
      while (true) {
        val read = input.read(buf)
        if (read <= 0) break
        md.update(buf, 0, read)
      }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
  }

  private fun loadBooks(): LoadedSpeechBooks {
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
    return LoadedSpeechBooks(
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
  }

  @Test
  fun `1 FdictReader verifies US and GB lookups missing word corrupt header and unsigned UTF-8 ordering`() {
    val core = FdictReader.openFile(assetFile(FolioBooksLoader.LEXICON_CORE_ASSET))
    val gbDelta = FdictReader.openFile(assetFile(FolioBooksLoader.LEXICON_GB_DELTA_ASSET))
    assertNotNull(core)
    assertNotNull(gbDelta)
    val layered = LayeredEnglishLexicon(core, gbDelta)
    try {
      for (w in listOf("hello", "water", "schedule", "tomato", "algorithm", "honest")) {
        assertNotNull("Missing US entry for $w", layered.lookupIpa(w, "en-US"))
        assertNotNull("Missing GB entry for $w", layered.lookupIpa(w, "en-GB"))
      }
      val usSchedule = layered.lookupIpa("schedule", "en-US")
      val gbSchedule = layered.lookupIpa("schedule", "en-GB")
      assertNotEquals("Expected distinct US vs GB schedule IPA", usSchedule, gbSchedule)
      assertNull(layered.lookupIpa("zzzznonexistentwordxyz", "en-US"))

      // Corrupt header returns null safely
      assertNull(FdictReader.fromBytes(byteArrayOf(1, 2, 3, 4)))
      val badMagic = ByteArray(FdictReader.HEADER_SIZE) { 'X'.code.toByte() }
      assertNull(FdictReader.fromBytes(badMagic))

      // Unsigned UTF-8 byte ordering check: 0xC3 (195) must sort AFTER 0x7A ('z' = 122)
      val buf = ByteBuffer.wrap(byteArrayOf(0xC3.toByte(), 0xA9.toByte())).order(ByteOrder.LITTLE_ENDIAN)
      assertTrue(FdictReader.compareUnsignedUtf8(buf, 0, 2, byteArrayOf('z'.code.toByte())) > 0)
    } finally {
      layered.close()
    }
  }

  @Test
  fun `2 IpaOverrideResolver enforces full chain User over Heteronym over Names over Core over OOV`() {
    val books = loadBooks()
    try {
      assertEquals("ˈbɛŋɡəluːruː", books.namesBook.lookupIpa("bengaluru"))
      val resolver =
        books.buildIpaOverrideResolver(
          userCustomLayer = IpaLookupLayer { text, _ ->
            val idx = text.indexOf("Bengaluru")
            if (idx >= 0) listOf(IpaSpan(idx, idx + "Bengaluru".length, "ˈjuːzər")) else emptyList()
          },
          oovG2pLayer = IpaLookupLayer { text, _ ->
            val idx = text.indexOf("Xyzzyq")
            if (idx >= 0) listOf(IpaSpan(idx, idx + "Xyzzyq".length, "ˈzɪzi")) else emptyList()
          },
        )
      // 1. User overrides Names ("Bengaluru")
      val resUser = resolver.resolve("Bengaluru read water Xyzzyq", "en-US")
      val byText = resUser.associateBy { "Bengaluru read water Xyzzyq".substring(it.span.start, it.span.end) }
      assertEquals(IpaOverrideSource.USER_CUSTOM, byText["Bengaluru"]?.source)
      assertEquals("ˈjuːzər", byText["Bengaluru"]?.span?.standardIpa)
      // 2. Heteronym ("read") beats Core .fdict
      assertEquals(IpaOverrideSource.NAMES_HETERONYMS, byText["read"]?.source)
      // 3. Core .fdict ("water") beats OOV
      assertEquals(IpaOverrideSource.CORE_LEXICON, byText["water"]?.source)
      // 4. OOV fallback catches unknown word
      assertEquals(IpaOverrideSource.OOV_G2P, byText["Xyzzyq"]?.source)

      // Without User rule, Names book wins for bengaluru with fixed IPA
      val resNames = books.buildIpaOverrideResolver().resolve("bengaluru", "en-US")
      assertEquals(IpaOverrideSource.NAMES_HETERONYMS, resNames.first().source)
      assertEquals("ˈbɛŋɡəluːruː", resNames.first().span.standardIpa)
    } finally {
      books.lexicon.close()
    }
  }

  @Test
  fun `3 heteronyms_en disambiguates context accurately`() {
    val book = HeteronymBook.parseJson(assetFile(FolioBooksLoader.HETERONYMS_ASSET).readText(Charsets.UTF_8))
    assertTrue("Expected >= 100 heteronyms, got ${book.size}", book.size >= 100)

    fun ipaFor(sentence: String, target: String): String? {
      val span = book.findSpans(sentence).firstOrNull { sentence.substring(it.start, it.end).equals(target, ignoreCase = true) }
      return span?.standardIpa
    }

    assertEquals("riːd", ipaFor("I read books", "read"))
    assertEquals("rɛd", ipaFor("I have read it", "read"))
    assertEquals("lɪv", ipaFor("We live in Delhi", "live"))
    assertEquals("laɪv", ipaFor("Watch a live show", "live"))
    assertEquals("lɛd", ipaFor("Replace the lead pipe", "lead"))
    assertEquals("liːd", ipaFor("She will lead the team", "lead"))
    assertEquals("baʊ", ipaFor("Please bow down", "bow"))
    assertEquals("boʊ", ipaFor("A red silk bow", "bow"))
    assertEquals("maɪˈnjuːt", ipaFor("Every minute detail matters", "minute"))
    assertEquals("ˈmɪnɪt", ipaFor("Wait one minute", "minute"))
    assertEquals("ˈpoʊlɪʃ", ipaFor("He speaks Polish fluently", "Polish"))
    assertEquals("ˈpɒlɪʃ", ipaFor("Buy shoe polish", "polish"))
    println("Sample heteronyms: read(pres)=${ipaFor("I read books", "read")} read(past)=${ipaFor("I have read it", "read")} live(v)=${ipaFor("We live in Delhi", "live")} live(adj)=${ipaFor("Watch a live show", "live")}")
  }

  @Test
  fun `4 acronyms_caps abbrev_en and abbrev_hi align with spoken rules`() {
    val books = loadBooks()
    try {
      assertEquals(AcronymsBook.AcronymKind.SPEAK_AS_WORD, books.acronyms.classify("NASA"))
      assertEquals(AcronymsBook.AcronymKind.SPELL_LETTERS, books.acronyms.classify("RBI"))
      assertEquals(AcronymsBook.AcronymKind.SPELL_LETTERS, books.acronyms.classify("CAGR"))
      assertEquals(null, books.namesBook.lookupIpa("cagr"))
      assertEquals("ˈjuːnɪsɛf", books.acronyms.wordIpa("UNICEF"))
      assertEquals("ˈjuːnɪsɛf", books.namesBook.lookupIpa("unicef"))
      assertEquals(AcronymsBook.AcronymKind.SPELL_LETTERS, books.acronyms.classify("US"))
      assertEquals(AcronymsBook.AcronymKind.NONE, books.acronyms.classify("us"))
      assertEquals(AcronymsBook.AcronymKind.SPELL_LETTERS, books.acronyms.classify("PDFs"))
      assertEquals(AcronymsBook.AcronymKind.NONE, books.acronyms.classify("IN", isAllCapsHeading = true))
      assertEquals("Doctor", books.abbrevEn.expand("Dr."))
      assertEquals("Section", books.abbrevEn.expand("Sec."))
      assertEquals("Private", books.abbrevEn.expand("Pvt."))
      assertEquals("डॉक्टर", books.abbrevHi.expand("डॉ."))
      assertEquals("किलोमीटर", books.abbrevHi.expand("कि.मी."))
      assertEquals("ईसा पूर्व", books.abbrevHi.expand("ई.पू."))

      val rupeeNorm = SpokenTextNormalizer.normalize("₹12.5 Cr", Locale.forLanguageTag("en-IN"), preserveQuotes = false)
      assertTrue("Expected crore expansion, got '$rupeeNorm'", rupeeNorm.lowercase(Locale.ROOT).contains("crore"))

      // Verify PackedWordSet.fromAuto* handles both gzipped and AAPT2-decompressed plain UTF-8 streams
      val plainWords = PackedWordSet.fromAutoWords("Bengaluru\nWorcester\n".byteInputStream(Charsets.UTF_8))
      assertTrue(plainWords.contains("bengaluru"))
      val plainFreq = PackedWordSet.fromAutoFreqTable("report 900000\nthe 23000000\n".byteInputStream(Charsets.UTF_8))
      assertEquals(900_000L, plainFreq.frequencyOf("report"))
      val gzShield = assetFile(FolioBooksLoader.PROPER_NOUN_SHIELD_ASSET).inputStream().use(PackedWordSet::fromAutoWords)
      assertTrue(gzShield.contains("bengaluru"))

      val customAcronyms =
        AcronymsBook.parseJson(
          """{"speakAsWord":{"nasa":"ˈnæsə"},"spellLetters":["RBI"]}""",
        )
      assertEquals(AcronymsBook.AcronymKind.SPEAK_AS_WORD, customAcronyms.classify("NASA"))
      assertEquals("ˈnæsə", customAcronyms.wordIpa("NASA"))
    } finally {
      books.lexicon.close()
    }
  }

  @Test
  fun `5 OCR repair fixes confusables and typos while shielding proper nouns acronyms and numbers`() {
    val books = loadBooks()
    try {
      val sample = "Join Z00m call on H20 report for र1,25,000 and ₹12.5 Gr (#0.2 mm) &oTP in bengaluru, hyderabad, worcester for RBI 2026."
      val fixed = books.ocrRepair.repairOcrText(sample)
      assertTrue("Expected Zoom in '$fixed'", "Zoom" in fixed)
      assertTrue("Expected H2O in '$fixed'", "H2O" in fixed)
      assertTrue("Expected ₹1,25,000 in '$fixed'", "₹1,25,000" in fixed)
      assertTrue("Expected ₹12.5 Cr in '$fixed'", "₹12.5 Cr" in fixed)
      assertTrue("Expected ±0.2 mm in '$fixed'", "±0.2 mm" in fixed)
      assertTrue("Expected & OTP in '$fixed'", "& OTP" in fixed)
      assertTrue("bengaluru altered in '$fixed'", "bengaluru" in fixed)
      assertTrue("hyderabad altered in '$fixed'", "hyderabad" in fixed)
      assertTrue("worcester altered in '$fixed'", "worcester" in fixed)
      assertTrue("RBI altered in '$fixed'", "RBI" in fixed)
      assertTrue("2026 altered in '$fixed'", "2026" in fixed)

      // Genuine OCR typo gets repaired by edit-distance-1 frequency lookup
      assertEquals("the", books.ocrRepair.repairOcrText("the"))
      assertEquals("report", books.ocrRepair.repairOcrText("reoprt"))

      val heapMb = books.estimatedHeapBytes / (1024.0 * 1024.0)
      println("Phase2B estimated heap footprint: ${"%.2f".format(Locale.ROOT, heapMb)} MB (shield=${books.ocrRepair.estimatedHeapBytes} B)")
      assertTrue("Heap footprint exceeded 10 MB budget: $heapMb MB", books.estimatedHeapBytes < 10L * 1024L * 1024L)
    } finally {
      books.lexicon.close()
    }
  }

  @Test
  fun `6 hinglish_core translates everyday words and shields English collision words`() {
    val book = HinglishCoreBook.parseTsv(assetFile(FolioBooksLoader.HINGLISH_CORE_ASSET).readText(Charsets.UTF_8))
    assertTrue("Expected >= 250 Hinglish entries, got ${book.size}", book.size >= 250)

    assertEquals("नमस्ते", book.transliterateIfSafe("namaste", hasHinglishContext = false))
    assertEquals("धन्यवाद", book.transliterateIfSafe("dhanyavaad", hasHinglishContext = false))

    val englishSentence = "He said to me in the man cave"
    assertFalse(book.hasStrongHinglishContext(englishSentence))
    for (collision in listOf("in", "to", "he", "me", "man")) {
      assertNull("Collision word '$collision' must not convert in English context", book.transliterateIfSafe(collision, hasHinglishContext = false))
    }

    // Single unambiguous Hinglish token is insufficient (< 2 threshold, aligned with SpokenTextNormalizer).
    assertFalse(book.hasStrongHinglishContext("He said namaste to me"))

    val hinglishSentence = "namaste bhai, kya haal hai?"
    assertTrue(book.hasStrongHinglishContext(hinglishSentence))
    assertEquals("मैं", book.transliterateIfSafe("main", hasHinglishContext = true))
  }

  @Test
  fun `7 KokoroIpaMapper standardIpaToKokoroEn adapts cleanly to Misaki vs pure Standard-IPA tokens`() {
    val misakiTokens = setOf('h', 'ə', 'l', 'O', 'A', 'I', 'W', 'Y', 'Q', 'ʧ', 'ʤ', 'T', 'ˈ', 'ˌ', 'a', 't', 'ɔ', 'r', 'd', 'w').map { it.code }.toSet()
    val pureIpaTokens = setOf('h', 'ə', 'l', 'o', 'ʊ', 'e', 'ɪ', 'a', 't', 'ʃ', 'd', 'ʒ', 'ɾ', 'ˈ', 'ˌ').map { it.code }.toSet()

    // With Misaki shorthand tokens present in tokens.txt:
    assertEquals("həlˈO", KokoroIpaMapper.standardIpaToKokoroEn("həlˈoʊ", misakiTokens))
    assertEquals("ʧe→", KokoroIpaMapper.standardIpaToKokoroEn("tʃe→", misakiTokens))
    assertEquals("wˈɔTə", KokoroIpaMapper.standardIpaToKokoroEn("wˈɔɾə", misakiTokens))
    assertEquals("A I W Y Q ʧ ʤ T", KokoroIpaMapper.standardIpaToKokoroEn("eɪ aɪ aʊ ɔɪ əʊ tʃ dʒ ɾ", misakiTokens))

    // With pure Standard-IPA tokens.txt (no Misaki shorthand chars): left untouched!
    assertEquals("həlˈoʊ", KokoroIpaMapper.standardIpaToKokoroEn("həlˈoʊ", pureIpaTokens))
    assertEquals("tʃeɪ dʒɾ", KokoroIpaMapper.standardIpaToKokoroEn("tʃeɪ dʒɾ", pureIpaTokens))
  }

  @Test
  fun `8 manifest integrity verifies all files SHA-256 and excludes dev report from assets`() {
    val assetsDir = assetFile(FolioBooksLoader.MANIFEST_ASSET).parentFile!!
    val assetNames = assetsDir.listFiles()?.map { it.name }?.toSet().orEmpty()
    assertFalse("Dev file must NOT be inside assets/", "misaki_heteronyms_report.json" in assetNames)
    assertFalse("Dev file must NOT be inside assets/", "manifest_books_2a.json" in assetNames)
    assertFalse("License doc must NOT be inside assets/", "LICENSES_ADDITIONS.md" in assetNames)

    val manifest = FolioBooksLoader.parseManifestJson(assetFile(FolioBooksLoader.MANIFEST_ASSET).readText(Charsets.UTF_8))
    val manifestNames = manifest.files.map { it.name }.toSet()
    assertEquals(assetNames - "manifest.json", manifestNames)

    for (meta in manifest.files) {
      val f = File(assetsDir, meta.name)
      assertTrue("Missing asset listed in manifest: ${meta.name}", f.isFile)
      assertEquals("Byte count mismatch for ${meta.name}", f.length(), meta.bytes)
      assertEquals("SHA-256 mismatch for ${meta.name}", sha256Hex(f), meta.sha256)
      assertTrue("Expected non-empty licenseIds for ${meta.name}", meta.licenseIds.isNotEmpty())
      for (lic in meta.licenseIds) {
        val up = lic.uppercase(Locale.ROOT)
        assertFalse("Banned license $lic on ${meta.name}", "GPL" in up || "CC-BY-NC" in up || "CC-BY-SA" in up)
      }
    }
  }
}
