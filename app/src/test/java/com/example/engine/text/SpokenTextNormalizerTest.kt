package com.example.engine.text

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
class SpokenTextNormalizerTest {

  @Test
  fun `expands integers decimals negatives and years in en-US`() {
    val result =
      SpokenTextNormalizer.normalize(
        "In 2026, temp dropped -12.5 degrees across 1,250 sites with 0.05 error and COVID-19.",
        Locale.US,
      )
    assertFalse("Should not contain raw digits: $result", result.any { it.isDigit() })
    assertTrue("Expected year twenty twenty-six in: $result", result.contains("twenty twenty-six"))
    assertTrue("Expected minus twelve point five in: $result", result.contains("minus twelve point five"))
    assertTrue("Expected zero point zero five in: $result", result.contains("zero point zero five"))
    assertTrue("Expected COVID nineteen in: $result", result.contains("COVID nineteen"))
  }

  @Test
  fun `expands currencies and percentages across en-US and hi-IN`() {
    val enResult =
      SpokenTextNormalizer.normalize(
        "Prices: ₹1,500.75, $1, $2.5M, €10.01, £4.50, and -15.2%.",
        Locale.US,
      )
    assertTrue(enResult, enResult.contains("rupees and seventy-five paise"))
    assertTrue(enResult, enResult.contains("one dollar"))
    assertTrue(enResult, enResult.contains("two point five million dollars"))
    assertTrue(enResult, enResult.contains("ten euros and one cent"))
    assertTrue(enResult, enResult.contains("four pounds and fifty pence"))
    assertTrue(enResult, enResult.contains("minus fifteen point two percent"))

    val hiLocale = Locale.Builder().setLanguage("hi").setRegion("IN").build()
    val hiResult = SpokenTextNormalizer.normalize("कुल ₹150.50 और 25% छूट।", hiLocale)
    assertFalse("Hindi result should not have ASCII digits: $hiResult", hiResult.any { it.isDigit() })
    assertTrue(hiResult, hiResult.contains("रुपये") && hiResult.contains("पैसे"))
    assertTrue(hiResult, hiResult.contains("प्रतिशत"))
  }

  @Test
  fun `expands abbreviations and strips citations and urls`() {
    val input =
      "Dr. Smith et al. [14, 15] compared A vs. B, e.g., apples, oranges, etc. [1]. See [report](https://example.com/a) and https://example.org."
    val result = SpokenTextNormalizer.normalize(input, Locale.US)

    assertTrue(result, result.contains("Doctor Smith and others compared A versus B, for example, apples, oranges, et cetera."))
    assertTrue(result, result.contains("See report and."))
    assertFalse(result, result.contains("[14"))
    assertFalse(result, result.contains("https://"))
  }

  @Test
  fun `replaces markdown and multi-tab tables with spoken cue`() {
    val input =
      """
      Summary below.
      | Model | Params | Latency |
      | :--- | ---: | ---: |
      | Kokoro | 82M | 120ms |
      | Kitten | 15M | 45ms |

      Next paragraph.
      """.trimIndent()

    val result = SpokenTextNormalizer.normalize(input, Locale.US)
    assertTrue(result, result.contains("Data table skipped."))
    assertFalse(result, result.contains("Kokoro"))
    assertTrue(result, result.contains("Summary below."))
    assertTrue(result, result.contains("Next paragraph."))

    val tsv =
      "ColA\tColB\tColC\n10\t20\t30\n40\t50\t60"
    assertEquals(
      TextCleanupHelper.TABLE_SPOKEN_CUE,
      SpokenTextNormalizer.normalize(tsv, Locale.US),
    )
  }

  @Test
  fun `applies custom pronunciation dictionary with word boundaries`() {
    val result =
      SpokenTextNormalizer.normalize(
        "SQLite and C++ work well, unlike SQLite3.",
        Locale.US,
        customPronunciations =
          mapOf(
            "SQLite" to "sequel lite",
            "C++" to "see plus plus",
          ),
      )
    assertEquals("sequel lite and see plus plus work well, unlike SQLite three.", result)
  }

