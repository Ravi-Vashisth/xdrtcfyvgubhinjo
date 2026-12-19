package com.example.engine.text

/**
 * Document-aware narration profiles mapping detected or user-chosen genres
 * to natural cadence timings and Kokoro-82M speaker IDs across v1.0 (53 speakers)
 * and v0.19 (11 speakers) model builds.
 */
enum class ReadingStyle(
  val label: String,
  val shortDescription: String,
  val baseSpeedMultiplier: Float,
  val sentencePauseMs: Long,
  val paragraphPauseMs: Long,
  val headingOrScenePauseMs: Long,
) {
  AUTO(
    label = "Auto",
    shortDescription = "Adapts to book",
    baseSpeedMultiplier = 1.0f,
    sentencePauseMs = 200L,
    paragraphPauseMs = 450L,
    headingOrScenePauseMs = 850L,
  ),
  STORYTELLER(
    label = "Storyteller",
    shortDescription = "Warm & expressive",
    baseSpeedMultiplier = 0.96f,
    sentencePauseMs = 240L,
    paragraphPauseMs = 580L,
    headingOrScenePauseMs = 1100L,
  ),
  NARRATOR(
    label = "Narrator",
    shortDescription = "Balanced audiobook",
    baseSpeedMultiplier = 1.0f,
    sentencePauseMs = 200L,
    paragraphPauseMs = 450L,
    headingOrScenePauseMs = 850L,
  ),
  REPORTER(
    label = "Reporter",
    shortDescription = "Crisp & brisk",
    baseSpeedMultiplier = 1.06f,
    sentencePauseMs = 160L,
    paragraphPauseMs = 340L,
    headingOrScenePauseMs = 650L,
  ),
  STUDY_TUTOR(
    label = "Study Tutor",
    shortDescription = "Clear & deliberate",
    baseSpeedMultiplier = 0.92f,
    sentencePauseMs = 280L,
    paragraphPauseMs = 560L,
    headingOrScenePauseMs = 950L,
  ),
  BEDTIME_CALM(
    label = "Bedtime Calm",
    shortDescription = "Soft & unhurried",
    baseSpeedMultiplier = 0.86f,
    sentencePauseMs = 340L,
    paragraphPauseMs = 720L,
    headingOrScenePauseMs = 1300L,
  );

  companion object {
    fun fromNameOrAuto(raw: String?): ReadingStyle =
      entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTO
  }
}

/**
 * Curated Kokoro-82M speaker options supporting both 53-speaker v1.0 and 11-speaker v0.19 layouts.
 */
data class KokoroVoiceOption(
  val key: String,
  val label: String,
  val accent: String,
  val gender: String,
  val speakerIdV1: Int,
  val speakerIdV019: Int,
) {
  fun speakerIdFor(numSpeakers: Int): Int {
    val maxIdx = (numSpeakers - 1).coerceAtLeast(0)
    val raw = if (numSpeakers >= 50) speakerIdV1 else speakerIdV019
    return raw.coerceIn(0, maxIdx)
  }
}

object ReadingStyleEngine {

  private const val DETECTION_SAMPLE_CHARS = 1500

  private val quoteCueRegex = Regex("""["\u201C][^"\u201D\n]{3,}["\u201D]""")
  private val narrativeCueRegex =
    Regex("""(?i)\b(chapter|whispered|murmured|replied|laughed|smiled|sighed|stared|walked|prologue|epilogue|once upon)\b""")
  private val reporterCueRegex =
    Regex("""(?i)\b(report|summary|abstract|executive|findings|quarter|revenue|forecast|analysis|market|percent|budget)\b""")
  private val reporterDataRegex = Regex("""(?:%|[₹$€£]\s*\d|\b\d+(?:\.\d+)?\s*(?:Cr|L|lakh|crore|million|billion)\b)""", RegexOption.IGNORE_CASE)
  private val bulletLineRegex = Regex("""(?m)^\s*(?:[-*•])\s+""")
  private val numberedListRegex = Regex("""(?m)^\s*\d+[.)]\s+""")
  private val tutorCueRegex =
    Regex("""(?i)\b(definition|defined as|theorem|lemma|equation|formula|exercise|example|concept|module|lesson|quiz|note that|refers to|in other words|step\s+\d+)\b""")

  val VOICE_OPTIONS: List<KokoroVoiceOption> =
    listOf(
      KokoroVoiceOption("af_heart", "Heart (US F)", "US", "Female", speakerIdV1 = 3, speakerIdV019 = 0),
      KokoroVoiceOption("af_bella", "Bella (US F)", "US", "Female", speakerIdV1 = 2, speakerIdV019 = 1),
      KokoroVoiceOption("af_sarah", "Sarah (US F)", "US", "Female", speakerIdV1 = 9, speakerIdV019 = 3),
      KokoroVoiceOption("am_michael", "Michael (US M)", "US", "Male", speakerIdV1 = 16, speakerIdV019 = 6),
      KokoroVoiceOption("am_adam", "Adam (US M)", "US", "Male", speakerIdV1 = 11, speakerIdV019 = 5),
      KokoroVoiceOption("bf_emma", "Emma (UK F)", "UK", "Female", speakerIdV1 = 21, speakerIdV019 = 7),
      KokoroVoiceOption("bm_george", "George (UK M)", "UK", "Male", speakerIdV1 = 26, speakerIdV019 = 9),
    )

