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
class Prompt3BStressAndRulesTest {

  private val hiLocale: Locale = Locale.Builder().setLanguage("hi").setRegion("IN").build()
  private val inLocale: Locale = Locale.Builder().setLanguage("en").setRegion("IN").build()

  private val sampleAcronymLex =
    mapOf(
      "r" to "ɑːr",
      "b" to "biː",
      "i" to "aɪ",
      "k" to "keɪ",
      "y" to "waɪ",
      "c" to "siː",
      "o" to "oʊ",
      "t" to "tiː",
      "p" to "piː",
      "n" to "ɛn",
      "s" to "ɛs",
      "g" to "dʒiː",
      "u" to "juː",
      "new" to "njuː",
      "and" to "ænd",
      "rules" to "ruːlz",
      "help" to "hɛlp",
      "zoom" to "zuːm",
      "us" to "ʌs",
      "in" to "ɪn",
      "it" to "ɪt",
      "am" to "æm",
      "or" to "ɔːr",
      "no" to "noʊ",
      "the" to "ðə",
      "mom" to "mɑːm",
    )

  private fun printStress(index: Int, before: String, after: String) {
    println("STRESS_${index}_BEFORE => $before")
    println("STRESS_${index}_AFTER  => $after")
  }

  @Test
  fun stressTestAllTwelveRealWorldSentences() {
    // 1
    val s1 = "Dr. R. K. Sharma paid ₹12.5 Cr at 10–15% p.a. to Acme Pvt. Ltd. on 25/12/2026."
    val r1 = SpokenTextNormalizer.normalize(s1, inLocale)
    printStress(1, s1, r1)
    assertTrue(r1, r1.contains("Doctor"))
    assertTrue(r1, r1.contains("twelve point five crore rupees"))
    assertTrue(r1, r1.contains("ten to fifteen percent"))
    assertTrue(r1, r1.contains("per annum"))
    assertTrue(r1, r1.contains("private limited"))
    assertFalse("No raw digits in #1: $r1", r1.any { it.isDigit() })

    // 2
    val s2 = "Under Sec. 144 in FY 2025-26, growth rose YoY +42 bps."
    val r2 = SpokenTextNormalizer.normalize(s2, inLocale)
    printStress(2, s2, r2)
    assertTrue(r2, r2.contains("Section"))
    assertTrue(r2, r2.contains("financial year") || r2.contains("fiscal year"))
    assertTrue(r2, r2.contains("twenty twenty-five to twenty-six"))
    assertTrue(r2, r2.contains("year over year"))
    assertTrue(r2, r2.contains("basis points"))
    assertFalse("No raw digits in #2: $r2", r2.any { it.isDigit() })

    // 3
    val s3 = "At 120 km/h it covered 350 km in 3 hrs 15 mins at 38°C."
    val r3 = SpokenTextNormalizer.normalize(s3, Locale.US)
    printStress(3, s3, r3)
    assertTrue(r3, r3.contains("kilometers per hour"))
    assertTrue(r3, r3.contains("three hundred fifty kilometers"))
    assertTrue(r3, r3.contains("three hours"))
    assertTrue(r3, r3.contains("fifteen minutes"))
    assertTrue(r3, r3.contains("thirty-eight degrees Celsius"))
    assertFalse("No raw digits in #3: $r3", r3.any { it.isDigit() })

    // 4
    val s4 = "Chapter IV notes Henry VIII, NASA, SEBI, 256 GB storage (PDF URL: https://example.com/report.pdf)."
    val r4 = SpokenTextNormalizer.normalize(s4, Locale.US)
    val r4Ipa = EnglishOovG2p.toIpa("NASA SEBI", sampleAcronymLex)
    printStress(4, s4, "$r4 [IPA NASA/SEBI => $r4Ipa]")
    assertTrue(r4, r4.contains("Chapter four"))
    assertTrue(r4, r4.contains("Henry eight"))
    assertTrue(r4, r4.contains("two hundred fifty-six gigabytes"))
    assertFalse(r4, r4.contains("PDF URL"))
    assertFalse(r4, r4.contains("https://"))
    assertTrue(r4Ipa, r4Ipa.contains("næsə"))
    assertTrue(r4Ipa, r4Ipa.contains("ˈseɪbi"))

    // 5
    val s5 = "Mr. Rao smiled. \"Let's begin,\" Priya whispered."
    val r5 = SpokenTextNormalizer.normalize(s5, Locale.US, preserveQuotes = true)
    val c5 = LanguageAndProsodyRouter.route(r5)
    val cast5 = CharacterCastEngine()
    val seg5 =
      c5.flatMapIndexed { idx, chunk ->
        cast5.splitAndAssign(
          chunk = chunk,
          precedingText = c5.getOrNull(idx - 1)?.text,
          followingText = c5.getOrNull(idx + 1)?.text,
          numSpeakers = 53,
          manualNarratorSid = 3,
        )
      }
    printStress(5, s5, "$r5 [chunks=${c5.size}, dialogue=${seg5.any { it.isDialogue }}, chars=${cast5.exportCharacterVoices()}]")
    assertTrue(r5, r5.contains("Mister Rao"))
    assertTrue(r5, r5.contains("\"Let's begin,\""))
    assertTrue(c5.any { it.voiceRole == VoiceRole.DIALOGUE })
    assertTrue(seg5.any { it.isDialogue })

    // 6
    val s6 = "In the 1990s, 1/2 of the 10k users earned $5M."
    val r6 = SpokenTextNormalizer.normalize(s6, Locale.US)
    printStress(6, s6, r6)
    assertTrue(r6, r6.contains("nineteen nineties"))
    assertTrue(r6, r6.contains("one half"))
    assertTrue(r6, r6.contains("ten thousand"))
    assertTrue(r6, r6.contains("five million dollars"))
    assertFalse("No raw digits in #6: $r6", r6.any { it.isDigit() })

    // 7
    val s7 = "डॉ. वर्मा ने क्र. 5, पृ. 20 पर उदा. और 5:30 PM का समय दिया।"
    val r7 = SpokenTextNormalizer.normalize(s7, hiLocale)
    printStress(7, s7, r7)
    assertTrue(r7, r7.contains("डॉक्टर"))
    assertTrue(r7, r7.contains("क्रमांक"))
    assertTrue(r7, r7.contains("पृष्ठ"))
    assertTrue(r7, r7.contains("उदाहरण"))
    assertTrue(r7, r7.contains("शाम") && r7.contains("बजकर"))
    assertFalse("No English AM/PM in #7: $r7", r7.contains("PM") || r7.contains("AM"))

    // 8
    val s8 = "आज Zoom मीटिंग में GST, RBI और UPI पर चर्चा हुई।"
    val runs8 = HindiDevanagariG2p.splitHinglishRuns(s8)
    val supported =
      (" .,:;!?" + "abcdefghijklmnopqrstuvwxyzəɪɛæɒʌʊɔɑɡʃʒθðŋʰːˈˌʋɦɲɳʈɖɽ").map { it.code }.toSet()
    val chunks8 =
      HindiDevanagariG2p.phonemizeToChunks(
        text = s8,
        supportedCodepoints = supported,
        englishLexicon = sampleAcronymLex,
      )
    val ipa8 = chunks8.joinToString(" ") { arr -> buildString { arr.forEach { appendCodePoint(it) } } }
    printStress(8, s8, "runs=${runs8.map { "${it.isDevanagari}:${it.text}" }} | ipa=$ipa8")
    assertTrue(runs8.any { !it.isDevanagari && it.text.contains("Zoom") })
    assertTrue(runs8.any { !it.isDevanagari && it.text.contains("GST") })
    assertTrue(ipa8, ipa8.contains("zuːm"))
    assertTrue(ipa8, ipa8.contains("dʒiː ɛs tiː"))
    assertTrue(ipa8, ipa8.contains("ɑːr biː aɪ"))
    assertTrue(ipa8, ipa8.contains("juː piː aɪ"))

    // 9
    val s9 = "कमल घर जाकर सड़क पर चला। विज्ञान और प्रश्न महत्वपूर्ण हैं।"
    val ipa9 = HindiDevanagariG2p.toIpa(s9)
    printStress(9, s9, ipa9)
    assertTrue(ipa9.isNotBlank())
    assertFalse("Must not leak Devanagari chars in IPA: $ipa9", ipa9.any { it in '\u0900'..'\u097F' })

    // 10
    val s10 = "‘No,’ whispered Priya."
    val r10 = SpokenTextNormalizer.normalize(s10, Locale.US, preserveQuotes = true)
    val c10 = LanguageAndProsodyRouter.route(r10)
    val cast10 = CharacterCastEngine()
    val seg10 =
      c10.flatMapIndexed { idx, chunk ->
        cast10.splitAndAssign(
          chunk = chunk,
          precedingText = c10.getOrNull(idx - 1)?.text,
          followingText = c10.getOrNull(idx + 1)?.text,
          numSpeakers = 53,
          manualNarratorSid = 3,
        )
      }
    printStress(10, s10, "$r10 [roles=${c10.map { it.voiceRole }}, seg=${seg10.map { "${it.isDialogue}:${it.genderHint}:${it.speakerId}" }}]")
    assertTrue(c10.any { it.voiceRole == VoiceRole.DIALOGUE })
    assertTrue(seg10.any { it.isDialogue && it.genderHint == CastGenderHint.FEMALE })

    // 11
    val s11 = "She won 1st place with 3/4 accuracy, 99.5% uptime, and ±0.2 mm tolerance."
    val r11 = SpokenTextNormalizer.normalize(s11, Locale.US)
    printStress(11, s11, r11)
    assertTrue(r11, r11.contains("first"))
    assertTrue(r11, r11.contains("three quarters"))
    assertTrue(r11, r11.contains("ninety-nine point five percent"))
    assertTrue(r11, r11.contains("plus or minus"))
    assertTrue(r11, r11.contains("millimeters"))
    assertFalse("No raw digits in #11: $r11", r11.any { it.isDigit() })

    // 12
    val s12 = "RBI's new KYC and OTP rules help NRIs."
    val ipa12 = EnglishOovG2p.toIpa(s12, sampleAcronymLex)
    printStress(12, s12, ipa12)
    assertTrue(ipa12, ipa12.contains("ɑːr biː aɪz"))
    assertTrue(ipa12, ipa12.contains("keɪ waɪ siː"))
    assertTrue(ipa12, ipa12.contains("oʊ tiː piː"))
    assertTrue(ipa12, ipa12.contains("ɛn ɑːr aɪz"))
  }

