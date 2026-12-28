package com.example.engine.text

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishOovG2pTest {

  @Test
  fun `loads both space-separated and compact tab-separated lexicon formats`() {
    val lexiconFile = File.createTempFile("lexicon_us_en", ".txt")
    val tokensFile = File.createTempFile("tokens", ".txt")
    try {
      tokensFile.writeText(
        """
          $ 0
            1
        . 2
        , 3
        a 4
        b 5
        d 6
        e 7
        f 8
        g 9
        h 10
        i 11
        j 12
        k 13
        l 14
        m 15
        n 16
        o 17
        p 18
        r 19
        s 20
        t 21
        u 22
        v 23
        w 24
        z 25
        ə 26
        ɪ 27
        ʊ 28
        ˈ 29
        ʃ 30
        θ 31
        æ 32
        ɛ 33
        ɔ 34
        """.trimIndent(),
      )
      lexiconFile.writeText(
        """
        # Comment line
        hello h ə l ˈ o ʊ
        world	wɜːld
        opened o ʊ p ə n d
        well w ɛ l
        known n o ʊ n
        color k ʌ l ə r
        """.trimIndent(),
      )

      val supported = HindiDevanagariG2p.loadSupportedCodepoints(tokensFile)
      val lexicon = EnglishOovG2p.loadLexicon(lexiconFile, supported)

      assertEquals("həlˈoʊ", lexicon["hello"])
      assertEquals("wəld", lexicon["world"])
      assertEquals("oʊpənd", lexicon["opened"])
      assertEquals("wɛl", lexicon["well"])
      assertEquals("noʊn", lexicon["known"])
      assertEquals("kələr", lexicon["color"])
    } finally {
      lexiconFile.delete()
      tokensFile.delete()
    }
  }

  @Test
  fun `applies lexicon-safe rewrites for hyphenated compounds British spellings and acronyms`() {
    val lexicon =
      mapOf(
        "well" to "wɛl",
        "known" to "noʊn",
        "color" to "kʌlər",
        "p" to "piː",
        "d" to "diː",
        "f" to "ɛf",
        "u" to "juː",
        "s" to "ɛs",
        "c" to "siː",
      )

    val compound = EnglishOovG2p.resolve("well-known", lexicon)
    assertTrue(compound is EnglishOovG2p.Resolution.NativeText)
    assertEquals("well known", (compound as EnglishOovG2p.Resolution.NativeText).text)

    val british = EnglishOovG2p.resolve("colour", lexicon)
    assertTrue(british is EnglishOovG2p.Resolution.NativeText)
    assertEquals("color", (british as EnglishOovG2p.Resolution.NativeText).text)

    val acronym = EnglishOovG2p.resolve("UPSC PDF", lexicon)
    assertTrue(acronym is EnglishOovG2p.Resolution.NativeText)
    assertEquals("U P S C P D F", (acronym as EnglishOovG2p.Resolution.NativeText).text)

    val extendedAcronymPlural = EnglishOovG2p.resolve("EBITDA\u2019s", mapOf("e" to "iː", "b" to "biː", "i" to "aɪ", "t" to "tiː", "d" to "diː", "a" to "eɪ"))
    assertTrue(extendedAcronymPlural is EnglishOovG2p.Resolution.PhonemeFallback)
    assertEquals("iː biː aɪ tiː diː eɪz", (extendedAcronymPlural as EnglishOovG2p.Resolution.PhonemeFallback).ipa)

    assertEquals("ˈseɪbi", EnglishOovG2p.toIpa("SEBI", emptyMap()))
    assertEquals("ˈjuːnɪsɛf", EnglishOovG2p.toIpa("UNICEF", emptyMap()))
    assertEquals("juːˈnɛskoʊ", EnglishOovG2p.toIpa("UNESCO", emptyMap()))
  }

  @Test
  fun `falls back to valid supported phoneme codepoints for mixed known and OOV proper nouns`() {
    val tokensFile = File.createTempFile("tokens_oov", ".txt")
    try {
      tokensFile.writeText(
        """
          $ 0
            1
        . 2
        , 3
        a 4
        b 5
        d 6
        e 7
        f 8
        g 9
        h 10
        i 11
        j 12
        k 13
        l 14
        m 15
        n 16
        o 17
        p 18
        r 19
        s 20
        t 21
        u 22
        v 23
        w 24
        z 25
        ə 26
        ɪ 27
        ʊ 28
        ʃ 29
        θ 30
        æ 31
        ɛ 32
        ɔ 33
        ʒ 34
        ŋ 35
        """.trimIndent(),
      )
      val supported = HindiDevanagariG2p.loadSupportedCodepoints(tokensFile)
      val lexicon =
        mapOf(
          "opened" to "oʊpənd",
          "u" to "juː",
          "p" to "piː",
          "s" to "ɛs",
          "c" to "siː",
          "d" to "diː",
          "f" to "ɛf",
        )

      val resolution = EnglishOovG2p.resolve("Vashisth opened UPSC PDF.", lexicon, supported)
      assertTrue("Expected PhonemeFallback for OOV proper noun, got $resolution", resolution is EnglishOovG2p.Resolution.PhonemeFallback)
      val fallback = resolution as EnglishOovG2p.Resolution.PhonemeFallback

      assertTrue("Fallback IPA must be non-empty", fallback.ipa.isNotEmpty())
      assertTrue("Fallback IPA should contain period", fallback.ipa.endsWith("."))
      assertTrue("Fallback IPA should keep opened lexicon entry", fallback.ipa.contains("oʊpənd"))
      assertTrue("Fallback IPA should include spaced words for all 4 tokens", fallback.ipa.split(' ').size >= 7)
      assertTrue("Expected non-empty codepoint chunks <= 299", fallback.chunks.isNotEmpty() && fallback.chunks.all { it.isNotEmpty() && it.size <= 299 })

      // Every emitted codepoint must exist in tokens.txt
      for (chunk in fallback.chunks) {
        for (cp in chunk) {
          assertTrue("Unsupported codepoint U+${cp.toString(16)} in '${fallback.ipa}'", cp in supported)
        }
      }
    } finally {
      tokensFile.delete()
    }
  }

  @Test
  fun `preserves digits attached to OOV tokens and avoids spelling CHAPTER letter by letter`() {
    val lexicon =
      mapOf(
        "chapter" to "tʃæptər",
        "c" to "siː",
        "s" to "ɛs",
        "p" to "piː",
        "r" to "ɑːr",
        "n" to "ɛn",
        "g" to "dʒiː",
      )

    val chatGpt = EnglishOovG2p.resolve("ChatGPT-5", lexicon)
    assertTrue("Expected PhonemeFallback for ChatGPT-5, got $chatGpt", chatGpt is EnglishOovG2p.Resolution.PhonemeFallback)
    val chatGptFallback = chatGpt as EnglishOovG2p.Resolution.PhonemeFallback
    assertTrue("Expected spoken 'five' IPA preserved in '${chatGptFallback.ipa}'", chatGptFallback.ipa.contains("faɪv"))

    val knownChapter = EnglishOovG2p.resolve("CHAPTER", lexicon)
    assertTrue(knownChapter is EnglishOovG2p.Resolution.NativeText)
    assertEquals("CHAPTER", (knownChapter as EnglishOovG2p.Resolution.NativeText).text)

    val oovChapter = EnglishOovG2p.resolve("CHAPTER", mapOf("c" to "siː", "h" to "eɪtʃ"))
    assertTrue(oovChapter is EnglishOovG2p.Resolution.PhonemeFallback)
    val oovChapterIpa = (oovChapter as EnglishOovG2p.Resolution.PhonemeFallback).ipa
    assertTrue("CHAPTER should use wordToIpa rather than letter names: $oovChapterIpa", oovChapterIpa.startsWith("tʃæpt"))

    val consonantAcronym = EnglishOovG2p.resolve("CSPRNG", lexicon)
    assertTrue(consonantAcronym is EnglishOovG2p.Resolution.NativeText)
    assertEquals("C S P R N G", (consonantAcronym as EnglishOovG2p.Resolution.NativeText).text)
  }

  @Test
  fun `keeps in-vocab possessives and contractions native while keeping OOV possessives on fallback`() {
    val lexicon =
      mapOf(
        "john" to "dʒɑn",
        "book" to "bʊk",
        "color" to "kʌlər",
        "we" to "wiː",
        "they" to "ðeɪ",
        "she" to "ʃiː",
        "he" to "hiː",
        "i" to "aɪ",
        "is" to "ɪz",
        "could" to "kʊd",
        "can" to "kæn",
      )

    val straightPoss = EnglishOovG2p.resolve("John's book.", lexicon)
    assertTrue(straightPoss is EnglishOovG2p.Resolution.NativeText)
    assertEquals("John's book.", (straightPoss as EnglishOovG2p.Resolution.NativeText).text)

    val curlyPoss = EnglishOovG2p.resolve("John\u2019s colour\u2019s book.", lexicon)
    assertTrue(curlyPoss is EnglishOovG2p.Resolution.NativeText)
    assertEquals("John's color's book.", (curlyPoss as EnglishOovG2p.Resolution.NativeText).text)

    val contractions = EnglishOovG2p.resolve("I'm sure we\u2019re fine, she'll see they've, he'd, couldn't, isn't.", lexicon + ("sure" to "ʃʊr") + ("fine" to "faɪn") + ("see" to "siː"))
    assertTrue(contractions is EnglishOovG2p.Resolution.NativeText)
    assertEquals("I'm sure we're fine, she'll see they've, he'd, couldn't, isn't.", (contractions as EnglishOovG2p.Resolution.NativeText).text)

    // Irregular n't not in lexicon and OOV proper noun possessives remain on PhonemeFallback
    val wontOov = EnglishOovG2p.resolve("He won't.", lexicon)
    assertTrue(wontOov is EnglishOovG2p.Resolution.PhonemeFallback)

    val oovPoss = EnglishOovG2p.resolve("Vashisth\u2019s book.", lexicon)
    assertTrue(oovPoss is EnglishOovG2p.Resolution.PhonemeFallback)
    assertTrue((oovPoss as EnglishOovG2p.Resolution.PhonemeFallback).ipa.contains("bʊk"))
  }
}
