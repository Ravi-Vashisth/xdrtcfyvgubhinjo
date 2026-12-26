package com.example.engine.speech.contract

import java.text.Normalizer

/**
 * Semantic role of a spoken utterance within a document.
 * Strictly model-independent (zero ONNX or engine-specific imports).
 */
enum class UtteranceRole {
  HEADING,
  BODY,
  DIALOGUE,
  TABLE_CUE,
  SCENE_BREAK,
  FOOTNOTE,
}

/**
 * Subtle prosody mood hint used for cadence/pause nudging.
 * Does not imply model-native emotion tags.
 */
enum class MoodHint {
  NEUTRAL,
  CALM,
  WARM,
  SERIOUS,
  TENSE,
  URGENT,
  GENTLE,
}

/**
 * Primary input representation expected by a [SpeechEngine].
 */
enum class InputMode {
  STANDARD_IPA,
  RAW_TEXT,
  HYBRID_TEXT_AND_IPA,
}

/**
 * NFC-normalized, slash-free Standard IPA override for a character span `[start, end)`
 * inside [SpokenUtterance.spokenText]. Never holds engine-specific token IDs.
 */
data class IpaSpan(
  val start: Int,
  val end: Int,
  val standardIpa: String,
) {
  init {
    require(start >= 0) { "IpaSpan.start must be >= 0 (was $start)" }
    require(end >= start) { "IpaSpan.end ($end) must be >= start ($start)" }
  }

  /** Returns a copy with [standardIpa] normalized to NFC UTF-8 and stripped of slashes. */
  fun normalized(): IpaSpan = copy(standardIpa = normalizeStandardIpa(standardIpa))

  companion object {
    /**
     * Normalizes an IPA string to NFC and strips enclosing/stray `/` delimiters.
     */
    fun normalizeStandardIpa(raw: String): String {
      if (raw.isEmpty()) return ""
      val noSlashes = raw.replace("/", "").trim()
      return Normalizer.normalize(noSlashes, Normalizer.Form.NFC)
    }
  }
}

/**
 * Model-independent spoken unit sent to any [SpeechEngine].
 */
data class SpokenUtterance(
  val id: String,
  val displayText: String,
  val spokenText: String,
  val ipaOverrides: List<IpaSpan> = emptyList(),
  val language: String = "en-US",
  val role: UtteranceRole = UtteranceRole.BODY,
  val speakerId: String? = null,
  val speakerGenderHint: String? = null,
  val pauseBeforeMs: Int = 0,
  val pauseAfterMs: Int = 0,
  val relativeRate: Float = 1.0f,
  val moodHint: MoodHint = MoodHint.NEUTRAL,
)

/**
 * Declares what a [SpeechEngine] supports so routers can make capability-driven decisions.
 */
data class SpeechModelCapabilities(
  val engineId: String,
  val supportedLanguages: Set<String>,
  val inputMode: InputMode,
  val supportsStyleBlending: Boolean,
  val supportsEmotionTags: Boolean,
  val supportsWordTimestamps: Boolean,
  val supportsVoiceCloning: Boolean,
  val optimalTokenRange: IntRange,
  val maxTokensPerCall: Int,
  val sampleRateHz: Int,
  val minSpeed: Float,
  val maxSpeed: Float,
)

/**
 * Weighted voice component for zero-disk-cost style vector blending.
 */
data class VoiceBlendComponent(
  val voiceKey: String,
  val weight: Float,
)

/**
 * Engine-agnostic voice profile covering single speakers and weighted blends.
 */
data class VoiceProfile(
  val id: String,
  val displayName: String,
  val language: String = "en-US",
  val gender: String = "Female",
  val components: List<VoiceBlendComponent> = emptyList(),
  val isBeta: Boolean = false,
  val subtitle: String? = null,
) {
  val isBlend: Boolean get() = components.size >= 2
}

/**
 * Mono audio output returned by a [SpeechEngine].
 */
data class AudioBuffer(
  val samples: FloatArray,
  val sampleRateHz: Int,
) {
  val isEmpty: Boolean get() = samples.isEmpty()

  val durationMs: Long
    get() =
      if (samples.isEmpty() || sampleRateHz <= 0) 0L
      else (samples.size.toLong() * 1000L) / sampleRateHz.toLong()

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is AudioBuffer) return false
    return sampleRateHz == other.sampleRateHz && samples.contentEquals(other.samples)
  }

  override fun hashCode(): Int = 31 * samples.contentHashCode() + sampleRateHz

  companion object {
    fun empty(sampleRateHz: Int): AudioBuffer = AudioBuffer(FloatArray(0), sampleRateHz)
  }
}

/**
 * Contract for any offline or platform TTS backend.
 */
interface SpeechEngine {
  val capabilities: SpeechModelCapabilities

  suspend fun synthesize(
    utterance: SpokenUtterance,
    voice: VoiceProfile,
    speed: Float = 1.0f,
  ): AudioBuffer
}
