package com.example.voicelab

import com.example.engine.text.SpokenTextNormalizer
import java.util.Locale

enum class BenchmarkMode(val label: String, val targetCount: Int) {
  QUICK("Quick (8 sentences)", 8),
  DEEP("Deep (30 sentences)", 30),
}

data class BenchmarkSentence(
  val id: Int,
  val bucket: String,
  val lang: String,
  val rawText: String,
  val isQuickSubset: Boolean,
  val isEndurance: Boolean = false,
)

/**
 * Stratified 30-sentence benchmark suite covering US English (8), UK English (6),
 * Pure Hindi Devanagari (8), and Mixed Hinglish & Real Indian Docs (8), with an 8-sentence
 * Quick subset (2 per category) and 1 calm multi-sentence endurance paragraph per language.
 */
object BakeoffBenchmarkSuite {

  const val BUCKET_US_EN = "US_EN"
  const val BUCKET_UK_EN = "UK_EN"
  const val BUCKET_PURE_HI = "PURE_HI"
  const val BUCKET_HINGLISH = "HINGLISH"

  val ALL_SENTENCES: List<BenchmarkSentence> = listOf(
    // US English (8)
    BenchmarkSentence(
      id = 1,
      bucket = BUCKET_US_EN,
      lang = "en-US",
      rawText = "\"I’m reading,\" she said, \"about the RBI’s new KYC & OTP rules for NRIs.\"",
      isQuickSubset = true,
    ),
    BenchmarkSentence(
      id = 2,
      bucket = BUCKET_US_EN,
      lang = "en-US",
      rawText = "In the 1990s, Dr. R. K. Sharma and Mrs. Meera Iyer lived near St. Joseph's Hospital, where Prof. A. K. Verma taught physics.",
      isQuickSubset = true,
    ),
    BenchmarkSentence(
      id = 3,
      bucket = BUCKET_US_EN,
      lang = "en-US",
      rawText = "In FY 2025-26 vs. FY24, revenue grew YoY +42 bps, QoQ +3.5%, and 1/2 of the 10k users earned $5M or more (a €250,000 bonus and £1,200 stipend).",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 4,
      bucket = BUCKET_US_EN,
      lang = "en-US",
      rawText = "Compare NASA, NATO, UNESCO, UNICEF, SEBI, ISRO, BRICS, NITI vs. RBI, UPI, GST, GDP, EMI, PDFs, ATMs, CEOs, and NRIs.",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 5,
      bucket = BUCKET_US_EN,
      lang = "en-US",
      rawText = "See Sec. 144, Art. 370, Para. 4, Cl. 2, Ch. 5, Vol. II, pp. 12–18, Fig. 3, Figs. 3 & 4, Eq. 2, and Eqs. 2–5 [1] [2-4].",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 6,
      bucket = BUCKET_US_EN,
      lang = "en-US",
      rawText = "At 120 km/h, the train covered 350 km in 3 hrs 15 mins at 38°C / 100.4°F, with ±0.2 mm tolerance, x² + y³ = z, √16 = 4, and ₹100/kg apples.",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 7,
      bucket = BUCKET_US_EN,
      lang = "en-US",
      rawText = "She read the book she had read, then used the lead pipe to lead the wind-up show live from a live stage without shedding a tear.",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 8,
      bucket = BUCKET_US_EN,
      lang = "en-US",
      rawText = "A gentle breeze moved across the quiet courtyard as Maya turned another page of her grandmother's leather-bound journal. Outside, evening shadows lengthened along the stone wall, and the distant hum of traffic faded into the soft rustle of banyan leaves before twilight settled completely.",
      isQuickSubset = false,
      isEndurance = true,
    ),

    // UK English (6)
    BenchmarkSentence(
      id = 9,
      bucket = BUCKET_UK_EN,
      lang = "en-GB",
      rawText = "The programme schedule changed after the petrol queue grew near the aluminium plant outside her flat, adding colour to the evening.",
      isQuickSubset = true,
    ),
    BenchmarkSentence(
      id = 10,
      bucket = BUCKET_UK_EN,
      lang = "en-GB",
      rawText = "On 25th December 1998, Hon. Justice Patel, Adv. Nair, and Rev. Father Thomas met near St. James's Hospital; dinner was £45.50.",
      isQuickSubset = true,
    ),
    BenchmarkSentence(
      id = 11,
      bucket = BUCKET_UK_EN,
      lang = "en-GB",
      rawText = "\"Right then,\" Arthur murmured, \"shall we put the kettle on before the rain starts?\"",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 12,
      bucket = BUCKET_UK_EN,
      lang = "en-GB",
      rawText = "Verify Roman numerals: Article IV, Phase II, World War II, Henry VIII, and Elizabeth II — check v2.4.1 and avg. score 99.5%.",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 13,
      bucket = BUCKET_UK_EN,
      lang = "en-GB",
      rawText = "Back in the '90s, nobody imagined 256 GB of storage running 5G on a 5000 mAh battery; customer support stays open 24/7.",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 14,
      bucket = BUCKET_UK_EN,
      lang = "en-GB",
      rawText = "Every October morning, we walked down the cobbled lane past the old bakery to catch the early train to Oxford. Raindrops clung to the iron railings along the park, while warm mist drifted over the canal and quiet bells chimed from the stone tower behind us.",
      isQuickSubset = false,
      isEndurance = true,
    ),

    // Pure Hindi / Devanagari (8)
    BenchmarkSentence(
      id = 15,
      bucket = BUCKET_PURE_HI,
      lang = "hi",
      rawText = "डॉ. वर्मा ने कहा, \"क्र. 5, पृ. 20 पर उदा. देखें — आज शाम 5:30 PM पर बैठक है।\"",
      isQuickSubset = true,
    ),
    BenchmarkSentence(
      id = 16,
      bucket = BUCKET_PURE_HI,
      lang = "hi",
      rawText = "प्रिया बोली, \"क्या आप सच कह रहे हैं? मुझे तो विश्वास ही नहीं हो रहा!\" रोहन ने पूछा, \"हमारी अगली ट्रेन दि. 25/12/2026 को सुबह 9:00 बजे है न?\"",
      isQuickSubset = true,
    ),
    BenchmarkSentence(
      id = 17,
      bucket = BUCKET_PURE_HI,
      lang = "hi",
      rawText = "क्षत्रिय, त्रिशूल, विज्ञान, श्रद्धा, प्रश्न और शब्द का शुद्ध उच्चारण ज़रूरी है।",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 18,
      bucket = BUCKET_PURE_HI,
      lang = "hi",
      rawText = "क़ानून, ख़बर, ज़िंदगी, फ़ैसला, सड़क और पढ़ाई — संवाद और संसार में सिंह की तरह साहस चाहिए।",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 19,
      bucket = BUCKET_PURE_HI,
      lang = "hi",
      rawText = "चाँद और माँ को देखकर बच्चे हँसने लगे। अतः प्रातः काल उठना चाहिए, ताकि मन में कोई दुःख न रहे।",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 20,
      bucket = BUCKET_PURE_HI,
      lang = "hi",
      rawText = "प्रो. शर्मा, पं. द्विवेदी, श्रीमती सुनीता देवी और स्व. राधेश्याम जी ई.पू. 300 से ई. 2026 तक का इतिहास सं. 12 में पढ़ा रहे हैं।",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 21,
      bucket = BUCKET_PURE_HI,
      lang = "hi",
      rawText = "कुल खर्च ₹1,25,000 या ₹12.5 करोड़ हुआ। दूरी 15 कि.मी., लंबाई 20 से.मी., दवा 10 मि.ली., वजन 5 कि.ग्रा., और कीमत रु. 500 है। कुल छात्र ४५० थे और अंक ९८% रहे।",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 22,
      bucket = BUCKET_PURE_HI,
      lang = "hi",
      rawText = "शाम ढलने पर गाँव के पुराने आँगन में ठंडी हवा चलने लगी और दूर मंदिर से घंटी की मधुर आवाज़ सुनाई दी। दादी ने किताब खोली और शांत स्वर में कहानी सुनाने लगीं। बच्चों की आँखों में चमक थी और घर में सुकून छाया हुआ था॥",
      isQuickSubset = false,
      isEndurance = true,
    ),

    // Mixed Hinglish & Real Indian Docs (8)
    BenchmarkSentence(
      id = 23,
      bucket = BUCKET_HINGLISH,
      lang = "hinglish",
      rawText = "आज Zoom मीटिंग में GST, RBI और UPI पर चर्चा हुई। टीम ने बताया कि FY 2025-26 में revenue YoY +42 bps बढ़ा और कुल ₹12.5 Cr का profit हुआ।",
      isQuickSubset = true,
    ),
    BenchmarkSentence(
      id = 24,
      bucket = BUCKET_HINGLISH,
      lang = "hinglish",
      rawText = "सर, कल सुबह 10:30 AM पर client call है — PDF report और PPT deck रात तक भेज देना।",
      isQuickSubset = true,
    ),
    BenchmarkSentence(
      id = 25,
      bucket = BUCKET_HINGLISH,
      lang = "hinglish",
      rawText = "Approx. 10–15% budget marketing और 256 GB cloud backup (₹1,25,000 p.a.) पर खर्च होगा।",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 26,
      bucket = BUCKET_HINGLISH,
      lang = "hinglish",
      rawText = "\"Wait, bhai,\" Rohan laughed. \"इतना tension मत लो! 5G speed पर सब 2 mins में upload हो जाएगा।\"",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 27,
      bucket = BUCKET_HINGLISH,
      lang = "hinglish",
      rawText = "\"ठीक है,\" Priya ने जवाब दिया, \"लेकिन RBI's new KYC & OTP rules ज़रूर check कर लेना, खासकर NRIs और corporate accounts के लिए!\"",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 28,
      bucket = BUCKET_HINGLISH,
      lang = "hinglish",
      rawText = "Sec. 144 और Art. 370 के key points पृ. 12–18 से Revise करें (e.g., Figs. 3 & 4, Ref. Laxmikanth).",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 29,
      bucket = BUCKET_HINGLISH,
      lang = "hinglish",
      rawText = "Science quick check: CO2, H2O, 120 km/h, 38°C, ±0.2 mm, 500 ml पानी (0.5 L) — ये सब exam में आते हैं! He paid ₹120 for 2 L of milk, while ₹12 L remained in reserve.",
      isQuickSubset = false,
    ),
    BenchmarkSentence(
      id = 30,
      bucket = BUCKET_HINGLISH,
      lang = "hinglish",
      rawText = "Evening: Mock test review & EBITDA / CAGR custom word check. बस इतना ही — Keep going, all the best!",
      isQuickSubset = false,
    ),
  )

