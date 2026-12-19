package com.example.engine.audio

import android.content.res.AssetManager
import com.example.engine.text.HindiDevanagariG2p
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.Closeable
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

enum class TtsModelType {
  KOKORO,
  KITTEN,
  PIPER_VITS,
}

data class TtsEngineConfig(
  val modelType: TtsModelType,
  val modelPath: String,
  val tokensPath: String,
  val voicesPath: String = "",
  val lexiconPath: String = "",
  val dataDir: String = "",
  val lang: String = "",
  val numThreads: Int = 3,
)

/**
 * Thread-safe wrapper around sherpa-onnx v2.0+ [OfflineTts] (Apache-2.0, zero espeak-ng).
 *
 * Enforces a single loaded ONNX model in memory at any time, thermal-safe thread limits (1..4),
 * mutex-guarded JNI calls, and deterministic C++ pointer cleanup via [release].
 */
class SherpaTtsWrapper : Closeable {

  private val nativeMutex = ReentrantLock()
  private var offlineTts: OfflineTts? = null
  private var cachedSampleRate: Int = DEFAULT_SAMPLE_RATE
  private var activeModelType: TtsModelType = TtsModelType.KOKORO
  private var cachedSupportedCodepoints: Set<Int>? = null

  val sampleRate: Int
    get() = nativeMutex.withLock { offlineTts?.sampleRate() ?: cachedSampleRate }

  val numSpeakers: Int
    get() = nativeMutex.withLock { offlineTts?.numSpeakers() ?: 0 }

  val isInitialized: Boolean
    get() = nativeMutex.withLock { offlineTts != null }

  val supportedTokenCodepoints: Set<Int>?
    get() = nativeMutex.withLock { cachedSupportedCodepoints }

  val supportsHindiKokoro: Boolean
    get() =
      nativeMutex.withLock {
        offlineTts != null &&
          activeModelType == TtsModelType.KOKORO &&
          (offlineTts?.numSpeakers() ?: 0) >= MIN_HINDI_SPEAKERS
      }

  fun initialize(
    config: TtsEngineConfig,
    assetManager: AssetManager? = null,
  ): Boolean {
    if (assetManager == null && !validateModelFiles(config)) {
      return false
    }

    val safeThreads = config.numThreads.coerceIn(1, MAX_SAFE_THREADS)
    val modelConfig = buildModelConfig(config, safeThreads)
    val ttsConfig = OfflineTtsConfig(model = modelConfig)
    val loadedCodepoints =
      if (assetManager == null && config.tokensPath.isNotBlank()) {
        HindiDevanagariG2p.loadSupportedCodepoints(File(config.tokensPath))
          .takeIf { it.isNotEmpty() }
      } else {
        null
      }

    return nativeMutex.withLock {
      releaseInternal()
      try {
        val instance = OfflineTts(assetManager = assetManager, config = ttsConfig)
        offlineTts = instance
        activeModelType = config.modelType
        cachedSampleRate = instance.sampleRate().takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
        cachedSupportedCodepoints = loadedCodepoints
        true
      } catch (_: Throwable) {
        releaseInternal()
        false
      }
    }
  }

  fun synthesize(
    text: String,
    speed: Float = 1.0f,
    speakerId: Int = 0,
  ): ShortArray? {
    if (text.isBlank()) return null

    return nativeMutex.withLock {
      val engine = offlineTts ?: return@withLock null
      // Keep Kokoro OfflineTts locked at 1.0x for int8 stability; ExoPlayer applies 0.75x–2.0x speed.
      val safeSpeed = if (activeModelType == TtsModelType.KOKORO) 1.0f else speed.coerceIn(0.5f, 2.5f)
      val maxSpeakerIdx = (engine.numSpeakers() - 1).coerceAtLeast(0)
      val safeSpeakerId = speakerId.coerceIn(0, maxSpeakerIdx)
      val generated =
        try {
          engine.generate(text = text, sid = safeSpeakerId, speed = safeSpeed)
        } catch (_: Throwable) {
          return@withLock null
        }

      floatSamplesToPcm(generated.samples)
    }
  }

