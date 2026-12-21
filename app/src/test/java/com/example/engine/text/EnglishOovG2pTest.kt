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
}