  @Test
  fun expandsBusinessAcademicAbbreviationsAndTitlesBeforeNames() {
    val biz =
      SpokenTextNormalizer.normalize(
        "The govt. approved Acme Inc. and Zenith Corp. w.r.t. Alpha Co. a.k.a. A1 viz. esp. misc. items est. 1995 by the assoc. univ. intl. team per ref. 4 rev. 2 with min. 5 max. 10 avg. 7 nos. 3, QoQ and MoM gains, Rs. 500 and Rs 1,25,000.",
        inLocale,
      )
    assertTrue(biz, biz.contains("government"))
    assertTrue(biz, biz.contains("incorporated"))
    assertTrue(biz, biz.contains("corporation"))
    assertTrue(biz, biz.contains("with respect to"))
    assertTrue(biz, biz.contains("also known as"))
    assertTrue(biz, biz.contains("namely"))
    assertTrue(biz, biz.contains("especially"))
    assertTrue(biz, biz.contains("miscellaneous"))
    assertTrue(biz, biz.contains("established"))
    assertTrue(biz, biz.contains("association"))
    assertTrue(biz, biz.contains("university"))
    assertTrue(biz, biz.contains("international"))
    assertTrue(biz, biz.contains("reference"))
    assertTrue(biz, biz.contains("revised"))
    assertTrue(biz, biz.contains("minimum"))
    assertTrue(biz, biz.contains("maximum"))
    assertTrue(biz, biz.contains("average"))
    assertTrue(biz, biz.contains("Numbers") || biz.contains("numbers"))
    assertTrue(biz, biz.contains("quarter over quarter"))
    assertTrue(biz, biz.contains("month over month"))
    assertTrue(biz, biz.contains("five hundred rupees"))
    assertTrue(biz, biz.contains("one lakh twenty-five thousand rupees"))

    val titles =
      SpokenTextNormalizer.normalize(
        "Rev. John, Hon. Rao, Fr. Paul, Gen. Verma, Col. Singh, Lt. Iyer, Sgt. Nair, Capt. Das, Maj. Roy, Adm. Bose, Gov. Patel, Sen. Mehta, Rep. Joshi, Pres. Khan, Adv. Gupta, Er. Kumar, Smt. Devi, Pt. Mishra, Kum. Rani, and Shri Ram attended.",
        inLocale,
      )
    assertTrue(titles, titles.contains("Reverend John"))
    assertTrue(titles, titles.contains("Honourable Rao"))
    assertTrue(titles, titles.contains("Father Paul"))
    assertTrue(titles, titles.contains("General Verma"))
    assertTrue(titles, titles.contains("Colonel Singh"))
    assertTrue(titles, titles.contains("Lieutenant Iyer"))
    assertTrue(titles, titles.contains("Sergeant Nair"))
    assertTrue(titles, titles.contains("Captain Das"))
    assertTrue(titles, titles.contains("Major Roy"))
    assertTrue(titles, titles.contains("Admiral Bose"))
    assertTrue(titles, titles.contains("Governor Patel"))
    assertTrue(titles, titles.contains("Senator Mehta"))
    assertTrue(titles, titles.contains("Representative Joshi"))
    assertTrue(titles, titles.contains("President Khan"))
    assertTrue(titles, titles.contains("Advocate Gupta"))
    assertTrue(titles, titles.contains("Engineer Kumar"))
    assertTrue(titles, titles.contains("Shrimati Devi"))
    assertTrue(titles, titles.contains("Pandit Mishra"))
    assertTrue(titles, titles.contains("Kumari Rani"))
    assertTrue(titles, titles.contains("Shri Ram"))
  }

