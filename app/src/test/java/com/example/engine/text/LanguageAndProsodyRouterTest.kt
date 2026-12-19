package com.example.engine.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageAndProsodyRouterTest {

  @Test
  fun `enforces 160 char upper bound by splitting long sentences at clauses and spaces`() {
    val longSentence =
      "When running neural text to speech models on mobile hardware with limited memory, " +
        "careful sentence segmentation ensures rapid first-audio playback, prevents thermal throttling, " +
        "and maintains natural rhythmic phrasing throughout the entire chapter."

    val chunks = LanguageAndProsodyRouter.route(longSentence)
    assertTrue("Expected multiple chunks", chunks.size >= 2)
    chunks.forEach { chunk ->
      assertTrue(
        "Chunk exceeded 160 chars (${chunk.text.length}): ${chunk.text}",
        chunk.text.length <= LanguageAndProsodyRouter.MAX_CHUNK_CHARS,
      )
    }
  }

  @Test
  fun `tags markdown and uppercase headings with expected prosody`() {
    val input =
      """
      # Chapter One
      
      EXECUTIVE SUMMARY
      
      Normal prose begins here.
      """.trimIndent()

    val chunks = LanguageAndProsodyRouter.route(input)
    assertEquals(3, chunks.size)

    assertEquals("Chapter One", chunks[0].text)
    assertEquals(VoiceRole.HEADING, chunks[0].voiceRole)
    assertEquals(700L, chunks[0].prePauseMs)
    assertEquals(0.93f, chunks[0].speedFactor, 0.001f)

    assertEquals("EXECUTIVE SUMMARY", chunks[1].text)
    assertEquals(VoiceRole.HEADING, chunks[1].voiceRole)
    assertEquals(700L, chunks[1].prePauseMs)
    assertEquals(0.93f, chunks[1].speedFactor, 0.001f)

    assertEquals(VoiceRole.NARRATION, chunks[2].voiceRole)
  }

  @Test
  fun `tags dialogue quotes and parenthetical speed factor`() {
    val input =
      "She paused (considering the risk) and said, \"We leave at dawn.\""

    val chunks = LanguageAndProsodyRouter.route(input)
    val paren = chunks.first { it.text.contains("considering the risk") }
    assertEquals(1.05f, paren.speedFactor, 0.001f)
    assertEquals(VoiceRole.NARRATION, paren.voiceRole)

    val dialogue = chunks.first { it.text.contains("We leave at dawn.") }
    assertEquals(VoiceRole.DIALOGUE, dialogue.voiceRole)

    val multiSentenceQuote =
      LanguageAndProsodyRouter.route("\"Wait here. Do not move!\" he called.")
    assertEquals(3, multiSentenceQuote.size)
    assertEquals(VoiceRole.DIALOGUE, multiSentenceQuote[0].voiceRole)
    assertEquals(VoiceRole.DIALOGUE, multiSentenceQuote[1].voiceRole)
    assertEquals(VoiceRole.NARRATION, multiSentenceQuote[2].voiceRole)
  }

  @Test
  fun `detects Latin Devanagari and mixed Hinglish scripts cleanly`() {
    val input =
      """
      नमस्ते दुनिया। यह हिंदी वाक्य है।

      Today we test mixed Hinglish। कल हम office जाएंगे।
      """.trimIndent()

    val chunks = LanguageAndProsodyRouter.route(input)
    assertEquals(ScriptType.DEVANAGARI, chunks[0].script)
    assertEquals(ScriptType.DEVANAGARI, chunks[1].script)
    assertEquals(ScriptType.LATIN, chunks[2].script)
    assertEquals(ScriptType.DEVANAGARI, chunks[3].script)
  }

  @Test
  fun `does not split sentences on arbitrary single newline wraps`() {
    val rawWrapped =
      "यह एक लंबी हिंदी\nपंक्ति है जो बीच में\nटूट गई है। दूसरी पंक्ति यहाँ है।"
    val chunks = LanguageAndProsodyRouter.route(rawWrapped)
    assertEquals("Expected exactly 2 sentences split at Purn Viraam, got: $chunks", 2, chunks.size)
    assertEquals("यह एक लंबी हिंदी पंक्ति है जो बीच में टूट गई है।", chunks[0].text)
    assertEquals("दूसरी पंक्ति यहाँ है।", chunks[1].text)

    val normalized = SpokenTextNormalizer.normalize(rawWrapped)
    val reflowedChunks = LanguageAndProsodyRouter.route(normalized)
    assertEquals(2, reflowedChunks.size)
    assertEquals("यह एक लंबी हिंदी पंक्ति है जो बीच में टूट गई है।", reflowedChunks[0].text)
    assertEquals("दूसरी पंक्ति यहाँ है।", reflowedChunks[1].text)
  }

  @Test
  fun `sub-splits sentences longer than 10 words at natural clause breaks`() {
    val short = "This sentence has exactly eight simple spoken words."
    val shortParts = com.example.engine.audio.AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(short)
    assertEquals(1, shortParts.size)

    val long =
      "When the morning fog lifted across the harbor, the small ferry sounded its brass horn, and passengers stepped onto the wooden dock."
    val longParts = com.example.engine.audio.AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(long)
    assertTrue("Expected sub-split into >= 2 chunks, got: $longParts", longParts.size >= 2)
    longParts.forEach { part ->
      val wc = part.split(Regex("\\s+")).count { it.isNotEmpty() }
      assertTrue("Clause chunk too large ($wc words): $part", wc <= 12)
    }
  }

  @Test
  fun `kokoro voice catalog maps v1_0 and v0_19 speakers accurately with Hindi beta badge`() {
    val v1 = com.example.engine.audio.KokoroVoiceCatalog.voicesForSpeakerCount(53)
    assertEquals(53, v1.size)
    assertEquals("Heart", com.example.engine.audio.KokoroVoiceCatalog.voiceFor(3, 53)?.name)
    assertEquals("George", com.example.engine.audio.KokoroVoiceCatalog.voiceFor(26, 53)?.name)
    val hindiVoices = v1.filter { it.group == com.example.engine.audio.KokoroVoiceGroup.HINDI }
    assertEquals(4, hindiVoices.size)
    assertTrue(hindiVoices.all { it.isBeta })
    assertEquals("Beta quality", com.example.engine.audio.KokoroVoiceGroup.HINDI.badge)

    val v019 = com.example.engine.audio.KokoroVoiceCatalog.voicesForSpeakerCount(11)
    assertEquals(11, v019.size)
    assertEquals("Emma", com.example.engine.audio.KokoroVoiceCatalog.voiceFor(7, 11)?.name)
    assertEquals("Lewis", com.example.engine.audio.KokoroVoiceCatalog.voiceFor(10, 11)?.name)
  }

  @Test
  fun `SpeechChunkCodec round-trips special characters Devanagari and metadata losslessly`() {
    val chunks =
      listOf(
        SpeechChunk(
          text = "Chapter One\tOverview\nLine two",
          speedFactor = 0.93f,
          prePauseMs = 700L,
          postPauseMs = 450L,
          voiceRole = VoiceRole.HEADING,
          script = ScriptType.LATIN,
          isParagraphEnd = true,
          isHeading = true,
          isSceneOrChapterBreak = true,
        ),
        SpeechChunk(
          text = "“यह ₹500 की किताब है।”",
          speedFactor = 1.0f,
          prePauseMs = 120L,
          postPauseMs = 300L,
          voiceRole = VoiceRole.DIALOGUE,
          script = ScriptType.DEVANAGARI,
          isParagraphEnd = false,
          isHeading = false,
          isSceneOrChapterBreak = false,
        ),
      )

    val encoded = SpeechChunkCodec.encode(chunks)
    val decoded = SpeechChunkCodec.decode(encoded)
    assertEquals(chunks, decoded)
  }
}
