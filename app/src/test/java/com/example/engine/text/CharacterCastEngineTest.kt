package com.example.engine.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CharacterCastEngineTest {

  private fun chunk(
    text: String,
    role: VoiceRole = VoiceRole.NARRATION,
    script: ScriptType = ScriptType.LATIN,
  ) =
    SpeechChunk(
      text = text,
      speedFactor = 1.0f,
      prePauseMs = 0L,
      postPauseMs = 200L,
      voiceRole = role,
      script = script,
    )

  @Test
  fun splitsMixedQuoteAndNarrativeWithTransitionPause() {
    val engine = CharacterCastEngine()
    val segments =
      engine.splitAndAssign(
        chunk = chunk("\"Wait here,\" Maya whispered. She checked the hallway."),
        numSpeakers = 53,
      )

    assertEquals(2, segments.size)
    assertTrue(segments[0].isDialogue)
    assertEquals("Wait here,", segments[0].text)
    assertEquals("Maya", segments[0].characterName)
    assertEquals(false, segments[1].isDialogue)
    assertEquals(CharacterCastEngine.TRANSITION_PAUSE_MS, segments[1].transitionPauseMs)
    assertNotEquals(segments[0].speakerId, segments[1].speakerId)
  }

  @Test
  fun recurringCharactersKeepSameVoiceAcrossSegments() {
    val engine = CharacterCastEngine()
    val first =
      engine.splitAndAssign(
        chunk = chunk("\"We leave at dawn,\" Maya said."),
        numSpeakers = 53,
      ).first { it.isDialogue }

    val john =
      engine.splitAndAssign(
        chunk = chunk("\"I'm ready,\" John replied."),
        numSpeakers = 53,
      ).first { it.isDialogue }

    val laterMaya =
      engine.splitAndAssign(
        chunk = chunk("\"Follow me.\" Maya smiled."),
        numSpeakers = 53,
      ).first { it.isDialogue }

    assertEquals(first.speakerId, laterMaya.speakerId)
    assertNotEquals(first.speakerId, john.speakerId)
  }

  @Test
  fun untaggedConsecutiveDialogueAlternatesBetweenActiveSpeakers() {
    val engine = CharacterCastEngine()
    val s1 =
      engine.splitAndAssign(
        chunk = chunk("\"Are you sure?\"", VoiceRole.DIALOGUE),
        precedingText = "Maya asked",
        numSpeakers = 53,
      ).single()
    val s2 =
      engine.splitAndAssign(
        chunk = chunk("\"Completely sure.\"", VoiceRole.DIALOGUE),
        followingText = "said John.",
        numSpeakers = 53,
      ).single()
    val s3 =
      engine.splitAndAssign(
        chunk = chunk("\"Then let's go.\"", VoiceRole.DIALOGUE),
        numSpeakers = 53,
      ).single()
    val s4 =
      engine.splitAndAssign(
        chunk = chunk("\"Right behind you.\"", VoiceRole.DIALOGUE),
        numSpeakers = 53,
      ).single()

    assertNotEquals(s1.speakerId, s2.speakerId)
    assertEquals(s1.speakerId, s3.speakerId)
    assertEquals(s2.speakerId, s4.speakerId)
  }

  @Test
  fun clampsSpeakerIdsForV019ElevenSpeakers() {
    val engine = CharacterCastEngine()
    val custom = CastVoiceConfig(narratorSid = 45, femaleLeadSid = 39, maleLeadSid = 52)
    val segments =
      engine.splitAndAssign(
        chunk = chunk("\"Hello there,\" Clara asked."),
        numSpeakers = 11,
        castConfig = custom,
      )
    assertTrue(segments.all { it.speakerId in 0..10 })
  }

  @Test
  fun selectsDevanagariVoicesWhenAvailable() {
    val engine = CharacterCastEngine()
    val seg =
      engine.splitAndAssign(
        chunk = chunk("नमस्ते दुनिया", VoiceRole.DIALOGUE, ScriptType.DEVANAGARI),
        followingText = "she said",
        numSpeakers = 53,
      ).single()

    assertEquals(31, seg.speakerId) // hf_alpha
  }

  @Test
  fun castConfigStorageRoundTrip() {
    val original =
      CastVoiceConfig(
        narratorSid = 21,
        femaleLeadSid = 3,
        maleLeadSid = null,
        supportingFemaleSid = 2,
        supportingMaleSid = 26,
      )
    val encoded = original.toStorageString()
    assertEquals(original, CastVoiceConfig.fromStorageString(encoded))
    assertEquals(null, CastVoiceConfig().toStorageString())
  }

  @Test
  fun devanagariGenderHintsWorkEvenWithoutKokoroModel() {
    val engine = CharacterCastEngine()
    val femaleSeg =
      engine.splitAndAssign(
        chunk = chunk("तुम कहाँ जा रहे हो?", VoiceRole.DIALOGUE, ScriptType.DEVANAGARI),
        followingText = "Maya asked",
        numSpeakers = 1,
      ).single()
    val maleSeg =
      engine.splitAndAssign(
        chunk = chunk("मैं घर जा रहा हूँ।", VoiceRole.DIALOGUE, ScriptType.DEVANAGARI),
        followingText = "John replied",
        numSpeakers = 1,
      ).single()

    assertEquals(CastGenderHint.FEMALE, femaleSeg.genderHint)
    assertEquals(CastGenderHint.MALE, maleSeg.genderHint)
    assertEquals(com.example.data.HindiVoiceEngine.SYSTEM_HI_IN, com.example.data.HindiVoiceEngine.fromStorageKey(null))
    assertEquals(com.example.data.HindiVoiceEngine.SYSTEM_HI_IN, com.example.data.HindiVoiceEngine.fromStorageKey("UNKNOWN"))
    assertEquals(com.example.data.HindiVoiceEngine.KOKORO_BETA, com.example.data.HindiVoiceEngine.fromStorageKey("KOKORO_BETA"))
  }
}