  fun isEnduranceSentence(sentenceId: Int): Boolean =
    ALL_SENTENCES.firstOrNull { it.id == sentenceId }?.isEndurance == true

  fun sentencesFor(mode: BenchmarkMode): List<BenchmarkSentence> =
    when (mode) {
      BenchmarkMode.QUICK -> ALL_SENTENCES.filter { it.isQuickSubset }
      BenchmarkMode.DEEP -> ALL_SENTENCES
    }

  fun sentencesForEngine(mode: BenchmarkMode, engineId: String): List<BenchmarkSentence> {
    val base = sentencesFor(mode)
    return when (engineId) {
      "phonon_en", "mesm_tts", "indic_tiny_en" -> base.filter { it.lang.startsWith("en") }
      "indic_tiny_hi" -> base.filter { it.lang == "hi" || it.lang == "hinglish" }
      else -> base
    }
  }

  fun localeForLang(lang: String): Locale =
    when (lang) {
      "en-GB" -> Locale.UK
      "hi", "hinglish" -> Locale.forLanguageTag("hi-IN")
      else -> Locale.US
    }

  fun normalizeSentence(sentence: BenchmarkSentence, engineId: String = ""): String =
    if (engineId == "phonon_en") {
      SpokenTextNormalizer.normalize(
        rawText = sentence.rawText,
        locale = localeForLang(sentence.lang),
        preserveQuotes = true,
      )
    } else {
      SpokenTextNormalizer.stripLeadingListHyphens(
        SpokenTextNormalizer.normalize(
          rawText = sentence.rawText,
          locale = localeForLang(sentence.lang),
          preserveQuotes = false,
        ),
      )
    }

  fun countWords(text: String): Int =
    text.trim().split(Regex("""\s+""")).count { it.isNotEmpty() }
}
