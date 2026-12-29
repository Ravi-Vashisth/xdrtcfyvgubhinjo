package com.example.engine.audio

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.example.BuildConfig
import com.example.SessionTraceLogger
import com.example.data.HindiVoiceEngine
import com.example.data.MixedVoiceMode
import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.text.CastGenderHint
import com.example.engine.text.CastSegment
import com.example.engine.text.EnglishOovG2p
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.ScriptType
import com.example.engine.text.SpeechChunk
import com.example.engine.text.SpokenTextNormalizer
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class SystemHindiVoiceStatus(
  val installedCount: Int = 0,
  val hasOfflineVoice: Boolean = false,
  val hasMultipleVoices: Boolean = false,
  val isChecked: Boolean = false,
)

/**
 * Intelligent audio synthesis router providing zero-configuration offline speech:
 * 1. English prose uses Kokoro Studio AI ONNX when initialized, with Android TTS fallback.
 * 2. Devanagari prose follows [hindiVoiceEngine]:
 *    - [HindiVoiceEngine.SYSTEM_HI_IN] (default): routes Hindi runs to Android `TextToSpeech`
 *      (`hi-IN` offline voices), alternating distinct installed voices for Full Cast Hindi while
 *      keeping Kokoro Studio AI active for English runs inside Hinglish sentences.
 *    - [HindiVoiceEngine.KOKORO_BETA]: routes Hindi runs to `HindiDevanagariG2p` + Kokoro `31..34`.
 * 3. If TTS is initializing or fails, synthesizes a silent fallback WAV with estimated sentence
 *    duration so playback progress, highlighting, and controls NEVER freeze.
 */