  @Test
  fun expandsUnitsWithSingularPluralAccuracy() {
    val singular =
      SpokenTextNormalizer.normalize(
        "1 km, 1 cm, 1 mm, 1 kg, 1 mg, 1 ml, 1 L water, 1 sq. ft., 1 ft, 1 lb, 1 oz, 1 hr, 1 min, 1 sec, 1 yr",
        Locale.US,
      )
    assertTrue(singular, singular.contains("one kilometer"))
    assertTrue(singular, singular.contains("one centimeter"))
    assertTrue(singular, singular.contains("one millimeter"))
    assertTrue(singular, singular.contains("one kilogram"))
    assertTrue(singular, singular.contains("one milligram"))
    assertTrue(singular, singular.contains("one milliliter"))
    assertTrue(singular, singular.contains("one liter water"))
    assertTrue(singular, singular.contains("one square foot"))
    assertTrue(singular, singular.contains("one foot"))
    assertTrue(singular, singular.contains("one pound"))
    assertTrue(singular, singular.contains("one ounce"))
    assertTrue(singular, singular.contains("one hour"))
    assertTrue(singular, singular.contains("one minute"))
    assertTrue(singular, singular.contains("one second"))
    assertTrue(singular, singular.contains("one year"))

    val plural =
      SpokenTextNormalizer.normalize(
        "350 km, 5 kg, 250 mg, 500 ml, 2 L milk, 500 sq. ft., 6 ft, 2 lbs, 8 oz, 60 mph, 32 psi, 3000 rpm, 200 kcal, 512 KB, 10 MB, 2 TB, 100 Mbps, 1 Gbps, 2.4 GHz, 5 kW, 10 MW, 12 kWh, 5000 mAh, 3 hrs, 15 mins, 30 secs, 4 yrs, 6 mos",
        Locale.US,
      )
    assertTrue(plural, plural.contains("kilometers"))
    assertTrue(plural, plural.contains("kilograms"))
    assertTrue(plural, plural.contains("milligrams"))
    assertTrue(plural, plural.contains("milliliters"))
    assertTrue(plural, plural.contains("liters milk"))
    assertTrue(plural, plural.contains("square feet"))
    assertTrue(plural, plural.contains("feet"))
    assertTrue(plural, plural.contains("pounds"))
    assertTrue(plural, plural.contains("ounces"))
    assertTrue(plural, plural.contains("miles per hour"))
    assertTrue(plural, plural.contains("P S I") || plural.contains("pounds per square inch"))
    assertTrue(plural, plural.contains("R P M") || plural.contains("revolutions per minute"))
    assertTrue(plural, plural.contains("kilocalories"))
    assertTrue(plural, plural.contains("kilobytes"))
    assertTrue(plural, plural.contains("megabytes"))
    assertTrue(plural, plural.contains("terabytes"))
    assertTrue(plural, plural.contains("megabits per second"))
    assertTrue(plural, plural.contains("one gigabit per second"))
    assertTrue(plural, plural.contains("gigahertz"))
    assertTrue(plural, plural.contains("kilowatts"))
    assertTrue(plural, plural.contains("megawatts"))
    assertTrue(plural, plural.contains("kilowatt hours"))
    assertTrue(plural, plural.contains("milliamp hours"))
    assertTrue(plural, plural.contains("hours"))
    assertTrue(plural, plural.contains("minutes"))
    assertTrue(plural, plural.contains("seconds"))
    assertTrue(plural, plural.contains("years"))
    assertTrue(plural, plural.contains("months"))
  }

