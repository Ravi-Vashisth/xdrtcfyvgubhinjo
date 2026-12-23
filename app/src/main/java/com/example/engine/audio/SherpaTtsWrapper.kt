package com.example.engine.audio

import android.content.res.AssetManager
import android.util.Log
import com.example.engine.text.EnglishOovG2p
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
import java.util.Locale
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
  private var activeNumThreads: Int = 0
  private var cachedSupportedCodepoints: Set<Int>? = null
  private var cachedEnglishLexicon: Map<String, String> = emptyMap()

  val sampleRate: Int
    get() = nativeMutex.withLock { offlineTts?.sampleRate() ?: cachedSampleRate }

  val numSpeakers: Int
    get() = nativeMutex.withLock { offlineTts?.numSpeakers() ?: 0 }

  val isInitialized: Boolean
    get() = nativeMutex.withLock { offlineTts != null }

  val supportedTokenCodepoints: Set<Int>?
    get() = nativeMutex.withLock { cachedSupportedCodepoints }

  val englishLexiconSize: Int
    get() = nativeMutex.withLock { cachedEnglishLexicon.size }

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
    val loadedLexicon =
      if (assetManager == null && config.modelType == TtsModelType.KOKORO && config.lexiconPath.isNotBlank()) {
        EnglishOovG2p.loadLexicon(File(config.lexiconPath), loadedCodepoints)
      } else {
        emptyMap()
      }

    return nativeMutex.withLock {
      releaseInternal()
      try {
        val instance = OfflineTts(assetManager = assetManager, config = ttsConfig)
        offlineTts = instance
        activeModelType = config.modelType
        activeNumThreads = safeThreads
        cachedSampleRate = instance.sampleRate().takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
        cachedSupportedCodepoints = loadedCodepoints
        cachedEnglishLexicon = loadedLexicon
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

      val resolution =
        if (activeModelType == TtsModelType.KOKORO && cachedEnglishLexicon.isNotEmpty()) {
          EnglishOovG2p.resolve(text, cachedEnglishLexicon, cachedSupportedCodepoints)
        } else {
          EnglishOovG2p.Resolution.NativeText(text)
        }

      val startNs = System.nanoTime()
      var synthMode = "native"
      val generatedSamples =
        when (resolution) {
          is EnglishOovG2p.Resolution.NativeText ->
            try {
              engine.generate(text = resolution.text, sid = safeSpeakerId, speed = safeSpeed).samples
            } catch (_: Throwable) {
              return@withLock null
            }
          is EnglishOovG2p.Resolution.PhonemeFallback -> {
            val combined = synthesizePhonemeChunksLocked(engine, resolution.chunks, safeSpeakerId, safeSpeed)
            if (combined != null && combined.isNotEmpty()) {
              synthMode = "fallback"
              combined
            } else {
              try {
                engine.generate(text = text, sid = safeSpeakerId, speed = safeSpeed).samples
              } catch (_: Throwable) {
                return@withLock null
              }
            }
          }
        }

      val pcm = floatSamplesToPcm(generatedSamples)
      logKokoroRtf(
        mode = synthMode,
        chars = text.length,
        startNs = startNs,
        sampleRate = cachedSampleRate,
        pcmSamples = pcm?.size ?: 0,
      )
      pcm
    }
  }

  private fun synthesizePhonemeChunksLocked(
    engine: OfflineTts,
    chunks: List<IntArray>,
    speakerId: Int,
    speed: Float,
  ): FloatArray? {
    if (chunks.isEmpty()) return null
    if (chunks.size == 1) {
      val genConfig =
        GenerationConfig(
          sid = speakerId,
          speed = speed,
          phonemeCodepoints = arrayOf(chunks[0]),
        )
      return try {
        engine.generateWithConfig(text = "", config = genConfig).samples
      } catch (_: Throwable) {
        null
      }
    }

    val parts = ArrayList<FloatArray>(chunks.size)
    var totalLen = 0
    for (chunk in chunks) {
      val genConfig =
        GenerationConfig(
          sid = speakerId,
          speed = speed,
          phonemeCodepoints = arrayOf(chunk),
        )
      val samples =
        try {
          engine.generateWithConfig(text = "", config = genConfig).samples
        } catch (_: Throwable) {
          continue
        }
      if (samples.isNotEmpty()) {
        parts.add(samples)
        totalLen += samples.size
      }
    }
    if (parts.isEmpty() || totalLen == 0) return null
    val engineSampleRate = runCatching { engine.sampleRate() }.getOrDefault(0).takeIf { it > 0 } ?: cachedSampleRate
    return stitchPhonemeAudioChunks(parts, engineSampleRate)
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
      val startNs = System.nanoTime()
      val generated =
        try {
          engine.generateWithConfig(text = "", config = genConfig)
        } catch (_: Throwable) {
          return@withLock null
        }

      val pcm = floatSamplesToPcm(generated.samples)
      logKokoroRtf(
        mode = "fallback",
        chars = codepoints.size,
        startNs = startNs,
        sampleRate = cachedSampleRate,
        pcmSamples = pcm?.size ?: 0,
      )
      pcm
    }
  }

  private fun logKokoroRtf(
    mode: String,
    chars: Int,
    startNs: Long,
    sampleRate: Int,
    pcmSamples: Int,
  ) {
    if (activeModelType != TtsModelType.KOKORO) return
    val synthMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
    val safeRate = sampleRate.takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
    val audioMs = if (pcmSamples > 0 && safeRate > 0) (pcmSamples * 1000L) / safeRate else 0L
    val rtf =
      if (audioMs > 0L) {
        String.format(Locale.US, "%.2f", synthMs.toDouble() / audioMs.toDouble())
      } else {
        "0.00"
      }
    runCatching {
      Log.i(
        RTF_LOG_TAG,
        "mode=$mode threads=$activeNumThreads chars=$chars synthMs=$synthMs audioMs=$audioMs rtf=$rtf",
      )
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
        activeNumThreads = 0
        cachedSampleRate = DEFAULT_SAMPLE_RATE
        cachedSupportedCodepoints = null
        cachedEnglishLexicon = emptyMap()
      }
    } else {
      activeNumThreads = 0
      cachedSupportedCodepoints = null
      cachedEnglishLexicon = emptyMap()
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
    private const val RTF_LOG_TAG = "FolioRTF"
    internal const val SUB_CHUNK_FADE_MS = 5
    internal const val SUB_CHUNK_GAP_MS = 25L

    /**
     * Stitches multiple phoneme sub-chunks with a 5ms linear fade-in/out at each sub-chunk boundary
     * and a 25ms silence gap between consecutive sub-chunks to prevent clicks/pops.
     */
    internal fun stitchPhonemeAudioChunks(
      parts: List<FloatArray>,
      sampleRate: Int = DEFAULT_SAMPLE_RATE,
    ): FloatArray? {
      val nonEmpty = parts.filter { it.isNotEmpty() }
      if (nonEmpty.isEmpty()) return null
      if (nonEmpty.size == 1) return nonEmpty[0].copyOf()

      val safeRate = sampleRate.coerceAtLeast(8000)
      val gapSamples = ((safeRate.toLong() * SUB_CHUNK_GAP_MS) / 1000L).toInt().coerceAtLeast(0)
      val fadeSamplesRequested = ((safeRate.toLong() * SUB_CHUNK_FADE_MS) / 1000L).toInt().coerceAtLeast(0)
      val totalSamples = nonEmpty.sumOf { it.size } + (nonEmpty.size - 1) * gapSamples
      val merged = FloatArray(totalSamples)
      var cursor = 0

      for ((idx, part) in nonEmpty.withIndex()) {
        part.copyInto(merged, destinationOffset = cursor)
        val fadeSamples = minOf(fadeSamplesRequested, part.size / 2)
        if (fadeSamples > 0) {
          val denom = fadeSamples.toFloat()
          val lastIdx = part.size - 1
          for (i in 0 until fadeSamples) {
            val gain = i / denom
            merged[cursor + i] *= gain
            merged[cursor + lastIdx - i] *= gain
          }
        }
        cursor += part.size
        if (idx < nonEmpty.lastIndex) {
          cursor += gapSamples
        }
      }
      return merged
    }
  }
}

