package com.example.engine.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.OrtSession.SessionOptions.ExecutionMode
import ai.onnxruntime.OrtSession.SessionOptions.OptLevel
import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.SessionTraceLogger
import com.example.data.ModelDownloadWorker
import com.example.data.VoicePackManager
import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.speech.contract.IpaLookupLayer
import com.example.engine.speech.contract.IpaOverrideResolver
import com.example.engine.text.EnglishOovG2p
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.KokoroTokenizer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

/**
 * Pure CPU ONNX Runtime inference engine for Kokoro-82M v1.0 (53 voices) and v0.19 (11 voices).
 *
 * Privacy & reliability design:
 * - Zero outbound telemetry (`OrtEnvironment.setTelemetry(false)` best-effort on singleton init).
 * - File-path session loading only (never reads `model.onnx` into Java heap).
 * - Canonical path confinement inside `filesDir` + non-empty checks + optional SHA-256 verification.
 * - RAM-aware `SessionOptions` (no NNAPI/QNN) with single ultra-safe retry on OOM / `OrtException`.
 * - Streaming `voices.bin` reads via `RandomAccessFile`/`FileChannel` (zero 27 MB heap load).
 * - Deterministic native closure of every `OnnxTensor`, `OrtSession.Result`, and `OrtSession`.
 */
