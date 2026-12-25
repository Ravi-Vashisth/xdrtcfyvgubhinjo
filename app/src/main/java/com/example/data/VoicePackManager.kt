package com.example.data

import android.content.Context
import android.os.StatFs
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
  private val workManager by lazy { WorkManager.getInstance(appContext) }
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  // Start without blocking the main thread on disk stats; observeDownloadWork() resolves real state on IO.
  private val _state = MutableStateFlow<VoicePackState>(VoicePackState.NotInstalled)
  val state: StateFlow<VoicePackState> = _state.asStateFlow()

  private val _justActivated = MutableStateFlow(false)
  val justActivated: StateFlow<Boolean> = _justActivated.asStateFlow()

  private val _detectedSpeakerCount = MutableStateFlow(0)
  val detectedSpeakerCount: StateFlow<Int> = _detectedSpeakerCount.asStateFlow()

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

  fun buildKokoroConfig(numThreads: Int = optimalKokoroThreads()): TtsEngineConfig? {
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
      numThreads = numThreads.coerceIn(1, MAX_KOKORO_THREADS),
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
    val availableBytes =
      runCatching { StatFs(appContext.filesDir.path).availableBytes }.getOrNull()
    if (availableBytes != null && availableBytes < MIN_FREE_STORAGE_BYTES) {
      val freeMb = (availableBytes / (1024L * 1024L)).coerceAtLeast(0L)
      _state.value =
        VoicePackState.Error(
          "Not enough storage to install the voice pack. At least 220 MB free is required ($freeMb MB available).",
        )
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
    val installed = isKokoroInstalled()
    _state.value = if (installed) VoicePackState.Ready else VoicePackState.NotInstalled
    _detectedSpeakerCount.value = if (installed) estimateSpeakerCountFromDisk() else 0
    return deleted
  }

  fun clearActivationNotice() {
    _justActivated.value = false
  }

  fun updateDetectedSpeakerCount(count: Int) {
    if (count > 0) {
      _detectedSpeakerCount.value = count
    } else {
      _detectedSpeakerCount.value = estimateSpeakerCountFromDisk()
    }
  }

  fun refreshState() {
    val current = _state.value
    if (current is VoicePackState.Downloading || current is VoicePackState.Extracting) return
    val installed = isKokoroInstalled()
    _state.value = if (installed) VoicePackState.Ready else VoicePackState.NotInstalled
    _detectedSpeakerCount.value = if (installed) estimateSpeakerCountFromDisk() else 0
  }

  private fun estimateSpeakerCountFromDisk(): Int {
    val voicesFile = File(kokoroDir(), "voices.bin")
    if (!voicesFile.isFile) return 0
    val bytes = voicesFile.length()
    if (bytes <= 0L) return 0
    // Kokoro voices.bin stores float32 [numSpeakers, 510, 256] (522,240 bytes per voice).
    return when {
      bytes >= 15_000_000L -> {
        val exact = (bytes / BYTES_PER_KOKORO_VOICE).toInt()
        if (exact >= 35) exact else 53
      }
      bytes >= 3_000_000L -> 11
      else -> 0
    }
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
            val installed = isKokoroInstalled()
            _detectedSpeakerCount.value = if (installed) estimateSpeakerCountFromDisk() else 0
            _state.value = if (installed) VoicePackState.Ready else VoicePackState.NotInstalled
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
                _detectedSpeakerCount.value = estimateSpeakerCountFromDisk()
                if (wasInstalling) {
                  wasInstalling = false
                  _justActivated.value = true
                }
                _state.value = VoicePackState.Ready
              } else {
                wasInstalling = false
                _detectedSpeakerCount.value = 0
                _state.value = VoicePackState.NotInstalled
              }
            }

            WorkInfo.State.FAILED -> {
              wasInstalling = false
              val installed = isKokoroInstalled()
              if (installed) {
                _detectedSpeakerCount.value = estimateSpeakerCountFromDisk()
                _state.value = VoicePackState.Ready
              } else {
                _detectedSpeakerCount.value = 0
                val msg =
                  info.outputData.getString(ModelDownloadWorker.KEY_ERROR)
                    ?: "Download failed. Check your connection and retry."
                _state.value = VoicePackState.Error(msg)
              }
            }

            WorkInfo.State.CANCELLED -> {
              wasInstalling = false
              val installed = isKokoroInstalled()
              _detectedSpeakerCount.value = if (installed) estimateSpeakerCountFromDisk() else 0
              _state.value = if (installed) VoicePackState.Ready else VoicePackState.NotInstalled
            }
          }
        }
    }
  }

  companion object {
    const val MODEL_PACK_URL = ModelDownloadWorker.KOKORO_PACK_URL
    const val MIN_FREE_STORAGE_BYTES = 220L * 1024L * 1024L
    const val MAX_KOKORO_THREADS = com.example.engine.audio.KokoroOrtEngine.MAX_SAFE_THREADS
    val DEBUG_THREAD_OVERRIDE: Int? = null
    private const val BYTES_PER_KOKORO_VOICE = 510L * 256L * 4L

    fun optimalKokoroThreads(): Int {
      val cores = Runtime.getRuntime().availableProcessors()
      return (DEBUG_THREAD_OVERRIDE ?: com.example.engine.audio.KokoroOrtEngine.recommendedThreadsForCores(cores))
        .coerceIn(1, MAX_KOKORO_THREADS)
    }
  }
}