  @Test
  fun `reflows short wrapped lines and preserves bullet continuations and headings`() {
    val wrapped =
      """
      CHAPTER ONE

      Dr. Smith walked down the quiet
      street in the pouring rain and
      checked his watch. It was late.

      - First bullet item that wraps
      onto a second line here.
      - Second bullet item.
      """.trimIndent()

    val normalized = SpokenTextNormalizer.normalize(wrapped, Locale.US)
    assertTrue(normalized, normalized.contains("Doctor Smith walked down the quiet street in the pouring rain and checked his watch. It was late."))
    assertTrue(normalized, normalized.contains("- First bullet item that wraps onto a second line here."))
    assertTrue(normalized, normalized.contains("CHAPTER ONE\n\nDoctor Smith"))
  }

  @Test
  fun `applies literal and regex pronunciation rules and ignores invalid regex safely`() {
    val rules =
      listOf(
        SpokenTextNormalizer.PronunciationRule(pattern = "Folio", replacement = "FOH-lee-oh", isRegex = false),
        SpokenTextNormalizer.PronunciationRule(pattern = "v(\\d+)\\.(\\d+)", replacement = "version $1 point $2", isRegex = true),
        SpokenTextNormalizer.PronunciationRule(pattern = "[unclosed(", replacement = "boom", isRegex = true),
      )

    val normalized = SpokenTextNormalizer.normalize("Folio v2.1 reads cleanly.", Locale.US, customRules = rules)
    assertTrue(normalized, normalized.contains("FOH-lee-oh"))
    assertTrue(normalized, normalized.contains("version two point one"))
    assertFalse(normalized, normalized.contains("boom"))

    val systemTtsText =
      SpokenTextNormalizer.cleanForSystemTts("Folio v2.1 costs ₹500.", customRules = rules)
    assertTrue(systemTtsText, systemTtsText.contains("FOH-lee-oh"))
    assertTrue(systemTtsText, systemTtsText.contains("version 2 point 1"))
    assertTrue(systemTtsText, systemTtsText.contains("₹500"))
  }

  @Test
  fun `expands slashes symbols and unwraps quotes while preserving contractions and decades`() {
    val input =
      "Use 'important' \"word\" day/night, and/or 24/7 at 60 km/h, 3/4 cup, 5/8 inch, FY 2025/26, 15/08/1947, A & B = 2 × 3 + 1 @ 25°C. Don't forget children's '90s hits."
    val result = SpokenTextNormalizer.normalize(input, Locale.US)

    assertFalse("Should contain no raw slashes: $result", result.contains('/'))
    assertFalse("Should contain no raw double quotes: $result", result.contains('"'))
    assertTrue("Expected important word without outer single quotes: $result", result.contains("important word"))
    assertTrue(result, result.contains("day or night"))
    assertTrue(result, result.contains("and or"))
    assertTrue(result, result.contains("twenty-four seven"))
    assertTrue(result, result.contains("kilometers per hour"))
    assertTrue(result, result.contains("three quarters"))
    assertTrue(result, result.contains("five over eight"))
    assertTrue(result, result.contains("twenty twenty-five, twenty-six"))
    assertTrue(result, result.contains("August fifteenth, nineteen forty-seven"))
    assertTrue(result, result.contains("A and B equals two times three plus one at twenty-five degrees Celsius"))
    assertTrue(result, result.contains("Don't"))
    assertTrue(result, result.contains("children's"))
    assertTrue(result, result.contains("nineties"))

    // Verify VoiceEngineRouter.prepareForSynthesis sanitizes raw Kokoro chunks cleanly
    val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    val router = com.example.engine.audio.VoiceEngineRouter(context, com.example.engine.audio.KokoroOrtEngine(context))
    try {
      assertEquals("important.", router.prepareForSynthesis("'important'", padShortStandalone = true))
      assertEquals("word.", router.prepareForSynthesis("\"word\"", padShortStandalone = true))
      assertEquals("day or night.", router.prepareForSynthesis("day/night", padShortStandalone = true))
      assertEquals("kilometers per hour.", router.prepareForSynthesis("km/h", padShortStandalone = true))
      assertEquals("three quarters.", router.prepareForSynthesis("3/4", padShortStandalone = true))
      assertEquals("twenty twenty-five, twenty-six.", router.prepareForSynthesis("2025/26", padShortStandalone = true))
      assertEquals("don't.", router.prepareForSynthesis("don't", padShortStandalone = true))
      assertEquals("word, word.", router.prepareForSynthesis("word—word", padShortStandalone = true))
      assertEquals("word, word.", router.prepareForSynthesis("word–word", padShortStandalone = true))
      assertEquals("word.", router.prepareForSynthesis("word¹", padShortStandalone = true))
      assertEquals("word.", router.prepareForSynthesis("word*", padShortStandalone = true))
      assertEquals("nineties.", router.prepareForSynthesis("‘90s", padShortStandalone = true))
      assertEquals("nineties.", router.prepareForSynthesis("'90s", padShortStandalone = true))
      assertEquals("nineteen nineties.", router.prepareForSynthesis("1990s", padShortStandalone = true))
    } finally {
      router.close()
    }
  }

