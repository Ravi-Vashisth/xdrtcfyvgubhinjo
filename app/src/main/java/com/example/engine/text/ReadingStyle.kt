package com.example.engine.text

import com.example.engine.audio.KokoroVoiceCatalog
import java.util.Locale

/**
 * Document-aware narration profiles mapping detected or user-chosen genres
 * to natural cadence timings and Kokoro-82M speaker IDs across v1.0 (53 speakers)
 * and v0.19 (11 speakers) model builds.
 */
enum class ReadingStyle(
  val label: String,
  val shortDescription: String,
  val baseSpeedMultiplier: Float,
  val pitch: Float,
  val sentencePauseMs: Long,
  val paragraphPauseMs: Long,
  val headingOrScenePauseMs: Long,
) {
  AUTO(
    label = "Auto",
    shortDescription = "Adapts to book",
    baseSpeedMultiplier = 1.0f,
    pitch = 1.0f,
    sentencePauseMs = 220L,
    paragraphPauseMs = 450L,
    headingOrScenePauseMs = 750L,
  ),
  STORYTELLER(
    label = "Storyteller",
    shortDescription = "Warm & expressive",
    baseSpeedMultiplier = 0.96f,
    pitch = 0.98f,
    sentencePauseMs = 260L,
    paragraphPauseMs = 620L,
    headingOrScenePauseMs = 850L,
  ),
  NARRATOR(
    label = "Narrator",
    shortDescription = "Balanced audiobook",
    baseSpeedMultiplier = 1.0f,
    pitch = 1.0f,
    sentencePauseMs = 220L,
    paragraphPauseMs = 450L,
    headingOrScenePauseMs = 750L,
  ),
  REPORTER(
    label = "Reporter",
    shortDescription = "Crisp & brisk",
    baseSpeedMultiplier = 1.06f,
    pitch = 1.01f,
    sentencePauseMs = 180L,
    paragraphPauseMs = 340L,
    headingOrScenePauseMs = 520L,
  ),
  STUDY_TUTOR(
    label = "Study Tutor",
    shortDescription = "Clear & deliberate",
    baseSpeedMultiplier = 0.92f,
    pitch = 1.0f,
    sentencePauseMs = 480L,
    paragraphPauseMs = 680L,
    headingOrScenePauseMs = 850L,
  ),
  BEDTIME_CALM(
    label = "Bedtime Calm",
    shortDescription = "Soft & unhurried",
    baseSpeedMultiplier = 0.86f,
    pitch = 0.96f,
    sentencePauseMs = 550L,
    paragraphPauseMs = 780L,
    headingOrScenePauseMs = 1100L,
  );

  companion object {
    fun fromNameOrAuto(raw: String?): ReadingStyle =
      entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTO
  }
}

/**
 * Curated Kokoro-82M speaker option backed by [KokoroVoiceCatalog] as single source of truth.
 */
data class KokoroVoiceOption(
  val key: String,
  private val fallbackV019Key: String = key,
) {
  val label: String
    get() =
      KokoroVoiceCatalog.voiceByKey(key, KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT)?.shortLabel
        ?: key

  fun speakerIdFor(numSpeakers: Int): Int {
    val maxIdx = (numSpeakers - 1).coerceAtLeast(0)
    val meta =
      KokoroVoiceCatalog.voiceByKey(key, numSpeakers)
        ?: KokoroVoiceCatalog.voiceByKey(fallbackV019Key, numSpeakers)
        ?: KokoroVoiceCatalog.voiceByKey(key, KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT)
    return (meta?.speakerId ?: 0).coerceIn(0, maxIdx)
  }
}

object ReadingStyleEngine {

  private const val DETECTION_SAMPLE_CHARS = 1500

  private val quoteCueRegex = Regex("""["\u201C][^"\u201D\n]{3,}["\u201D]""")
  private val narrativeCueRegex =
    Regex("""(?i)\b(chapter|whispered|murmured|replied|laughed|smiled|sighed|stared|walked|prologue|epilogue|once upon)\b|अध्याय|कहानी|उपन्यास""")
  private val reporterCueRegex =
    Regex("""(?i)\b(report|summary|abstract|executive|findings|quarter|revenue|forecast|analysis|market|percent|budget)\b|समाचार""")
  private val reporterDataRegex = Regex("""(?:%|[₹$€£]\s*\d|\b\d+(?:\.\d+)?\s*(?:Cr|L|lakh|crore|million|billion)\b)""", RegexOption.IGNORE_CASE)
  private val bulletLineRegex = Regex("""(?m)^\s*(?:[-*•])\s+""")
  private val numberedListRegex = Regex("""(?m)^\s*\d+[.)]\s+""")
  private val tutorCueRegex =
    Regex("""(?i)\b(definition|defined as|theorem|lemma|equation|formula|exercise|example|concept|module|lesson|quiz|note that|refers to|in other words|step\s+\d+)\b|सूत्र|उदाहरण|परिभाषा""")
  private val bedtimeCueRegex =
    Regex("""(?i)\b(bedtime|sleep|lullaby|peaceful|calm|drift\s+off)\b|निद्रा|शांति""")