  @Test
  fun expandsDatesTimesSymbolsUnicodeFractionsAndRomanNumerals() {
    val dates =
      SpokenTextNormalizer.normalize(
        "25 Dec 2026, Dec. 25, 2026, Jan 1, Sept. 15, Mon., Dec. 25, 09:00 hrs, 18:30 hrs, 5 pm, 11 am, IST, GMT, UTC",
        Locale.US,
      )
    assertTrue(dates, dates.contains("December"))
    assertTrue(dates, dates.contains("January"))
    assertTrue(dates, dates.contains("September"))
    assertTrue(dates, dates.contains("Monday"))
    assertTrue(dates, dates.contains("oh nine hundred hours") || dates.contains("nine hundred hours"))
    assertTrue(dates, dates.contains("eighteen thirty hours"))
    assertTrue(dates, dates.contains("five P M"))
    assertTrue(dates, dates.contains("eleven A M"))
    assertTrue(dates, dates.contains("IST") && dates.contains("GMT") && dates.contains("UTC"))

    val symbols =
      SpokenTextNormalizer.normalize(
        "½ cup, ¼ tsp, ¾ full, ⅓ share, ⅔ vote, Folio™, Brand®, x < 5, y > 2, √9, ∞, π, Δx",
        Locale.US,
      )
    assertTrue(symbols, symbols.contains("one half"))
    assertTrue(symbols, symbols.contains("one quarter"))
    assertTrue(symbols, symbols.contains("three quarters"))
    assertTrue(symbols, symbols.contains("one third"))
    assertTrue(symbols, symbols.contains("two thirds"))
    assertFalse(symbols, symbols.contains("™") || symbols.contains("®"))
    assertTrue(symbols, symbols.contains("less than"))
    assertTrue(symbols, symbols.contains("greater than"))
    assertTrue(symbols, symbols.contains("square root"))
    assertTrue(symbols, symbols.contains("infinity"))
    assertTrue(symbols, symbols.contains("pi"))
    assertTrue(symbols, symbols.contains("delta"))

    val roman =
      SpokenTextNormalizer.normalize(
        "Article IV, World War II, Elizabeth II, Charles III, Pope John Paul II, George VI, Louis XIV. I read (i) first and (ii) second.",
        Locale.US,
      )
    assertTrue(roman, roman.contains("Article four"))
    assertTrue(roman, roman.contains("World War two"))
    assertTrue(roman, roman.contains("Elizabeth two"))
    assertTrue(roman, roman.contains("Charles three"))
    assertTrue(roman, roman.contains("Pope John Paul two"))
    assertTrue(roman, roman.contains("George six"))
    assertTrue(roman, roman.contains("Louis fourteen"))
    assertTrue("Pronoun I must stay intact: $roman", roman.contains(" I read "))
    assertTrue(roman, roman.contains("one,") && roman.contains("two,"))
  }