  @Test
  fun `expands numbers after opening quotes and dashes`() {
    val input = "He whispered, “1999” —2025"
    val normalized = SpokenTextNormalizer.normalize(input, Locale.US)
    assertEquals("He whispered, nineteen ninety-nine, twenty twenty-five", normalized)

    val kokoroSanitized = SpokenTextNormalizer.sanitizeForKokoro(input, Locale.US)
    assertEquals("He whispered, nineteen ninety-nine, twenty twenty-five", kokoroSanitized)
  }

  @Test
  fun `detects Indian context for DD-MM dates and lakh-crore currency while preserving Locale US`() {
    val indianResult =
      SpokenTextNormalizer.normalize("Dr. Mehta paid ₹1,25,000 on 12/04/2026.", Locale.US)
    assertTrue(indianResult, indianResult.contains("Doctor Mehta paid one lakh twenty-five thousand rupees"))
    assertTrue(indianResult, indianResult.contains("April twelfth, twenty twenty-six"))

    val usResult = SpokenTextNormalizer.normalize("Paid $500 on 12/04/2026.", Locale.US)
    assertTrue(usResult, usResult.contains("five hundred dollars"))
    assertTrue(usResult, usResult.contains("December fourth, twenty twenty-six"))
  }

  @Test
  fun `separates mid-token alphanumeric boundaries without breaking versions or 24-7`() {
    val normalized =
      SpokenTextNormalizer.normalize("B2B on 4G via ChatGPT-5 running v2.0.1 is 24/7.", Locale.US)
    assertFalse("Should contain no raw digits: $normalized", normalized.any { it.isDigit() })
    assertTrue(normalized, normalized.contains("B two B on four G via ChatGPT five"))
    assertTrue(normalized, normalized.contains("version two point zero point one"))
    assertTrue(normalized, normalized.contains("twenty-four seven"))

    val sanitized = SpokenTextNormalizer.sanitizeForKokoro("B2B on 4G via ChatGPT-5", Locale.US)
    assertEquals("B two B on four G via ChatGPT five", sanitized)
  }

  @Test
  fun `expands case-insensitive Roman headings strips markdown emphasis and speaks emails`() {
    val normalized =
      SpokenTextNormalizer.normalize(
        "CHAPTER IV and Section IV cover **bold** and __italic__ topics. I liked the part I wrote to user@example.com.",
        Locale.US,
      )
    assertTrue(normalized, normalized.contains("CHAPTER four and Section four"))
    assertTrue(normalized, normalized.contains("cover bold and italic topics."))
    assertTrue(normalized, normalized.contains("I liked the part I wrote to user at example dot com."))
  }

  @Test
  fun `safely handles out-of-range dollar groups and skips oversized regex patterns`() {
    val oversizedPattern = "a".repeat(201)
    val rules =
      listOf(
        SpokenTextNormalizer.PronunciationRule(pattern = "foo", replacement = "bar $5", isRegex = true),
        SpokenTextNormalizer.PronunciationRule(pattern = oversizedPattern, replacement = "never", isRegex = true),
      )

    val systemResult = SpokenTextNormalizer.cleanForSystemTts("Check foo carefully.", customRules = rules)
    assertEquals("Check bar $5 carefully.", systemResult)

    val normalizedResult = SpokenTextNormalizer.normalize("Check foo carefully.", Locale.US, customRules = rules)
    assertEquals("Check bar five dollars carefully.", normalizedResult)
  }

