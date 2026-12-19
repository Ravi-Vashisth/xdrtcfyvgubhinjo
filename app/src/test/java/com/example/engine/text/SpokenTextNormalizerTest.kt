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
}