class VoiceEngineRouter(
  private val context: Context,
  val ttsWrapper: KokoroOrtEngine = KokoroOrtEngine(context.applicationContext),
) : Closeable {

  private val isTtsReady = AtomicBoolean(false)
  private val isTtsFailed = AtomicBoolean(false)
  private val isTtsInitializing = AtomicBoolean(false)
  private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
  private val systemTtsMutex = Mutex()
  private val ttsControlLock = Any()
  private val synthesisGeneration = AtomicLong(0L)
  private val ttsCacheDir = File(context.applicationContext.cacheDir, "tts_cache").apply { mkdirs() }
  private var textToSpeech: TextToSpeech? = null
  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile
  var hindiVoiceEngine: HindiVoiceEngine = HindiVoiceEngine.SYSTEM_HI_IN

  @Volatile
  var mixedVoiceMode: MixedVoiceMode = MixedVoiceMode.SEPARATE

  @Volatile
  var activeBlendKey: String? = null

  @Volatile
  var customPronunciationRules: List<SpokenTextNormalizer.PronunciationRule> = emptyList()

  @Volatile
  var speechBooks: LoadedSpeechBooks? = null

  @Volatile
  private var offlineHindiVoices: List<Voice> = emptyList()

  private val _systemHindiVoiceStatus = MutableStateFlow(SystemHindiVoiceStatus())
  val systemHindiVoiceStatus: StateFlow<SystemHindiVoiceStatus> = _systemHindiVoiceStatus.asStateFlow()

  private val _debugEngineNotice = MutableStateFlow<String?>(null)
  val debugEngineNotice: StateFlow<String?> = _debugEngineNotice.asStateFlow()

  fun clearDebugEngineNotice() {
    _debugEngineNotice.value = null
  }

  init {
    initializeAndroidTts()
  }

  /**
   * Eagerly initializes Android `TextToSpeech` and scans `hi-IN` voices once so switching between
   * English and Hindi pays zero cold-init delay.
   */
  fun prewarmAndroidTts() {
    if (isTtsReady.get()) {
      refreshSystemHindiVoices()
      return
    }
    initializeAndroidTts()
  }

  /**
   * Immediately halts any active Android `TextToSpeech` utterance and fails all awaiting
   * `synthesizeToFile` waiters so book switches, seeks, and voice switches never bleed audio.
   */
  fun stopActiveSynthesis() {
    val cancelledGen = synthesisGeneration.incrementAndGet()
    val iterator = pendingUtterances.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      entry.value.complete(false)
      iterator.remove()
    }
    val stopAction = {
      synchronized(ttsControlLock) {
        if (synthesisGeneration.get() == cancelledGen || pendingUtterances.isEmpty()) {
          runCatching { textToSpeech?.stop() }
        }
      }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      stopAction()
    } else {
      mainHandler.post { stopAction() }
    }
  }

  private fun initializeAndroidTts() {
    if (isTtsReady.get() || !isTtsInitializing.compareAndSet(false, true)) return
    isTtsFailed.set(false)
    mainHandler.post {
      try {
        val tts = TextToSpeech(context.applicationContext) { status ->
          isTtsInitializing.set(false)
          if (status == TextToSpeech.SUCCESS) {
            setupTtsProgressListener()
            isTtsReady.set(true)
            runCatching {
              val avail = textToSpeech?.isLanguageAvailable(HINDI_INDIA_LOCALE) ?: TextToSpeech.LANG_MISSING_DATA
              if (avail >= TextToSpeech.LANG_AVAILABLE) {
                textToSpeech?.setSpeechRate(1.0f)
              }
            }
            refreshSystemHindiVoices()
          } else {
            isTtsFailed.set(true)
            _systemHindiVoiceStatus.value = SystemHindiVoiceStatus(isChecked = true)
          }
        }
        textToSpeech = tts
      } catch (t: Throwable) {
        if (BuildConfig.DEBUG) Log.w(TAG, "Android TTS init failed: ${t::class.simpleName}")
        isTtsInitializing.set(false)
        isTtsFailed.set(true)
        _systemHindiVoiceStatus.value = SystemHindiVoiceStatus(isChecked = true)
      }
    }
  }

  /**
   * Re-scans installed Android TTS voices for offline `hi-IN` voices (`!isNetworkConnectionRequired`).
   * Safe to call whenever the user returns from `ACTION_INSTALL_TTS_DATA`.
   */
  fun refreshSystemHindiVoices() {
    val tts = textToSpeech
    if (!isTtsReady.get() || tts == null) {
      if (isTtsFailed.get()) {
        _systemHindiVoiceStatus.value = SystemHindiVoiceStatus(isChecked = true)
      }
      return
    }
    val voices =
      runCatching { tts.voices }
        .onFailure { t ->
          if (BuildConfig.DEBUG) Log.w(TAG, "Failed to query Android TTS voices: ${t::class.simpleName}")
        }
        .getOrNull()
        .orEmpty()
        .filterNotNull()
        .filter { voice ->
          val loc = voice.locale ?: return@filter false
          val isHindi = loc.language.equals("hi", ignoreCase = true)
          val notMissing =
            voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
          isHindi && !voice.isNetworkConnectionRequired && notMissing
        }
    val preferredIndian =
      voices.filter { it.locale.country.equals("IN", ignoreCase = true) }
    val resolved = (if (preferredIndian.isNotEmpty()) preferredIndian else voices)
      .sortedWith(
        compareByDescending<Voice> { it.quality }
          .thenBy { it.latency }
          .thenBy { it.name },
      )

    offlineHindiVoices = resolved
    _systemHindiVoiceStatus.value =
      SystemHindiVoiceStatus(
        installedCount = resolved.size,
        hasOfflineVoice = resolved.isNotEmpty(),
        hasMultipleVoices = resolved.size >= 2,
        isChecked = true,
      )
  }

  private fun setupTtsProgressListener() {
    textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(utteranceId: String?) {}

      override fun onDone(utteranceId: String?) {
        if (utteranceId != null) {
          pendingUtterances.remove(utteranceId)?.complete(true)
        }
      }

      override fun onError(utteranceId: String?) {
        if (utteranceId != null) {
          pendingUtterances.remove(utteranceId)?.complete(false)
        }
      }

      @Deprecated("Deprecated in Java")
      override fun onError(utteranceId: String?, errorCode: Int) {
        if (utteranceId != null) {
          pendingUtterances.remove(utteranceId)?.complete(false)
        }
      }
    })
  }

  fun hasOnnxModel(config: TtsEngineConfig? = null): Boolean {
    if (config != null) {
      if (config.modelPath.isNotBlank() && File(config.modelPath).isFile &&
        config.tokensPath.isNotBlank() && File(config.tokensPath).isFile
      ) {
        if (
          (config.modelType == TtsModelType.KOKORO || config.modelType == TtsModelType.KITTEN) &&
          (config.voicesPath.isBlank() || !File(config.voicesPath).isFile)
        ) {
          return false
        }
        return true
      }
      return false
    }

    return ttsWrapper.isInitialized
  }

  suspend fun synthesizeChunk(
    chunk: SpeechChunk,
    index: Int,
    targetFile: File,
    tmpFile: File,
    speakerId: Int = 0,
    postPauseMsOverride: Long? = null,
    genderHint: CastGenderHint = CastGenderHint.NEUTRAL,
    sessionId: Long = 0L,
    isSessionActive: (Long) -> Boolean = { true },
  ): File = withContext(Dispatchers.IO) {
    if (!isSessionActive(sessionId)) return@withContext targetFile
    val preparedText = prepareForSynthesis(chunk.text)
    if (preparedText.isEmpty()) {
      return@withContext generateFallbackSentenceWav(chunk, targetFile, postPauseMsOverride = postPauseMsOverride)
    }

    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(preparedText)
    val shouldUseKokoroHindi = hasDevanagari && shouldUseKokoroForHindi(forceKokoroHindi = false)
    val useSystemHindi = hasDevanagari && !shouldUseKokoroHindi

    var debugKokoroVoiceSpeakerOverride: Int? = null
    var debugKokoroBlendOverride: String? = null
    if (BuildConfig.DEBUG) {
      val debugDelegate = DebugTtsBridge.getOrNull(context)
      if (debugDelegate != null) {
        if (debugDelegate.isExperimentalEngineActive()) {
          val outcome = debugDelegate.synthesizeChunkToWav(
            rawText = chunk.text,
            preparedText = preparedText,
            langHint = if (hasDevanagari) "hi" else "en-US",
            targetFile = targetFile,
            tmpFile = tmpFile,
            prePauseMs = chunk.prePauseMs,
            postPauseMs = postPauseMsOverride ?: chunk.postPauseMs,
            onReleaseShippingKokoro = {
              if (ttsWrapper.isInitialized) {
                ttsWrapper.release()
              }
            },
            onNotice = { msg -> _debugEngineNotice.value = msg },
          )
          if (!isSessionActive(sessionId)) {
            runCatching { tmpFile.delete() }
            runCatching { targetFile.delete() }
            return@withContext targetFile
          }
          if (outcome == DebugSynthOutcome.SYNTHESIZED && targetFile.isFile && targetFile.length() > 44L) {
            _debugEngineNotice.value = null
            return@withContext targetFile
          }
          if (outcome == DebugSynthOutcome.INCOMPATIBLE_LANGUAGE || outcome == DebugSynthOutcome.FAILED) {
            return@withContext generateFallbackSentenceWav(
              chunk = chunk,
              targetFile = targetFile,
              postPauseMsOverride = postPauseMsOverride,
            )
          }
        } else {
          debugDelegate.releaseActiveExperimentalEngine()
          _debugEngineNotice.value = null
          val kokoroKey = debugDelegate.kokoroVoiceOverrideKey()
          if (!kokoroKey.isNullOrBlank()) {
            if (KokoroVoiceCatalog.blendByKey(kokoroKey) != null) {
              debugKokoroBlendOverride = kokoroKey
            } else {
              val voiceMeta = KokoroVoiceCatalog.voiceByKey(
                key = kokoroKey,
                numSpeakers = KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT,
              )
              if (voiceMeta != null) {
                debugKokoroVoiceSpeakerOverride = voiceMeta.speakerId
              }
            }
          }
        }
      }
    }

    val effectiveSpeakerId = debugKokoroVoiceSpeakerOverride ?: speakerId

    // 1. If ONNX model is ready, route pure English via Kokoro, and Devanagari/Hinglish via
    //    either Hybrid (Kokoro English + System hi-IN Hindi) or Kokoro Hindi Beta.
    if (hasOnnxModel()) {
      val file =
        synthesizeViaHybridOrKokoro(
          chunk = chunk,
          preparedText = preparedText,
          rawText = chunk.text,
          index = index,
          targetFile = targetFile,
          tmpFile = tmpFile,
          speakerId = effectiveSpeakerId,
          genderHint = genderHint,
          postPauseMsOverride = postPauseMsOverride,
          forceKokoroHindi = false,
          blendKeyOverride = debugKokoroBlendOverride,
          sessionId = sessionId,
          isSessionActive = isSessionActive,
        )
      if (!isSessionActive(sessionId)) {
        runCatching { tmpFile.delete() }
        runCatching { targetFile.delete() }
        return@withContext targetFile
      }
      if (file != null && file.isFile && file.length() > 44L) {
        return@withContext file
      }
    }

    if (!isSessionActive(sessionId)) return@withContext targetFile

    // 2. Android OS built-in TextToSpeech fallback (also primary path for pure Hindi when SYSTEM_HI_IN is selected)
    val systemText =
      if (hasDevanagari) SpokenTextNormalizer.cleanForSystemTts(preparedText) else preparedText
    val voiceOverride = if (useSystemHindi || hasDevanagari) pickSystemHindiVoice(speakerId, genderHint) else null
    val ttsFile =
      synthesizeViaAndroidTts(
        chunk = chunk,
        preparedText = systemText.ifEmpty { preparedText },
        index = index,
        targetFile = targetFile,
        tmpFile = tmpFile,
        postPauseMsOverride = postPauseMsOverride,
        localeOverride = if (hasDevanagari) HINDI_INDIA_LOCALE else null,
        voiceOverride = voiceOverride,
        sessionId = sessionId,
        isSessionActive = isSessionActive,
      )
    if (!isSessionActive(sessionId)) {
      runCatching { tmpFile.delete() }
      runCatching { targetFile.delete() }
      return@withContext targetFile
    }
    if (ttsFile != null && ttsFile.isFile && ttsFile.length() > 44L) {
      if (SessionTraceLogger.isEnabled) {
        SessionTraceLogger.tts(
          chunkIndex = index,
          voiceId = voiceOverride?.name ?: if (hasDevanagari) "sys:hi-IN" else "sys:en-US",
          style = null,
          speed = null,
          lang = if (hasDevanagari) "hi-IN" else "en-US",
          rawText = chunk.text,
          normalizedText = systemText.ifEmpty { preparedText },
          droppedChars = "",
          tokenCount = 0,
          threads = null,
          synthMs = 0L,
          audioMs = 0L,
          rtf = null,
          cacheStatus = "system_tts",
          event = "synth_sys",
        )
      }
      return@withContext ttsFile
    }

    // 3. Fallback silence WAV so playback progress, highlighting, and controls NEVER freeze!
    if (SessionTraceLogger.isEnabled) {
      SessionTraceLogger.tts(
        chunkIndex = index,
        voiceId = "silence_fallback",
        style = null,
        speed = null,
        lang = if (hasDevanagari) "hi" else "en",
        rawText = chunk.text,
        normalizedText = "",
        droppedChars = "",
        tokenCount = 0,
        threads = null,
        synthMs = 0L,
        audioMs = 0L,
        rtf = null,
        cacheStatus = "silence_fallback",
      )
    }
    generateFallbackSentenceWav(chunk, targetFile, postPauseMsOverride = postPauseMsOverride)
  }

  /**
   * Synthesizes a multi-voice parent sentence (narrator + quoted dialogue segments) into one
   * single WAV file so Media3 playback and Spotlight highlighting remain synced to the parent index.
   * Respects [hindiVoiceEngine] so English segments stay on Kokoro while Hindi segments alternate
   * across distinct offline Indian system voices when [HindiVoiceEngine.SYSTEM_HI_IN] is selected.
   */
  suspend fun synthesizeSegments(
    chunk: SpeechChunk,
    segments: List<CastSegment>,
    index: Int,
    targetFile: File,
    tmpFile: File,
    postPauseMsOverride: Long? = null,
    sessionId: Long = 0L,
    isSessionActive: (Long) -> Boolean = { true },
  ): File = withContext(Dispatchers.IO) {
    if (!isSessionActive(sessionId)) return@withContext targetFile
    if (BuildConfig.DEBUG && DebugTtsBridge.getOrNull(context)?.isExperimentalEngineActive() == true) {
      return@withContext synthesizeChunk(
        chunk = chunk,
        index = index,
        targetFile = targetFile,
        tmpFile = tmpFile,
        speakerId = segments.firstOrNull()?.speakerId ?: 0,
        postPauseMsOverride = postPauseMsOverride,
        genderHint = segments.firstOrNull()?.genderHint ?: CastGenderHint.NEUTRAL,
        sessionId = sessionId,
        isSessionActive = isSessionActive,
      )
    }
    if (segments.isEmpty()) {
      return@withContext synthesizeChunk(
        chunk = chunk,
        index = index,
        targetFile = targetFile,
        tmpFile = tmpFile,
        postPauseMsOverride = postPauseMsOverride,
        sessionId = sessionId,
        isSessionActive = isSessionActive,
      )
    }
    if (segments.size == 1) {
      val single = segments[0]
      return@withContext synthesizeChunk(
        chunk = chunk.copy(text = single.text),
        index = index,
        targetFile = targetFile,
        tmpFile = tmpFile,
        speakerId = single.speakerId,
        postPauseMsOverride = postPauseMsOverride,
        genderHint = single.genderHint,
        sessionId = sessionId,
        isSessionActive = isSessionActive,
      )
    }

    val targetSampleRate = if (hasOnnxModel()) ttsWrapper.sampleRate.coerceAtLeast(8000) else 24000
    val multiFile =
      try {
        val pcmSegments = mutableListOf<AudioDspProcessor.PcmSegment>()
        for ((segIdx, segment) in segments.withIndex()) {
          if (!isSessionActive(sessionId)) {
            runCatching { tmpFile.delete() }
            return@withContext targetFile
          }
          val prepared = prepareForSynthesis(segment.text)
          if (prepared.isEmpty()) continue
          val hasDevanagari = HindiDevanagariG2p.containsDevanagari(prepared)
          val synthesizedRuns =
            when {
              hasOnnxModel() ->
                synthesizeTextRuns(
                  text = prepared,
                  rawText = segment.text,
                  speakerId = segment.speakerId,
                  genderHint = segment.genderHint,
                  sampleRate = targetSampleRate,
                  index = index * 100 + segIdx,
                  forceKokoroHindi = false,
                  allowActiveBlend = !segment.isDialogue,
                  normalizeSubRuns = false,
                  sessionId = sessionId,
                  isSessionActive = isSessionActive,
                )
              else -> {
                val systemText =
                  if (hasDevanagari) SpokenTextNormalizer.cleanForSystemTts(prepared).ifEmpty { prepared } else prepared
                val voiceOverride =
                  if (hasDevanagari) pickSystemHindiVoice(segment.speakerId, segment.genderHint) else null
                val pcm =
                  synthesizeAndroidTtsPcm(
                    text = systemText,
                    locale = if (hasDevanagari) HINDI_INDIA_LOCALE else Locale.US,
                    voiceOverride = voiceOverride,
                    index = index * 100 + segIdx,
                    targetSampleRate = targetSampleRate,
                    sessionId = sessionId,
                    isSessionActive = isSessionActive,
                  )
                if (pcm != null) {
                  listOf(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = 0L))
                } else {
                  emptyList()
                }
              }
            }
          if (synthesizedRuns.isEmpty()) {
            if (hasDevanagari && hindiVoiceEngine == HindiVoiceEngine.KOKORO_BETA && !ttsWrapper.supportsHindiKokoro) {
              pcmSegments.clear()
              break
            }
            continue
          }
          for (runIdx in synthesizedRuns.indices) {
            val run = synthesizedRuns[runIdx]
            val pauseBefore =
              when {
                pcmSegments.isEmpty() -> 0L
                runIdx == 0 -> segment.transitionPauseMs
                else -> run.pauseBeforeMs
              }
            pcmSegments.add(AudioDspProcessor.PcmSegment(pcm = run.pcm, pauseBeforeMs = pauseBefore))
          }
        }

        if (!isSessionActive(sessionId)) {
          runCatching { tmpFile.delete() }
          return@withContext targetFile
        }

        if (pcmSegments.isNotEmpty()) {
          val isMultiSegment = pcmSegments.size > 1
          val finalSegments =
            if (isMultiSegment) matchRmsAndCrossfade(pcmSegments, targetSampleRate) else pcmSegments
          AudioDspProcessor.writeMultiSegmentWav(
            target = tmpFile,
            segments = finalSegments,
            sampleRate = targetSampleRate,
            prePauseMs = chunk.prePauseMs,
            postPauseMs = postPauseMsOverride ?: chunk.postPauseMs,
            applyInlineDsp = !isMultiSegment,
          )
          if (tmpFile.renameTo(targetFile) ||
            tmpFile.copyTo(targetFile, overwrite = true).also { tmpFile.delete() }.exists()
          ) {
            targetFile
          } else {
            null
          }
        } else {
          null
        }
      } catch (t: Throwable) {
        if (BuildConfig.DEBUG) Log.w(TAG, "Full Cast synthesis failed at idx=$index: ${t::class.simpleName}")
        SessionTraceLogger.error("Tts", t, detail = "segments_idx=$index")
        runCatching { tmpFile.delete() }
        null
      }

    if (multiFile != null && multiFile.isFile && multiFile.length() > 44L) {
      return@withContext multiFile
    }

    if (!isSessionActive(sessionId)) return@withContext targetFile

    // Fallback: synthesize entire parent chunk via single path so playback never breaks.
    synthesizeChunk(
      chunk = chunk,
      index = index,
      targetFile = targetFile,
      tmpFile = tmpFile,
      speakerId = segments.first().speakerId,
      postPauseMsOverride = postPauseMsOverride,
      genderHint = segments.first().genderHint,
      sessionId = sessionId,
      isSessionActive = isSessionActive,
    )
  }

  /**
   * Synthesizes a short audition clip for 1-tap voice Preview buttons.
   * Pass [forceKokoro] = true when auditioning a specific Kokoro Hindi speaker (`31..34`)
   * from the All Studio Voices sheet even while default reading uses Indian System Hindi.
   */
  suspend fun synthesizePreview(
    sampleText: String,
    speakerId: Int,
    targetFile: File,
    forceKokoro: Boolean = false,
    blendKeyOverride: String? = null,
  ): File? = withContext(Dispatchers.IO) {
    val prepared = prepareForSynthesis(sampleText)
    if (prepared.isEmpty()) return@withContext null
    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(prepared)
    val tmpFile = File(targetFile.parentFile ?: context.cacheDir, "${targetFile.name}.tmp")
    val chunk =
      SpeechChunk(
        text = prepared,
        speedFactor = 1.0f,
        prePauseMs = 0L,
        postPauseMs = 120L,
        voiceRole = com.example.engine.text.VoiceRole.DIALOGUE,
        script = if (hasDevanagari) ScriptType.DEVANAGARI else ScriptType.LATIN,
      )
    if (BuildConfig.DEBUG) {
      val debugDelegate = DebugTtsBridge.getOrNull(context)
      if (debugDelegate != null && debugDelegate.isExperimentalEngineActive()) {
        val outcome = debugDelegate.synthesizeChunkToWav(
          rawText = sampleText,
          preparedText = prepared,
          langHint = if (hasDevanagari) "hi" else "en-US",
          targetFile = targetFile,
          tmpFile = tmpFile,
          prePauseMs = 0L,
          postPauseMs = 120L,
          onReleaseShippingKokoro = {
            if (ttsWrapper.isInitialized) {
              ttsWrapper.release()
            }
          },
          onNotice = { msg -> _debugEngineNotice.value = msg },
        )
        return@withContext if (outcome == DebugSynthOutcome.SYNTHESIZED && targetFile.isFile && targetFile.length() > 44L) {
          _debugEngineNotice.value = null
          targetFile
        } else {
          null
        }
      }
    }
    if (hasOnnxModel()) {
      val onnxFile =
        synthesizeViaHybridOrKokoro(
          chunk = chunk,
          preparedText = prepared,
          rawText = sampleText,
          index = -1,
          targetFile = targetFile,
          tmpFile = tmpFile,
          speakerId = speakerId,
          genderHint = CastGenderHint.NEUTRAL,
          postPauseMsOverride = 120L,
          forceKokoroHindi = forceKokoro,
          blendKeyOverride = blendKeyOverride,
          sessionId = 0L,
          isSessionActive = { true },
        )
      if (onnxFile != null && onnxFile.isFile && onnxFile.length() > 44L) {
        return@withContext onnxFile
      }
    }
    val systemText = if (hasDevanagari) SpokenTextNormalizer.cleanForSystemTts(prepared).ifEmpty { prepared } else prepared
    synthesizeViaAndroidTts(
      chunk = chunk,
      preparedText = systemText,
      index = -1,
      targetFile = targetFile,
      tmpFile = tmpFile,
      postPauseMsOverride = 120L,
      localeOverride = if (hasDevanagari) HINDI_INDIA_LOCALE else null,
      voiceOverride = if (hasDevanagari) pickSystemHindiVoice(speakerId, CastGenderHint.NEUTRAL) else null,
      sessionId = 0L,
      isSessionActive = { true },
    )
  }

  internal fun prepareForSynthesis(
    raw: String,
    padShortStandalone: Boolean = true,
  ): String {
    val trimmed = markdownHeadingPrefixRegex.replace(raw.trim(), "").trim()
    if (trimmed.isEmpty()) return ""
    val textPronunciationRules =
      if (customPronunciationRules.isEmpty()) emptyList()
      else customPronunciationRules.filterNot { EnglishOovG2p.isSlashIpaRule(it) }
    val pronounced =
      if (textPronunciationRules.isEmpty()) {
        trimmed
      } else {
        SpokenTextNormalizer.applyPronunciationRules(trimmed, textPronunciationRules).trim()
      }
    if (pronounced.isEmpty()) return ""
    // Skip pure symbol fragments that cause int8 ONNX NaN artifacts.
    if (pronounced.none { it.isLetterOrDigit() }) return ""
    val sanitized =
      if (HindiDevanagariG2p.containsDevanagari(pronounced)) {
        pronounced
      } else if (
        englishNeedsFullNormalizeRegex.containsMatchIn(pronounced) ||
          SpokenTextNormalizer.hasStrongHinglishContext(pronounced)
      ) {
        SpokenTextNormalizer.stripLeadingListHyphens(
          SpokenTextNormalizer.normalize(pronounced, locale = Locale.US, preserveQuotes = false),
        )
          .ifEmpty { SpokenTextNormalizer.sanitizeForKokoro(pronounced) }
          .ifEmpty { pronounced }
      } else {
        SpokenTextNormalizer.sanitizeForKokoro(pronounced).ifEmpty { pronounced }
      }
    if (!padShortStandalone) return sanitized
    // Add trailing period to tiny 1–3 word standalone headings/bullets so neural TTS terminates cleanly.
    val wordCount = sanitized.split(Regex("""\s+""")).count { it.isNotEmpty() }
    val endsPunct = sanitized.last() in charArrayOf('.', '!', '?', '।', '॥', ',', ';', ':')
    return if (wordCount <= 3 && !endsPunct) "$sanitized." else sanitized
  }

  private fun shouldUseKokoroForHindi(forceKokoroHindi: Boolean): Boolean {
    if (forceKokoroHindi) return true
    if (hindiVoiceEngine == HindiVoiceEngine.KOKORO_BETA) return true
    val status = _systemHindiVoiceStatus.value
    return status.isChecked && !status.hasOfflineVoice && ttsWrapper.supportsHindiKokoro
  }

  /**
   * Splits mixed Hinglish text into Devanagari and English runs so English always renders via
   * Kokoro Studio AI while Devanagari renders via Indian System Hindi (default, raw Devanagari
   * numbers/₹/punctuation) or Kokoro Beta (with `MessageFormat` Hindi spellout).
   */
  private suspend fun synthesizeTextRuns(
    text: String,
    rawText: String = text,
    speakerId: Int,
    genderHint: CastGenderHint,
    sampleRate: Int,
    index: Int,
    forceKokoroHindi: Boolean,
    blendKeyOverride: String? = null,
    allowActiveBlend: Boolean = true,
    normalizeSubRuns: Boolean = true,
    sessionId: Long,
    isSessionActive: (Long) -> Boolean,
  ): List<AudioDspProcessor.PcmSegment> {
    if (!isSessionActive(sessionId)) return emptyList()
    val effectiveBlendKey =
      resolveEffectiveBlendKey(
        activeBlendKey = activeBlendKey,
        blendKeyOverride = blendKeyOverride,
        allowActiveBlend = allowActiveBlend,
      )
    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(text)
    val userIpaLayer = EnglishOovG2p.buildUserCustomIpaLayer(customPronunciationRules)

    val useSystemHindi =
      blendKeyOverride == null &&
        hasDevanagari &&
        !shouldUseKokoroForHindi(forceKokoroHindi = forceKokoroHindi)
    val canUseActiveBlend =
      effectiveBlendKey != null &&
        (!hasDevanagari || (!useSystemHindi && ttsWrapper.supportsHindiKokoro))

    // Route EN, HI, and mixed Hinglish uniformly through the active/preview Signature Blend.
    if (canUseActiveBlend) {
      val blendComponents =
        KokoroVoiceCatalog.resolveBlendComponents(effectiveBlendKey, ttsWrapper.numSpeakers)
      if (blendComponents != null) {
        if (!hasDevanagari) {
          val blendPcm =
            ttsWrapper.synthesizePcmWithBlend(
              text = text,
              languageHint = "en",
              components = blendComponents,
              speed = KokoroOrtEngine.KOKORO_SPEED,
              traceBlendKey = effectiveBlendKey,
              traceChunkIndex = index,
              traceRawText = rawText,
              userCustomLayer = userIpaLayer,
            )
          if (blendPcm != null && blendPcm.isNotEmpty()) {
            return listOf(AudioDspProcessor.PcmSegment(pcm = blendPcm, pauseBeforeMs = 0L))
          }
        } else {
          val blendRuns =
            HindiDevanagariG2p.splitHinglishRuns(
              text = text,
              minLatinRunWords = MIN_LATIN_WORDS_FOR_KOKORO_SPLIT,
            )
          val blendHasBothScripts =
            blendRuns.any { it.isDevanagari } && blendRuns.any { !it.isDevanagari }
          if (blendHasBothScripts) {
            val primarySid = blendComponents.first().first
            val unifiedIpa =
              KokoroOrtEngine.buildUnifiedMixedIpa(
                runs = blendRuns,
                supportedCodepoints = ttsWrapper.supportedTokenCodepoints,
                englishLexicon = ttsWrapper.englishLexicon,
                speechBooks = ttsWrapper.speechBooks ?: speechBooks,
                englishLanguageTag =
                  KokoroOrtEngine.resolveEnglishLanguageTag(primarySid, ttsWrapper.numSpeakers),
                userCustomLayer = userIpaLayer,
                normalizeRun = { run ->
                  if (run.isDevanagari) {
                    SpokenTextNormalizer.normalize(run.text)
                  } else {
                    prepareForSynthesis(run.text, padShortStandalone = false)
                  }
                },
              )
            if (unifiedIpa.isNotEmpty()) {
              val codepoints = unifiedIpa.codePoints().toArray()
              val blendPcm =
                ttsWrapper.synthesizePhonemesWithStyle(
                  codepoints = codepoints,
                  hiSpeakerId = primarySid,
                  blendComponents = blendComponents,
                  traceBlendKey = effectiveBlendKey,
                  speed = KokoroOrtEngine.KOKORO_SPEED,
                  traceChunkIndex = index,
                  traceRawText = rawText,
                  traceNormalizedText = unifiedIpa,
                )
              if (blendPcm != null && blendPcm.isNotEmpty()) {
                if (SessionTraceLogger.isEnabled) {
                  SessionTraceLogger.tts(
                    chunkIndex = index,
                    voiceId = effectiveBlendKey,
                    style = null,
                    speed = KokoroOrtEngine.KOKORO_SPEED,
                    lang = "hi_en",
                    rawText = rawText,
                    normalizedText = unifiedIpa,
                    droppedChars = "",
                    tokenCount = codepoints.size,
                    threads = null,
                    synthMs = 0L,
                    audioMs = (blendPcm.size.toLong() * 1000L) / sampleRate.coerceAtLeast(1),
                    rtf = null,
                    cacheStatus = "mixed_mode=ACTIVE_BLEND blend=$effectiveBlendKey unifiedCall=true",
                    event = "mixed_mode",
                  )
                }
                return listOf(AudioDspProcessor.PcmSegment(pcm = blendPcm, pauseBeforeMs = 0L))
              }
            }
          } else {
            val normalizedHi = SpokenTextNormalizer.normalize(text).ifEmpty { text }
            val blendPcm =
              ttsWrapper.synthesizePcmWithBlend(
                text = normalizedHi,
                languageHint = "hi",
                components = blendComponents,
                speed = KokoroOrtEngine.KOKORO_SPEED,
                traceBlendKey = effectiveBlendKey,
                traceChunkIndex = index,
                traceRawText = rawText,
                userCustomLayer = userIpaLayer,
              )
            if (blendPcm != null && blendPcm.isNotEmpty()) {
              return listOf(AudioDspProcessor.PcmSegment(pcm = blendPcm, pauseBeforeMs = 0L))
            }
          }
        }
      }
    }

    if (!hasDevanagari) {
      val safeFallbackSid =
        if (effectiveBlendKey != null) {
          KokoroVoiceCatalog.primarySpeakerIdForBlend(effectiveBlendKey, ttsWrapper.numSpeakers)
        } else {
          speakerId
        }
      val pcm =
        ttsWrapper.synthesizePcm(
          text,
          speed = 1.0f,
          speakerId = safeFallbackSid,
          traceChunkIndex = index,
          traceRawText = rawText,
          userCustomLayer = userIpaLayer,
        ) ?: return emptyList()
      return listOf(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = 0L))
    }

    if (!useSystemHindi && !ttsWrapper.supportsHindiKokoro) {
      return emptyList()
    }

    val runs =
      if (useSystemHindi) {
        // Keep mixed Hindi + English sentences in one smooth hi-IN call when System Hindi is active.
        listOf(HindiDevanagariG2p.LanguageRun(text = text, isDevanagari = true))
      } else {
        HindiDevanagariG2p.splitHinglishRuns(
          text = text,
          minLatinRunWords = MIN_LATIN_WORDS_FOR_KOKORO_SPLIT,
        )
      }
    if (runs.isEmpty()) return emptyList()
    val isMultiRun = runs.size > 1

    val hindiSid =
      if (speakerId in 31..34) speakerId else KokoroOrtEngine.DEFAULT_HINDI_SPEAKER_ID
    val pairedEnSid = pairEnglishVoiceForHindi(hindiSid, speakerId)
    val supported = ttsWrapper.supportedTokenCodepoints
    val hasBothScripts = runs.any { it.isDevanagari } && runs.any { !it.isDevanagari }
    val decision =
      resolveMixedRoutingDecision(
        useSystemHindi = useSystemHindi,
        hasBothScripts = hasBothScripts,
        effectiveBlendKey = effectiveBlendKey,
        mixedVoiceMode = mixedVoiceMode,
        runs = runs,
      )
    val useUnifiedMixed =
      !useSystemHindi &&
        hasBothScripts &&
        (decision == MixedRoutingDecision.UNIFIED_HINDI ||
          decision == MixedRoutingDecision.BLENDED ||
          decision == MixedRoutingDecision.SEPARATE_COLLAPSED)

    // Unified single-ORT-call path for mixed Hindi + English (UNIFIED_HINDI, BLENDED 60/40, or collapsed short connectors)
    if (useUnifiedMixed) {
      val unifiedIpa =
        KokoroOrtEngine.buildUnifiedMixedIpa(
          runs = runs,
          supportedCodepoints = supported,
          englishLexicon = ttsWrapper.englishLexicon,
          speechBooks = ttsWrapper.speechBooks ?: speechBooks,
          englishLanguageTag = KokoroOrtEngine.resolveEnglishLanguageTag(pairedEnSid, ttsWrapper.numSpeakers),
          userCustomLayer = userIpaLayer,
          normalizeRun = { run ->
            if (run.isDevanagari) {
              SpokenTextNormalizer.normalize(run.text)
            } else {
              prepareForSynthesis(run.text, padShortStandalone = false)
            }
          },
        )
      if (unifiedIpa.isNotEmpty()) {
        val codepoints = unifiedIpa.codePoints().toArray()
        val isBlended = decision == MixedRoutingDecision.BLENDED
        val pcm =
          ttsWrapper.synthesizePhonemesWithStyle(
            codepoints = codepoints,
            hiSpeakerId = hindiSid,
            enSpeakerId = if (isBlended) pairedEnSid else null,
            blendEnabled = isBlended,
            traceChunkIndex = index,
            traceRawText = rawText,
            traceNormalizedText = unifiedIpa,
          )
        if (pcm != null && pcm.isNotEmpty()) {
          if (SessionTraceLogger.isEnabled) {
            SessionTraceLogger.tts(
              chunkIndex = index,
              voiceId = if (isBlended) "blend:$hindiSid+$pairedEnSid" else "sid:$hindiSid",
              style = null,
              speed = null,
              lang = "hi_en",
              rawText = rawText,
              normalizedText = unifiedIpa,
              droppedChars = "",
              tokenCount = codepoints.size,
              threads = null,
              synthMs = 0L,
              audioMs = (pcm.size.toLong() * 1000L) / sampleRate.coerceAtLeast(1),
              rtf = null,
              cacheStatus = "mixed_mode=${decision.name} hiVoice=$hindiSid enVoice=$pairedEnSid unifiedCall=true",
              event = "mixed_mode",
            )
          }
          return listOf(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = 0L))
        }
      }
      // Graceful fallback to SEPARATE if blended vector missing/mismatched or unified synthesis failed.
    }

    if (!useSystemHindi && hasBothScripts && SessionTraceLogger.isEnabled) {
      SessionTraceLogger.tts(
        chunkIndex = index,
        voiceId = "hi:$hindiSid+en:$pairedEnSid",
        style = null,
        speed = null,
        lang = "hi_en",
        rawText = rawText,
        normalizedText = "",
        droppedChars = "",
        tokenCount = 0,
        threads = null,
        synthMs = 0L,
        audioMs = 0L,
        rtf = null,
        cacheStatus = "mixed_mode=SEPARATE hiVoice=$hindiSid enVoice=$pairedEnSid unifiedCall=false",
        event = "mixed_mode",
      )
    }

    val segments = mutableListOf<AudioDspProcessor.PcmSegment>()
    var prevWasDevanagari: Boolean? = null

    for ((runIdx, run) in runs.withIndex()) {
      if (!isSessionActive(sessionId)) return emptyList()
      val traceRunRaw = if (!isMultiRun) rawText else run.text
      if (run.isDevanagari) {
        if (useSystemHindi) {
          // Pass clean Devanagari/Hinglish directly to Android hi-IN TTS as one natural phrase.
          val cleanRun = SpokenTextNormalizer.cleanForSystemTts(run.text)
          val voiceOverride = pickSystemHindiVoice(speakerId, genderHint)
          val synthStartMs = System.currentTimeMillis()
          val pcm =
            synthesizeAndroidTtsPcm(
              text = cleanRun.ifEmpty { run.text },
              locale = HINDI_INDIA_LOCALE,
              voiceOverride = voiceOverride,
              index = index * 10 + runIdx,
              targetSampleRate = sampleRate,
              sessionId = sessionId,
              isSessionActive = isSessionActive,
              padShortStandalone = !isMultiRun,
            ) ?: continue
          if (SessionTraceLogger.isEnabled) {
            val audioMs = (pcm.size.toLong() * 1000L) / sampleRate.coerceAtLeast(1)
            SessionTraceLogger.tts(
              chunkIndex = index,
              voiceId = voiceOverride?.name ?: "sys:hi-IN",
              style = null,
              speed = null,
              lang = "hi-IN",
              rawText = traceRunRaw,
              normalizedText = cleanRun.ifEmpty { run.text },
              droppedChars = "",
              tokenCount = 0,
              threads = null,
              synthMs = (System.currentTimeMillis() - synthStartMs).coerceAtLeast(0L),
              audioMs = audioMs,
              rtf = null,
              cacheStatus = "system_tts",
              event = "synth_sys",
            )
          }
          val pauseBefore =
            when {
              segments.isEmpty() -> 0L
              prevWasDevanagari == false -> 40L
              else -> 25L
            }
          segments.add(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = pauseBefore))
          prevWasDevanagari = true
        } else {
          // Reserve ICU MessageFormat Hindi spellout strictly for Kokoro Hindi Beta.
          val normalizedRun = SpokenTextNormalizer.normalize(run.text)
          val activeBooks = ttsWrapper.speechBooks ?: speechBooks
          val embeddedEnResolver =
            if (activeBooks != null && activeBooks.hasAnyLoadedData) {
              KokoroOrtEngine.buildEmbeddedEnglishResolver(
                books = activeBooks,
                englishLanguageTag = KokoroOrtEngine.resolveEnglishLanguageTag(pairedEnSid, ttsWrapper.numSpeakers),
                supportedCodepoints = supported,
                userCustomLayer = userIpaLayer,
              )
            } else {
              null
            }
          val phonemeChunks =
            HindiDevanagariG2p.phonemizeToChunks(
              text = normalizedRun,
              supportedCodepoints = supported,
              englishLexicon = ttsWrapper.englishLexicon,
              englishWordToIpa = embeddedEnResolver,
            )
          for (chunkPoints in phonemeChunks) {
            if (!isSessionActive(sessionId)) return emptyList()
            val hindiSpeed =
              if (hasBothScripts) KOKORO_HINDI_PAIRED_SPEED else KokoroOrtEngine.KOKORO_SPEED
            val pcm =
              ttsWrapper.synthesizePhonemes(
                codepoints = chunkPoints,
                speakerId = hindiSid,
                speed = hindiSpeed,
                traceChunkIndex = index,
                traceRawText = traceRunRaw,
                traceNormalizedText = normalizedRun,
                traceSpeed = if (hasBothScripts) hindiSpeed else null,
              ) ?: continue
            val pauseBefore =
              when {
                segments.isEmpty() -> 0L
                prevWasDevanagari == false -> 40L
                else -> 25L
              }
            segments.add(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = pauseBefore))
            prevWasDevanagari = true
          }
        }
      } else {
        val preparedEnglish = prepareForSynthesis(run.text, padShortStandalone = !isMultiRun)
        if (preparedEnglish.isEmpty()) continue
        val enSid = if (hasBothScripts) pairedEnSid else speakerId
        val pcm =
          ttsWrapper.synthesizePcm(
            preparedEnglish,
            speed = 1.0f,
            speakerId = enSid,
            traceChunkIndex = index,
            traceRawText = traceRunRaw,
            userCustomLayer = userIpaLayer,
          ) ?: continue
        val pauseBefore = if (segments.isEmpty()) 0L else 40L
        segments.add(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = pauseBefore))
        prevWasDevanagari = false
      }
    }
    return if (normalizeSubRuns && segments.size > 1) {
      matchRmsAndCrossfade(segments, sampleRate)
    } else {
      segments
    }
  }

  private fun pairEnglishVoiceForHindi(hindiSid: Int, requestedSpeakerId: Int): Int {
    val hindiIsMale = hindiSid == 33 || hindiSid == 34
    val requestedMeta = KokoroVoiceCatalog.voiceFor(requestedSpeakerId, ttsWrapper.numSpeakers)
    val requestedIsEnglish =
      requestedMeta != null &&
        requestedMeta.group in setOf(
          KokoroVoiceGroup.US_FEMALE,
          KokoroVoiceGroup.US_MALE,
          KokoroVoiceGroup.UK_FEMALE,
          KokoroVoiceGroup.UK_MALE,
        )
    if (requestedIsEnglish) {
      val requestedIsMale = requestedMeta.gender.startsWith("M", ignoreCase = true)
      if (requestedIsMale == hindiIsMale) return requestedSpeakerId
    }
    return if (hindiIsMale) {
      KokoroOrtEngine.DEFAULT_ENGLISH_BLEND_MALE_ID
    } else {
      KokoroOrtEngine.DEFAULT_ENGLISH_BLEND_FEMALE_ID
    }
  }

  /**
   * Trims excessive leading/trailing near-silence on mixed sub-spans, gently matches RMS loudness
   * across spans (capped safely against clipping), and applies ~11ms linear splice edge fades.
   */
  internal fun matchRmsAndCrossfade(
    segments: List<AudioDspProcessor.PcmSegment>,
    sampleRate: Int,
  ): List<AudioDspProcessor.PcmSegment> {
    if (segments.size <= 1) return segments
    val safeRate = sampleRate.coerceAtLeast(8000)
    val fadeSamples = (safeRate * 11) / 1000
    val trimmed =
      segments.map { seg ->
        AudioDspProcessor.PcmSegment(
          pcm = trimSubSpanSilence(seg.pcm, safeRate),
          pauseBeforeMs = seg.pauseBeforeMs,
        )
      }

    val targetRms = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO * 32767.0
    val activeThreshold = SUB_SPAN_SILENCE_THRESHOLD.toDouble()

    return trimmed.map { seg ->
      val pcm = seg.pcm
      if (pcm.isEmpty()) return@map seg
      var sum = 0.0
      for (s in pcm) {
        sum += s.toDouble()
      }
      val mean = sum / pcm.size
      val dcOffset =
        if (abs(mean) / 32768.0 >= AudioDspProcessor.DC_OFFSET_THRESHOLD) mean else 0.0

      var sumSqAll = 0.0
      var sumSqActive = 0.0
      var activeCount = 0
      var peakAbs = 0.0
      for (s in pcm) {
        val d = s.toDouble() - dcOffset
        val sq = d * d
        sumSqAll += sq
        val a = abs(d)
        if (a >= activeThreshold) {
          sumSqActive += sq
          activeCount++
        }
        if (a > peakAbs) peakAbs = a
      }
      val segRms =
        if (activeCount > 0) sqrt(sumSqActive / activeCount) else sqrt(sumSqAll / pcm.size)
      val rawGain =
        if (segRms > 50.0) {
          (targetRms / segRms)
            .toFloat()
            .coerceIn(0.45f, AudioDspProcessor.MAX_UPWARD_GAIN.toFloat())
        } else {
          1.0f
        }
      // Peak-safe linear headroom cap: never push waveform peaks above MAX_PEAK (-4.0 dBFS).
      val peakNorm = (peakAbs / 32767.0).toFloat()
      val gain =
        if (peakNorm > 0f && rawGain * peakNorm > AudioDspProcessor.MAX_PEAK) {
          AudioDspProcessor.MAX_PEAK / peakNorm
        } else {
          rawGain
        }
      val out = ShortArray(pcm.size)
      val edgeFade = minOf(fadeSamples, pcm.size / 2)
      for (i in pcm.indices) {
        var fade = 1.0f
        if (edgeFade > 0) {
          if (i < edgeFade) {
            val t = i.toDouble() / edgeFade.toDouble()
            fade = (0.5 * (1.0 - cos(PI * t))).toFloat()
          } else if (i >= pcm.size - edgeFade) {
            val t = (pcm.size - 1 - i).toDouble() / edgeFade.toDouble()
            fade = (0.5 * (1.0 - cos(PI * t))).toFloat()
          }
        }
        val centered = (pcm[i].toDouble() - dcOffset).toFloat()
        val scaled = centered * gain * fade
        out[i] =
          scaled
            .roundToInt()
            .coerceIn(-AudioDspProcessor.MAX_PEAK_SHORT, AudioDspProcessor.MAX_PEAK_SHORT)
            .toShort()
      }
      AudioDspProcessor.PcmSegment(pcm = out, pauseBeforeMs = seg.pauseBeforeMs)
    }
  }

  private suspend fun synthesizeViaHybridOrKokoro(
    chunk: SpeechChunk,
    preparedText: String,
    rawText: String = preparedText,
    index: Int,
    targetFile: File,
    tmpFile: File,
    speakerId: Int,
    genderHint: CastGenderHint,
    postPauseMsOverride: Long?,
    forceKokoroHindi: Boolean,
    blendKeyOverride: String? = null,
    sessionId: Long,
    isSessionActive: (Long) -> Boolean,
  ): File? {
    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(preparedText)
    val useSystemHindi =
      blendKeyOverride == null &&
        hasDevanagari &&
        !shouldUseKokoroForHindi(forceKokoroHindi = forceKokoroHindi)
    if (hasDevanagari && !useSystemHindi && !ttsWrapper.supportsHindiKokoro) {
      return null
    }
    return try {
      val sampleRate = ttsWrapper.sampleRate.coerceAtLeast(8000)
      val segments =
        synthesizeTextRuns(
          text = preparedText,
          rawText = rawText,
          speakerId = speakerId,
          genderHint = genderHint,
          sampleRate = sampleRate,
          index = index,
          forceKokoroHindi = forceKokoroHindi,
          blendKeyOverride = blendKeyOverride,
          sessionId = sessionId,
          isSessionActive = isSessionActive,
        )
      if (!isSessionActive(sessionId) || segments.isEmpty()) return null

      if (segments.size == 1) {
        AudioDspProcessor.writeNormalizedFadedWav(
          target = tmpFile,
          pcm = segments[0].pcm,
          sampleRate = sampleRate,
          prePauseMs = chunk.prePauseMs,
          postPauseMs = postPauseMsOverride ?: chunk.postPauseMs,
        )
      } else {
        AudioDspProcessor.writeMultiSegmentWav(
          target = tmpFile,
          segments = segments,
          sampleRate = sampleRate,
          prePauseMs = chunk.prePauseMs,
          postPauseMs = postPauseMsOverride ?: chunk.postPauseMs,
          applyInlineDsp = false,
        )
      }

      if (!isSessionActive(sessionId)) {
        runCatching { tmpFile.delete() }
        return null
      }
      if (tmpFile.renameTo(targetFile) || tmpFile.copyTo(targetFile, overwrite = true).also { tmpFile.delete() }.exists()) {
        targetFile
      } else {
        null
      }
    } catch (t: Throwable) {
      if (BuildConfig.DEBUG) Log.w(TAG, "Hybrid/Kokoro synthesis failed at idx=$index: ${t::class.simpleName}")
      SessionTraceLogger.error("Tts", t, detail = "hybrid_or_kokoro_idx=$index")
      runCatching { tmpFile.delete() }
      null
    }
  }

  private fun sessionTempDir(sessionId: Long): File =
    File(ttsCacheDir, "${AudioSynthesisQueue.SESSION_DIR_PREFIX}$sessionId").apply { mkdirs() }

  private suspend fun synthesizeAndroidTtsPcm(
    text: String,
    locale: Locale,
    voiceOverride: Voice?,
    index: Int,
    targetSampleRate: Int,
    sessionId: Long,
    isSessionActive: (Long) -> Boolean,
    padShortStandalone: Boolean = true,
  ): ShortArray? {
    if (!isSessionActive(sessionId)) return null
    val prepared = prepareForSynthesis(text, padShortStandalone = padShortStandalone)
    if (prepared.isEmpty()) return null
    val rawTtsFile = File(sessionTempDir(sessionId), "raw_${sessionId}_${System.nanoTime()}_$index.wav")
    return try {
      val ok =
        synthesizeToRawAndroidWav(
          preparedText = prepared,
          locale = locale,
          voiceOverride = voiceOverride,
          rawTtsFile = rawTtsFile,
          index = index,
          sessionId = sessionId,
          isSessionActive = isSessionActive,
        )
      if (!ok || !isSessionActive(sessionId)) {
        runCatching { rawTtsFile.delete() }
        return null
      }
      val pcmData = AudioDspProcessor.readPcmFromWav(rawTtsFile)
      runCatching { rawTtsFile.delete() }
      if (pcmData == null || pcmData.pcm.isEmpty()) return null
      AudioDspProcessor.resamplePcm(
        pcmData = pcmData.pcm,
        sourceSampleRate = pcmData.sampleRate,
        targetSampleRate = targetSampleRate,
      )
    } catch (t: Throwable) {
      if (BuildConfig.DEBUG) Log.w(TAG, "Android TTS PCM synthesis failed at idx=$index: ${t::class.simpleName}")
      SessionTraceLogger.error("Tts", t, detail = "android_tts_pcm_idx=$index")
      runCatching { rawTtsFile.delete() }
      null
    }
  }

  private suspend fun synthesizeViaAndroidTts(
    chunk: SpeechChunk,
    preparedText: String,
    index: Int,
    targetFile: File,
    tmpFile: File,
    postPauseMsOverride: Long?,
    localeOverride: Locale? = null,
    voiceOverride: Voice? = null,
    sessionId: Long = 0L,
    isSessionActive: (Long) -> Boolean = { true },
  ): File? {
    if (!isSessionActive(sessionId)) return null
    val rawTtsFile = File(sessionTempDir(sessionId), "raw_${sessionId}_${System.nanoTime()}_$index.wav")
    val locale =
      localeOverride
        ?: when (chunk.script) {
          ScriptType.DEVANAGARI -> HINDI_INDIA_LOCALE
          else -> Locale.US
        }

    return try {
      val ok =
        synthesizeToRawAndroidWav(
          preparedText = preparedText,
          locale = locale,
          voiceOverride = voiceOverride,
          rawTtsFile = rawTtsFile,
          index = index,
          sessionId = sessionId,
          isSessionActive = isSessionActive,
        )
      if (!ok || !isSessionActive(sessionId)) {
        runCatching { rawTtsFile.delete() }
        return null
      }

      // Stream PCM from Android TTS WAV, then write normalized + 5ms-faded WAV in a single buffered pass.
      val pcmData = AudioDspProcessor.readPcmFromWav(rawTtsFile)
      runCatching { rawTtsFile.delete() }
      if (pcmData != null && pcmData.pcm.isNotEmpty()) {
        AudioDspProcessor.writeNormalizedFadedWav(
          target = tmpFile,
          pcm = pcmData.pcm,
          sampleRate = pcmData.sampleRate,
          prePauseMs = chunk.prePauseMs,
          postPauseMs = postPauseMsOverride ?: chunk.postPauseMs,
        )

        if (!isSessionActive(sessionId)) {
          runCatching { tmpFile.delete() }
          return null
        }

        if (tmpFile.renameTo(targetFile) || tmpFile.copyTo(targetFile, overwrite = true).also { tmpFile.delete() }.exists()) {
          targetFile
        } else {
          null
        }
      } else {
        null
      }
    } catch (t: Throwable) {
      if (BuildConfig.DEBUG) Log.w(TAG, "Android TTS WAV synthesis failed at idx=$index: ${t::class.simpleName}")
      SessionTraceLogger.error("Tts", t, detail = "android_tts_wav_idx=$index")
      runCatching { rawTtsFile.delete() }
      runCatching { tmpFile.delete() }
      null
    }
  }

  private suspend fun synthesizeToRawAndroidWav(
    preparedText: String,
    locale: Locale,
    voiceOverride: Voice?,
    rawTtsFile: File,
    index: Int,
    sessionId: Long,
    isSessionActive: (Long) -> Boolean,
  ): Boolean {
    // Wait briefly (up to 1200ms) if TTS is still initializing on app start
    var waitedMs = 0
    while (!isTtsReady.get() && !isTtsFailed.get() && waitedMs < 1200) {
      if (!isSessionActive(sessionId)) return false
      delay(50)
      waitedMs += 50
    }
    if (!isTtsReady.get() || !isSessionActive(sessionId)) return false
    val tts = textToSpeech ?: return false

    return systemTtsMutex.withLock {
      val expectedGen = synthesisGeneration.get()
      if (!isSessionActive(sessionId)) return@withLock false
      val utteranceId = "tts_${sessionId}_${UUID.randomUUID()}_$index"
      val deferred = CompletableDeferred<Boolean>()
      pendingUtterances[utteranceId] = deferred

      try {
        val status =
          synchronized(ttsControlLock) {
            if (!isSessionActive(sessionId) || synthesisGeneration.get() != expectedGen) {
              return@synchronized TextToSpeech.STOPPED
            }
            // Keep TTS speech rate at 1.0x so ExoPlayer handles dynamic pitch-corrected speed cleanly.
            runCatching {
              if (voiceOverride != null) {
                tts.voice = voiceOverride
              } else {
                tts.language = locale
              }
              tts.setSpeechRate(1.0f)
            }.onFailure { t ->
              if (BuildConfig.DEBUG) Log.w(TAG, "Android TTS voice/rate config failed: ${t::class.simpleName}")
            }
            val params = Bundle().apply {
              putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            runCatching {
              tts.synthesizeToFile(preparedText, params, rawTtsFile, utteranceId)
            }.onFailure { t ->
              if (BuildConfig.DEBUG) Log.w(TAG, "Android TTS synthesizeToFile threw: ${t::class.simpleName}")
            }.getOrDefault(TextToSpeech.ERROR)
          }

        if (status != TextToSpeech.SUCCESS) {
          pendingUtterances.remove(utteranceId)
          runCatching { rawTtsFile.delete() }
          return@withLock false
        }

        val completed = withTimeoutOrNull(5000L) {
          deferred.await()
        } ?: false
        pendingUtterances.remove(utteranceId)
        val valid =
          completed &&
            isSessionActive(sessionId) &&
            synthesisGeneration.get() == expectedGen &&
            rawTtsFile.isFile &&
            rawTtsFile.length() > 44L
        if (!valid) {
          runCatching { rawTtsFile.delete() }
        }
        valid
      } catch (t: Throwable) {
        if (BuildConfig.DEBUG) Log.w(TAG, "Android TTS raw wait failed at idx=$index: ${t::class.simpleName}")
        SessionTraceLogger.error("Tts", t, detail = "android_tts_raw_idx=$index")
        pendingUtterances.remove(utteranceId)
        runCatching { rawTtsFile.delete() }
        false
      }
    }
  }

  /**
   * Selects an installed offline `hi-IN` system voice using gender hints (so Full Cast Hindi
   * alternates cleanly across distinct male/female Indian voices when available).
   */
  private fun pickSystemHindiVoice(speakerId: Int, genderHint: CastGenderHint): Voice? {
    val voices = offlineHindiVoices
    if (voices.isEmpty()) return null
    if (voices.size == 1) return voices[0]

    val femaleVoices = voices.filter { isLikelyFemaleHindiVoice(it) }
    val maleVoices = voices.filter { isLikelyMaleHindiVoice(it) }

    return when (genderHint) {
      CastGenderHint.FEMALE ->
        femaleVoices.firstOrNull() ?: voices[0]
      CastGenderHint.MALE ->
        maleVoices.firstOrNull() ?: voices[voices.lastIndex]
      CastGenderHint.NEUTRAL ->
        voices[speakerId.coerceAtLeast(0) % voices.size]
    }
  }

  private fun isLikelyFemaleHindiVoice(voice: Voice): Boolean {
    val name = voice.name.lowercase(Locale.ROOT)
    val featureText = voice.features.orEmpty().joinToString(" ").lowercase(Locale.ROOT)
    val combined = "$name $featureText"
    if (combined.contains("female") || combined.contains("woman")) return true
    return GOOGLE_HI_FEMALE_TOKENS.any { name.contains(it) }
  }

  private fun isLikelyMaleHindiVoice(voice: Voice): Boolean {
    val name = voice.name.lowercase(Locale.ROOT)
    val featureText = voice.features.orEmpty().joinToString(" ").lowercase(Locale.ROOT)
    val combined = "$name $featureText"
    if (combined.contains("female") || combined.contains("woman")) return false
    if (combined.contains("male") || combined.contains("man")) return true
    return GOOGLE_HI_MALE_TOKENS.any { name.contains(it) }
  }

  internal enum class MixedRoutingDecision {
    SYSTEM_HINDI,
    ACTIVE_BLEND,
    UNIFIED_HINDI,
    BLENDED,
    SEPARATE_COLLAPSED,
    SEPARATE,
  }

  companion object {
    private const val TAG = "VoiceEngineRouter"
    val HINDI_INDIA_LOCALE: Locale = Locale.forLanguageTag("hi-IN")
    const val MIN_LATIN_WORDS_FOR_KOKORO_SPLIT = 2
    const val MAX_DEVANAGARI_CONNECTOR_WORDS = 2
    const val KOKORO_HINDI_PAIRED_SPEED = 1.0f
    const val SUB_SPAN_SILENCE_MARGIN_MS = 50
    const val SUB_SPAN_SILENCE_THRESHOLD = 96 // ~-50.7 dBFS so unvoiced s/sh/f/k/t tails survive
    const val SUB_SPAN_TRIM_FADE_MS = 7

    /** Returns true when a mixed sentence has short Devanagari connector spans (<= 2 words) that would trigger 1-word Kokoro padding ping-pong. */
    internal fun hasShortDevanagariConnector(
      runs: List<HindiDevanagariG2p.LanguageRun>,
      maxConnectorWords: Int = MAX_DEVANAGARI_CONNECTOR_WORDS,
    ): Boolean {
      if (runs.size < 2) return false
      val hasDeva = runs.any { it.isDevanagari }
      val hasLatin = runs.any { !it.isDevanagari }
      if (!hasDeva || !hasLatin) return false
      return runs.withIndex().any { (idx, run) ->
        if (!run.isDevanagari) return@any false
        val flankedByLatin =
          idx > 0 && idx < runs.lastIndex && !runs[idx - 1].isDevanagari && !runs[idx + 1].isDevanagari
        if (!flankedByLatin) return@any false
        val wordCount =
          run.text.trim().split(Regex("""\s+""")).count { token ->
            HindiDevanagariG2p.containsDevanagari(token)
          }
        wordCount in 1..maxConnectorWords
      }
    }

    /** Pure routing decision for mixed Devanagari + Latin text so active blends and short connectors stay on one coherent ORT call. */
    internal fun resolveMixedRoutingDecision(
      useSystemHindi: Boolean,
      hasBothScripts: Boolean,
      effectiveBlendKey: String?,
      mixedVoiceMode: MixedVoiceMode,
      runs: List<HindiDevanagariG2p.LanguageRun>,
    ): MixedRoutingDecision =
      when {
        useSystemHindi -> MixedRoutingDecision.SYSTEM_HINDI
        !effectiveBlendKey.isNullOrBlank() -> MixedRoutingDecision.ACTIVE_BLEND
        !hasBothScripts -> MixedRoutingDecision.SEPARATE
        mixedVoiceMode == MixedVoiceMode.BLENDED -> MixedRoutingDecision.BLENDED
        mixedVoiceMode == MixedVoiceMode.UNIFIED_HINDI -> MixedRoutingDecision.UNIFIED_HINDI
        hasShortDevanagariConnector(runs) -> MixedRoutingDecision.SEPARATE_COLLAPSED
        else -> MixedRoutingDecision.SEPARATE
      }

    /** Returns the active blend key unless overridden or disabled for a Full Cast dialogue character slot. */
    internal fun resolveEffectiveBlendKey(
      activeBlendKey: String?,
      blendKeyOverride: String? = null,
      allowActiveBlend: Boolean = true,
    ): String? = blendKeyOverride ?: if (allowActiveBlend) activeBlendKey else null

    /**
     * Trims excessive leading/trailing near-silence on synthesized sub-spans while preserving
     * a soft [marginMs] edge margin (~50 ms) and applying a smooth raised-cosine fade (~7 ms)
     * at the cut edges to prevent step clicks. Returns [pcm] unchanged if empty or all-silent.
     */
    internal fun trimSubSpanSilence(
      pcm: ShortArray,
      sampleRate: Int,
      marginMs: Int = SUB_SPAN_SILENCE_MARGIN_MS,
      threshold: Int = SUB_SPAN_SILENCE_THRESHOLD,
      fadeMs: Int = SUB_SPAN_TRIM_FADE_MS,
    ): ShortArray {
      if (pcm.isEmpty()) return pcm
      val safeRate = sampleRate.coerceAtLeast(8000)
      val marginSamples = (safeRate * marginMs.coerceAtLeast(0)) / 1000
      val safeThreshold = threshold.coerceAtLeast(1)
      var first = 0
      while (first < pcm.size && abs(pcm[first].toInt()) < safeThreshold) first++
      var last = pcm.size - 1
      while (last > first && abs(pcm[last].toInt()) < safeThreshold) last--
      if (first >= last) return pcm
      val start = (first - marginSamples).coerceAtLeast(0)
      val end = (last + marginSamples + 1).coerceAtMost(pcm.size)
      val wasTrimmed = start != 0 || end != pcm.size
      val needsEdgeFade = wasTrimmed || abs(pcm[start].toInt()) > 16 || abs(pcm[end - 1].toInt()) > 16
      if (!needsEdgeFade) return pcm
      val out = pcm.copyOfRange(start, end)
      val fadeSamples = minOf((safeRate * fadeMs.coerceAtLeast(0)) / 1000, out.size / 2)
      if (fadeSamples > 0) {
        val lastIdx = out.size - 1
        for (i in 0 until fadeSamples) {
          val t = i.toDouble() / fadeSamples.toDouble()
          val gain = 0.5 * (1.0 - cos(PI * t))
          out[i] = (out[i] * gain).roundToInt().toShort()
          out[lastIdx - i] = (out[lastIdx - i] * gain).roundToInt().toShort()
        }
      }
      return out
    }

    private val markdownHeadingPrefixRegex = Regex("""^\s{0,3}#{1,6}\s+""")
    private val englishNeedsFullNormalizeRegex =
      Regex(
        """(?i)(?:\b(?:p\.a|e\.g|i\.e|w\.r\.t|a\.k\.a|et\s+al|etc|viz|esp|misc|vs|pvt|ltd|inc|corp|govt|est|assoc|univ|intl|ref|rev|min|max|avg|dr|mr|mrs|ms|prof|sr|jr|figs?|eqs?|vol|approx|dept|ch|sec|art|para|cl|nos?|pp?|rs|fy|yoy|qoq|mom)\b|\d+\s*(?:hrs?|mins?|secs?|yrs?|mos|km|cm|mm|kg|mg|ml|ft|lbs?|oz|mph|kcal|cal|kbps|mbps|gbps|kb|mb|gb|tb|ghz|mhz|khz|hz|kwh|kw|mw|mah|bps|g|m|l)\b|\*\*|https?://|www\.)""",
      )
    private val GOOGLE_HI_FEMALE_TOKENS = setOf("hia", "hic", "hie", "hin-a", "hin-c", "hin-e")
    private val GOOGLE_HI_MALE_TOKENS = setOf("hid", "hif", "hih", "hin-d", "hin-f", "hin-h")
  }

  fun generateFallbackSentenceWav(
    chunk: SpeechChunk,
    targetFile: File,
    sampleRate: Int = 24000,
    postPauseMsOverride: Long? = null,
  ): File {
    val words = chunk.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val wordDurationMs = (words.size * 320L).coerceIn(800L, 8000L)
    val charDurationMs = (chunk.text.length * 60L).coerceIn(800L, 8000L)
    val baseDurationMs = maxOf(wordDurationMs, charDurationMs)
    val totalDurationMs = baseDurationMs + chunk.prePauseMs + (postPauseMsOverride ?: chunk.postPauseMs)

    val silenceBytes = AudioDspProcessor.generateSilenceWav(totalDurationMs, sampleRate)
    targetFile.parentFile?.mkdirs()
    targetFile.writeBytes(silenceBytes)
    return targetFile
  }

  override fun close() {
    mainHandler.post {
      try {
        textToSpeech?.stop()
        textToSpeech?.shutdown()
      } catch (t: Throwable) {
        if (BuildConfig.DEBUG) Log.w(TAG, "Android TTS shutdown error: ${t::class.simpleName}")
      } finally {
        textToSpeech = null
        isTtsReady.set(false)
      }
    }
    ttsWrapper.release()
    if (BuildConfig.DEBUG) {
      DebugTtsBridge.getOrNull(context)?.releaseActiveExperimentalEngine()
    }
    pendingUtterances.clear()
  }
}