  @Test
  fun stripsStandalonePageNumbersAndPipeHeadersWhileKeepingContent() {
    assertTrue(TextCleanupHelper.standalonePageNumberRegex.matches("12"))
    assertTrue(TextCleanupHelper.standalonePageNumberRegex.matches("  124  "))
    assertTrue(TextCleanupHelper.standalonePageNumberRegex.matches("12 | Chapter 3"))
    assertTrue(TextCleanupHelper.standalonePageNumberRegex.matches("Chapter 3 | 12"))
    assertFalse(TextCleanupHelper.standalonePageNumberRegex.matches("1. First item"))
    assertFalse(TextCleanupHelper.standalonePageNumberRegex.matches("Chapter 3"))
    assertFalse(TextCleanupHelper.standalonePageNumberRegex.matches("2026"))
  }

  @Test
  fun expandsHindiAbbreviationsInSystemTtsAndSupportsHindiDialogueAndStyles() {
    val sysHi =
      SpokenTextNormalizer.cleanForSystemTts(
        "डॉ. प्रो. पं. शर्मा 5 कि.मी. 10 से.मी. 200 मि.ली. 2 कि.ग्रा. 500 ई.पू. 500 ई. दि. रु. 500",
      )
    assertTrue(sysHi, sysHi.contains("डॉक्टर"))
    assertTrue(sysHi, sysHi.contains("प्रोफेसर"))
    assertTrue(sysHi, sysHi.contains("पंडित"))
    assertTrue(sysHi, sysHi.contains("किलोमीटर"))
    assertTrue(sysHi, sysHi.contains("सेंटीमीटर"))
    assertTrue(sysHi, sysHi.contains("मिलीलीटर"))
    assertTrue(sysHi, sysHi.contains("किलोग्राम"))
    assertTrue(sysHi, sysHi.contains("ईसा पूर्व"))
    assertTrue(sysHi, sysHi.contains("ईस्वी"))
    assertTrue(sysHi, sysHi.contains("दिनांक"))
    assertTrue(sysHi, sysHi.contains("500 रुपये") || sysHi.contains("रुपये"))

    val hiNormRupee = SpokenTextNormalizer.normalize("रु. 500", hiLocale)
    assertTrue(hiNormRupee, hiNormRupee.contains("पाँच सौ") && hiNormRupee.contains("रुपये"))

    // Hindi dialogue attribution
    val hiDialogue = "\"नमस्ते,\" प्रिया बोली। \"चलो,\" मोहन चिल्लाया। \"ठीक है,\" राम ने कहा।"
    val chunks = LanguageAndProsodyRouter.route(hiDialogue)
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
    assertTrue("Expected FEMALE hint for प्रिया बोली: $segments", segments.any { it.isDialogue && it.genderHint == CastGenderHint.FEMALE })
    assertTrue("Expected MALE hint for मोहन चिल्लाया / राम ने कहा: $segments", segments.any { it.isDialogue && it.genderHint == CastGenderHint.MALE })

    // Hindi Auto Reading Style detection
    assertEquals(
      ReadingStyle.STUDY_TUTOR,
      ReadingStyleEngine.detectReadingStyle("यह उदाहरण और परिभाषा इस सूत्र को स्पष्ट करती है।"),
    )
    assertEquals(
      ReadingStyle.REPORTER,
      ReadingStyleEngine.detectReadingStyle("आज के समाचार में बाजार 12% बढ़ा और ₹500 करोड़ निवेश आया।"),
    )
    assertEquals(
      ReadingStyle.STORYTELLER,
      ReadingStyleEngine.detectReadingStyle("यह कहानी एक पुराने अध्याय से शुरू होती है। \"आओ,\" उसने कहा।"),
    )
    assertEquals(
      ReadingStyle.BEDTIME_CALM,
      ReadingStyleEngine.detectReadingStyle("गहरी निद्रा और असीम शांति की ओर धीमी साँस लें।"),
    )
  }