  @Test
  fun `expands all common symbols in English and Hindi without leaving raw dropped symbols`() {
    val forbiddenSymbols =
      listOf('%', '&', '+', '=', '°', '₹', '$', '€', '£', '¥', '@', '#', '×', '÷', '≤', '≥', '≠', '≈', '±', '~', '^', '→', '⇒', 'µ', 'μ', '²', '³', '/')

    val enInput =
      "7.2%., A & B, 2+2=4, 30°C, 98°F, 45°, ₹500, $10, €5, £2, ¥100, 3×4, 8÷2, ±5, x≤5, y≥10, a≠b, π≈3.14, ~20, 2^3, 2*3, user@example.com, @home, #1, #hashtag, a→b, c=>d, 5µm, x², m³, 60 km/h, day/night"
    val enNormalized = SpokenTextNormalizer.normalize(enInput, Locale.US)
    for (sym in forbiddenSymbols) {
      assertFalse("EN normalize leaked '$sym' in: $enNormalized", enNormalized.contains(sym))
    }
    assertFalse("EN normalize leaked '*' in: $enNormalized", enNormalized.contains('*'))
    assertTrue(enNormalized, enNormalized.contains("seven point two percent."))
    assertTrue(enNormalized, enNormalized.contains("A and B"))
    assertTrue(enNormalized, enNormalized.contains("two plus two equals four"))
    assertTrue(enNormalized, enNormalized.contains("thirty degrees Celsius"))
    assertTrue(enNormalized, enNormalized.contains("ninety-eight degrees Fahrenheit"))
    assertTrue(enNormalized, enNormalized.contains("forty-five degrees"))
    assertTrue(enNormalized, enNormalized.contains("five hundred rupees"))
    assertTrue(enNormalized, enNormalized.contains("ten dollars"))
    assertTrue(enNormalized, enNormalized.contains("five euros"))
    assertTrue(enNormalized, enNormalized.contains("two pounds"))
    assertTrue(enNormalized, enNormalized.contains("one hundred yen"))
    assertTrue(enNormalized, enNormalized.contains("three times four"))
    assertTrue(enNormalized, enNormalized.contains("eight divided by two"))
    assertTrue(enNormalized, enNormalized.contains("plus or minus five"))
    assertTrue(enNormalized, enNormalized.contains("less than or equal to five"))
    assertTrue(enNormalized, enNormalized.contains("greater than or equal to ten"))
    assertTrue(enNormalized, enNormalized.contains("not equal to b"))
    assertTrue(enNormalized, enNormalized.contains("approximately three point one four"))
    assertTrue(enNormalized, enNormalized.contains("two to the power of three"))
    assertTrue(enNormalized, enNormalized.contains("two times three"))
    assertTrue(enNormalized, enNormalized.contains("user at example dot com"))
    assertTrue(enNormalized, enNormalized.contains("at home"))
    assertTrue(enNormalized, enNormalized.contains("number one"))
    assertTrue(enNormalized, enNormalized.contains("hash hashtag"))
    assertTrue(enNormalized, enNormalized.contains("a to b"))
    assertTrue(enNormalized, enNormalized.contains("c gives d"))
    assertTrue(enNormalized, enNormalized.contains("five micro m"))
    assertTrue(enNormalized, enNormalized.contains("x squared"))
    assertTrue(enNormalized, enNormalized.contains("m cubed"))
    assertTrue(enNormalized, enNormalized.contains("sixty kilometers per hour"))
    assertTrue(enNormalized, enNormalized.contains("day or night"))

    val enShort = "7.2%, A & B, 2+2=4, 30°C, ₹500, #1, x²"
    val enSanitized = SpokenTextNormalizer.sanitizeForKokoro(enShort, Locale.US)
    for (sym in forbiddenSymbols) {
      assertFalse("EN sanitizeForKokoro leaked '$sym' in: $enSanitized", enSanitized.contains(sym))
    }
    assertTrue(enSanitized, enSanitized.contains("seven point two percent"))
    assertTrue(enSanitized, enSanitized.contains("five hundred rupees"))
    assertTrue(enSanitized, enSanitized.contains("number one"))
    assertTrue(enSanitized, enSanitized.contains("x squared"))

    // Verify Hindi normalization + leading neutral token ("15%") staying in Hindi run
    val hiLocale = Locale.Builder().setLanguage("hi").setRegion("IN").build()
    val hiInput = "15% छूट, माता & पिता, 2+2=4, 30°C, ₹500, #1, 3×4, 8÷2, x²"
    val hiRuns = HindiDevanagariG2p.splitHinglishRuns("15% छूट, माता और पिता, 30°C, ₹500", minLatinRunWords = 1)
    assertTrue("Leading 15% must stay in Devanagari run: $hiRuns", hiRuns.first().isDevanagari)
    val hiNormalized = SpokenTextNormalizer.normalize(hiInput, hiLocale)
    for (sym in listOf('%', '&', '+', '=', '°', '₹', '@', '#', '×', '÷', '²')) {
      assertFalse("HI normalize leaked '$sym' in: $hiNormalized", hiNormalized.contains(sym))
    }
    assertTrue(hiNormalized, hiNormalized.contains("प्रतिशत"))
    assertTrue(hiNormalized, hiNormalized.contains("और"))
    assertTrue(hiNormalized, hiNormalized.contains("प्लस"))
    assertTrue(hiNormalized, hiNormalized.contains("बराबर"))
    assertTrue(hiNormalized, hiNormalized.contains("डिग्री सेल्सियस"))
    assertTrue(hiNormalized, hiNormalized.contains("रुपये"))
    assertTrue(hiNormalized, hiNormalized.contains("नंबर"))
    assertTrue(hiNormalized, hiNormalized.contains("गुणा"))
    assertTrue(hiNormalized, hiNormalized.contains("भाग"))
    assertTrue(hiNormalized, hiNormalized.contains("वर्ग"))

    val hiSanitized = SpokenTextNormalizer.sanitizeForKokoro(hiInput, hiLocale)
    for (sym in listOf('%', '&', '+', '=', '°', '₹', '@', '#', '×', '÷', '²')) {
      assertFalse("HI sanitizeForKokoro leaked '$sym' in: $hiSanitized", hiSanitized.contains(sym))
    }
  }

