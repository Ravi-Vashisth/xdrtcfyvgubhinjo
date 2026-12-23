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

    assertTrue(result, result.contains("Doctor Smith and others compared A versus B, for example apples, oranges, et cetera."))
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
    assertTrue(result, result.contains("There is a data table here. Tap screen to inspect."))
    assertFalse(result, result.contains("Kokoro"))
    assertTrue(result, result.contains("Summary below."))
    assertTrue(result, result.contains("Next paragraph."))

    val tsv =
      "ColA\tColB\tColC\n10\t20\t30\n40\t50\t60"
    assertEquals(
      "There is a data table here. Tap screen to inspect.",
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
}
