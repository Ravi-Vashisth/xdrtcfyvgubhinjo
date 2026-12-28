package com.example.engine.speech.kokoro

import com.example.engine.audio.AudioDspProcessor
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.speech.contract.AudioBuffer
import com.example.engine.speech.contract.InputMode
import com.example.engine.speech.contract.SpeechEngine
import com.example.engine.speech.contract.SpeechModelCapabilities
import com.example.engine.speech.contract.SpokenUtterance
import com.example.engine.speech.contract.VoiceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [SpeechEngine] adapter wrapping [KokoroOrtEngine] without modifying existing `VoiceEngineRouter`
 * synthesis paths. Routes blended [VoiceProfile] components through [VoiceStyleBlender] and
 * preserves `-4.0 dBFS` (`MAX_PEAK = 0.63f`) linear peak-safe headroom on every returned buffer.
 */
class KokoroSpeechEngineAdapter(
  private val engine: KokoroOrtEngine,
) : SpeechEngine {

  override val capabilities: SpeechModelCapabilities = DEFAULT_CAPABILITIES

  override suspend fun synthesize(
    utterance: SpokenUtterance,
    voice: VoiceProfile,
    speed: Float,
  ): AudioBuffer =
    withContext(Dispatchers.IO) {
      if (utterance.spokenText.isBlank() || !engine.isInitialized) {
        return@withContext AudioBuffer.empty(engine.sampleRateHz)
      }
      val safeSpeed =
        (speed * utterance.relativeRate)
          .takeIf { it.isFinite() }
          ?.coerceIn(capabilities.minSpeed, capabilities.maxSpeed)
          ?: 1.0f
      val numSpeakers = engine.numSpeakers.coerceAtLeast(1)

      val rawFloats =
        if (voice.isBlend) {
          val resolved =
            voice.components.mapNotNull { component ->
              val meta = KokoroVoiceCatalog.voiceByKey(component.voiceKey, numSpeakers)
              meta?.let { it.speakerId to component.weight }
            }
          if (resolved.isEmpty()) {
            engine.synthesize(
              text = utterance.spokenText,
              speakerId = KokoroVoiceCatalog.safeSelectableSpeakerId(0, numSpeakers),
              languageHint = utterance.language,
            )
          } else {
            engine.synthesizeWithBlend(
              text = utterance.spokenText,
              languageHint = utterance.language,
              components = resolved,
              speed = safeSpeed,
            )
          }
        } else {
          val sid =
            KokoroVoiceCatalog.voiceByKey(voice.id, numSpeakers)?.speakerId
              ?: voice.id.toIntOrNull()?.let { KokoroVoiceCatalog.safeSelectableSpeakerId(it, numSpeakers) }
              ?: KokoroVoiceCatalog.safeSelectableSpeakerId(
                KokoroVoiceCatalog.DEFAULT_ENGLISH_SPEAKER_ID,
                numSpeakers,
              )
          engine.synthesizeWithBlend(
            text = utterance.spokenText,
            languageHint = utterance.language,
            components = listOf(sid to 1.0f),
            speed = safeSpeed,
          )
        }

      if (rawFloats == null || rawFloats.isEmpty()) {
        return@withContext AudioBuffer.empty(engine.sampleRateHz)
      }
      val safeFloats = limitFloatBufferPeakSafe(rawFloats, AudioDspProcessor.MAX_PEAK)
      AudioBuffer(samples = safeFloats, sampleRateHz = engine.sampleRateHz)
    }

  companion object {
    const val ENGINE_ID = "kokoro-82m-int8"
    val OPTIMAL_TOKEN_RANGE = 100..200

    val DEFAULT_CAPABILITIES =
      SpeechModelCapabilities(
        engineId = ENGINE_ID,
        supportedLanguages = setOf("en-US", "en-GB", "hi-IN", "hi-en"),
        inputMode = InputMode.STANDARD_IPA,
        supportsStyleBlending = true,
        supportsEmotionTags = false,
        supportsWordTimestamps = false,
        supportsVoiceCloning = false,
        optimalTokenRange = OPTIMAL_TOKEN_RANGE,
        maxTokensPerCall = 508,
        sampleRateHz = KokoroOrtEngine.DEFAULT_SAMPLE_RATE,
        minSpeed = KokoroOrtEngine.MIN_KOKORO_SPEED,
        maxSpeed = KokoroOrtEngine.MAX_KOKORO_SPEED,
      )

    /**
     * Applies DC removal, `NaN`/`Inf` zeroing, and pure linear `-4.0 dBFS` peak limiting so
     * [AudioBuffer] outputs never clip or distort downstream.
     */
    internal fun limitFloatBufferPeakSafe(
      raw: FloatArray,
      maxPeak: Float = AudioDspProcessor.MAX_PEAK,
    ): FloatArray {
      if (raw.isEmpty()) return raw
      var sum = 0.0
      var finiteCount = 0
      for (s in raw) {
        if (s.isFinite()) {
          sum += s.toDouble()
          finiteCount++
        }
      }
      if (finiteCount == 0) return FloatArray(raw.size)
      val mean = (sum / finiteCount).toFloat()
      val removeDc = kotlin.math.abs(mean) >= AudioDspProcessor.DC_OFFSET_THRESHOLD
      var peak = 0f
      for (s in raw) {
        if (!s.isFinite()) continue
        val centered = if (removeDc) s - mean else s
        val a = kotlin.math.abs(centered)
        if (a > peak) peak = a
      }
      val gain = if (peak > maxPeak && peak > 0f) maxPeak / peak else 1.0f
      val out = FloatArray(raw.size)
      for (i in raw.indices) {
        val s = raw[i]
        out[i] =
          if (!s.isFinite()) {
            0f
          } else {
            val centered = if (removeDc) s - mean else s
            (centered * gain).coerceIn(-maxPeak, maxPeak)
          }
      }
      return out
    }
  }
}
