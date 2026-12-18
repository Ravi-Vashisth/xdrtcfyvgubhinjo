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
}
