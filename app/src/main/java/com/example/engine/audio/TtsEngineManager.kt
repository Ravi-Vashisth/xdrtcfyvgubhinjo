package com.example.engine.audio

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.data.HindiVoiceEngine
import com.example.data.MixedVoiceMode
import com.example.data.VoicePackManager
import com.example.data.VoicePackState
import com.example.engine.speech.FolioBooksLoader
import com.example.engine.speech.LoadedSpeechBooks
import com.example.engine.text.CastVoiceConfig
import com.example.engine.text.CharacterCastEngine
import com.example.engine.text.OcrPageExtractor
import com.example.engine.text.ReadingStyle
import com.example.engine.text.ReadingStyleEngine
import com.example.engine.text.SpokenTextNormalizer
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class ActiveTtsEngine {
  SYSTEM_TTS,
  LOADING_KOKORO,
  KOKORO_AI,
}

/**
 * Dual-engine TTS coordinator managing instant fallback to Android native [android.speech.tts.TextToSpeech],
 * automatic background initialization / hot-swapping to Kokoro-82M via ONNX Runtime Android,
 * and document-aware [ReadingStyle] speaker and pause cadence resolution.
 */
class TtsEngineManager(
  context: Context,
  val voicePackManager: VoicePackManager,
  private val scope: CoroutineScope,
  private val onInvalidateQueuedSession: (() -> Unit)? = null,
  private val onCharacterVoicesChanged: ((Map<String, Int>) -> Unit)? = null,
) : Closeable {

  private val appContext = context.applicationContext
  val ttsWrapper = KokoroOrtEngine(appContext)
  val voiceRouter = VoiceEngineRouter(appContext, ttsWrapper)
  val castEngine = CharacterCastEngine()

  private val _selectedStyle = MutableStateFlow(ReadingStyle.AUTO)
  val selectedStyle: StateFlow<ReadingStyle> = _selectedStyle.asStateFlow()

  private val _effectiveStyle = MutableStateFlow(ReadingStyle.NARRATOR)
  val effectiveStyle: StateFlow<ReadingStyle> = _effectiveStyle.asStateFlow()

  private val _manualSpeakerId = MutableStateFlow<Int?>(null)
  val manualSpeakerId: StateFlow<Int?> = _manualSpeakerId.asStateFlow()

  private val _numSpeakers = MutableStateFlow(0)
  val numSpeakers: StateFlow<Int> = _numSpeakers.asStateFlow()

  private val _isFullCastEnabled = MutableStateFlow(false)
  val isFullCastEnabled: StateFlow<Boolean> = _isFullCastEnabled.asStateFlow()

  private val _castConfig = MutableStateFlow(CastVoiceConfig())
  val castConfig: StateFlow<CastVoiceConfig> = _castConfig.asStateFlow()

  private val _hindiVoiceEngine = MutableStateFlow(HindiVoiceEngine.SYSTEM_HI_IN)
  val hindiVoiceEngine: StateFlow<HindiVoiceEngine> = _hindiVoiceEngine.asStateFlow()

  private val _mixedVoiceMode = MutableStateFlow(MixedVoiceMode.SEPARATE)
  val mixedVoiceMode: StateFlow<MixedVoiceMode> = _mixedVoiceMode.asStateFlow()

  private val _activeBlendKey = MutableStateFlow<String?>(null)
  val activeBlendKey: StateFlow<String?> = _activeBlendKey.asStateFlow()

  val systemHindiVoiceStatus: StateFlow<SystemHindiVoiceStatus> = voiceRouter.systemHindiVoiceStatus
  val debugEngineNotice: StateFlow<String?> = voiceRouter.debugEngineNotice

  @Volatile
  private var lastDebugSelectionVersion: Long = -1L

  val synthesisQueue =
    AudioSynthesisQueue(
      context = appContext,
      voiceRouter = voiceRouter,
      parentScope = scope,
      speakerIdForChunk = { chunk ->
        ReadingStyleEngine.resolveSpeakerId(
          style = _effectiveStyle.value,
          manualSpeakerId = _manualSpeakerId.value,
          numSpeakers = ttsWrapper.numSpeakers.coerceAtLeast(1),
          voiceRole = chunk.voiceRole,
        )
      },
      pauseMsForChunk = { chunk ->
        ReadingStyleEngine.resolvePostPauseMs(_effectiveStyle.value, chunk)
      },
      segmentsForChunk = { index, allChunks ->
        if (!_isFullCastEnabled.value) {
          null
        } else {
          val chunk = allChunks.getOrNull(index) ?: return@AudioSynthesisQueue null
          val prevText = allChunks.getOrNull(index - 1)?.text
          val nextText = allChunks.getOrNull(index + 1)?.text
          val beforeCount = castEngine.assignedCharacterCount()
          val assigned =
            castEngine.splitAndAssign(
              chunk = chunk,
              precedingText = prevText,
              followingText = nextText,
              numSpeakers = ttsWrapper.numSpeakers.coerceAtLeast(1),
              castConfig = _castConfig.value,
              manualNarratorSid = _manualSpeakerId.value,
            )
          if (castEngine.assignedCharacterCount() != beforeCount) {
            val snapshot = castEngine.exportCharacterVoices()
            _castConfig.value = _castConfig.value.copy(characterVoices = snapshot)
            onCharacterVoicesChanged?.invoke(snapshot)
          }
          assigned
        }
      },
      isFullCastEnabled = { _isFullCastEnabled.value },
    )

  private val _activeEngine = MutableStateFlow(ActiveTtsEngine.SYSTEM_TTS)
  val activeEngine: StateFlow<ActiveTtsEngine> = _activeEngine.asStateFlow()

  private var stateObserverJob: Job? = null
  private val initMutex = Mutex()

  init {
    observeVoicePackState()
  }

  /**
   * Silently pre-warms BOTH Kokoro `OfflineTts` (when installed) on `Dispatchers.IO` and Android
   * `TextToSpeech` (`hi-IN`) once on app/reader startup so switching languages pays zero cold-init delay.
   */
  fun prewarmEngines() {
    voiceRouter.prewarmAndroidTts()
    scope.launch(Dispatchers.IO) {
      val book = FolioBooksLoader.loadProsodyBook(appContext)
      ReadingStyleEngine.installProsodyBook(book)
      val speechBooks = FolioBooksLoader.loadSpeechBooks(appContext)
      installSpeechBooks(speechBooks)
      val debugExpActive =
        BuildConfig.DEBUG && DebugTtsBridge.getOrNull(appContext)?.isExperimentalEngineActive() == true
      if (!debugExpActive && !ttsWrapper.isInitialized && voicePackManager.isKokoroInstalled()) {
        ensureKokoroInitialized()
      }
    }
  }

  fun installSpeechBooks(books: LoadedSpeechBooks?) {
    ttsWrapper.setSpeechBooks(books)
    voiceRouter.speechBooks = books
    SpokenTextNormalizer.installRuleBooks(
      abbrevEn = books?.abbrevEn,
      abbrevHi = books?.abbrevHi,
      acronyms = books?.acronyms,
      hinglish = books?.hinglishCore,
    )
    OcrPageExtractor.installOcrRepair(books?.ocrRepair)
    castEngine.installDialogueVerbsBook(books?.dialogueVerbs)
    ReadingStyleEngine.installDialogueVerbsBook(books?.dialogueVerbs)
    if (BuildConfig.DEBUG && books != null) {
      Log.d(
        TAG,
        "Installed speech books (loadMs=${FolioBooksLoader.lastSpeechBooksLoadMs}, " +
          "fdict=${books.lexicon.core != null}, gbDelta=${books.lexicon.gbDelta != null}, " +
          "names=${books.namesBook.size}, heteronyms=${books.heteronymBook.size}, " +
          "abbrevEn=${books.abbrevEn.size}, abbrevHi=${books.abbrevHi.size}, " +
          "acronyms=${books.acronyms.speakAsWord.size + books.acronyms.spellLetters.size}, " +
          "hinglish=${books.hinglishCore.size}, dialogueVerbs=${books.dialogueVerbs.size}, " +
          "heapKB=${books.estimatedHeapBytes / 1024L})",
      )
    }
  }

  fun prewarmIfInstalled() = prewarmEngines()

  fun startNewSession(bookId: String? = null, requestedSessionId: Long? = null): Long =
    synthesisQueue.startNewSession(bookId = bookId, requestedSessionId = requestedSessionId)

  fun stopAndReleaseSession() {
    voiceRouter.stopActiveSynthesis()
    synthesisQueue.clear()
  }

  fun configureStyleAndVoice(
    selected: ReadingStyle,
    documentOpeningText: String,
    speakerId: Int?,
    isFullCastEnabled: Boolean = _isFullCastEnabled.value,
    castConfig: CastVoiceConfig = _castConfig.value,
    resetCastMemory: Boolean = false,
    invalidateQueued: Boolean = true,
    sessionId: Long? = null,
  ) {
    val resolved = ReadingStyleEngine.resolveEffectiveStyle(selected, documentOpeningText)
    val roleSlotsChanged = !_castConfig.value.hasSameRoleSlotsAs(castConfig)
    val castChanged =
      _isFullCastEnabled.value != isFullCastEnabled || roleSlotsChanged
    val changed =
      _selectedStyle.value != selected ||
        _effectiveStyle.value != resolved ||
        _manualSpeakerId.value != speakerId ||
        castChanged
    _selectedStyle.value = selected
    _effectiveStyle.value = resolved
    _manualSpeakerId.value = speakerId
    _isFullCastEnabled.value = isFullCastEnabled
    _castConfig.value = castConfig
    if (resetCastMemory || castChanged) {
      castEngine.reset()
      if (castConfig.characterVoices.isNotEmpty()) {
        castEngine.restoreCharacterVoices(castConfig.characterVoices)
      }
    }
    if (changed && invalidateQueued) {
      notifySessionInvalidation(sessionId)
    }
  }

  fun setHindiVoiceEngine(
    engine: HindiVoiceEngine,
    invalidateQueued: Boolean = true,
    sessionId: Long? = null,
  ) {
    val changed = _hindiVoiceEngine.value != engine || voiceRouter.hindiVoiceEngine != engine
    _hindiVoiceEngine.value = engine
    voiceRouter.hindiVoiceEngine = engine
    if (changed && invalidateQueued) {
      notifySessionInvalidation(sessionId)
    }
  }

  fun setMixedVoiceMode(
    mode: MixedVoiceMode,
    invalidateQueued: Boolean = true,
    sessionId: Long? = null,
  ) {
    val changed = _mixedVoiceMode.value != mode || voiceRouter.mixedVoiceMode != mode
    _mixedVoiceMode.value = mode
    voiceRouter.mixedVoiceMode = mode
    if (changed && invalidateQueued) {
      notifySessionInvalidation(sessionId)
    }
  }

  /**
   * Sets or clears the active Signature Blend key. Unknown/invalid keys safely normalize to `null`
   * (falling back to the active single voice or `af_heart`).
   */
  fun setActiveBlendKey(
    blendKey: String?,
    invalidateQueued: Boolean = true,
    sessionId: Long? = null,
  ): String? {
    val validated =
      blendKey?.trim()?.takeIf { it.isNotEmpty() && KokoroVoiceCatalog.blendByKey(it) != null }
    val changed = _activeBlendKey.value != validated || voiceRouter.activeBlendKey != validated
    _activeBlendKey.value = validated
    voiceRouter.activeBlendKey = validated
    if (changed && invalidateQueued) {
      notifySessionInvalidation(sessionId)
    }
    return validated
  }

  fun setPronunciationRules(
    rules: List<SpokenTextNormalizer.PronunciationRule>,
    invalidateQueued: Boolean = true,
    sessionId: Long? = null,
  ): Boolean {
    val changed = voiceRouter.customPronunciationRules != rules
    voiceRouter.customPronunciationRules = rules
    if (changed && invalidateQueued) {
      notifySessionInvalidation(sessionId)
    }
    return changed
  }

  private fun notifySessionInvalidation(sessionId: Long? = null) {
    val callback = onInvalidateQueuedSession
    if (sessionId == null && callback != null) {
      scope.launch(Dispatchers.Main.immediate) {
        callback()
      }
    } else {
      synthesisQueue.invalidateAheadFromNext(requestedSessionId = sessionId)
    }
  }

  fun refreshSystemHindiVoices() {
    voiceRouter.refreshSystemHindiVoices()
  }

  fun clearDebugEngineNotice() {
    voiceRouter.clearDebugEngineNotice()
  }

  fun syncDebugEngineSelectionIfChanged(): Boolean {
    if (!BuildConfig.DEBUG) return false
    val delegate = DebugTtsBridge.getOrNull(appContext) ?: return false
    val currentVersion = delegate.selectionVersion()
    val expActive = delegate.isExperimentalEngineActive()
    if (expActive && ttsWrapper.isInitialized) {
      ttsWrapper.release()
      _numSpeakers.value = 0
      _activeEngine.value = ActiveTtsEngine.SYSTEM_TTS
    } else if (!expActive && lastDebugSelectionVersion != -1L && lastDebugSelectionVersion != currentVersion) {
      delegate.releaseActiveExperimentalEngine()
      if (!ttsWrapper.isInitialized && voicePackManager.isKokoroInstalled()) {
        scope.launch(Dispatchers.IO) { ensureKokoroInitialized() }
      }
    }
    val changed = lastDebugSelectionVersion != -1L && lastDebugSelectionVersion != currentVersion
    lastDebugSelectionVersion = currentVersion
    if (changed) {
      voiceRouter.clearDebugEngineNotice()
      notifySessionInvalidation()
    }
    return changed
  }

  suspend fun synthesizeVoicePreview(
    speakerId: Int,
    sampleText: String,
    forceKokoro: Boolean = false,
  ): File? {
    if (!ttsWrapper.isInitialized && voicePackManager.isKokoroInstalled()) {
      ensureKokoroInitialized()
    }
    val previewFile = File(appContext.cacheDir, "voice_preview_$speakerId.wav")
    return voiceRouter.synthesizePreview(
      sampleText = sampleText,
      speakerId = speakerId,
      targetFile = previewFile,
      forceKokoro = forceKokoro,
    )
  }

  suspend fun synthesizeBlendPreview(
    blendKey: String,
    sampleText: String,
  ): File? {
    val validated = KokoroVoiceCatalog.blendByKey(blendKey) ?: return null
    if (!ttsWrapper.isInitialized && voicePackManager.isKokoroInstalled()) {
      ensureKokoroInitialized()
    }
    val safeName = validated.id.replace(Regex("[^a-zA-Z0-9_]"), "_")
    val previewFile = File(appContext.cacheDir, "voice_preview_$safeName.wav")
    val fallbackSid = KokoroVoiceCatalog.primarySpeakerIdForBlend(validated.id, ttsWrapper.numSpeakers)
    return voiceRouter.synthesizePreview(
      sampleText = sampleText,
      speakerId = fallbackSid,
      targetFile = previewFile,
      forceKokoro = true,
      blendKeyOverride = validated.id,
    )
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

  private suspend fun ensureKokoroInitialized() {
    initMutex.withLock {
      if (BuildConfig.DEBUG && DebugTtsBridge.getOrNull(appContext)?.isExperimentalEngineActive() == true) {
        return
      }
      if (ttsWrapper.isInitialized) {
        _numSpeakers.value = ttsWrapper.numSpeakers
        voicePackManager.updateDetectedSpeakerCount(ttsWrapper.numSpeakers)
        _activeEngine.value = ActiveTtsEngine.KOKORO_AI
        return
      }
      val config = voicePackManager.buildKokoroConfig(numThreads = VoicePackManager.optimalKokoroThreads())
      if (config == null) {
        _activeEngine.value = ActiveTtsEngine.SYSTEM_TTS
        return
      }

      _activeEngine.value = ActiveTtsEngine.LOADING_KOKORO
      val ok = withContext(Dispatchers.IO) { ttsWrapper.initialize(config) }
      if (ok) {
        _numSpeakers.value = ttsWrapper.numSpeakers
        voicePackManager.updateDetectedSpeakerCount(ttsWrapper.numSpeakers)
        com.example.SessionTraceLogger.setActiveVoicePackInfo(
          com.example.data.VoicePackState.Ready,
          ttsWrapper.numSpeakers,
        )
        com.example.SessionTraceLogger.ttsEvent(
          "kokoro_initialized",
          "speakers" to ttsWrapper.numSpeakers,
          "threads" to ttsWrapper.activeNumThreads,
          "tier" to ttsWrapper.activeMemoryTier.name,
        )
        Log.i(
          TAG,
          "Kokoro-82M ORT initialized (threads=${ttsWrapper.activeNumThreads}, tier=${ttsWrapper.activeMemoryTier}, speakers=${ttsWrapper.numSpeakers}, lexicon=${config.lexiconPath.isNotEmpty()})",
        )
        _activeEngine.value = ActiveTtsEngine.KOKORO_AI
        // Hot-swap next queued sentence to Studio AI Voice without desyncing ViewModel sessionId
        notifySessionInvalidation()
      } else {
        Log.w(TAG, "Kokoro-82M initialization failed (${ttsWrapper.lastError?.message ?: "unknown"}); staying on system TTS fallback")
        _activeEngine.value = ActiveTtsEngine.SYSTEM_TTS
      }
    }
  }

  private fun unloadKokoroIfLoaded() {
    if (ttsWrapper.isInitialized || _activeEngine.value != ActiveTtsEngine.SYSTEM_TTS) {
      ttsWrapper.release()
      _numSpeakers.value = 0
      voicePackManager.updateDetectedSpeakerCount(0)
      _activeEngine.value = ActiveTtsEngine.SYSTEM_TTS
      notifySessionInvalidation()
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
