package com.example.engine.speech.system

import com.example.engine.speech.contract.AudioBuffer
import com.example.engine.speech.contract.InputMode
import com.example.engine.speech.contract.SpeechEngine
import com.example.engine.speech.contract.SpeechModelCapabilities
import com.example.engine.speech.contract.SpokenUtterance
import com.example.engine.speech.contract.VoiceProfile

/**
 * Capability adapter card for Android's built-in `TextToSpeech` engine (used for `hi-IN`
 * system Hindi and fallback narration via `VoiceEngineRouter`).
 */
class SystemTtsEngineAdapter(
  private val synthesizer: suspend (SpokenUtterance, VoiceProfile, Float) -> AudioBuffer = { _, _, _ ->
    AudioBuffer.empty(SAMPLE_RATE_HZ)
  },
) : SpeechEngine {

  override val capabilities: SpeechModelCapabilities = DEFAULT_CAPABILITIES

  override suspend fun synthesize(
    utterance: SpokenUtterance,
    voice: VoiceProfile,
    speed: Float,
  ): AudioBuffer = synthesizer(utterance, voice, speed.coerceIn(capabilities.minSpeed, capabilities.maxSpeed))

  companion object {
    const val ENGINE_ID = "android-system-tts"
    const val SAMPLE_RATE_HZ = 22050

    val DEFAULT_CAPABILITIES =
      SpeechModelCapabilities(
        engineId = ENGINE_ID,
        supportedLanguages = setOf("hi-IN", "en-US", "en-IN", "en-GB"),
        inputMode = InputMode.RAW_TEXT,
        supportsStyleBlending = false,
        supportsEmotionTags = false,
        supportsWordTimestamps = false,
        supportsVoiceCloning = false,
        optimalTokenRange = 1..200,
        maxTokensPerCall = 4000,
        sampleRateHz = SAMPLE_RATE_HZ,
        minSpeed = 0.65f,
        maxSpeed = 2.2f,
      )
  }
}
