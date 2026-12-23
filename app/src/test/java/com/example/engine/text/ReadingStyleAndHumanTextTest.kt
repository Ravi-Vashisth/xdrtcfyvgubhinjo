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
class ReadingStyleAndHumanTextTest {

  @Test
  fun `detects Storyteller Reporter Study Tutor and Narrator from opening text`() {
    val story =
      "Chapter IV\n\"Where are you going?\" she whispered as she stared down the corridor and laughed."
    assertEquals(ReadingStyle.STORYTELLER, ReadingStyleEngine.detectReadingStyle(story))

    val report =
      "Executive Summary: Quarterly Report shows revenue up 18% to ₹1.5 Cr with budget growth of 12%."
    assertEquals(ReadingStyle.REPORTER, ReadingStyleEngine.detectReadingStyle(report))

    val tutor =
      "Lesson 1: Definition of entropy. Entropy is defined as a measure of disorder. Example: note that in other words, Formula 1 applies."
    assertEquals(ReadingStyle.STUDY_TUTOR, ReadingStyleEngine.detectReadingStyle(tutor))

    val neutral = "A quiet afternoon unfolded across the valley as clouds drifted slowly overhead."
    assertEquals(ReadingStyle.NARRATOR, ReadingStyleEngine.detectReadingStyle(neutral))
  }

  @Test
  fun `maps Kokoro speaker IDs safely for both v1 53-speaker and v019 11-speaker models`() {
    val v1Auto = ReadingStyleEngine.resolveSpeakerId(ReadingStyle.AUTO, null, numSpeakers = 53)
    val v1Narrator = ReadingStyleEngine.resolveSpeakerId(ReadingStyle.NARRATOR, null, numSpeakers = 53)
    val v019Narrator = ReadingStyleEngine.resolveSpeakerId(ReadingStyle.NARRATOR, null, numSpeakers = 11)
    val v1Story = ReadingStyleEngine.resolveSpeakerId(ReadingStyle.STORYTELLER, null, numSpeakers = 53)
    val v019Story = ReadingStyleEngine.resolveSpeakerId(ReadingStyle.STORYTELLER, null, numSpeakers = 11)
    val v1ReporterHeading =
      ReadingStyleEngine.resolveSpeakerId(ReadingStyle.REPORTER, null, numSpeakers = 53, VoiceRole.HEADING)
    val v019ReporterHeading =
      ReadingStyleEngine.resolveSpeakerId(ReadingStyle.REPORTER, null, numSpeakers = 11, VoiceRole.HEADING)

    assertEquals(3, v1Auto) // af_heart
    assertEquals(3, v1Narrator) // af_heart
    assertEquals(0, v019Narrator) // af_heart
    assertEquals(3, v1Story) // af_heart
    assertEquals(0, v019Story) // af_heart
    assertEquals(26, v1ReporterHeading) // bm_george
    assertEquals(9, v019ReporterHeading) // bm_george

    val keys = ReadingStyleEngine.VOICE_OPTIONS.map { it.key }
    assertFalse(keys.contains("am_adam"))
    assertEquals("af_heart", keys.first())
    assertEquals(16, ReadingStyleEngine.voiceOptionForKey("am_adam").speakerIdFor(53))
    assertEquals(6, ReadingStyleEngine.voiceOptionForKey("am_adam").speakerIdFor(11))
    assertEquals(3, ReadingStyleEngine.voiceOptionForKey("unknown_legacy").speakerIdFor(53))

    val clamped = ReadingStyleEngine.resolveSpeakerId(ReadingStyle.NARRATOR, manualSpeakerId = 42, numSpeakers = 11)
    assertEquals(10, clamped)
  }

  @Test
  fun `expands Indian shorthand Roman chapters decades times de-hyphenates and strips clutter`() {
    val raw =
      """
      Chapter IV
      Page 12 of 140
      Table of Contents .... 14
      The extra-
      ordinary launch raised ₹50K and 1.5 Cr (plus 20 L bonus) in the 1990s at 8:30 AM—right on time...
      * * *
      See pp. 12–18.
      """.trimIndent()

    val normalized = SpokenTextNormalizer.normalize(raw, Locale.US)
    assertTrue(normalized, normalized.contains("Chapter four"))
    assertFalse(normalized, normalized.contains("Page 12"))
    assertFalse(normalized, normalized.contains(".... 14"))
    assertTrue(normalized, normalized.contains("extraordinary"))
    assertTrue(normalized, normalized.contains("fifty thousand rupees"))
    assertTrue(normalized, normalized.contains("one point five crore"))
    assertTrue(normalized, normalized.contains("twenty lakh"))
    assertTrue(normalized, normalized.contains("nineteen nineties"))
    assertTrue(normalized, normalized.contains("eight thirty A M"))
    assertTrue(normalized, normalized.contains(SpokenTextNormalizer.SCENE_BREAK_MARKER))
    assertTrue(normalized, normalized.contains("pages twelve to eighteen"))

    val chunks = LanguageAndProsodyRouter.route(normalized)
    assertFalse(chunks.any { it.text.contains("SCENE_BREAK") })
    assertTrue(chunks.any { it.isSceneOrChapterBreak })
    assertTrue(chunks.any { it.isParagraphEnd })
  }

  @Test
  fun `protects abbreviations from false sentence splits`() {
    val raw = "Mr. Patel met Dr. Rao at St. Jude vs. Prof. Sen on Vol. 2."
    val chunks = LanguageAndProsodyRouter.route(raw)
    assertEquals("Expected single unsplit sentence: $chunks", 1, chunks.size)
  }
}
