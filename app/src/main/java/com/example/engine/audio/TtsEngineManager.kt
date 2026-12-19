package com.example.engine.audio

import android.content.Context
import android.util.Log
import com.example.data.VoicePackManager
import com.example.data.VoicePackState
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class ActiveTtsEngine {
  SYSTEM_TTS,
  LOADING_KOKORO,
  KOKORO_AI,
}

/**
 * Dual-engine TTS coordinator managing instant fallback to Android native [android.speech.tts.TextToSpeech]
 * and automatic background initialization / hot-swapping to Kokoro-82M via sherpa-onnx v2.0+
 * as soon as [VoicePackState.Ready] is emitted.
 */
class TtsEngineManager(
  context: Context,
  val voicePackManager: VoicePackManager,
  private val scope: CoroutineScope,
) : Closeable {

  val ttsWrapper = SherpaTtsWrapper()
  val voiceRouter = VoiceEngineRouter(context.applicationContext, ttsWrapper)
  val synthesisQueue = AudioSynthesisQueue(context.applicationContext, voiceRouter, scope)

  private val _activeEngine = MutableStateFlow(ActiveTtsEngine.SYSTEM_TTS)
  val activeEngine: StateFlow<ActiveTtsEngine> = _activeEngine.asStateFlow()

  private var stateObserverJob: Job? = null

  init {
    observeVoicePackState()
  }

  private fun observeVoicePackState() {
    stateObserverJob =
      scope.launch(Dispatchers.IO) {
        voicePackManager.state.collect { packState ->
          when (packState) {
            is VoicePackState.Ready -> ensureKokoroInitialized()
            is VoicePackState.NotInstalled -> unloadKokoroIfLoaded()
            is VoicePackState.Downloading,
            is VoicePackState.Extracting,
            is VoicePackState.Error, -> Unit
          }
        }
      }
  }

  private fun ensureKokoroInitialized() {
    if (ttsWrapper.isInitialized) {
      _activeEngine.value = ActiveTtsEngine.KOKORO_AI
      return
    }
    val config = voicePackManager.buildKokoroConfig(numThreads = VoicePackManager.DEFAULT_NUM_THREADS)
    if (config == null) {
      _activeEngine.value = ActiveTtsEngine.SYSTEM_TTS
      return
    }

    _activeEngine.value = ActiveTtsEngine.LOADING_KOKORO
    val ok = ttsWrapper.initialize(config)
    if (ok) {
      Log.i(TAG, "Kokoro-82M initialized (${config.numThreads} threads, lexicon=${config.lexiconPath.isNotEmpty()})")
      _activeEngine.value = ActiveTtsEngine.KOKORO_AI
      // Hot-swap next queued sentence to Studio AI Voice without cutting off active playback
      synthesisQueue.invalidateAheadFromNext()
    } else {
      Log.w(TAG, "Kokoro-82M initialization failed; staying on system TTS fallback")
      _activeEngine.value = ActiveTtsEngine.SYSTEM_TTS
    }
  }

  private fun unloadKokoroIfLoaded() {
    if (ttsWrapper.isInitialized || _activeEngine.value != ActiveTtsEngine.SYSTEM_TTS) {
      ttsWrapper.release()
      _activeEngine.value = ActiveTtsEngine.SYSTEM_TTS
      synthesisQueue.invalidateAheadFromNext()
    }
  }

  override fun close() {
    stateObserverJob?.cancel()
    stateObserverJob = null
    synthesisQueue.clear()
    voiceRouter.close()
  }

  companion object {
    private const val TAG = "TtsEngineManager"
  }
}
