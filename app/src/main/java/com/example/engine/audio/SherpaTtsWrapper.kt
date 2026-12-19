package com.example.engine.audio

import android.content.res.AssetManager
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

  val sampleRate: Int
    get() = nativeMutex.withLock { offlineTts?.sampleRate() ?: cachedSampleRate }

  val numSpeakers: Int
    get() = nativeMutex.withLock { offlineTts?.numSpeakers() ?: 0 }

  val isInitialized: Boolean
    get() = nativeMutex.withLock { offlineTts != null }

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

    return nativeMutex.withLock {
      releaseInternal()
      try {
        val instance = OfflineTts(assetManager = assetManager, config = ttsConfig)
        offlineTts = instance
        activeModelType = config.modelType
        cachedSampleRate = instance.sampleRate().takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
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

      val floatSamples = generated.samples
      if (floatSamples.isEmpty()) return@withLock null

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
        return@withLock null
      }
      pcm
    }
  }

  fun release() {
    nativeMutex.withLock { releaseInternal() }
  }

  override fun close() {
    release()
  }

  private fun releaseInternal() {
    val current = offlineTts ?: return
    try {
      current.release()
    } finally {
      offlineTts = null
      cachedSampleRate = DEFAULT_SAMPLE_RATE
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
    private const val MAX_SAFE_THREADS = 4
    private const val SHORT_MAX_FLOAT = 32767.0f
  }
}
