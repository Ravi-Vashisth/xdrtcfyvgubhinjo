package com.example.engine.audio

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.example.data.ModelDownloadWorker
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Intelligent audio synthesis router providing zero-configuration offline speech:
 * 1. Checks if Kokoro/Piper ONNX voice weights exist at specified path or in storage.
 * 2. If ONNX weights are not present: seamlessly routes synthesis to Android's built-in
 *    [TextToSpeech] (0 MB OS fallback), applying 5ms DSP boundary fade via [AudioDspProcessor].
 * 3. If [TextToSpeech] is initializing or fails, synthesizes a fallback tone/silence WAV with
 *    proper sentence duration so playback progress, highlighting, and controls NEVER freeze.
 */
class VoiceEngineRouter(
  private val context: Context,
  val ttsWrapper: SherpaTtsWrapper = SherpaTtsWrapper(),
) : Closeable {

  private val isTtsReady = AtomicBoolean(false)
  private val isTtsFailed = AtomicBoolean(false)
  private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
  private var textToSpeech: TextToSpeech? = null
  private val mainHandler = Handler(Looper.getMainLooper())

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
          } else {
            isTtsFailed.set(true)
          }
        }
        textToSpeech = tts
      } catch (_: Throwable) {
        isTtsFailed.set(true)
      }
    }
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
  ): File = withContext(Dispatchers.IO) {
    val preparedText = prepareForSynthesis(chunk.text)
    if (preparedText.isEmpty()) {
      return@withContext generateFallbackSentenceWav(chunk, targetFile, postPauseMsOverride = postPauseMsOverride)
    }

    // 1. Check if ONNX model exists on disk and is ready
    if (hasOnnxModel()) {
      val onnxFile = synthesizeViaOnnx(chunk, preparedText, targetFile, tmpFile, speakerId, postPauseMsOverride)
      if (onnxFile != null && onnxFile.isFile && onnxFile.length() > 44L) {
        return@withContext onnxFile
      }
    }

    // 2. Automatically route to Android OS built-in TextToSpeech (0 MB fallback)
    val ttsFile = synthesizeViaAndroidTts(chunk, preparedText, index, targetFile, tmpFile, postPauseMsOverride)
    if (ttsFile != null && ttsFile.isFile && ttsFile.length() > 44L) {
      return@withContext ttsFile
    }

    // 3. If TextToSpeech is initializing, unavailable, or failed, generate fallback sentence wav
    // Ensures playback progress, highlighting, and controls NEVER freeze!
    generateFallbackSentenceWav(chunk, targetFile, postPauseMsOverride = postPauseMsOverride)
  }

  /**
   * Synthesizes a multi-voice parent sentence (narrator + quoted dialogue segments) into one
   * single WAV file so Media3 playback and Spotlight highlighting remain synced to the parent index.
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
      )
    }

    if (hasOnnxModel()) {
      val multiFile =
        try {
          val sampleRate = ttsWrapper.sampleRate.coerceAtLeast(8000)
          val pcmSegments = mutableListOf<AudioDspProcessor.PcmSegment>()
          for (segment in segments) {
            val prepared = prepareForSynthesis(segment.text)
            if (prepared.isEmpty()) continue
            val synthesizedRuns =
              synthesizeTextWithKokoro(
                text = prepared,
                speakerId = segment.speakerId,
                sampleRate = sampleRate,
              )
            if (synthesizedRuns.isEmpty()) {
              // If any Hindi segment cannot use Kokoro (e.g., <35 speakers), let outer fallback handle cleanly.
              if (HindiDevanagariG2p.containsDevanagari(prepared) && !ttsWrapper.supportsHindiKokoro) {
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
              sampleRate = sampleRate,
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
    }

    // Fallback: synthesize entire parent chunk via Android TTS so playback never breaks.
    synthesizeChunk(
      chunk = chunk,
      index = index,
      targetFile = targetFile,
      tmpFile = tmpFile,
      speakerId = segments.first().speakerId,
      postPauseMsOverride = postPauseMsOverride,
    )
  }

  /**
   * Synthesizes a short audition clip for the Customize Cast 1-tap Preview button.
   */
  suspend fun synthesizePreview(
    sampleText: String,
    speakerId: Int,
    targetFile: File,
  ): File? = withContext(Dispatchers.IO) {
    val prepared = prepareForSynthesis(sampleText)
    if (prepared.isEmpty()) return@withContext null
    val tmpFile = File(targetFile.parentFile ?: context.cacheDir, "${targetFile.name}.tmp")
    val chunk =
      SpeechChunk(
        text = prepared,
        speedFactor = 1.0f,
        prePauseMs = 0L,
        postPauseMs = 120L,
        voiceRole = com.example.engine.text.VoiceRole.DIALOGUE,
      )
    if (hasOnnxModel()) {
      val onnxFile = synthesizeViaOnnx(chunk, prepared, targetFile, tmpFile, speakerId, postPauseMsOverride = 120L)
      if (onnxFile != null && onnxFile.isFile && onnxFile.length() > 44L) {
        return@withContext onnxFile
      }
    }
    synthesizeViaAndroidTts(chunk, prepared, index = -1, targetFile = targetFile, tmpFile = tmpFile, postPauseMsOverride = 120L)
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

  private fun synthesizeTextWithKokoro(
    text: String,
    speakerId: Int,
    sampleRate: Int,
  ): List<AudioDspProcessor.PcmSegment> {
    if (!HindiDevanagariG2p.containsDevanagari(text)) {
      val pcm = ttsWrapper.synthesize(text, speed = 1.0f, speakerId = speakerId) ?: return emptyList()
      AudioDspProcessor.normalizeLoudness(pcm)
      AudioDspProcessor.applyBoundaryFade(pcm, sampleRate = sampleRate, fadeDurationMs = 5)
      return listOf(AudioDspProcessor.PcmSegment(pcm = pcm, pauseBeforeMs = 0L))
    }

    if (!ttsWrapper.supportsHindiKokoro) {
      return emptyList()
    }

    val runs = HindiDevanagariG2p.splitHinglishRuns(text)
    if (runs.isEmpty()) return emptyList()

    val hindiSid =
      if (speakerId in 31..34) speakerId else SherpaTtsWrapper.DEFAULT_HINDI_SPEAKER_ID
    val supported = ttsWrapper.supportedTokenCodepoints
    val segments = mutableListOf<AudioDspProcessor.PcmSegment>()
    var prevWasDevanagari: Boolean? = null

    for (run in runs) {
      if (run.isDevanagari) {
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

  private fun synthesizeViaOnnx(
    chunk: SpeechChunk,
    preparedText: String,
    targetFile: File,
    tmpFile: File,
    speakerId: Int,
    postPauseMsOverride: Long?,
  ): File? {
    if (HindiDevanagariG2p.containsDevanagari(preparedText) && !ttsWrapper.supportsHindiKokoro) {
      return null
    }
    return try {
      val sampleRate = ttsWrapper.sampleRate.coerceAtLeast(8000)
      val segments = synthesizeTextWithKokoro(preparedText, speakerId, sampleRate)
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

  private suspend fun synthesizeViaAndroidTts(
    chunk: SpeechChunk,
    preparedText: String,
    index: Int,
    targetFile: File,
    tmpFile: File,
    postPauseMsOverride: Long?,
  ): File? {
    // Wait briefly (up to 1200ms) if TTS is still initializing on app start
    var waitedMs = 0
    while (!isTtsReady.get() && !isTtsFailed.get() && waitedMs < 1200) {
      delay(50)
      waitedMs += 50
    }

    if (!isTtsReady.get()) return null
    val tts = textToSpeech ?: return null

    val utteranceId = "tts_${UUID.randomUUID()}_$index"
    val deferred = CompletableDeferred<Boolean>()
    pendingUtterances[utteranceId] = deferred

    val rawTtsFile = File(context.cacheDir, "raw_tts_${System.nanoTime()}_$index.wav")

    return try {
      // Keep TTS speech rate at 1.0x so ExoPlayer handles dynamic pitch-corrected speed cleanly.
      val locale = when (chunk.script) {
        ScriptType.DEVANAGARI -> Locale.forLanguageTag("hi-IN")
        else -> Locale.US
      }
      runCatching {
        tts.language = locale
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
        runCatching { rawTtsFile.delete() }
        return null
      }

      val completed = withTimeoutOrNull(5000L) {
        deferred.await()
      } ?: false

      pendingUtterances.remove(utteranceId)

      if (!completed || !rawTtsFile.isFile || rawTtsFile.length() <= 44L) {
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
      pendingUtterances.remove(utteranceId)
      runCatching { rawTtsFile.delete() }
      runCatching { tmpFile.delete() }
      null
    }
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