  @Test
  fun `KokoroTokenizer expands raw symbols directly for both English and Hindi`() {
    val tokensText =
      buildString {
        append("$ 0\n  1\n")
        var id = 2
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.,!?;:-əɪɛæɒʌʊɔɑɡʃʒθðŋʰːˈˌʋɦɲɳʈɖɽɣqxjktdpbszflmnrvwyehouia"
        for (ch in chars.toSet()) {
          append("$ch ${id++}\n")
        }
      }
    val tokenToId = KokoroTokenizer.parseTokensText(tokensText)
    val enLexicon =
      mapOf(
        "percent" to "pərsɛnt",
        "and" to "ænd",
        "plus" to "plʌs",
        "equals" to "ikwəlz",
        "rupees" to "rupiz",
        "number" to "nʌmbər",
        "squared" to "skwɛrd",
      )
    val rawEn = "7.2%, A & B, 2+2=4, 30°C, ₹500, #1, x²"
    val enIds = KokoroTokenizer.tokenizeEnglishToChunks(rawEn, enLexicon, tokenToId).flatMap { it.toList() }
    val noSymbolEnIds =
      KokoroTokenizer.tokenizeEnglishToChunks("7.2, A  B, 2 2 4, 30, 500, 1, x", enLexicon, tokenToId).flatMap { it.toList() }
    assertTrue("Direct EN tokenization should emit extra tokens for expanded symbols", enIds.size > noSymbolEnIds.size + 10)

    val rawHi = "15% छूट, माता & पिता, 30°C, ₹500"
    val hiIds = KokoroTokenizer.tokenizeHindiToChunks(rawHi, tokenToId, enLexicon).flatMap { it.toList() }
    val noSymbolHiIds =
      KokoroTokenizer.tokenizeHindiToChunks("15 छूट, माता पिता, 30, 500", tokenToId, enLexicon).flatMap { it.toList() }
    assertTrue("Direct HI tokenization should emit extra tokens for expanded symbols", hiIds.size > noSymbolHiIds.size + 10)

    // Ensure markdown heading lines preserve leading '# '
    val headingPreserved = SpokenTextNormalizer.expandUnexpandedSymbols("# Chapter 1", isHindi = false)
    assertEquals("# Chapter 1", headingPreserved)
  }