  val VOICE_OPTIONS: List<KokoroVoiceOption> =
    listOf(
      KokoroVoiceOption("af_heart"),
      KokoroVoiceOption("af_bella"),
      KokoroVoiceOption("bf_emma"),
      KokoroVoiceOption("am_michael"),
      KokoroVoiceOption("am_puck", fallbackV019Key = "am_michael"),
      KokoroVoiceOption("am_fenrir", fallbackV019Key = "am_michael"),
      KokoroVoiceOption("bm_george"),
      KokoroVoiceOption("bm_fable", fallbackV019Key = "bm_george"),
      KokoroVoiceOption("af_sarah"),
      KokoroVoiceOption("af_nicole"),
    )

  private val LEGACY_VOICE_KEY_FALLBACK: Map<String, String> =
    mapOf("am_adam" to "am_michael")

  /**
   * Resolves a stored voice key safely against [VOICE_OPTIONS], remapping deprecated keys such as
   * `"am_adam"` to `"am_michael"` and falling back to `"af_heart"` when unknown.
   */
  fun voiceOptionForKey(key: String?): KokoroVoiceOption {
    val normalized = key?.trim()?.lowercase(Locale.ROOT)
    val targetKey = LEGACY_VOICE_KEY_FALLBACK[normalized] ?: normalized
    return VOICE_OPTIONS.firstOrNull { it.key == targetKey } ?: VOICE_OPTIONS.first()
  }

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

    val bedtimeCount = bedtimeCueRegex.findAll(sample).count()