enum class KokoroVoiceGroup(val label: String, val badge: String? = null) {
  US_FEMALE("US Female"),
  US_MALE("US Male"),
  UK_FEMALE("UK Female"),
  UK_MALE("UK Male"),
  HINDI("Hindi", badge = "Beta quality"),
  OTHER("Other Languages"),
}

data class KokoroVoiceMeta(
  val speakerId: Int,
  val key: String,
  val name: String,
  val accent: String,
  val gender: String,
  val group: KokoroVoiceGroup,
  val isBeta: Boolean = false,
) {
  val shortLabel: String get() = "$name ($accent ${if (gender.startsWith("F")) "F" else "M"})"
}

/**
 * Metadata catalog for Kokoro-82M `voices.bin` speaker tables:
 * - v1.0 multilingual (`0..52`, 53 voices)
 * - v0.19 English (`0..10`, 11 voices)
 */
object KokoroVoiceCatalog {

  val V1_VOICES: List<KokoroVoiceMeta> =
    listOf(
      // US Female (0..10)
      KokoroVoiceMeta(0, "af_alloy", "Alloy", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(1, "af_aoede", "Aoede", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(2, "af_bella", "Bella", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(3, "af_heart", "Heart", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(4, "af_jessica", "Jessica", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(5, "af_kore", "Kore", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(6, "af_nicole", "Nicole", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(7, "af_nova", "Nova", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(8, "af_river", "River", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(9, "af_sarah", "Sarah", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(10, "af_sky", "Sky", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      // US Male (11..19)
      KokoroVoiceMeta(11, "am_adam", "Adam", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(12, "am_echo", "Echo", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(13, "am_eric", "Eric", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(14, "am_fenrir", "Fenrir", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(15, "am_liam", "Liam", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(16, "am_michael", "Michael", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(17, "am_onyx", "Onyx", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(18, "am_puck", "Puck", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(19, "am_santa", "Santa", "US", "Male", KokoroVoiceGroup.US_MALE),
      // UK Female (20..23)
      KokoroVoiceMeta(20, "bf_alice", "Alice", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(21, "bf_emma", "Emma", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(22, "bf_isabella", "Isabella", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(23, "bf_lily", "Lily", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      // UK Male (24..27)
      KokoroVoiceMeta(24, "bm_daniel", "Daniel", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      KokoroVoiceMeta(25, "bm_fable", "Fable", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      KokoroVoiceMeta(26, "bm_george", "George", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      KokoroVoiceMeta(27, "bm_lewis", "Lewis", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      // Spanish / French (28..30)
      KokoroVoiceMeta(28, "ef_dora", "Dora", "ES", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(29, "em_alex", "Alex", "ES", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(30, "ff_siwis", "Siwis", "FR", "Female", KokoroVoiceGroup.OTHER),
      // Hindi (31..34)
      KokoroVoiceMeta(31, "hf_alpha", "Alpha (F)", "HI", "Female", KokoroVoiceGroup.HINDI, isBeta = true),
      KokoroVoiceMeta(32, "hf_beta", "Beta (F)", "HI", "Female", KokoroVoiceGroup.HINDI, isBeta = true),
      KokoroVoiceMeta(33, "hm_omega", "Omega (M)", "HI", "Male", KokoroVoiceGroup.HINDI, isBeta = true),
      KokoroVoiceMeta(34, "hm_psi", "Psi (M)", "HI", "Male", KokoroVoiceGroup.HINDI, isBeta = true),
      // Italian / Japanese / Portuguese / Mandarin (35..52)
      KokoroVoiceMeta(35, "if_sara", "Sara", "IT", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(36, "im_nicola", "Nicola", "IT", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(37, "jf_alpha", "Alpha", "JA", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(38, "jf_gongitsune", "Gongitsune", "JA", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(39, "jf_nezumi", "Nezumi", "JA", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(40, "jf_tebukuro", "Tebukuro", "JA", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(41, "jm_kumo", "Kumo", "JA", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(42, "pf_dora", "Dora", "PT", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(43, "pm_alex", "Alex", "PT", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(44, "pm_santa", "Santa", "PT", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(45, "zf_xiaobei", "Xiaobei", "ZH", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(46, "zf_xiaoni", "Xiaoni", "ZH", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(47, "zf_xiaoxiao", "Xiaoxiao", "ZH", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(48, "zf_xiaoyi", "Xiaoyi", "ZH", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(49, "zm_yunjian", "Yunjian", "ZH", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(50, "zm_yunxi", "Yunxi", "ZH", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(51, "zm_yunxia", "Yunxia", "ZH", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(52, "zm_yunyang", "Yunyang", "ZH", "Male", KokoroVoiceGroup.OTHER),
    )

  val V019_VOICES: List<KokoroVoiceMeta> =
    listOf(
      KokoroVoiceMeta(0, "af_heart", "Heart", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(1, "af_bella", "Bella", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(2, "af_nicole", "Nicole", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(3, "af_sarah", "Sarah", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(4, "af_sky", "Sky", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(5, "am_adam", "Adam", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(6, "am_michael", "Michael", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(7, "bf_emma", "Emma", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(8, "bf_isabella", "Isabella", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(9, "bm_george", "George", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      KokoroVoiceMeta(10, "bm_lewis", "Lewis", "UK", "Male", KokoroVoiceGroup.UK_MALE),
    )

  const val DEFAULT_SPEAKER_COUNT: Int = 53
  const val DEFAULT_ENGLISH_SPEAKER_ID: Int = 3

  private val V1_BY_KEY: Map<String, KokoroVoiceMeta> by lazy { V1_VOICES.associateBy { it.key } }
  private val V019_BY_KEY: Map<String, KokoroVoiceMeta> by lazy { V019_VOICES.associateBy { it.key } }

  fun voiceByKey(key: String, numSpeakers: Int): KokoroVoiceMeta? =
    if (numSpeakers in 1..V019_VOICES.size) {
      V019_BY_KEY[key]?.takeIf { it.speakerId < numSpeakers }
    } else {
      val limit = if (numSpeakers > 0) numSpeakers else V1_VOICES.size
      V1_BY_KEY[key]?.takeIf { it.speakerId < limit }
    }

  fun voicesForSpeakerCount(numSpeakers: Int): List<KokoroVoiceMeta> {
    if (numSpeakers <= 0) return V1_VOICES
    if (numSpeakers <= V019_VOICES.size) {
      return V019_VOICES.filter { it.speakerId < numSpeakers }
    }
    return V1_VOICES.filter { it.speakerId < numSpeakers }
  }

  fun groupedVoices(
    numSpeakers: Int,
    includeOther: Boolean = false,
  ): List<Pair<KokoroVoiceGroup, List<KokoroVoiceMeta>>> {
    val available = voicesForSpeakerCount(numSpeakers)
    return KokoroVoiceGroup.entries.mapNotNull { group ->
      if (!includeOther && group == KokoroVoiceGroup.OTHER) return@mapNotNull null
      val items = available.filter { it.group == group }
      if (items.isEmpty()) null else group to items
    }
  }

  fun safeSelectableSpeakerId(speakerId: Int, numSpeakers: Int): Int {
    val voice = voiceFor(speakerId, numSpeakers)
    return if (voice == null || voice.group == KokoroVoiceGroup.OTHER) {
      if (numSpeakers in 1..V019_VOICES.size) 0 else DEFAULT_ENGLISH_SPEAKER_ID
    } else {
      voice.speakerId
    }
  }

  fun voiceFor(speakerId: Int, numSpeakers: Int): KokoroVoiceMeta? {
    val safeCount = if (numSpeakers > 0) numSpeakers else V1_VOICES.size
    val clamped = speakerId.coerceIn(0, (safeCount - 1).coerceAtLeast(0))
    return voicesForSpeakerCount(safeCount).firstOrNull { it.speakerId == clamped }
  }

  fun displayLabelFor(speakerId: Int, numSpeakers: Int): String {
    val safeCount = if (numSpeakers > 0) numSpeakers else V1_VOICES.size
    val clamped = speakerId.coerceIn(0, (safeCount - 1).coerceAtLeast(0))
    val meta = voiceFor(clamped, safeCount) ?: return "Voice #$clamped"
    return if (meta.group == KokoroVoiceGroup.HINDI) meta.name else meta.shortLabel
  }
}