  @Test
  fun `normalizes FY year ranges rupee dot-thousands typos and URL slashes without injecting or`() {
    val input =
      "See Sec. 42 and Art. 14 on https://example.com/docs/v1 or secure-phone-apps.github.io/Secure-Phone-Guide for FY 2025-26 budget ₹1,25.000, day/night and and/or."
    val normalized = SpokenTextNormalizer.normalize(input, Locale.US)

    assertFalse("URL/domain slashes must not leak: $normalized", normalized.contains('/'))
    assertFalse("https:// URL must be stripped cleanly: $normalized", normalized.contains("example.com"))
    assertFalse("Bare domain slash must not speak 'or' between path segments: $normalized", normalized.contains("github.io or Secure"))
    assertTrue("Domain path should remain readable with spaces: $normalized", normalized.contains("secure-phone-apps.github.io Secure-Phone-Guide"))
    assertTrue("Sec. and Art. should expand naturally: $normalized", normalized.contains("Section forty-two and Article fourteen"))
    assertTrue("FY year range must expand: $normalized", normalized.contains("twenty twenty-five to twenty-six"))
    assertTrue("OCR rupee dot-thousands typo must become lakh: $normalized", normalized.contains("one lakh twenty-five thousand rupees"))
    assertTrue("Prose slashes must still speak 'or': $normalized", normalized.contains("day or night and and or"))

    val sanitized =
      SpokenTextNormalizer.sanitizeForKokoro(
        "FY 2025-26 budget ₹1,25.000 via secure-phone-apps.github.io/Secure-Phone-Guide",
        Locale.US,
      )
    assertTrue(sanitized, sanitized.contains("twenty twenty-five to twenty-six"))
    assertTrue(sanitized, sanitized.contains("one lakh twenty-five thousand rupees"))
    assertFalse(sanitized, sanitized.contains("github.io or Secure"))
  }

  @Test
  fun `S29 cross-sentence Hinglish boundary preserves He paid in English`() {
    val books = com.example.engine.speech.HinglishCoreBook.parseTsv(
      """
      word	devanagari	collision_sensitive
      he	ही	true
      mein	में	false
      ye	ये	false
      sab	सब	false
      in	इन	true
      """.trimIndent(),
    )
    SpokenTextNormalizer.installRuleBooks(hinglish = books)
    try {
      val s29 =
        "500 ml पानी (0.5 L) — ये सब exam में आते हैं! He paid ₹120 for 2 L of milk, while ₹12 L remained in reserve."
      val normalized = SpokenTextNormalizer.normalize(s29, Locale.forLanguageTag("hi-IN"))
      assertTrue("Second sentence must stay English 'He paid': $normalized", normalized.contains("He paid"))
      assertFalse("Second sentence must NOT transliterate 'He' to 'ही': $normalized", normalized.contains("ही paid"))
      assertFalse("Second sentence must NOT transliterate 'in' to 'इन': $normalized", normalized.contains("इन reserve"))

      // True Hinglish inside the same sentence should still transliterate collision-sensitive tokens next to anchors.
      val trueHinglish = "ye sab he mein aata hai"
      val hiNorm = SpokenTextNormalizer.normalize(trueHinglish, Locale.forLanguageTag("hi-IN"))
      assertTrue("Unambiguous Hinglish anchors must still convert: $hiNorm", hiNorm.contains("ये") && hiNorm.contains("सब") && hiNorm.contains("में"))
    } finally {
      SpokenTextNormalizer.installRuleBooks(hinglish = null)
    }
  }
}