  @Test
  fun negativeSafetyChecksPreserveNormalWordsCodesAndDanda() {
    val safe = SpokenTextNormalizer.normalize("I told mom in the morning it is or is not no problem.", Locale.US)
    assertTrue(safe, safe.contains("I told mom in the morning it is or is not no problem."))
    assertFalse("Lowercase 'mom' must not expand to 'month over month': $safe", safe.contains("month over month"))

    val tech = SpokenTextNormalizer.normalize("5G 4G CO2 H2O MP3", Locale.US)
    assertFalse("5G must not become 5 grams: $tech", tech.contains("gram"))
    assertTrue(tech, tech.contains("five G"))
    assertTrue(tech, tech.contains("four G"))
    assertTrue(tech, tech.contains("C O two"))
    assertTrue(tech, tech.contains("H two O"))
    assertTrue(tech, tech.contains("M P three"))

    val urlClean = SpokenTextNormalizer.normalize("Read more at https://example.com/docs today.", Locale.US)
    assertFalse(urlClean, urlClean.contains("https://"))

    val dandaChunks = LanguageAndProsodyRouter.route("पहला वाक्य। दूसरा वाक्य।")
    assertEquals(2, dandaChunks.size)
    assertTrue(dandaChunks[0].text.endsWith("।"))
    assertTrue(dandaChunks[1].text.endsWith("।"))
  }
}