    return when {
      tutorScore >= 5 && tutorScore >= reporterScore && tutorScore >= storyScore ->
        ReadingStyle.STUDY_TUTOR
      reporterScore >= 5 && reporterScore >= storyScore ->
        ReadingStyle.REPORTER
      bedtimeCount >= 2 && bedtimeCount * 2 >= storyScore ->
        ReadingStyle.BEDTIME_CALM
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
            if (isV1) 3 else 0 // af_heart
          }
        ReadingStyle.NARRATOR ->
          if (voiceRole == VoiceRole.HEADING) {
            if (isV1) 16 else 6 // am_michael
          } else {
            if (isV1) 3 else 0 // af_heart
          }
        ReadingStyle.REPORTER ->
          if (voiceRole == VoiceRole.HEADING) {
            if (isV1) 26 else 9 // bm_george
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
          if (isV1) 3 else 0 // af_heart
      }
    return chosenId.coerceIn(0, maxIdx)
  }

  /**
   * Computes style-aware ExoPlayer `(effectiveSpeed, stylePitch)` keeping user speed separate
   * from [ReadingStyle] cadence and per-chunk prosody speed factors.
   */
  fun computePlaybackParameters(
    userPlaybackSpeed: Float,
    effectiveStyle: ReadingStyle,
    chunkSpeedFactor: Float = 1.0f,
  ): Pair<Float, Float> {
    val resolved = if (effectiveStyle == ReadingStyle.AUTO) ReadingStyle.NARRATOR else effectiveStyle
    val effectiveSpeed =
      (userPlaybackSpeed * resolved.baseSpeedMultiplier * chunkSpeedFactor).coerceIn(0.65f, 2.2f)
    return effectiveSpeed to resolved.pitch
  }

  @Volatile private var activeProsodyBook: com.example.engine.speech.ProsodyBook? = null
  @Volatile private var activeDialogueVerbsBook: com.example.engine.speech.DialogueVerbsBook? = null

  /** Installs a parsed [com.example.engine.speech.ProsodyBook] (e.g., loaded on `Dispatchers.IO`). */
  fun installProsodyBook(book: com.example.engine.speech.ProsodyBook?) {
    activeProsodyBook = book
  }

  /** Installs a parsed [com.example.engine.speech.DialogueVerbsBook] for gentle pause/rate nudges. */
  fun installDialogueVerbsBook(book: com.example.engine.speech.DialogueVerbsBook?) {
    activeDialogueVerbsBook = book
  }

  /** Detects attribution [com.example.engine.speech.contract.MoodHint] without altering text or quotes. */
  fun detectMoodHint(text: String): com.example.engine.speech.contract.MoodHint =
    activeDialogueVerbsBook?.detectMoodHint(text) ?: com.example.engine.speech.contract.MoodHint.NEUTRAL

  /** Subtle relative speech-rate multiplier for detected dialogue attribution moods (`0.96f..1.05f`). */
  fun moodRelativeRate(mood: com.example.engine.speech.contract.MoodHint): Float =
    when (mood) {
      com.example.engine.speech.contract.MoodHint.GENTLE -> 0.96f
      com.example.engine.speech.contract.MoodHint.CALM -> 0.97f
      com.example.engine.speech.contract.MoodHint.SERIOUS -> 0.98f
      com.example.engine.speech.contract.MoodHint.NEUTRAL,
      com.example.engine.speech.contract.MoodHint.WARM, -> 1.00f
      com.example.engine.speech.contract.MoodHint.TENSE -> 1.03f
      com.example.engine.speech.contract.MoodHint.URGENT -> 1.05f
    }

  /** Returns the active [com.example.engine.speech.ProsodyStyleConfig] for [style]. */
  fun activeProsodyStyle(style: ReadingStyle): com.example.engine.speech.ProsodyStyleConfig {
    val book = activeProsodyBook ?: com.example.engine.speech.ProsodyBook.DEFAULT
    return book.styleFor(style.name)
  }

  /**
   * Computes Pause Book post-pause (ms) including subtle [mood] nudge offsets while preserving
   * intentional sub-chunk clause pauses (`1..160 ms`) and long scene breaks (`>= 900 ms`).
   */
  fun resolveBookPostPauseMs(
    style: ReadingStyle,
    chunk: SpeechChunk,
    mood: com.example.engine.speech.contract.MoodHint = com.example.engine.speech.contract.MoodHint.NEUTRAL,
    book: com.example.engine.speech.ProsodyBook = activeProsodyBook ?: com.example.engine.speech.ProsodyBook.DEFAULT,
  ): Long {
    if (!chunk.isHeading && !chunk.isSceneOrChapterBreak && chunk.postPauseMs in 1L..160L) {
      return chunk.postPauseMs
    }
    val resolvedStyle = if (style == ReadingStyle.AUTO) ReadingStyle.NARRATOR else style
    val cfg = book.styleFor(resolvedStyle.name)
    val base =
      when {
        chunk.isSceneOrChapterBreak -> cfg.sceneBreakMs
        chunk.isHeading -> cfg.headingMs
        chunk.isParagraphEnd -> cfg.paragraphMs
        chunk.text.trimEnd().endsWith("...") || chunk.text.trimEnd().endsWith("…") -> cfg.ellipsisMs
        chunk.voiceRole == VoiceRole.DIALOGUE -> cfg.sentenceMs + cfg.dialogueTagMs - 110L
        else -> cfg.sentenceMs
      }
    val nudged = (base + book.moodOffsetMs(mood)).coerceAtLeast(80L)
    return if (chunk.postPauseMs >= 900L) maxOf(nudged, chunk.postPauseMs) else nudged
  }

  /**
   * Computes style-aware trailing silence pause (ms) based on chunk structural metadata.
   * When a [com.example.engine.speech.ProsodyBook] has been installed via [installProsodyBook],
   * resolves pause targets from the book; otherwise preserves built-in Kotlin defaults.
   */
  fun resolvePostPauseMs(style: ReadingStyle, chunk: SpeechChunk): Long {
    val installedBook = activeProsodyBook
    if (installedBook != null) {
      val mood = detectMoodHint(chunk.text)
      return resolveBookPostPauseMs(style = style, chunk = chunk, mood = mood, book = installedBook)
    }
    // Preserve intentional sub-chunk clause pauses (e.g., 120 ms comma/colon splits) and long scene breaks (e.g., 1100 ms).
    if (!chunk.isHeading && !chunk.isSceneOrChapterBreak && chunk.postPauseMs in 1L..160L) {
      return chunk.postPauseMs
    }
    val effective = if (style == ReadingStyle.AUTO) ReadingStyle.NARRATOR else style
    val stylePause =
      when (effective) {
        ReadingStyle.STORYTELLER ->
          when {
            chunk.isSceneOrChapterBreak || chunk.isHeading -> 850L
            chunk.isParagraphEnd -> 620L
            chunk.voiceRole == VoiceRole.DIALOGUE -> 550L
            else -> 260L
          }
        ReadingStyle.STUDY_TUTOR ->
          when {
            chunk.isSceneOrChapterBreak || chunk.isHeading -> 850L
            chunk.isParagraphEnd -> 680L
            else -> 480L
          }
        ReadingStyle.BEDTIME_CALM ->
          when {
            chunk.isSceneOrChapterBreak || chunk.isHeading -> 1100L
            chunk.isParagraphEnd -> 780L
            else -> 550L
          }
        ReadingStyle.REPORTER ->
          when {
            chunk.isSceneOrChapterBreak || chunk.isHeading -> 520L
            chunk.isParagraphEnd -> 340L
            else -> 180L
          }
        ReadingStyle.NARRATOR, ReadingStyle.AUTO ->
          when {
            chunk.isSceneOrChapterBreak || chunk.isHeading -> effective.headingOrScenePauseMs
            chunk.isParagraphEnd -> effective.paragraphPauseMs
            chunk.voiceRole == VoiceRole.DIALOGUE -> effective.sentencePauseMs + 60L
            else -> effective.sentencePauseMs
          }
      }
    return if (chunk.postPauseMs >= 900L) maxOf(stylePause, chunk.postPauseMs) else stylePause
  }
}
