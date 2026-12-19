package com.example.data

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.engine.audio.TtsEngineConfig
import com.example.engine.audio.TtsModelType
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * State of the single-tap offline Kokoro-82M Studio AI Voice pack stored in filesDir/kokoro/.
 */
sealed interface VoicePackState {
  data object NotInstalled : VoicePackState
  data class Downloading(val progress: Float) : VoicePackState {
    val percent: Int get() = (progress * 100f).toInt().coerceIn(0, 100)
  }
  data object Extracting : VoicePackState
  data object Ready : VoicePackState
  data class Error(val message: String) : VoicePackState
}

/**
 * Coordinates the one-tap Kokoro-82M voice pack download lifecycle, disk validation,
 * and config resolution via a single shared [StateFlow].
 */
class VoicePackManager(context: Context) {

  private val appContext = context.applicationContext
  private val workManager = WorkManager.getInstance(appContext)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private val _state =
    MutableStateFlow<VoicePackState>(
      if (isKokoroInstalled()) VoicePackState.Ready else VoicePackState.NotInstalled,
    )
  val state: StateFlow<VoicePackState> = _state.asStateFlow()

  private val _justActivated = MutableStateFlow(false)
  val justActivated: StateFlow<Boolean> = _justActivated.asStateFlow()

  private var wasInstalling = false

  init {
    observeDownloadWork()
  }

  fun kokoroDir(): File = ModelDownloadWorker.kokoroDir(appContext)

  fun isKokoroInstalled(): Boolean = ModelDownloadWorker.isKokoroInstalled(appContext)

  fun findLexiconFile(): File? {
    val dir = kokoroDir()
    val usEn = File(dir, "lexicon-us-en.txt")
    if (usEn.isFile && usEn.length() > 0L) return usEn
    val generic = File(dir, "lexicon.txt")
    if (generic.isFile && generic.length() > 0L) return generic
    return null
  }

  fun buildKokoroConfig(numThreads: Int = DEFAULT_NUM_THREADS): TtsEngineConfig? {
    if (!isKokoroInstalled()) return null
    val dir = kokoroDir()
    val lexicon = findLexiconFile()
    return TtsEngineConfig(
      modelType = TtsModelType.KOKORO,
      modelPath = File(dir, "model.onnx").absolutePath,
      voicesPath = File(dir, "voices.bin").absolutePath,
      tokensPath = File(dir, "tokens.txt").absolutePath,
      lexiconPath = lexicon?.absolutePath.orEmpty(),
      dataDir = "",
      lang = "",
      numThreads = numThreads.coerceIn(2, 4),
    )
  }

  fun installedSizeBytes(): Long {
    val dir = kokoroDir()
    if (!dir.isDirectory) return 0L
    return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
  }

  fun startDownload() {
    if (isKokoroInstalled()) {
      _state.value = VoicePackState.Ready
      return
    }
    wasInstalling = true
    _justActivated.value = false
    _state.value = VoicePackState.Downloading(0f)
    ModelDownloadWorker.enqueueKokoroDownload(appContext)
  }

  fun cancelDownload() {
    wasInstalling = false
    ModelDownloadWorker.cancelKokoroDownload(appContext)
    _state.value = if (isKokoroInstalled()) VoicePackState.Ready else VoicePackState.NotInstalled
  }

  fun deletePack(): Boolean {
    wasInstalling = false
    _justActivated.value = false
    ModelDownloadWorker.cancelKokoroDownload(appContext)
    val dir = kokoroDir()
    val deleted = if (dir.exists()) dir.deleteRecursively() else true
    _state.value = if (isKokoroInstalled()) VoicePackState.Ready else VoicePackState.NotInstalled
    return deleted
  }

  fun clearActivationNotice() {
    _justActivated.value = false
  }

  fun refreshState() {
    val current = _state.value
    if (current is VoicePackState.Downloading || current is VoicePackState.Extracting) return
    _state.value = if (isKokoroInstalled()) VoicePackState.Ready else VoicePackState.NotInstalled
  }

  private fun observeDownloadWork() {
    scope.launch {
      workManager
        .getWorkInfosForUniqueWorkFlow(ModelDownloadWorker.KOKORO_WORK_NAME)
        .collect { infos ->
          val info =
            infos.firstOrNull { !it.state.isFinished }
              ?: infos.maxByOrNull { it.runAttemptCount }
          if (info == null) {
            _state.value =
              if (isKokoroInstalled()) VoicePackState.Ready else VoicePackState.NotInstalled
            return@collect
          }

          when (info.state) {
            WorkInfo.State.ENQUEUED,
            WorkInfo.State.BLOCKED, -> {
              wasInstalling = true
              _state.value = VoicePackState.Downloading(0f)
            }

            WorkInfo.State.RUNNING -> {
              wasInstalling = true
              val stage = info.progress.getString(ModelDownloadWorker.KEY_STAGE)
              val pct = info.progress.getInt(ModelDownloadWorker.KEY_PROGRESS, 0)
              _state.value =
                if (stage == ModelDownloadWorker.STAGE_EXTRACTING || pct >= 90) {
                  VoicePackState.Extracting
                } else {
                  VoicePackState.Downloading((pct / 100f).coerceIn(0f, 0.9f))
                }
            }

            WorkInfo.State.SUCCEEDED -> {
              if (isKokoroInstalled()) {
                if (wasInstalling) {
                  wasInstalling = false
                  _justActivated.value = true
                }
                _state.value = VoicePackState.Ready
              } else {
                wasInstalling = false
                _state.value = VoicePackState.NotInstalled
              }
            }

            WorkInfo.State.FAILED -> {
              wasInstalling = false
              if (isKokoroInstalled()) {
                _state.value = VoicePackState.Ready
              } else {
                val msg =
                  info.outputData.getString(ModelDownloadWorker.KEY_ERROR)
                    ?: "Download failed. Check your connection and retry."
                _state.value = VoicePackState.Error(msg)
              }
            }

            WorkInfo.State.CANCELLED -> {
              wasInstalling = false
              _state.value =
                if (isKokoroInstalled()) VoicePackState.Ready else VoicePackState.NotInstalled
            }
          }
        }
    }
  }

  companion object {
    const val MODEL_PACK_URL = ModelDownloadWorker.KOKORO_PACK_URL
    const val DEFAULT_NUM_THREADS = 3
  }
}