class KokoroOrtEngine(
  private val context: Context? = null,
) : TtsBackend {

  enum class MemoryTier {
    LOW_RAM,
    NORMAL_RAM,
  }

  internal data class OrtSessionTierConfig(
    val tier: MemoryTier,
    val intraOpThreads: Int,
    val useArena: Boolean,
    val useMemoryPattern: Boolean,
    val optLevel: OptLevel,
  )

  internal data class BindingNames(
    val tokensInput: String,
    val styleInput: String,
    val speedInput: String?,
    val audioOutput: String,
  )

  private val nativeMutex = ReentrantLock()
  private var session: OrtSession? = null
  private var envRef: OrtEnvironment? = null
  private var voicesRaf: RandomAccessFile? = null
  private var voicesFileLength: Long = 0L
  private var detectedSpeakerCount: Int = 0
  private var bindings: BindingNames? = null
  private var tokenToId: Map<Int, Long> = emptyMap()
  private var cachedSupportedCodepoints: Set<Int>? = null
  private var cachedEnglishLexicon: Map<String, String> = emptyMap()
  private var cachedSampleRate: Int = DEFAULT_SAMPLE_RATE
  private var activeThreads: Int = 0
  private var activeTier: MemoryTier = MemoryTier.NORMAL_RAM
  @Volatile private var cachedSpeechBooks: LoadedSpeechBooks? = null
  @Volatile private var _lastError: TtsEngineError? = null

  override val sampleRateHz: Int
    get() = nativeMutex.withLock { cachedSampleRate }

  val sampleRate: Int
    get() = sampleRateHz

  val numSpeakers: Int
    get() = nativeMutex.withLock { detectedSpeakerCount }

  val isInitialized: Boolean
    get() = nativeMutex.withLock { session != null }

  val supportedTokenCodepoints: Set<Int>?
    get() = nativeMutex.withLock { cachedSupportedCodepoints }

  val englishLexiconSize: Int
    get() = nativeMutex.withLock { cachedEnglishLexicon.size }

  val englishLexicon: Map<String, String>
    get() = nativeMutex.withLock { cachedEnglishLexicon }

  val speechBooks: LoadedSpeechBooks?
    get() = cachedSpeechBooks

  fun setSpeechBooks(books: LoadedSpeechBooks?) {
    cachedSpeechBooks = books
    if (books != null && books.lexicon.core != null) {
      nativeMutex.withLock {
        if (cachedEnglishLexicon.isNotEmpty()) {
          cachedEnglishLexicon = emptyMap()
        }
      }
    }
  }

  val activeNumThreads: Int
    get() = nativeMutex.withLock { activeThreads }

  val activeMemoryTier: MemoryTier
    get() = nativeMutex.withLock { activeTier }

  val lastError: TtsEngineError?
    get() = _lastError

  val supportsHindiKokoro: Boolean
    get() =
      nativeMutex.withLock {
        session != null && detectedSpeakerCount >= MIN_HINDI_SPEAKERS
      }

  fun initialize(
    config: TtsEngineConfig,
    allowedRootDir: File? = context?.filesDir,
  ): Boolean {
    val modelFile = validateModelFile(config.modelPath, allowedRootDir)
      ?: return false
    val tokensFile = validateModelFile(config.tokensPath, allowedRootDir)
      ?: return false
    val voicesFile = validateModelFile(config.voicesPath, allowedRootDir)
      ?: return false

    if (config.expectedModelSha256.isNotBlank() &&
      !ModelDownloadWorker.verifyExpectedSha256(modelFile, config.expectedModelSha256)
    ) {
      _lastError = TtsEngineError.IntegrityMismatch(modelFile.name)
      return false
    }

    val parsedTokens = KokoroTokenizer.parseTokensFile(tokensFile)
    if (parsedTokens.isEmpty()) {
      _lastError = TtsEngineError.EmptyTokensTable()
      return false
    }
    val supportedCps = parsedTokens.keys.toSet()

    val hasFdictCore = cachedSpeechBooks?.lexicon?.core != null
    val loadedLexicon =
      if (!hasFdictCore && config.lexiconPath.isNotBlank()) {
        val lexFile = validateOptionalFile(config.lexiconPath, allowedRootDir)
        if (lexFile != null) {
          EnglishOovG2p.loadLexicon(lexFile, supportedCps)
        } else {
          emptyMap()
        }
      } else {
        emptyMap()
      }

    val tierConfig = queryDeviceSessionConfig(config.numThreads)

    return nativeMutex.withLock {
      releaseInternal()
      var openedRaf: RandomAccessFile? = null
      try {
        val env = obtainEnvironment()
        val raf = RandomAccessFile(voicesFile, "r")
        openedRaf = raf
        val voicesLen = raf.length()
        val speakers = computeSpeakerCount(voicesLen)
        if (speakers <= 0) {
          runCatching { raf.close() }
          openedRaf = null
          _lastError = TtsEngineError.InvalidVoicesTable("length=$voicesLen bytes")
          return@withLock false
        }

        val (createdSession, usedConfig) = createSessionWithRecovery(env, modelFile, tierConfig)
        val resolvedBindings = resolveBindings(createdSession.inputNames, createdSession.outputNames)

        envRef = env
        session = createdSession
        voicesRaf = raf
        openedRaf = null
        voicesFileLength = voicesLen
        detectedSpeakerCount = speakers
        bindings = resolvedBindings
        tokenToId = parsedTokens
        cachedSupportedCodepoints = supportedCps
        cachedEnglishLexicon = loadedLexicon
        cachedSampleRate = DEFAULT_SAMPLE_RATE
        activeThreads = usedConfig.intraOpThreads
        activeTier = usedConfig.tier
        _lastError = null
        true
      } catch (ule: UnsatisfiedLinkError) {
        runCatching { openedRaf?.close() }
        releaseInternal()
        _lastError = TtsEngineError.NativeLoadFailed(ule.message ?: ule.javaClass.simpleName)
        SessionTraceLogger.error("Ort", ule, detail = "init_native")
        Log.e(TAG, _lastError?.message.orEmpty())
        false
      } catch (oom: OutOfMemoryError) {
        runCatching { openedRaf?.close() }
        releaseInternal()
        _lastError = TtsEngineError.OutOfMemory(oom.message ?: "OOM")
        SessionTraceLogger.error("Ort", oom, detail = "init_oom")
        Log.e(TAG, _lastError?.message.orEmpty())
        false
      } catch (oe: OrtException) {
        runCatching { openedRaf?.close() }
        releaseInternal()
        _lastError = TtsEngineError.SessionInitFailed(oe.message ?: oe.code.toString())
        SessionTraceLogger.error("Ort", oe, detail = "init_ort")
        Log.e(TAG, _lastError?.message.orEmpty())
        false
      } catch (t: Throwable) {
        runCatching { openedRaf?.close() }
        releaseInternal()
        _lastError = TtsEngineError.SessionInitFailed(t.message ?: t.javaClass.simpleName)
        SessionTraceLogger.error("Ort", t, detail = "init")
        Log.e(TAG, _lastError?.message.orEmpty())
        false
      }
    }
  }

  override fun synthesize(
    text: String,
    speakerId: Int,
    languageHint: String,
  ): FloatArray? =
    synthesizeInternal(
      text = text,
      speakerId = speakerId,
      languageHint = languageHint,
      traceChunkIndex = -1,
      traceRawText = null,
      traceStyle = null,
      traceSpeed = null,
    )

  private fun synthesizeInternal(
    text: String,
    speakerId: Int,
    languageHint: String,
    traceChunkIndex: Int,
    traceRawText: String?,
    traceStyle: String?,
    traceSpeed: Float?,
    speed: Float = KOKORO_SPEED,
    userCustomLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
  ): FloatArray? {
    if (text.isBlank()) return null
    val isHindi =
      languageHint.lowercase(Locale.ROOT).startsWith("hi") ||
        HindiDevanagariG2p.containsDevanagari(text)

    return nativeMutex.withLock {
      val currentSession = session ?: return@withLock null
      val env = envRef ?: return@withLock null
      val currentBindings = bindings ?: return@withLock null
      val raf = voicesRaf ?: return@withLock null
      if (tokenToId.isEmpty() || detectedSpeakerCount <= 0) return@withLock null

      val safeSpeakerId = speakerId.coerceIn(0, (detectedSpeakerCount - 1).coerceAtLeast(0))
      var droppedChars: String? = null
      val droppedCallback: ((String) -> Unit)? =
        if (SessionTraceLogger.isEnabled) {
          { droppedChars = it }
        } else {
          null
        }
      val books = cachedSpeechBooks
      val embeddedEnResolver =
        if (books != null && books.hasAnyLoadedData) {
          val langTag = resolveEnglishLanguageTag(safeSpeakerId, detectedSpeakerCount)
          buildEmbeddedEnglishResolver(books, langTag, tokenToId.keys, userCustomLayer)
        } else {
          null
        }
      val chunks =
        if (isHindi) {
          KokoroTokenizer.tokenizeHindiToChunks(
            text = text,
            tokenToId = tokenToId,
            englishLexicon = cachedEnglishLexicon,
            maxInnerTokens = KokoroTokenizer.MAX_INNER_TOKENS,
            onDroppedChars = droppedCallback,
            englishWordToIpa = embeddedEnResolver,
          )
        } else {
          tokenizeEnglishWithBooksLocked(
            text = text,
            speakerId = safeSpeakerId,
            userCustomLayer = userCustomLayer,
            onDroppedChars = droppedCallback,
          )
        }
      if (chunks.isEmpty()) return@withLock null
      val startNs = System.nanoTime()
      val audio =
        runTokenChunksLocked(
          env = env,
          ortSession = currentSession,
          binding = currentBindings,
          raf = raf,
          fileLength = voicesFileLength,
          chunks = chunks,
          speakerId = safeSpeakerId,
          speed = speed,
        )
      val stats = audio?.let { computeFloatPeakStats(it) }
      logRtf(
        chars = text.length,
        startNs = startNs,
        sampleRate = cachedSampleRate,
        samples = audio?.size ?: 0,
        chunkIndex = traceChunkIndex,
        voiceId = "sid:$safeSpeakerId",
        style = traceStyle,
        speed = traceSpeed,
        lang = if (isHindi) "hi" else "en",
        rawText = traceRawText ?: text,
        normalizedText = text,
        droppedChars = droppedChars,
        tokenCount = chunks.sumOf { it.size },
        peak = stats?.peak,
        clipped = stats?.clippedCount,
      )
      audio
    }
  }

  /**
   * Synthesizes English text directly to 16-bit PCM [ShortArray].
   * ExoPlayer applies user playback speeds (`0.65x–2.2x`) downstream; callers may pass a subtle
   * relative pace factor (e.g., for mixed-language balance), clamped to `0.5f..2.0f`.
   */
  fun synthesizePcm(
    text: String,
    speed: Float = KOKORO_SPEED,
    speakerId: Int = 0,
    traceChunkIndex: Int = -1,
    traceRawText: String? = null,
    traceStyle: String? = null,
    traceSpeed: Float? = null,
    userCustomLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
  ): ShortArray? {
    val samples =
      synthesizeInternal(
        text = text,
        speakerId = speakerId,
        languageHint = "en",
        traceChunkIndex = traceChunkIndex,
        traceRawText = traceRawText,
        traceStyle = traceStyle,
        traceSpeed = traceSpeed,
        speed = speed,
        userCustomLayer = userCustomLayer,
      ) ?: return null
    return floatSamplesToPcm(samples)
  }

  /**
   * Synthesizes pre-phonemized IPA Unicode codepoints directly via Kokoro ONNX (used by Hindi Beta).
   */
  fun synthesizePhonemes(
    codepoints: IntArray,
    speakerId: Int = DEFAULT_HINDI_SPEAKER_ID,
    speed: Float = KOKORO_SPEED,
    traceChunkIndex: Int = -1,
    traceRawText: String? = null,
    traceNormalizedText: String? = null,
    traceStyle: String? = null,
    traceSpeed: Float? = null,
  ): ShortArray? {
    if (codepoints.isEmpty()) return null
    return nativeMutex.withLock {
      val currentSession = session ?: return@withLock null
      val env = envRef ?: return@withLock null
      val currentBindings = bindings ?: return@withLock null
      val raf = voicesRaf ?: return@withLock null
      if (tokenToId.isEmpty() || detectedSpeakerCount <= 0) return@withLock null

      var droppedChars: String? = null
      val droppedCallback: ((String) -> Unit)? =
        if (SessionTraceLogger.isEnabled) {
          { droppedChars = it }
        } else {
          null
        }
      val chunks =
        KokoroTokenizer.tokenizeCodepointsToChunks(
          codepoints = codepoints,
          tokenToId = tokenToId,
          maxInnerTokens = KokoroTokenizer.MAX_INNER_TOKENS,
          onDroppedChars = droppedCallback,
        )
      if (chunks.isEmpty()) return@withLock null

      val safeSpeakerId = speakerId.coerceIn(0, (detectedSpeakerCount - 1).coerceAtLeast(0))
      val startNs = System.nanoTime()
      val audio =
        runTokenChunksLocked(
          env = env,
          ortSession = currentSession,
          binding = currentBindings,
          raf = raf,
          fileLength = voicesFileLength,
          chunks = chunks,
          speakerId = safeSpeakerId,
          speed = speed,
        )
      val conv = audio?.let { convertFloatSamplesToPcmWithStats(it) }
      val pcm = conv?.pcm
      logRtf(
        chars = codepoints.size,
        startNs = startNs,
        sampleRate = cachedSampleRate,
        samples = pcm?.size ?: 0,
        chunkIndex = traceChunkIndex,
        voiceId = "sid:$safeSpeakerId",
        style = traceStyle,
        speed = traceSpeed,
        lang = "hi_ipa",
        rawText = traceRawText,
        normalizedText = traceNormalizedText ?: traceRawText,
        droppedChars = droppedChars,
        tokenCount = chunks.sumOf { it.size },
        peak = conv?.peak,
        clipped = conv?.clippedCount,
      )
      pcm
    }
  }

  /**
   * Synthesizes a unified mixed-language IPA codepoint sequence in a single ORT call, optionally
   * using an in-memory cached 60/40 norm-matched blend of [hiSpeakerId] and [enSpeakerId].
   * Returns `null` if either style vector is missing or dimensions mismatch so caller can fall back.
   */
  fun synthesizePhonemesWithStyle(
    codepoints: IntArray,
    hiSpeakerId: Int = DEFAULT_HINDI_SPEAKER_ID,
    enSpeakerId: Int? = null,
    blendEnabled: Boolean = false,
    blendComponents: List<Pair<Int, Float>>? = null,
    traceBlendKey: String? = null,
    speed: Float = KOKORO_SPEED,
    traceChunkIndex: Int = -1,
    traceRawText: String? = null,
    traceNormalizedText: String? = null,
    traceStyle: String? = null,
    traceSpeed: Float? = null,
  ): ShortArray? {
    if (codepoints.isEmpty()) return null
    return nativeMutex.withLock {
      val currentSession = session ?: return@withLock null
      val env = envRef ?: return@withLock null
      val currentBindings = bindings ?: return@withLock null
      val raf = voicesRaf ?: return@withLock null
      if (tokenToId.isEmpty() || detectedSpeakerCount <= 0) return@withLock null

      var droppedChars: String? = null
      val droppedCallback: ((String) -> Unit)? =
        if (SessionTraceLogger.isEnabled) {
          { droppedChars = it }
        } else {
          null
        }
      val chunks =
        KokoroTokenizer.tokenizeCodepointsToChunks(
          codepoints = codepoints,
          tokenToId = tokenToId,
          maxInnerTokens = KokoroTokenizer.MAX_INNER_TOKENS,
          onDroppedChars = droppedCallback,
        )
      if (chunks.isEmpty()) return@withLock null

      val safeHiSid = hiSpeakerId.coerceIn(0, (detectedSpeakerCount - 1).coerceAtLeast(0))
      val safeEnSid = enSpeakerId?.takeIf { it in 0 until detectedSpeakerCount }
      val useCustomBlend = blendComponents != null && blendComponents.size >= 2
      val startNs = System.nanoTime()
      val parts = ArrayList<FloatArray>(chunks.size)
      for (chunkIds in chunks) {
        val styleOverride =
          when {
            useCustomBlend -> {
              val row = chunkIds.size.coerceIn(0, STYLE_ROWS - 1)
              val cacheKey =
                blendComponents.joinToString(",") { "${it.first}:${it.second}" } + "|$row"
              blendedStyleCache[cacheKey]
                ?: run {
                  val vectorsWithWeights =
                    blendComponents.map { (sid, w) ->
                      val safeSid = sid.coerceIn(0, (detectedSpeakerCount - 1).coerceAtLeast(0))
                      readStyleVector(raf.channel, voicesFileLength, safeSid, chunkIds.size) to w
                    }
                  val primaryVec = vectorsWithWeights.firstOrNull()?.first
                  val blended =
                    com.example.engine.speech.kokoro.VoiceStyleBlender.blendOrFallback(
                      components = vectorsWithWeights,
                      primaryFallback = primaryVec,
                    ) ?: return@withLock null
                  blendedStyleCache[cacheKey] = blended
                  blended
                }
            }
            blendEnabled && safeEnSid != null && safeEnSid != safeHiSid -> {
              val cacheKey = "$safeHiSid|$safeEnSid|${chunkIds.size.coerceIn(0, STYLE_ROWS - 1)}"
              blendedStyleCache[cacheKey]
                ?: run {
                  val hiVec = readStyleVector(raf.channel, voicesFileLength, safeHiSid, chunkIds.size)
                  val enVec = readStyleVector(raf.channel, voicesFileLength, safeEnSid, chunkIds.size)
                  if (hiVec == null || enVec == null) {
                    return@withLock null
                  }
                  val blended = blendStyleVectors(hiVec, enVec, BLEND_HI_WEIGHT, BLEND_EN_WEIGHT)
                    ?: return@withLock null
                  blendedStyleCache[cacheKey] = blended
                  blended
                }
            }
            else -> null
          }
        val samples =
          runSingleChunkLocked(
            env = env,
            ortSession = currentSession,
            binding = currentBindings,
            raf = raf,
            fileLength = voicesFileLength,
            innerIds = chunkIds,
            speakerId = safeHiSid,
            styleOverride = styleOverride,
            speed = speed,
          ) ?: return@withLock null
        if (samples.isNotEmpty()) parts.add(samples)
      }
      val audio = if (parts.size == 1) parts[0] else stitchPhonemeAudioChunks(parts, cachedSampleRate)
      val conv = audio?.let { convertFloatSamplesToPcmWithStats(it) }
      val pcm = conv?.pcm
      val voiceLabel =
        when {
          useCustomBlend && !traceBlendKey.isNullOrBlank() -> traceBlendKey
          blendEnabled && safeEnSid != null -> "blend:$safeHiSid+$safeEnSid"
          else -> "sid:$safeHiSid"
        }
      logRtf(
        chars = codepoints.size,
        startNs = startNs,
        sampleRate = cachedSampleRate,
        samples = pcm?.size ?: 0,
        chunkIndex = traceChunkIndex,
        voiceId = voiceLabel,
        style = traceStyle,
        speed = traceSpeed,
        lang = if (useCustomBlend || blendEnabled) "hi_en_blend" else "hi_en_unified",
        rawText = traceRawText,
        normalizedText = traceNormalizedText ?: traceRawText,
        droppedChars = droppedChars,
        tokenCount = chunks.sumOf { it.size },
        peak = conv?.peak,
        clipped = conv?.clippedCount,
      )
      pcm
    }
  }

  /**
   * Synthesizes a pre-phonemized or text utterance using an arbitrary weighted blend of Kokoro
   * voice keys/speaker IDs (0 MB extra disk cost). Falls back cleanly to the first component if
   * any secondary vector is missing or invalid.
   *
   * Output floats are DC-centered and linearly peak-limited to [MAX_PEAK] (`0.63f` ≈ `-4.0 dBFS`)
   * with zero hard-clipping.
   */
  internal fun synthesizeWithBlend(
    text: String,
    languageHint: String,
    components: List<Pair<Int, Float>>,
    speed: Float = KOKORO_SPEED,
    userCustomLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
    onDroppedChars: ((String) -> Unit)? = null,
  ): FloatArray? {
    if (text.isBlank() || components.isEmpty()) return null
    val isHindi =
      languageHint.lowercase(Locale.ROOT).startsWith("hi") ||
        HindiDevanagariG2p.containsDevanagari(text)

    return nativeMutex.withLock {
      val currentSession = session ?: return@withLock null
      val env = envRef ?: return@withLock null
      val currentBindings = bindings ?: return@withLock null
      val raf = voicesRaf ?: return@withLock null
      if (tokenToId.isEmpty() || detectedSpeakerCount <= 0) return@withLock null

      val primarySid = components[0].first.coerceIn(0, (detectedSpeakerCount - 1).coerceAtLeast(0))
      val books = cachedSpeechBooks
      val embeddedEnResolver =
        if (books != null && books.hasAnyLoadedData) {
          val langTag = resolveEnglishLanguageTag(primarySid, detectedSpeakerCount)
          buildEmbeddedEnglishResolver(books, langTag, tokenToId.keys, userCustomLayer)
        } else {
          null
        }
      val droppedCallback: ((String) -> Unit)? =
        if (onDroppedChars != null || BuildConfig.DEBUG || SessionTraceLogger.isEnabled) {
          { dropped ->
            onDroppedChars?.invoke(dropped)
            if (BuildConfig.DEBUG && dropped.isNotEmpty()) {
              runCatching { Log.d(TAG, "blend droppedCharsCount=${dropped.length} chars=$dropped") }
            }
          }
        } else {
          null
        }
      val chunks =
        if (isHindi) {
          KokoroTokenizer.tokenizeHindiToChunks(
            text = text,
            tokenToId = tokenToId,
            englishLexicon = cachedEnglishLexicon,
            maxInnerTokens = KokoroTokenizer.MAX_INNER_TOKENS,
            onDroppedChars = droppedCallback,
            englishWordToIpa = embeddedEnResolver,
          )
        } else {
          tokenizeEnglishWithBooksLocked(
            text = text,
            speakerId = primarySid,
            userCustomLayer = userCustomLayer,
            onDroppedChars = droppedCallback,
          )
        }
      if (chunks.isEmpty()) return@withLock null
      val parts = ArrayList<FloatArray>(chunks.size)
      for (chunkIds in chunks) {
        val styleOverride =
          if (components.size >= 2) {
            val row = chunkIds.size.coerceIn(0, STYLE_ROWS - 1)
            val cacheKey =
              components.joinToString(",") { "${it.first}:${it.second}" } + "|$row"
            blendedStyleCache[cacheKey]
              ?: run {
                val vectorsWithWeights =
                  components.map { (sid, w) ->
                    val safeSid = sid.coerceIn(0, (detectedSpeakerCount - 1).coerceAtLeast(0))
                    readStyleVector(raf.channel, voicesFileLength, safeSid, chunkIds.size) to w
                  }
                val primaryVec = vectorsWithWeights.firstOrNull()?.first
                val blended =
                  com.example.engine.speech.kokoro.VoiceStyleBlender.blendOrFallback(
                    components = vectorsWithWeights,
                    primaryFallback = primaryVec,
                  ) ?: return@withLock null
                blendedStyleCache[cacheKey] = blended
                blended
              }
          } else {
            null
          }
        val samples =
          runSingleChunkLocked(
            env = env,
            ortSession = currentSession,
            binding = currentBindings,
            raf = raf,
            fileLength = voicesFileLength,
            innerIds = chunkIds,
            speakerId = primarySid,
            styleOverride = styleOverride,
            speed = speed,
          ) ?: return@withLock null
        if (samples.isNotEmpty()) parts.add(samples)
      }
      if (parts.size == 1) parts[0] else stitchPhonemeAudioChunks(parts, cachedSampleRate)
    }
  }

  /**
   * Synthesizes text with a Signature Blend into DC-centered, peak-safe (`-4.0 dBFS`, zero clipping)
   * mono 16-bit PCM while logging `FolioRTF` / `[TTS]` trace metrics with `peak=`, `clipped=`, and `droppedChars=`.
   */
  fun synthesizePcmWithBlend(
    text: String,
    languageHint: String,
    components: List<Pair<Int, Float>>,
    speed: Float = KOKORO_SPEED,
    traceBlendKey: String = "blend",
    traceChunkIndex: Int = -1,
    traceRawText: String? = null,
    traceStyle: String? = null,
    traceSpeed: Float? = null,
    userCustomLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
  ): ShortArray? {
    val startNs = System.nanoTime()
    var droppedChars: String? = null
    val samples =
      synthesizeWithBlend(
        text = text,
        languageHint = languageHint,
        components = components,
        speed = speed,
        userCustomLayer = userCustomLayer,
        onDroppedChars = { dropped -> droppedChars = dropped },
      ) ?: return null
    val conv = convertFloatSamplesToPcmWithStats(samples) ?: return null
    logRtf(
      chars = text.length,
      startNs = startNs,
      sampleRate = sampleRateHz,
      samples = conv.pcm.size,
      chunkIndex = traceChunkIndex,
      voiceId = traceBlendKey,
      style = traceStyle,
      speed = traceSpeed,
      lang = if (languageHint.lowercase(Locale.ROOT).startsWith("hi")) "hi_blend" else "en_blend",
      rawText = traceRawText ?: text,
      normalizedText = text,
      droppedChars = droppedChars,
      peak = conv.peak,
      clipped = conv.clippedCount,
    )
    return conv.pcm
  }

  // Strictly bounded LRU cache: max 8 entries × 256 floats × 4 bytes = 8 KB (< 10 KB budget).
  private val blendedStyleCache =
    object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
        size > MAX_BLENDED_CACHE_ENTRIES
    }

  fun release() {
    nativeMutex.withLock { releaseInternal() }
  }

  override fun close() {
    release()
  }

  private fun tokenizeEnglishWithBooksLocked(
    text: String,
    speakerId: Int,
    userCustomLayer: IpaLookupLayer,
    onDroppedChars: ((String) -> Unit)?,
  ): List<LongArray> {
    val books = cachedSpeechBooks
    if (books == null || !books.hasAnyLoadedData) {
      return KokoroTokenizer.tokenizeEnglishToChunks(
        text = text,
        lexicon = cachedEnglishLexicon,
        tokenToId = tokenToId,
        maxInnerTokens = KokoroTokenizer.MAX_INNER_TOKENS,
        onDroppedChars = onDroppedChars,
      )
    }
    val normalized =
      com.example.engine.text.SpokenTextNormalizer.expandUnexpandedSymbols(
        rawText = KokoroTokenizer.normalizeForTokenization(text),
        isHindi = false,
      )
    val langTag = resolveEnglishLanguageTag(speakerId, detectedSpeakerCount)
    val kokoroIpa =
      EnglishOovG2p.toKokoroIpaWithBooks(
        text = normalized,
        language = langTag,
        books = books,
        legacyLexicon = cachedEnglishLexicon,
        supportedCodepoints = tokenToId.keys,
        userCustomLayer = userCustomLayer,
      )
    return KokoroTokenizer.tokenizeIpaToChunks(
      ipa = kokoroIpa,
      tokenToId = tokenToId,
      maxInnerTokens = KokoroTokenizer.MAX_INNER_TOKENS,
      onDroppedChars = onDroppedChars,
    )
  }

  private fun runTokenChunksLocked(
    env: OrtEnvironment,
    ortSession: OrtSession,
    binding: BindingNames,
    raf: RandomAccessFile,
    fileLength: Long,
    chunks: List<LongArray>,
    speakerId: Int,
    speed: Float = KOKORO_SPEED,
  ): FloatArray? {
    if (chunks.size == 1) {
      return runSingleChunkLocked(env, ortSession, binding, raf, fileLength, chunks[0], speakerId, speed = speed)
    }

    val parts = ArrayList<FloatArray>(chunks.size)
    for (chunk in chunks) {
      val samples = runSingleChunkLocked(env, ortSession, binding, raf, fileLength, chunk, speakerId, speed = speed)
      if (samples != null && samples.isNotEmpty()) {
        parts.add(samples)
      }
    }
    return stitchPhonemeAudioChunks(parts, cachedSampleRate)
  }

  private fun runSingleChunkLocked(
    env: OrtEnvironment,
    ortSession: OrtSession,
    binding: BindingNames,
    raf: RandomAccessFile,
    fileLength: Long,
    innerIds: LongArray,
    speakerId: Int,
    styleOverride: FloatArray? = null,
    speed: Float = KOKORO_SPEED,
  ): FloatArray? {
    if (innerIds.isEmpty()) return null
    val padded = KokoroTokenizer.wrapWithPad(innerIds)
    val styleVec = styleOverride ?: readStyleVector(raf.channel, fileLength, speakerId, innerIds.size)
    if (styleVec == null) {
      _lastError = TtsEngineError.InvalidVoicesTable("speakerId=$speakerId len=${innerIds.size}")
      return null
    }

    var tokenTensor: OnnxTensor? = null
    var styleTensor: OnnxTensor? = null
    var speedTensor: OnnxTensor? = null
    return try {
      tokenTensor =
        OnnxTensor.createTensor(
          env,
          LongBuffer.wrap(padded),
          longArrayOf(1L, padded.size.toLong()),
        )
      styleTensor =
        OnnxTensor.createTensor(
          env,
          FloatBuffer.wrap(styleVec),
          longArrayOf(1L, STYLE_DIM.toLong()),
        )
      val inputs = HashMap<String, OnnxTensor>(3)
      inputs[binding.tokensInput] = tokenTensor
      inputs[binding.styleInput] = styleTensor
      if (binding.speedInput != null) {
        val safeSpeed = speed.takeIf { it.isFinite() }?.coerceIn(MIN_KOKORO_SPEED, MAX_KOKORO_SPEED) ?: KOKORO_SPEED
        speedTensor =
          OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(floatArrayOf(safeSpeed)),
            longArrayOf(1L),
          )
        inputs[binding.speedInput] = speedTensor
      }

      ortSession.run(inputs).use { result ->
        val value = result.get(binding.audioOutput).orElse(null) ?: result.get(0)
        val tensor = value as? OnnxTensor ?: return null
        val buf = tensor.floatBuffer ?: return null
        val dup = buf.duplicate()
        val out = FloatArray(dup.remaining())
        dup.get(out)
        out
      }
    } catch (oom: OutOfMemoryError) {
      _lastError = TtsEngineError.OutOfMemory(oom.message ?: "OOM during inference")
      SessionTraceLogger.error("Ort", oom, detail = "inference_oom")
      null
    } catch (oe: OrtException) {
      _lastError = TtsEngineError.SynthesisFailed(oe.message ?: oe.code.toString())
      SessionTraceLogger.error("Ort", oe, detail = "inference_ort")
      null
    } catch (t: Throwable) {
      _lastError = TtsEngineError.SynthesisFailed(t.message ?: t.javaClass.simpleName)
      SessionTraceLogger.error("Ort", t, detail = "inference")
      null
    } finally {
      runCatching { speedTensor?.close() }
      runCatching { styleTensor?.close() }
      runCatching { tokenTensor?.close() }
    }
  }

  private fun createSessionWithRecovery(
    env: OrtEnvironment,
    modelFile: File,
    primaryConfig: OrtSessionTierConfig,
  ): Pair<OrtSession, OrtSessionTierConfig> {
    return try {
      createOrtSession(env, modelFile, primaryConfig) to primaryConfig
    } catch (e: Throwable) {
      if (e !is OrtException && e !is OutOfMemoryError) throw e
      val ultraSafe =
        OrtSessionTierConfig(
          tier = MemoryTier.LOW_RAM,
          intraOpThreads = 1,
          useArena = false,
          useMemoryPattern = false,
          optLevel = OptLevel.BASIC_OPT,
        )
      Log.w(TAG, "ORT session init failed (${e.javaClass.simpleName}); retrying once with ultra-safe options")
      createOrtSession(env, modelFile, ultraSafe) to ultraSafe
    }
  }

  private fun createOrtSession(
    env: OrtEnvironment,
    modelFile: File,
    config: OrtSessionTierConfig,
  ): OrtSession {
    return OrtSession.SessionOptions().use { opts ->
      opts.setExecutionMode(ExecutionMode.SEQUENTIAL)
      opts.setInterOpNumThreads(1)
      opts.setIntraOpNumThreads(config.intraOpThreads)
      opts.setCPUArenaAllocator(config.useArena)
      opts.setMemoryPatternOptimization(config.useMemoryPattern)
      opts.setOptimizationLevel(config.optLevel)
      // Load strictly by canonical file path — never readBytes() into Java heap.
      // Pure CPUExecutionProvider only (no NNAPI / QNN) for universal OEM stability.
      env.createSession(modelFile.canonicalPath, opts)
    }
  }

  private fun queryDeviceSessionConfig(requestedThreads: Int): OrtSessionTierConfig {
    val am = context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val isLowRam = am?.isLowRamDevice ?: false
    val totalRamBytes =
      if (am != null) {
        val info = ActivityManager.MemoryInfo()
        runCatching { am.getMemoryInfo(info) }
        info.totalMem
      } else {
        0L
      }
    val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    return resolveSessionConfig(
      isLowRamDevice = isLowRam,
      totalRamBytes = totalRamBytes,
      availableCores = cores,
      threadOverride = VoicePackManager.DEBUG_THREAD_OVERRIDE,
      requestedThreads = requestedThreads,
    )
  }

  private fun validateModelFile(path: String, allowedRootDir: File?): File? {
    if (path.isBlank()) {
      _lastError = TtsEngineError.MissingFile(path)
      return null
    }
    val file = File(path)
    if (!file.isFile || file.length() <= 0L) {
      _lastError = TtsEngineError.MissingFile(path)
      return null
    }
    if (allowedRootDir != null && !isPathInsideDirectory(file, allowedRootDir)) {
      _lastError = TtsEngineError.UnsafePath(path)
      return null
    }
    return file
  }

  private fun validateOptionalFile(path: String, allowedRootDir: File?): File? {
    val file = File(path)
    if (!file.isFile || file.length() <= 0L) return null
    if (allowedRootDir != null && !isPathInsideDirectory(file, allowedRootDir)) return null
    return file
  }

  private fun logRtf(
    chars: Int,
    startNs: Long,
    sampleRate: Int,
    samples: Int,
    chunkIndex: Int = -1,
    voiceId: String? = null,
    style: String? = null,
    speed: Float? = null,
    lang: String? = null,
    rawText: String? = null,
    normalizedText: String? = null,
    droppedChars: String? = null,
    tokenCount: Int? = null,
    peak: Float? = null,
    clipped: Int? = null,
  ) {
    val synthMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
    val safeRate = sampleRate.takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
    val audioMs = if (samples > 0 && safeRate > 0) (samples * 1000L) / safeRate else 0L
    val rtfValue =
      if (audioMs > 0L) (synthMs.toDouble() / audioMs.toDouble()).toFloat() else null
    val rtf =
      if (rtfValue != null) {
        String.format(Locale.ROOT, "%.2f", rtfValue)
      } else {
        "0.00"
      }
    runCatching {
      Log.i(
        RTF_LOG_TAG,
        "mode=ort threads=$activeThreads chars=$chars synthMs=$synthMs audioMs=$audioMs rtf=$rtf",
      )
    }
    if (SessionTraceLogger.isEnabled) {
      SessionTraceLogger.tts(
        chunkIndex = chunkIndex,
        voiceId = voiceId,
        style = style,
        speed = speed,
        lang = lang ?: "unknown",
        rawText = rawText.orEmpty(),
        normalizedText = normalizedText.orEmpty(),
        droppedChars = droppedChars.orEmpty(),
        tokenCount = tokenCount ?: 0,
        threads = activeThreads,
        synthMs = synthMs,
        audioMs = audioMs,
        rtf = rtfValue,
        cacheStatus = "miss",
        peak = peak,
        clipped = clipped,
      )
    }
  }

  private fun floatSamplesToPcm(floatSamples: FloatArray): ShortArray? =
    convertFloatSamplesToPcmWithStats(floatSamples)?.pcm

  private fun releaseInternal() {
    val currentSession = session
    val currentRaf = voicesRaf
    session = null
    voicesRaf = null
    envRef = null
    voicesFileLength = 0L
    detectedSpeakerCount = 0
    bindings = null
    tokenToId = emptyMap()
    cachedSupportedCodepoints = null
    cachedEnglishLexicon = emptyMap()
    blendedStyleCache.clear()
    cachedSampleRate = DEFAULT_SAMPLE_RATE
    activeThreads = 0
    runCatching { currentSession?.close() }
    runCatching { currentRaf?.close() }
  }

  companion object {
    const val DEFAULT_SAMPLE_RATE = 24000
    const val MIN_HINDI_SPEAKERS = 35
    const val DEFAULT_HINDI_SPEAKER_ID = 31
    const val DEFAULT_ENGLISH_BLEND_FEMALE_ID = 3 // af_heart (calm Grade-A female)
    const val DEFAULT_ENGLISH_BLEND_MALE_ID = 16 // am_michael (calm male)
    const val BLEND_HI_WEIGHT = 0.60f
    const val BLEND_EN_WEIGHT = 0.40f
    const val KOKORO_SPEED = 1.0f
    const val MIN_KOKORO_SPEED = 0.5f
    const val MAX_KOKORO_SPEED = 2.0f
    const val STYLE_ROWS = 510
    const val STYLE_DIM = 256
    private const val FLOAT_BYTES = 4L
    const val STYLE_VECTOR_BYTES: Long = STYLE_DIM * FLOAT_BYTES
    const val BYTES_PER_SPEAKER: Long = STYLE_ROWS * STYLE_DIM * FLOAT_BYTES
    internal const val MAX_SAFE_THREADS = 4
    internal const val MAX_BLENDED_CACHE_ENTRIES = 8
    internal const val MAX_PEAK = AudioDspProcessor.MAX_PEAK
    internal const val DC_OFFSET_THRESHOLD = AudioDspProcessor.DC_OFFSET_THRESHOLD
    private const val FOUR_GB_BYTES = 4L * 1024L * 1024L * 1024L
    private const val LOW_CORE_RAM_BYTES = 2_500_000_000L
    private const val SHORT_MAX_FLOAT = 32767.0f
    private const val RTF_LOG_TAG = "FolioRTF"
    private const val TAG = "KokoroOrtEngine"
    internal const val SUB_CHUNK_FADE_MS = 5
    internal const val SUB_CHUNK_GAP_MS = 25L

    internal data class PcmConversionResult(
      val pcm: ShortArray,
      val peak: Float,
      val clippedCount: Int,
      val dcOffset: Float,
    )

    internal data class FloatPeakStats(
      val peak: Float,
      val clippedCount: Int,
    )

    internal fun computeFloatPeakStats(floatSamples: FloatArray, maxPeak: Float = MAX_PEAK): FloatPeakStats {
      if (floatSamples.isEmpty()) return FloatPeakStats(peak = 0f, clippedCount = 0)
      var sum = 0.0
      var finiteCount = 0
      for (raw in floatSamples) {
        if (raw.isFinite()) {
          sum += raw.toDouble()
          finiteCount++
        }
      }
      if (finiteCount == 0) return FloatPeakStats(peak = 0f, clippedCount = 0)
      val mean = (sum / finiteCount).toFloat()
      val removeDc = kotlin.math.abs(mean) >= DC_OFFSET_THRESHOLD
      var peakAfterDc = 0f
      var rawClippedCount = 0
      for (raw in floatSamples) {
        if (!raw.isFinite()) continue
        val centered = if (removeDc) raw - mean else raw
        val absVal = kotlin.math.abs(centered)
        if (absVal > 1.0f) rawClippedCount++
        if (absVal > peakAfterDc) peakAfterDc = absVal
      }
      val gain = if (peakAfterDc > maxPeak && peakAfterDc > 0f) maxPeak / peakAfterDc else 1.0f
      var postPeak = 0f
      for (raw in floatSamples) {
        if (!raw.isFinite()) continue
        val centered = if (removeDc) raw - mean else raw
        val clamped = (centered * gain).coerceIn(-maxPeak, maxPeak)
        val absClamped = kotlin.math.abs(clamped)
        if (absClamped > postPeak) postPeak = absClamped
      }
      return FloatPeakStats(peak = postPeak, clippedCount = rawClippedCount)
    }

    /**
     * Converts raw ONNX float audio samples into peak-safe mono 16-bit PCM:
     * - Guards `NaN` / `±Infinity` safely (replaced with `0`; aborts if `> 5%` bad samples).
     * - Subtracts DC offset if significant (`|mean| >= DC_OFFSET_THRESHOLD`).
     * - Applies linear peak-safe gain limiting to [maxPeak] (`0.63f` ≈ `-4.0 dBFS`) with zero
     *   hard-clipping and zero `Short` wraparound.
     * - Reports `clippedCount` as the count of raw pre-gain samples exceeding `1.0f` after DC centering.
     */
    internal fun convertFloatSamplesToPcmWithStats(
      floatSamples: FloatArray,
      maxPeak: Float = MAX_PEAK,
    ): PcmConversionResult? {
      if (floatSamples.isEmpty()) return null
      var badSampleCount = 0
      var finiteCount = 0
      var sum = 0.0
      for (raw in floatSamples) {
        if (!raw.isFinite()) {
          badSampleCount++
        } else {
          sum += raw.toDouble()
          finiteCount++
        }
      }
      if (finiteCount == 0 || badSampleCount > floatSamples.size / 20) return null

      val dcOffset = (sum / finiteCount).toFloat()
      val removeDc = kotlin.math.abs(dcOffset) >= DC_OFFSET_THRESHOLD
      var peakAfterDc = 0f
      var rawClippedCount = 0
      for (raw in floatSamples) {
        if (!raw.isFinite()) continue
        val centered = if (removeDc) raw - dcOffset else raw
        val absVal = kotlin.math.abs(centered)
        if (absVal > 1.0f) rawClippedCount++
        if (absVal > peakAfterDc) peakAfterDc = absVal
      }
      if (peakAfterDc <= 1e-6f) return null

      val gain = if (peakAfterDc > maxPeak) maxPeak / peakAfterDc else 1.0f
      val pcm = ShortArray(floatSamples.size)
      var nonZeroCount = 0
      var postPeak = 0f
      val maxShortBound = (maxPeak * SHORT_MAX_FLOAT).roundToInt().coerceIn(1, Short.MAX_VALUE.toInt())

      for (i in floatSamples.indices) {
        val raw = floatSamples[i]
        if (!raw.isFinite()) {
          pcm[i] = 0
          continue
        }
        val centered = if (removeDc) raw - dcOffset else raw
        val clamped = (centered * gain).coerceIn(-maxPeak, maxPeak)
        val absClamped = kotlin.math.abs(clamped)
        if (absClamped > postPeak) postPeak = absClamped
        val sampleShort =
          (clamped * SHORT_MAX_FLOAT).roundToInt().coerceIn(-maxShortBound, maxShortBound).toShort()
        if (sampleShort != 0.toShort()) nonZeroCount++
        pcm[i] = sampleShort
      }
      if (nonZeroCount == 0) return null
      return PcmConversionResult(
        pcm = pcm,
        peak = postPeak,
        clippedCount = rawClippedCount,
        dcOffset = if (removeDc) dcOffset else 0f,
      )
    }

    /**
     * Pure-Kotlin norm-matched linear blend of Hindi and English Kokoro style embedding vectors.
     * Scales the blended result to `(hiWeight * ||hi|| + enWeight * ||en||)` to preserve loudness
     * and stability. Returns `null` on empty input, mismatched dimensions, or non-finite values.
     */
    internal fun blendStyleVectors(
      hiVec: FloatArray,
      enVec: FloatArray,
      hiWeight: Float = BLEND_HI_WEIGHT,
      enWeight: Float = BLEND_EN_WEIGHT,
    ): FloatArray? =
      com.example.engine.speech.kokoro.VoiceStyleBlender.blendTwo(
        first = hiVec,
        second = enVec,
        firstWeight = hiWeight,
        secondWeight = enWeight,
      )

    /**
     * Resolves the English accent tag (`en-GB` for UK/`b*` voices, else `en-US`) for `.fdict` layering.
     */
    internal fun resolveEnglishLanguageTag(speakerId: Int, numSpeakers: Int): String {
      val meta = KokoroVoiceCatalog.voiceFor(speakerId, numSpeakers)
      return if (meta != null && (meta.accent.equals("UK", ignoreCase = true) || meta.key.startsWith("b"))) {
        "en-GB"
      } else {
        "en-US"
      }
    }

    /**
     * Joins normalized English and Hindi runs into a single `tokens.txt`-sanitized IPA string
     * for unified single-ORT-call mixed-language synthesis.
     */
    internal fun buildUnifiedMixedIpa(
      runs: List<com.example.engine.text.HindiDevanagariG2p.LanguageRun>,
      supportedCodepoints: Set<Int>?,
      englishLexicon: Map<String, String> = emptyMap(),
      speechBooks: LoadedSpeechBooks? = null,
      englishLanguageTag: String = "en-US",
      userCustomLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
      normalizeRun: (com.example.engine.text.HindiDevanagariG2p.LanguageRun) -> String = { it.text },
    ): String {
      if (runs.isEmpty()) return ""
      val sb = StringBuilder()
      val embeddedEnResolver =
        if (speechBooks != null && speechBooks.hasAnyLoadedData) {
          buildEmbeddedEnglishResolver(speechBooks, englishLanguageTag, supportedCodepoints, userCustomLayer)
        } else {
          null
        }
      for (run in runs) {
        val normalized = normalizeRun(run).trim()
        if (normalized.isEmpty()) continue
        val ipa =
          if (run.isDevanagari) {
            com.example.engine.text.HindiDevanagariG2p.toIpa(
              text = normalized,
              supportedCodepoints = supportedCodepoints,
              englishLexicon = englishLexicon,
              englishWordToIpa = embeddedEnResolver,
            )
          } else if (speechBooks != null && speechBooks.hasAnyLoadedData) {
            EnglishOovG2p.toKokoroIpaWithBooks(
              text = normalized,
              language = englishLanguageTag,
              books = speechBooks,
              legacyLexicon = englishLexicon,
              supportedCodepoints = supportedCodepoints,
              userCustomLayer = userCustomLayer,
            )
          } else {
            val enIpa =
              com.example.engine.text.EnglishOovG2p.toIpa(
                text = normalized,
                lexicon = englishLexicon,
                supportedCodepoints = supportedCodepoints,
              )
            com.example.engine.text.HindiDevanagariG2p.sanitizeIpa(
              ipa = enIpa,
              supportedCodepoints = supportedCodepoints,
            )
          }
        val clean = ipa.trim()
        if (clean.isEmpty()) continue
        if (sb.isNotEmpty()) sb.append(' ')
        sb.append(clean)
      }
      return sb.toString().trim()
    }

    internal fun buildEmbeddedEnglishResolver(
      books: LoadedSpeechBooks,
      englishLanguageTag: String,
      supportedCodepoints: Set<Int>?,
      userCustomLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
    ): (String) -> String = { word ->
      EnglishOovG2p.toKokoroIpaWithBooks(
        text = word,
        language = englishLanguageTag,
        books = books,
        legacyLexicon = emptyMap(),
        supportedCodepoints = supportedCodepoints,
        userCustomLayer = userCustomLayer,
      )
    }

    private fun obtainEnvironment(): OrtEnvironment {
      val env = OrtEnvironment.getEnvironment()
      runCatching { env.setTelemetry(false) }
      return env
    }

    internal fun isPathInsideDirectory(file: File, rootDir: File): Boolean =
      runCatching {
        val canonicalRoot = rootDir.canonicalPath + File.separator
        file.canonicalPath.startsWith(canonicalRoot)
      }.getOrDefault(false)

    internal fun recommendedThreadsForCores(availableCores: Int): Int {
      val safeCores = availableCores.coerceAtLeast(1)
      return when {
        safeCores <= 2 -> 1
        safeCores <= 4 -> 2
        safeCores >= 6 -> 3
        else -> 2
      }
    }

    internal fun resolveSessionConfig(
      isLowRamDevice: Boolean,
      totalRamBytes: Long,
      availableCores: Int,
      threadOverride: Int? = VoicePackManager.DEBUG_THREAD_OVERRIDE,
      requestedThreads: Int? = null,
    ): OrtSessionTierConfig {
      val safeCores = availableCores.coerceAtLeast(1)
      val lowRam = isLowRamDevice || (totalRamBytes in 1L..FOUR_GB_BYTES)
      val tierCeiling =
        when {
          isLowRamDevice || safeCores <= 2 || (totalRamBytes in 1L..LOW_CORE_RAM_BYTES) -> 1
          lowRam -> minOf(2, recommendedThreadsForCores(safeCores))
          else -> recommendedThreadsForCores(safeCores)
        }
      val threads =
        when {
          threadOverride != null -> threadOverride.coerceIn(1, MAX_SAFE_THREADS)
          requestedThreads != null && requestedThreads > 0 ->
            minOf(requestedThreads, tierCeiling).coerceIn(1, MAX_SAFE_THREADS)
          else -> tierCeiling
        }
      return if (lowRam) {
        OrtSessionTierConfig(
          tier = MemoryTier.LOW_RAM,
          intraOpThreads = threads,
          useArena = false,
          useMemoryPattern = false,
          optLevel = OptLevel.BASIC_OPT,
        )
      } else {
        OrtSessionTierConfig(
          tier = MemoryTier.NORMAL_RAM,
          intraOpThreads = threads,
          useArena = true,
          useMemoryPattern = true,
          optLevel = OptLevel.ALL_OPT,
        )
      }
    }

    internal fun resolveBindings(
      inputNames: Set<String>,
      outputNames: Set<String>,
    ): BindingNames {
      val tokensName =
        when {
          "tokens" in inputNames -> "tokens"
          "input_ids" in inputNames -> "input_ids"
          else -> inputNames.firstOrNull() ?: "tokens"
        }
      val styleName = "style"
      val speedName = if ("speed" in inputNames) "speed" else null
      val audioName =
        if ("audio" in outputNames) "audio" else outputNames.firstOrNull() ?: "audio"
      return BindingNames(
        tokensInput = tokensName,
        styleInput = styleName,
        speedInput = speedName,
        audioOutput = audioName,
      )
    }

    internal fun computeSpeakerCount(fileLengthBytes: Long): Int =
      if (fileLengthBytes >= BYTES_PER_SPEAKER) {
        (fileLengthBytes / BYTES_PER_SPEAKER).toInt()
      } else {
        0
      }

    internal fun computeStyleByteOffset(
      speakerId: Int,
      innerTokenCount: Int,
      fileLengthBytes: Long,
    ): Long? {
      val speakerCount = computeSpeakerCount(fileLengthBytes)
      if (speakerCount <= 0) return null
      val safeSpeaker = speakerId.coerceIn(0, speakerCount - 1)
      val row = innerTokenCount.coerceIn(0, STYLE_ROWS - 1)
      val offset = (safeSpeaker.toLong() * STYLE_ROWS.toLong() + row.toLong()) * STYLE_VECTOR_BYTES
      if (offset < 0L || offset + STYLE_VECTOR_BYTES > fileLengthBytes) return null
      return offset
    }

    internal fun readStyleVector(
      channel: FileChannel,
      fileLengthBytes: Long,
      speakerId: Int,
      innerTokenCount: Int,
    ): FloatArray? {
      val offset = computeStyleByteOffset(speakerId, innerTokenCount, fileLengthBytes) ?: return null
      val buffer = ByteBuffer.allocate(STYLE_VECTOR_BYTES.toInt()).order(ByteOrder.LITTLE_ENDIAN)
      var readTotal = 0
      while (buffer.hasRemaining()) {
        val n = channel.read(buffer, offset + readTotal)
        if (n <= 0) return null
        readTotal += n
      }
      buffer.flip()
      val style = FloatArray(STYLE_DIM)
      buffer.asFloatBuffer().get(style)
      return style
    }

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