  /**
   * Fast 0ms heuristic classifying the opening ~1,500 chars into the best narration style.
   */
  fun detectReadingStyle(openingText: String): ReadingStyle {
    if (openingText.isBlank()) return ReadingStyle.NARRATOR
    val sample = openingText.take(DETECTION_SAMPLE_CHARS)

    val dialogueCount = quoteCueRegex.findAll(sample).count()
    val narrativeCueCount = narrativeCueRegex.findAll(sample).count()
    val storyScore = dialogueCount * 2 + narrativeCueCount * 2

    val reporterCueCount = reporterCueRegex.findAll(sample).count()
    val dataMetricCount = reporterDataRegex.findAll(sample).count()
    val bulletCount = bulletLineRegex.findAll(sample).count()
    val reporterScore = reporterCueCount * 2 + dataMetricCount * 2 + bulletCount

    val numberedCount = numberedListRegex.findAll(sample).count()
    val tutorCueCount = tutorCueRegex.findAll(sample).count()
    val tutorScore = tutorCueCount * 3 + numberedCount * 2

    return when {
      tutorScore >= 5 && tutorScore >= reporterScore && tutorScore >= storyScore ->
        ReadingStyle.STUDY_TUTOR
      reporterScore >= 5 && reporterScore >= storyScore ->
        ReadingStyle.REPORTER
      storyScore >= 4 ->
        ReadingStyle.STORYTELLER
      else -> ReadingStyle.NARRATOR
    }
  }

  /**
   * Resolves the effective [ReadingStyle] when user selects [ReadingStyle.AUTO].
   */
  fun resolveEffectiveStyle(selected: ReadingStyle, documentOpeningText: String): ReadingStyle =
    if (selected == ReadingStyle.AUTO) detectReadingStyle(documentOpeningText) else selected

  /**
   * Resolves the Kokoro speaker ID for the active model speaker count (53 for v1.0, 11 for v0.19).
   * If [manualSpeakerId] is set, clamps it safely to [0, numSpeakers - 1].
   */
  fun resolveSpeakerId(
    style: ReadingStyle,
    manualSpeakerId: Int?,
    numSpeakers: Int,
    voiceRole: VoiceRole = VoiceRole.NARRATION,
  ): Int {
    val safeCount = numSpeakers.coerceAtLeast(1)
    val maxIdx = safeCount - 1
    if (manualSpeakerId != null && manualSpeakerId >= 0) {
      return manualSpeakerId.coerceIn(0, maxIdx)
    }

    val isV1 = safeCount >= 50
    val chosenId =
      when (style) {
        ReadingStyle.STORYTELLER, ReadingStyle.AUTO ->
          if (voiceRole == VoiceRole.DIALOGUE) {
            if (isV1) 26 else 9 // bm_george
          } else {
            if (isV1) 3 else 1 // af_heart (v1.0) / af_bella (v0.19)
          }
        ReadingStyle.NARRATOR ->
          if (voiceRole == VoiceRole.HEADING) {
            if (isV1) 21 else 7 // bf_emma
          } else {
            if (isV1) 16 else 6 // am_michael
          }
        ReadingStyle.REPORTER ->
          if (voiceRole == VoiceRole.HEADING) {
            if (isV1) 11 else 5 // am_adam
          } else {
            if (isV1) 9 else 3 // af_sarah
          }
        ReadingStyle.STUDY_TUTOR ->
          if (voiceRole == VoiceRole.HEADING) {
            if (isV1) 16 else 6 // am_michael
          } else {
            if (isV1) 21 else 7 // bf_emma
          }
        ReadingStyle.BEDTIME_CALM ->
          if (isV1) 3 else 1 // af_heart / af_bella
      }
    return chosenId.coerceIn(0, maxIdx)
  }

  /**
   * Computes style-aware trailing silence pause (ms) based on chunk structural metadata.
   */
  fun resolvePostPauseMs(style: ReadingStyle, chunk: SpeechChunk): Long {
    val effective = if (style == ReadingStyle.AUTO) ReadingStyle.NARRATOR else style
    return when {
      chunk.isSceneOrChapterBreak || chunk.isHeading -> effective.headingOrScenePauseMs
      chunk.isParagraphEnd -> effective.paragraphPauseMs
      chunk.voiceRole == VoiceRole.DIALOGUE -> (effective.sentencePauseMs + 40L)
      else -> effective.sentencePauseMs
    }
  }
}
