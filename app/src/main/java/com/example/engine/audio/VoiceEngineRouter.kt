package com.example.engine.audio

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.example.data.HindiVoiceEngine
import com.example.engine.text.CastGenderHint
import com.example.engine.text.CastSegment
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.ScriptType
import com.example.engine.text.SpeechChunk
import com.example.engine.text.SpokenTextNormalizer
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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
  val ttsWrapper: SherpaTtsWrapper = SherpaTtsWrapper(),
) : Closeable {

  private val isTtsReady = AtomicBoolean(false)
  private val isTtsFailed = AtomicBoolean(false)
  private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
  private val systemTtsMutex = Mutex()
  private var textToSpeech: TextToSpeech? = null
  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile
  var hindiVoiceEngine: HindiVoiceEngine = HindiVoiceEngine.SYSTEM_HI_IN

  @Volatile
  private var offlineHindiVoices: List<Voice> = emptyList()

  private val _systemHindiVoiceStatus = MutableStateFlow(SystemHindiVoiceStatus())
  val systemHindiVoiceStatus: StateFlow<SystemHindiVoiceStatus> = _systemHindiVoiceStatus.asStateFlow()

  init {
    initializeAndroidTts()
  }

  private fun initializeAndroidTts() {
    mainHandler.post {
      try {
        val tts = TextToSpeech(context.applicationContext) { status ->
          if (status == TextToSpeech.SUCCESS) {
            setupTtsProgressListener()
            isTtsReady.set(true)
            refreshSystemHindiVoices()
          } else {
            isTtsFailed.set(true)
            _systemHindiVoiceStatus.value = SystemHindiVoiceStatus(isChecked = true)
          }
        }
        textToSpeech = tts
      } catch (_: Throwable) {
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
      .sortedBy { it.name }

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
  ): File = withContext(Dispatchers.IO) {
    val preparedText = prepareForSynthesis(chunk.text)
    if (preparedText.isEmpty()) {
      return@withContext generateFallbackSentenceWav(chunk, targetFile, postPauseMsOverride = postPauseMsOverride)
    }

    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(preparedText)
    val useSystemHindi = hasDevanagari && hindiVoiceEngine == HindiVoiceEngine.SYSTEM_HI_IN

    // 1. If ONNX model is ready, route pure English via Kokoro, and Devanagari/Hinglish via
    //    either Hybrid (Kokoro English + System hi-IN Hindi) or Kokoro Hindi Beta.
    if (hasOnnxModel()) {
      val file =
        synthesizeViaHybridOrKokoro(
          chunk = chunk,
          preparedText = preparedText,
          index = index,
          targetFile = targetFile,
          tmpFile = tmpFile,
          speakerId = speakerId,
          genderHint = genderHint,
          postPauseMsOverride = postPauseMsOverride,
          forceKokoroHindi = false,
        )
      if (file != null && file.isFile && file.length() > 44L) {
        return@withContext file
      }
    }

    // 2. Android OS built-in TextToSpeech fallback (also primary path for pure Hindi when SYSTEM_HI_IN is selected)
    val voiceOverride = if (useSystemHindi || hasDevanagari) pickSystemHindiVoice(speakerId, genderHint) else null
    val ttsFile =
      synthesizeViaAndroidTts(
        chunk = chunk,
        preparedText = preparedText,
        index = index,
        targetFile = targetFile,
        tmpFile = tmpFile,
        postPauseMsOverride = postPauseMsOverride,
        localeOverride = if (hasDevanagari) HINDI_INDIA_LOCALE else null,
        voiceOverride = voiceOverride,
      )
    if (ttsFile != null && ttsFile.isFile && ttsFile.length() > 44L) {
      return@withContext ttsFile
    }

    // 3. Fallback silence WAV so playback progress, highlighting, and controls NEVER freeze!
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
  ): File = withContext(Dispatchers.IO) {
    if (segments.isEmpty()) {
      return@withContext synthesizeChunk(chunk, index, targetFile, tmpFile, postPauseMsOverride = postPauseMsOverride)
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
      )
    }

    val targetSampleRate = if (hasOnnxModel()) ttsWrapper.sampleRate.coerceAtLeast(8000) else 24000
    val multiFile =
      try {
        val pcmSegments = mutableListOf<AudioDspProcessor.PcmSegment>()
        for ((segIdx, segment) in segments.withIndex()) {
          val prepared = prepareForSynthesis(segment.text)
          if (prepared.isEmpty()) continue
          val hasDevanagari = HindiDevanagariG2p.containsDevanagari(prepared)
          val synthesizedRuns =
            when {
              hasOnnxModel() ->
                synthesizeTextRuns(
                  text = prepared,
                  speakerId = segment.speakerId,
                  genderHint = segment.genderHint,
                  sampleRate = targetSampleRate,
                  index = index * 100 + segIdx,
                  forceKokoroHindi = false,
                )
              else -> {
                val voiceOverride =
                  if (hasDevanagari) pickSystemHindiVoice(segment.speakerId, segment.genderHint) else null
                val pcm =
                  synthesizeAndroidTtsPcm(
                    text = prepared,
                    locale = if (hasDevanagari) HINDI_INDIA_LOCALE else Locale.US,
                    voiceOverride = voiceOverride,
                    index = index * 100 + segIdx,
                    targetSampleRate = targetSampleRate,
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

        if (pcmSegments.isNotEmpty()) {
          AudioDspProcessor.writeMultiSegmentWav(
            target = tmpFile,
            segments = pcmSegments,
            sampleRate = targetSampleRate,
            prePauseMs = chunk.prePauseMs,
            postPauseMs = postPauseMsOverride ?: chunk.postPauseMs,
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
      } catch (_: Throwable) {
        runCatching { tmpFile.delete() }
        null
      }

    if (multiFile != null && multiFile.isFile && multiFile.length() > 44L) {
      return@withContext multiFile
    }

    // Fallback: synthesize entire parent chunk via single path so playback never breaks.
    synthesizeChunk(
      chunk = chunk,
      index = index,
      targetFile = targetFile,
      tmpFile = tmpFile,
      speakerId = segments.first().speakerId,
      postPauseMsOverride = postPauseMsOverride,
      genderHint = segments.first().genderHint,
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
    if (hasOnnxModel()) {
      val onnxFile =
        synthesizeViaHybridOrKokoro(
          chunk = chunk,
          preparedText = prepared,
          index = -1,
          targetFile = targetFile,
          tmpFile = tmpFile,
          speakerId = speakerId,
          genderHint = CastGenderHint.NEUTRAL,
          postPauseMsOverride = 120L,
          forceKokoroHindi = forceKokoro,
        )
      if (onnxFile != null && onnxFile.isFile && onnxFile.length() > 44L) {
        return@withContext onnxFile
      }
    }
    synthesizeViaAndroidTts(
      chunk = chunk,
      preparedText = prepared,
      index = -1,
      targetFile = targetFile,
      tmpFile = tmpFile,
      postPauseMsOverride = 120L,
      localeOverride = if (hasDevanagari) HINDI_INDIA_LOCALE else null,
      voiceOverride = if (hasDevanagari) pickSystemHindiVoice(speakerId, CastGenderHint.NEUTRAL) else null,
    )
  }

  private fun prepareForSynthesis(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    // Skip pure symbol fragments that cause int8 ONNX NaN artifacts.
    if (trimmed.none { it.isLetterOrDigit() }) return ""
    // Add trailing period to tiny 1–2 word headings/bullets so neural TTS terminates cleanly.
    val wordCount = trimmed.split(Regex("""\s+""")).count { it.isNotEmpty() }
    val endsPunct = trimmed.last() in charArrayOf('.', '!', '?', '।', '॥', ',', ';', ':')
    return if (wordCount <= 3 && !endsPunct) "$trimmed." else trimmed
  }

  /**
   * Splits mixed Hinglish text into Devanagari and English runs so English always renders via
   * Kokoro Studio AI while Devanagari renders via Indian System Hindi (default) or Kokoro Beta.
   */
  private suspend fun synthesizeTextRuns(
    text: String,
    speakerId: Int,
    genderHint: CastGenderHint,
    sampleRate: Int,
    index: Int,
    forceKokoroHindi: Boolean,
  ): List<AudioDspProcessor.PcmSegment> {
    if (!HindiDevanagariG2p.containsDevanagari(text)) {
      val pcm = ttsWrapper.synthesize(text, speed = 1.0f, speakerId = speakerId) ?: return emptyList()
      AudioDspProcessor.normalizeLoudness(pcm)
      AudioDspProcessor.applyBoundaryFade(pcm, sampleRate = sampleRate, fadeDurationMs = 5)
      return listOf(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = 0L))
    }

    val useSystemHindi = !forceKokoroHindi && hindiVoiceEngine == HindiVoiceEngine.SYSTEM_HI_IN
    if (!useSystemHindi && !ttsWrapper.supportsHindiKokoro) {
      return emptyList()
    }

    val runs = HindiDevanagariG2p.splitHinglishRuns(text)
    if (runs.isEmpty()) return emptyList()

    val hindiSid =
      if (speakerId in 31..34) speakerId else SherpaTtsWrapper.DEFAULT_HINDI_SPEAKER_ID
    val supported = ttsWrapper.supportedTokenCodepoints
    val segments = mutableListOf<AudioDspProcessor.PcmSegment>()
    var prevWasDevanagari: Boolean? = null

    for ((runIdx, run) in runs.withIndex()) {
      if (run.isDevanagari) {
        if (useSystemHindi) {
          val normalizedRun = SpokenTextNormalizer.normalize(run.text)
          val voiceOverride = pickSystemHindiVoice(speakerId, genderHint)
          val pcm =
            synthesizeAndroidTtsPcm(
              text = normalizedRun,
              locale = HINDI_INDIA_LOCALE,
              voiceOverride = voiceOverride,
              index = index * 10 + runIdx,
              targetSampleRate = sampleRate,
            ) ?: continue
          val pauseBefore =
            when {
              segments.isEmpty() -> 0L
              prevWasDevanagari == false -> 40L
              else -> 25L
            }
          segments.add(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = pauseBefore))
          prevWasDevanagari = true
        } else {
          val normalizedRun = SpokenTextNormalizer.normalize(run.text)
          val phonemeChunks =
            HindiDevanagariG2p.phonemizeToChunks(
              text = normalizedRun,
              supportedCodepoints = supported,
            )
          for (chunkPoints in phonemeChunks) {
            val pcm =
              ttsWrapper.synthesizePhonemes(
                codepoints = chunkPoints,
                speakerId = hindiSid,
                speed = 1.0f,
              ) ?: continue
            AudioDspProcessor.normalizeLoudness(pcm)
            AudioDspProcessor.applyBoundaryFade(pcm, sampleRate = sampleRate, fadeDurationMs = 5)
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
        val preparedEnglish = prepareForSynthesis(run.text)
        if (preparedEnglish.isEmpty()) continue
        val pcm =
          ttsWrapper.synthesize(preparedEnglish, speed = 1.0f, speakerId = speakerId) ?: continue
        AudioDspProcessor.normalizeLoudness(pcm)
        AudioDspProcessor.applyBoundaryFade(pcm, sampleRate = sampleRate, fadeDurationMs = 5)
        val pauseBefore = if (segments.isEmpty()) 0L else 40L
        segments.add(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = pauseBefore))
        prevWasDevanagari = false
      }
    }
    return segments
  }

  private suspend fun synthesizeViaHybridOrKokoro(
    chunk: SpeechChunk,
    preparedText: String,
    index: Int,
    targetFile: File,
    tmpFile: File,
    speakerId: Int,
    genderHint: CastGenderHint,
    postPauseMsOverride: Long?,
    forceKokoroHindi: Boolean,
  ): File? {
    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(preparedText)
    val useSystemHindi = hasDevanagari && !forceKokoroHindi && hindiVoiceEngine == HindiVoiceEngine.SYSTEM_HI_IN
    if (hasDevanagari && !useSystemHindi && !ttsWrapper.supportsHindiKokoro) {
      return null
    }
    return try {
      val sampleRate = ttsWrapper.sampleRate.coerceAtLeast(8000)
      val segments =
        synthesizeTextRuns(
          text = preparedText,
          speakerId = speakerId,
          genderHint = genderHint,
          sampleRate = sampleRate,
          index = index,
          forceKokoroHindi = forceKokoroHindi,
        )
      if (segments.isEmpty()) return null

      if (segments.size == 1) {
        AudioDspProcessor.writeWavWithPauses(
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
        )
      }

      if (tmpFile.renameTo(targetFile) || tmpFile.copyTo(targetFile, overwrite = true).also { tmpFile.delete() }.exists()) {
        targetFile
      } else {
        null
      }
    } catch (_: Throwable) {
      runCatching { tmpFile.delete() }
      null
    }
  }

  private suspend fun synthesizeAndroidTtsPcm(
    text: String,
    locale: Locale,
    voiceOverride: Voice?,
    index: Int,
    targetSampleRate: Int,
  ): ShortArray? {
    val prepared = prepareForSynthesis(text)
    if (prepared.isEmpty()) return null
    val rawTtsFile = File(context.cacheDir, "raw_tts_${System.nanoTime()}_$index.wav")
    return try {
      val ok =
        synthesizeToRawAndroidWav(
          preparedText = prepared,
          locale = locale,
          voiceOverride = voiceOverride,
          rawTtsFile = rawTtsFile,
          index = index,
        )
      if (!ok) {
        runCatching { rawTtsFile.delete() }
        return null
      }
      val pcmData = AudioDspProcessor.readPcmFromWav(rawTtsFile)
      runCatching { rawTtsFile.delete() }
      if (pcmData == null || pcmData.pcm.isEmpty()) return null
      val alignedPcm =
        AudioDspProcessor.resamplePcm(
          pcmData = pcmData.pcm,
          sourceSampleRate = pcmData.sampleRate,
          targetSampleRate = targetSampleRate,
        )
      AudioDspProcessor.normalizeLoudness(alignedPcm)
      AudioDspProcessor.applyBoundaryFade(
        alignedPcm,
        sampleRate = targetSampleRate,
        fadeDurationMs = 5,
      )
      alignedPcm
    } catch (_: Throwable) {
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
  ): File? {
    val rawTtsFile = File(context.cacheDir, "raw_tts_${System.nanoTime()}_$index.wav")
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
        )
      if (!ok) {
        runCatching { rawTtsFile.delete() }
        return null
      }

      // Read PCM from Android TTS WAV, apply loudness normalization and 5ms boundary fade
      val pcmData = AudioDspProcessor.readPcmFromWav(rawTtsFile)
      if (pcmData != null && pcmData.pcm.isNotEmpty()) {
        AudioDspProcessor.normalizeLoudness(pcmData.pcm)
        AudioDspProcessor.applyBoundaryFade(
          pcmData.pcm,
          sampleRate = pcmData.sampleRate,
          fadeDurationMs = 5,
        )

        AudioDspProcessor.writeWavWithPauses(
          target = tmpFile,
          pcm = pcmData.pcm,
          sampleRate = pcmData.sampleRate,
          prePauseMs = chunk.prePauseMs,
          postPauseMs = postPauseMsOverride ?: chunk.postPauseMs,
        )

        runCatching { rawTtsFile.delete() }

        if (tmpFile.renameTo(targetFile) || tmpFile.copyTo(targetFile, overwrite = true).also { tmpFile.delete() }.exists()) {
          targetFile
        } else {
          null
        }
      } else {
        // Fallback: apply boundary fade in-place on raw WAV file
        AudioDspProcessor.applyBoundaryFadeToWavFile(rawTtsFile, fadeDurationMs = 5)
        if (rawTtsFile.renameTo(targetFile) || rawTtsFile.copyTo(targetFile, overwrite = true).also { rawTtsFile.delete() }.exists()) {
          targetFile
        } else {
          null
        }
      }
    } catch (_: Throwable) {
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
  ): Boolean {
    // Wait briefly (up to 1200ms) if TTS is still initializing on app start
    var waitedMs = 0
    while (!isTtsReady.get() && !isTtsFailed.get() && waitedMs < 1200) {
      delay(50)
      waitedMs += 50
    }
    if (!isTtsReady.get()) return false
    val tts = textToSpeech ?: return false

    return systemTtsMutex.withLock {
      val utteranceId = "tts_${UUID.randomUUID()}_$index"
      val deferred = CompletableDeferred<Boolean>()
      pendingUtterances[utteranceId] = deferred

      try {
        // Keep TTS speech rate at 1.0x so ExoPlayer handles dynamic pitch-corrected speed cleanly.
        runCatching {
          if (voiceOverride != null) {
            tts.voice = voiceOverride
          } else {
            tts.language = locale
          }
          tts.setSpeechRate(1.0f)
        }

        val params = Bundle().apply {
          putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }

        val status = runCatching {
          tts.synthesizeToFile(preparedText, params, rawTtsFile, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)

        if (status != TextToSpeech.SUCCESS) {
          pendingUtterances.remove(utteranceId)
          return@withLock false
        }

        val completed = withTimeoutOrNull(5000L) {
          deferred.await()
        } ?: false
        pendingUtterances.remove(utteranceId)
        completed && rawTtsFile.isFile && rawTtsFile.length() > 44L
      } catch (_: Throwable) {
        pendingUtterances.remove(utteranceId)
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
    val name = voice.name.lowercase(Locale.US)
    val featureText = voice.features.orEmpty().joinToString(" ").lowercase(Locale.US)
    val combined = "$name $featureText"
    if (combined.contains("female") || combined.contains("woman")) return true
    return GOOGLE_HI_FEMALE_TOKENS.any { name.contains(it) }
  }

  private fun isLikelyMaleHindiVoice(voice: Voice): Boolean {
    val name = voice.name.lowercase(Locale.US)
    val featureText = voice.features.orEmpty().joinToString(" ").lowercase(Locale.US)
    val combined = "$name $featureText"
    if (combined.contains("female") || combined.contains("woman")) return false
    if (combined.contains("male") || combined.contains("man")) return true
    return GOOGLE_HI_MALE_TOKENS.any { name.contains(it) }
  }

  companion object {
    val HINDI_INDIA_LOCALE: Locale = Locale.forLanguageTag("hi-IN")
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
      } catch (_: Throwable) {
      } finally {
        textToSpeech = null
        isTtsReady.set(false)
      }
    }
    ttsWrapper.release()
    pendingUtterances.clear()
  }
}