  /**
   * Synthesizes pre-phonemized IPA Unicode codepoints directly via sherpa-onnx v2.0+
   * [GenerationConfig.phonemeCodepoints] (used for pure-Kotlin Hindi Devanagari synthesis).
   */
  fun synthesizePhonemes(
    codepoints: IntArray,
    speakerId: Int = DEFAULT_HINDI_SPEAKER_ID,
    speed: Float = 1.0f,
  ): ShortArray? {
    if (codepoints.isEmpty()) return null

    return nativeMutex.withLock {
      val engine = offlineTts ?: return@withLock null
      val safeSpeed = if (activeModelType == TtsModelType.KOKORO) 1.0f else speed.coerceIn(0.5f, 2.5f)
      val maxSpeakerIdx = (engine.numSpeakers() - 1).coerceAtLeast(0)
      val safeSpeakerId = speakerId.coerceIn(0, maxSpeakerIdx)
      val genConfig =
        GenerationConfig(
          sid = safeSpeakerId,
          speed = safeSpeed,
          phonemeCodepoints = arrayOf(codepoints),
        )
      val generated =
        try {
          engine.generateWithConfig(text = "", config = genConfig)
        } catch (_: Throwable) {
          return@withLock null
        }

      floatSamplesToPcm(generated.samples)
    }
  }

  private fun floatSamplesToPcm(floatSamples: FloatArray): ShortArray? {
    if (floatSamples.isEmpty()) return null

    var badSampleCount = 0
    var nonZeroCount = 0
    val pcm = ShortArray(floatSamples.size)
    for (i in floatSamples.indices) {
      val raw = floatSamples[i]
      if (raw.isNaN() || !raw.isFinite()) {
        badSampleCount++
        pcm[i] = 0
      } else {
        val clamped = raw.coerceIn(-1.0f, 1.0f)
        val sampleShort = (clamped * SHORT_MAX_FLOAT).roundToInt().toShort()
        if (sampleShort != 0.toShort()) nonZeroCount++
        pcm[i] = sampleShort
      }
    }
    // Reject corrupted or completely silent generations so router can fall back gracefully.
    if (nonZeroCount == 0 || badSampleCount > floatSamples.size / 20) {
      return null
    }
    return pcm
  }

  fun release() {
    nativeMutex.withLock { releaseInternal() }
  }

  override fun close() {
    release()
  }

  private fun releaseInternal() {
    val current = offlineTts
    if (current != null) {
      try {
        current.release()
      } finally {
        offlineTts = null
        cachedSampleRate = DEFAULT_SAMPLE_RATE
        cachedSupportedCodepoints = null
      }
    } else {
      cachedSupportedCodepoints = null
    }
  }

  private fun validateModelFiles(config: TtsEngineConfig): Boolean {
    if (config.modelPath.isBlank() || !File(config.modelPath).isFile) return false
    if (config.tokensPath.isBlank() || !File(config.tokensPath).isFile) return false
    if (
      (config.modelType == TtsModelType.KOKORO || config.modelType == TtsModelType.KITTEN) &&
        (config.voicesPath.isBlank() || !File(config.voicesPath).isFile)
    ) {
      return false
    }
    return true
  }

  private fun buildModelConfig(
    config: TtsEngineConfig,
    safeThreads: Int,
  ): OfflineTtsModelConfig {
    return when (config.modelType) {
      TtsModelType.KOKORO ->
        OfflineTtsModelConfig(
          kokoro =
            OfflineTtsKokoroModelConfig(
              model = config.modelPath,
              voices = config.voicesPath,
              tokens = config.tokensPath,
              dataDir = config.dataDir,
              lexicon = config.lexiconPath,
              lang = config.lang,
            ),
          numThreads = safeThreads,
          debug = false,
          provider = "cpu",
        )
      TtsModelType.KITTEN ->
        OfflineTtsModelConfig(
          kitten =
            OfflineTtsKittenModelConfig(
              model = config.modelPath,
              voices = config.voicesPath,
              tokens = config.tokensPath,
              dataDir = config.dataDir,
              lexicon = config.lexiconPath,
            ),
          numThreads = safeThreads,
          debug = false,
          provider = "cpu",
        )
      TtsModelType.PIPER_VITS ->
        OfflineTtsModelConfig(
          vits =
            OfflineTtsVitsModelConfig(
              model = config.modelPath,
              lexicon = config.lexiconPath,
              tokens = config.tokensPath,
              dataDir = config.dataDir,
            ),
          numThreads = safeThreads,
          debug = false,
          provider = "cpu",
        )
    }
  }

  companion object {
    const val DEFAULT_SAMPLE_RATE = 24000
    const val MIN_HINDI_SPEAKERS = 35
    const val DEFAULT_HINDI_SPEAKER_ID = 31
    private const val MAX_SAFE_THREADS = 4
    private const val SHORT_MAX_FLOAT = 32767.0f
  }
}
