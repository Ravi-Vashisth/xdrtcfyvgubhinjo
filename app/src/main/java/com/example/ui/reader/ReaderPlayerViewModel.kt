package com.example.ui.reader

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaPlayer
import android.net.Uri
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.example.ReaderApplication
import com.example.R
import com.example.data.AppDatabase
import com.example.data.HindiVoiceEngine
import com.example.data.LibraryRepository
import com.example.data.ReaderPreferences
import com.example.data.VoicePackManager
import com.example.engine.audio.ActiveTtsEngine
import com.example.engine.audio.PlaybackForegroundService
import com.example.engine.audio.QueueState
import com.example.engine.audio.SynthesizedItem
import com.example.engine.audio.SystemHindiVoiceStatus
import com.example.engine.audio.TtsEngineManager
import com.example.engine.text.CastRole
import com.example.engine.text.CastVoiceConfig
import com.example.engine.text.CharacterCastEngine
import com.example.engine.text.PdfCleanExtractor
import com.example.engine.text.ReadingStyle
import com.example.engine.text.ReadingStyleEngine
import com.example.engine.text.SpeechChunk
import com.example.engine.text.VoiceRole
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class ReaderUiState(
  val documentId: Long? = null,
  val documentTitle: String = "",
  val currentSentenceIndex: Int = 0,
  val isPlaying: Boolean = false,
  val isBuffering: Boolean = false,
  val playbackSpeed: Float = 1.0f,
  val sleepTimerRemainingSec: Long? = null,
  val isSleepAtEndOfChapter: Boolean = false,
  val sentencesList: List<SpeechChunk> = emptyList(),
  val bookmarkedIndices: Set<Int> = emptySet(),
  val topCropFraction: Float = PdfCleanExtractor.DEFAULT_TOP_CROP_FRACTION,
  val bottomCropFraction: Float = PdfCleanExtractor.DEFAULT_BOTTOM_CROP_FRACTION,
  val activeEngine: ActiveTtsEngine = ActiveTtsEngine.SYSTEM_TTS,
  val selectedReadingStyle: ReadingStyle = ReadingStyle.AUTO,
  val effectiveReadingStyle: ReadingStyle = ReadingStyle.NARRATOR,
  val manualSpeakerId: Int? = null,
  val availableSpeakersCount: Int = 0,
  val isFullCastEnabled: Boolean = false,
  val isFullCastSuggested: Boolean = false,
  val castConfig: CastVoiceConfig = CastVoiceConfig(),
  val previewingCastRole: CastRole? = null,
  val previewingSpeakerId: Int? = null,
  val hindiVoiceEngine: HindiVoiceEngine = HindiVoiceEngine.SYSTEM_HI_IN,
  val systemHindiVoiceStatus: SystemHindiVoiceStatus = SystemHindiVoiceStatus(),
  val statusMessage: String? = null,
)

@OptIn(UnstableApi::class)
class ReaderPlayerViewModel(application: Application) : AndroidViewModel(application) {

  private val appContext = application.applicationContext
  private val repository: LibraryRepository by lazy {
    val db = AppDatabase.getInstance(appContext)
    LibraryRepository(
      documentDao = db.documentDao(),
      bookmarkDao = db.audioBookmarkDao(),
      pronunciationRuleDao = db.pronunciationRuleDao(),
    )
  }
  val voicePackManager: VoicePackManager =
    (application as? ReaderApplication)?.voicePackManager ?: VoicePackManager(appContext)
  private val readerPreferences: ReaderPreferences =
    (application as? ReaderApplication)?.readerPreferences ?: ReaderPreferences(appContext)
  private val ttsEngineManager = TtsEngineManager(appContext, voicePackManager, viewModelScope)
  private val synthesisQueue get() = ttsEngineManager.synthesisQueue

  private val _uiState = MutableStateFlow(ReaderUiState())
  val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

  private var controllerFuture: ListenableFuture<MediaController>? = null
  private var mediaController: MediaController? = null
  private var boundService: PlaybackForegroundService? = null
  private var isServiceBound = false
  private var serviceCollectorsJob: Job? = null

  private var playWhenSynthesized = false
  private var loadedItemId: String? = null
  private val enqueuedItemIds = LinkedHashSet<String>()
  private var documentOpeningSample: String = ""
  private var previewPlayer: MediaPlayer? = null
  private var previewJob: Job? = null

  private val playerListener =
    object : Player.Listener {
      override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
          _uiState.update { it.copy(isPlaying = true, isBuffering = false) }
        } else if (!playWhenSynthesized) {
          _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
        }
      }

      override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
        _uiState.update { it.copy(playbackSpeed = playbackParameters.speed) }
      }

      override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (mediaItem == null || !playWhenSynthesized) return
        val itemId = mediaItem.mediaId.takeIf { it.isNotBlank() } ?: return
        val parentIdx = parseParentSentenceIndex(itemId) ?: return
        loadedItemId = itemId

        val state = _uiState.value
        if (parentIdx != state.currentSentenceIndex && parentIdx in state.sentencesList.indices) {
          val nextChunk = state.sentencesList[parentIdx]
          val reachedChapterEnd =
            state.isSleepAtEndOfChapter &&
              (nextChunk.voiceRole == VoiceRole.HEADING || parentIdx == state.sentencesList.lastIndex)
          if (reachedChapterEnd) {
            boundService?.triggerEndOfChapterFade()
          }
          // Keep Spotlight strictly synced to the parent sentence index until all its sub-chunks finish.
          updateCurrentSentenceIndex(parentIdx, isBuffering = false)
        }
        synthesisQueue.onItemStarted(itemId)
        appendContiguousReadyItems(mediaItemIdAnchor = itemId)
      }

      override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED && playWhenSynthesized) {
          val lastItem = loadedItemId
          if (lastItem != null) {
            val lastParent = parseParentSentenceIndex(lastItem) ?: _uiState.value.currentSentenceIndex
            val state = _uiState.value
            val isLastSentence = lastParent >= state.sentencesList.lastIndex
            synthesisQueue.onItemCompleted(lastItem)
            val nextParent = synthesisQueue.parentIndexOfActiveSlot()
            if (isLastSentence && nextParent == lastParent && lastItem == loadedItemId) {
              // Check if there was genuinely no more sub-chunks left
              val controller = mediaController
              if (controller == null || !controller.hasNextMediaItem()) {
                val activeSlotFile = synthesisQueue.state.value
                if (activeSlotFile is QueueState.Ready && activeSlotFile.currentItem?.itemId == lastItem) {
                  playWhenSynthesized = false
                  _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
                }
              }
            } else if (nextParent in state.sentencesList.indices && nextParent != state.currentSentenceIndex) {
              updateCurrentSentenceIndex(nextParent, isBuffering = true)
            }
          } else {
            val state = _uiState.value
            val finishedIndex = state.currentSentenceIndex
            val nextIndex = finishedIndex + 1
            if (nextIndex in state.sentencesList.indices) {
              updateCurrentSentenceIndex(nextIndex, isBuffering = true)
              synthesisQueue.onSentenceCompleted(finishedIndex)
            } else {
              playWhenSynthesized = false
              _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
            }
          }
        }
      }
    }

  private val serviceConnection =
    object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        val local = binder as? PlaybackForegroundService.LocalBinder ?: return
        val service = local.service
        boundService = service
        isServiceBound = true
        service.setPlaybackSpeed(_uiState.value.playbackSpeed)
        service.updateActiveSentenceIndex(_uiState.value.currentSentenceIndex)
        service.setSentenceNavigationCallbacks(
          onNext = { onStepSentence(+1) },
          onPrevious = { onStepSentence(-1) },
        )

        serviceCollectorsJob?.cancel()
        serviceCollectorsJob =
          viewModelScope.launch {
            launch {
              service.sleepTimerRemainingMs.collect { remainingMs ->
                _uiState.update {
                  it.copy(sleepTimerRemainingSec = remainingMs?.let { ms -> (ms + 999L) / 1000L })
                }
              }
            }
            launch {
              service.sleepTimerEndOfChapter.collect { endOfChapter ->
                _uiState.update { it.copy(isSleepAtEndOfChapter = endOfChapter) }
              }
            }
            launch {
              service.sleepCompletionEvent.collect { event ->
                if (event != null) {
                  handleSleepFadeCompleted(event.preFadeSentenceIndex, event.rewindSentences)
                  service.clearSleepCompletionEvent()
                }
              }
            }
          }
      }

      override fun onServiceDisconnected(name: ComponentName?) {
        serviceCollectorsJob?.cancel()
        boundService?.setSentenceNavigationCallbacks(onNext = null, onPrevious = null)
        boundService = null
        isServiceBound = false
      }
    }

  init {
    connectMediaController()
    bindPlaybackService()
    observeSynthesisQueue()
    observeActiveEngine()
  }

  fun loadDocument(
    title: String,
    sentences: List<SpeechChunk>,
    documentId: Long? = null,
    initialSentenceIndex: Int = 0,
    topCropFraction: Float = PdfCleanExtractor.DEFAULT_TOP_CROP_FRACTION,
    bottomCropFraction: Float = PdfCleanExtractor.DEFAULT_BOTTOM_CROP_FRACTION,
    readingStyle: ReadingStyle = ReadingStyle.AUTO,
    speakerId: Int? = null,
    playbackSpeed: Float = 1.0f,
    isFullCastEnabled: Boolean = false,
    castConfig: CastVoiceConfig = CastVoiceConfig(),
    openingText: String = "",
  ) {
    val current = _uiState.value
    val isSameDoc =
      if (documentId != null) {
        current.documentId == documentId && current.sentencesList == sentences
      } else {
        current.documentId == null && current.documentTitle == title && current.sentencesList == sentences
      }
    if (isSameDoc && current.sentencesList.isNotEmpty()) {
      return
    }

    val safeStartIndex =
      if (sentences.isEmpty()) 0 else initialSentenceIndex.coerceIn(0, sentences.lastIndex)

    documentOpeningSample =
      openingText.ifBlank { sentences.take(15).joinToString(" ") { it.text } }.take(1500)
    val resolvedStyle = ReadingStyleEngine.resolveEffectiveStyle(readingStyle, documentOpeningSample)
    val safeSpeed = playbackSpeed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)

    // Pre-warm Kokoro OfflineTts silently on Dispatchers.IO as soon as the Reader loads a book.
    ttsEngineManager.prewarmIfInstalled()

    stopVoicePreview()
    playWhenSynthesized = false
    resetPlayerQueue()
    ttsEngineManager.configureStyleAndVoice(
      selected = readingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = speakerId,
      isFullCastEnabled = isFullCastEnabled,
      castConfig = castConfig,
      resetCastMemory = true,
      invalidateQueued = false,
    )
    synthesisQueue.setChunks(sentences)
    boundService?.updateActiveSentenceIndex(safeStartIndex)
    boundService?.setPlaybackSpeed(safeSpeed)
    mediaController?.playbackParameters = PlaybackParameters(safeSpeed, 1.0f)

    _uiState.update {
      it.copy(
        documentId = documentId,
        documentTitle = title,
        currentSentenceIndex = safeStartIndex,
        isPlaying = false,
        isBuffering = false,
        playbackSpeed = safeSpeed,
        sentencesList = sentences,
        bookmarkedIndices = emptySet(),
        topCropFraction = topCropFraction,
        bottomCropFraction = bottomCropFraction,
        selectedReadingStyle = readingStyle,
        effectiveReadingStyle = resolvedStyle,
        manualSpeakerId = speakerId,
        isFullCastEnabled = isFullCastEnabled,
        isFullCastSuggested = CharacterCastEngine.isFullCastSuggested(resolvedStyle),
        castConfig = castConfig,
        previewingCastRole = null,
        previewingSpeakerId = null,
        statusMessage = null,
      )
    }

    if (documentId != null && sentences.isNotEmpty()) {
      viewModelScope.launch(Dispatchers.IO) {
        runCatching { repository.updateTotalSentences(documentId, sentences.size) }
      }
    }
  }

  fun onPlayPauseClicked() {
    val state = _uiState.value
    if (state.sentencesList.isEmpty()) return

    val controller = mediaController
    val isCurrentlyActive = state.isPlaying || playWhenSynthesized || (controller?.isPlaying == true)

    if (isCurrentlyActive) {
      playWhenSynthesized = false
      controller?.pause()
      synthesisQueue.pause()
      _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
    } else {
      stopVoicePreview()
      playWhenSynthesized = true
      _uiState.update { it.copy(isPlaying = true, isBuffering = true, statusMessage = null) }
      val currentParent = loadedItemId?.let(::parseParentSentenceIndex)
      if (
        controller != null &&
          currentParent == state.currentSentenceIndex &&
          controller.currentMediaItem != null &&
          controller.playbackState != Player.STATE_ENDED
      ) {
        controller.play()
        loadedItemId?.let { synthesisQueue.onItemStarted(it) }
      } else {
        resetPlayerQueue()
        synthesisQueue.playSentence(state.currentSentenceIndex)
      }
    }
  }

  fun onSentenceClicked(index: Int) {
    val sentences = _uiState.value.sentencesList
    if (index !in sentences.indices) return

    stopVoicePreview()
    resetPlayerQueue()
    playWhenSynthesized = true
    updateCurrentSentenceIndex(index, isPlaying = true, isBuffering = true)
    synthesisQueue.playSentence(index)
  }

  fun onSeekToSentence(index: Int) {
    val state = _uiState.value
    val sentences = state.sentencesList
    if (index !in sentences.indices) return
    if (index == state.currentSentenceIndex) return

    val wasPlaying = state.isPlaying || playWhenSynthesized
    resetPlayerQueue()
    if (wasPlaying) {
      playWhenSynthesized = true
      updateCurrentSentenceIndex(index, isPlaying = true, isBuffering = true)
      synthesisQueue.playSentence(index)
    } else {
      playWhenSynthesized = false
      updateCurrentSentenceIndex(index, isPlaying = false, isBuffering = false)
    }
  }

  fun onSeekRelativeSeconds(deltaSeconds: Int) {
    val state = _uiState.value
    val sentences = state.sentencesList
    if (sentences.isEmpty() || deltaSeconds == 0) return

    val controller = mediaController
    val currentIdx = state.currentSentenceIndex
    val deltaMs = deltaSeconds * 1000L

    if (controller != null && controller.currentMediaItem != null) {
      val duration = controller.duration
      val pos = controller.currentPosition
      if (deltaMs < 0 && pos >= -deltaMs) {
        controller.seekTo(pos + deltaMs)
        return
      }
      if (deltaMs > 0 && duration > 0 && pos + deltaMs < duration) {
        controller.seekTo(pos + deltaMs)
        return
      }
    }

    val sentenceSteps =
      if (kotlin.math.abs(deltaSeconds) >= 25) {
        if (deltaSeconds > 0) 3 else -3
      } else {
        if (deltaSeconds > 0) 1 else -1
      }
    val targetIdx = (currentIdx + sentenceSteps).coerceIn(0, sentences.lastIndex)
    if (targetIdx != currentIdx) {
      val wasPlaying = state.isPlaying || playWhenSynthesized
      if (wasPlaying) {
        onSentenceClicked(targetIdx)
      } else {
        updateCurrentSentenceIndex(targetIdx, isPlaying = false, isBuffering = false)
      }
    } else if (deltaMs < 0) {
      controller?.seekTo(0L)
    }
  }

  fun onRewind10SecondsClicked() {
    onSeekRelativeSeconds(-10)
  }

  fun onStepSentence(delta: Int) {
    val state = _uiState.value
    val sentences = state.sentencesList
    if (sentences.isEmpty() || delta == 0) return
    val targetIdx = (state.currentSentenceIndex + delta).coerceIn(0, sentences.lastIndex)
    if (targetIdx == state.currentSentenceIndex) return
    val wasPlaying = state.isPlaying || playWhenSynthesized
    if (wasPlaying) {
      onSentenceClicked(targetIdx)
    } else {
      updateCurrentSentenceIndex(targetIdx, isPlaying = false, isBuffering = false)
    }
  }

  fun onSpeedChange(speed: Float) {
    val clamped = speed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
    _uiState.update { it.copy(playbackSpeed = clamped) }
    mediaController?.playbackParameters = PlaybackParameters(clamped, 1.0f)
    boundService?.setPlaybackSpeed(clamped)
    persistVoicePreferencesToRoom(
      readingStyle = _uiState.value.selectedReadingStyle,
      speakerId = _uiState.value.manualSpeakerId,
      playbackSpeed = clamped,
    )
  }

  fun onReadingStyleSelected(style: ReadingStyle) {
    val effective = ReadingStyleEngine.resolveEffectiveStyle(style, documentOpeningSample)
    val suggestedSpeed = effective.baseSpeedMultiplier.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
    val currentSpeaker = _uiState.value.manualSpeakerId
    pruneUpcomingMediaItems()
    ttsEngineManager.configureStyleAndVoice(
      selected = style,
      documentOpeningText = documentOpeningSample,
      speakerId = currentSpeaker,
      invalidateQueued = true,
    )
    mediaController?.playbackParameters = PlaybackParameters(suggestedSpeed, 1.0f)
    boundService?.setPlaybackSpeed(suggestedSpeed)
    _uiState.update {
      it.copy(
        selectedReadingStyle = style,
        effectiveReadingStyle = effective,
        isFullCastSuggested = CharacterCastEngine.isFullCastSuggested(effective),
        playbackSpeed = suggestedSpeed,
      )
    }
    persistVoicePreferencesToRoom(
      readingStyle = style,
      speakerId = currentSpeaker,
      playbackSpeed = suggestedSpeed,
    )
  }

  fun onSpeakerOverrideSelected(speakerId: Int?) {
    val state = _uiState.value
    pruneUpcomingMediaItems()
    ttsEngineManager.configureStyleAndVoice(
      selected = state.selectedReadingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = speakerId,
      invalidateQueued = true,
    )
    _uiState.update { it.copy(manualSpeakerId = speakerId) }
    persistVoicePreferencesToRoom(
      readingStyle = state.selectedReadingStyle,
      speakerId = speakerId,
      playbackSpeed = state.playbackSpeed,
    )
  }

  fun onToggleFullCast(enabled: Boolean) {
    val state = _uiState.value
    if (state.isFullCastEnabled == enabled) return
    pruneUpcomingMediaItems()
    ttsEngineManager.configureStyleAndVoice(
      selected = state.selectedReadingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = state.manualSpeakerId,
      isFullCastEnabled = enabled,
      castConfig = state.castConfig,
      resetCastMemory = true,
      invalidateQueued = true,
    )
    _uiState.update { it.copy(isFullCastEnabled = enabled) }
    persistFullCastPreferencesToRoom(enabled, state.castConfig)
  }

  fun onCastVoiceSelected(role: CastRole, speakerId: Int?) {
    val state = _uiState.value
    val updatedConfig = state.castConfig.withRoleSid(role, speakerId)
    pruneUpcomingMediaItems()
    ttsEngineManager.configureStyleAndVoice(
      selected = state.selectedReadingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = state.manualSpeakerId,
      isFullCastEnabled = state.isFullCastEnabled,
      castConfig = updatedConfig,
      resetCastMemory = true,
      invalidateQueued = true,
    )
    _uiState.update { it.copy(castConfig = updatedConfig) }
    persistFullCastPreferencesToRoom(state.isFullCastEnabled, updatedConfig)
  }

  fun onPreviewCastVoice(role: CastRole) {
    val state = _uiState.value
    val speakerCount = state.availableSpeakersCount.takeIf { it > 0 } ?: 53
    val targetSid =
      CharacterCastEngine.effectiveSidForRole(
        role = role,
        castConfig = state.castConfig,
        numSpeakers = speakerCount,
        manualNarratorSid = state.manualSpeakerId,
      )
    val sampleLine =
      when (role) {
        CastRole.NARRATOR -> "The evening train slipped quietly past the lantern-lit station."
        CastRole.FEMALE_LEAD -> "Wait for me by the garden gate, I have news."
        CastRole.MALE_LEAD -> "Don't worry, we will find a way through before dawn."
        CastRole.SUPPORTING_FEMALE -> "Did you hear that sound coming from upstairs?"
        CastRole.SUPPORTING_MALE -> "Keep your voice down, someone might be listening."
      }

    pauseBookForPreview()
    stopVoicePreview()
    _uiState.update { it.copy(previewingCastRole = role, previewingSpeakerId = null) }
    launchPreviewPlayback(targetSid, sampleLine)
  }

  fun onHindiVoiceEngineSelected(engine: HindiVoiceEngine) {
    if (_uiState.value.hindiVoiceEngine == engine) return
    pruneUpcomingMediaItems()
    ttsEngineManager.setHindiVoiceEngine(engine, invalidateQueued = true)
    _uiState.update { it.copy(hindiVoiceEngine = engine) }
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { readerPreferences.setHindiVoiceEngine(engine) }
    }
  }

  fun onRefreshSystemHindiVoices() {
    ttsEngineManager.refreshSystemHindiVoices()
  }

  fun onPreviewVoiceBySpeakerId(speakerId: Int, sampleText: String? = null) {
    val state = _uiState.value
    val isHindiKokoro =
      speakerId in 31..34 && (state.availableSpeakersCount >= 35 || voicePackManager.detectedSpeakerCount.value >= 35)
    val line =
      sampleText
        ?: if (isHindiKokoro) {
          "नमस्ते, मैं आपके लिए यह किताब शांति और स्पष्टता से पढ़ रहा हूँ।"
        } else {
          "The evening train slipped quietly past the lantern-lit station."
        }

    // Pause active book narration cleanly so preview clip never overlaps.
    pauseBookForPreview()
    stopVoicePreview()
    _uiState.update { it.copy(previewingSpeakerId = speakerId, previewingCastRole = null) }
    launchPreviewPlayback(speakerId, line, forceKokoro = isHindiKokoro)
  }

  fun onStopVoicePreview() {
    stopVoicePreview()
  }

  private fun pauseBookForPreview() {
    val state = _uiState.value
    if (state.isPlaying || playWhenSynthesized) {
      playWhenSynthesized = false
      mediaController?.pause()
      synthesisQueue.pause()
      _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
    }
  }

  private fun launchPreviewPlayback(
    targetSid: Int,
    sampleLine: String,
    forceKokoro: Boolean = false,
  ) {
    previewJob =
      viewModelScope.launch {
        val wavFile = ttsEngineManager.synthesizeVoicePreview(targetSid, sampleLine, forceKokoro = forceKokoro)
        if (wavFile == null || !wavFile.isFile) {
          _uiState.update {
            it.copy(
              previewingCastRole = null,
              previewingSpeakerId = null,
              statusMessage = appContext.getString(R.string.full_cast_preview_failed),
            )
          }
          return@launch
        }
        runCatching {
          val player = MediaPlayer()
          previewPlayer = player
          player.setDataSource(wavFile.absolutePath)
          player.setOnCompletionListener {
            stopVoicePreview()
          }
          player.setOnErrorListener { _, _, _ ->
            stopVoicePreview()
            true
          }
          player.prepare()
          player.start()
        }.onFailure {
          stopVoicePreview()
        }
      }
  }

  private fun stopVoicePreview() {
    previewJob?.cancel()
    previewJob = null
    val player = previewPlayer
    previewPlayer = null
    if (player != null) {
      runCatching {
        if (player.isPlaying) player.stop()
        player.release()
      }
    }
    _uiState.update {
      if (it.previewingCastRole != null || it.previewingSpeakerId != null) {
        it.copy(previewingCastRole = null, previewingSpeakerId = null)
      } else {
        it
      }
    }
  }

  private fun persistVoicePreferencesToRoom(
    readingStyle: ReadingStyle,
    speakerId: Int?,
    playbackSpeed: Float,
  ) {
    val docId = _uiState.value.documentId ?: return
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        repository.updateVoicePreferences(
          documentId = docId,
          readingStyle = readingStyle.name,
          speakerId = speakerId,
          playbackSpeed = playbackSpeed,
        )
      }
    }
  }

  private fun persistFullCastPreferencesToRoom(
    isFullCastEnabled: Boolean,
    castConfig: CastVoiceConfig,
  ) {
    val docId = _uiState.value.documentId ?: return
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        repository.updateFullCastPreferences(
          documentId = docId,
          isFullCastEnabled = isFullCastEnabled,
          castVoiceConfig = castConfig.toStorageString(),
        )
      }
    }
  }

  fun onSetSleepTimer(minutes: Int) {
    if (!isServiceBound) {
      bindPlaybackService()
    }
    if (minutes <= 0) {
      boundService?.cancelSleepTimer()
      _uiState.update {
        it.copy(sleepTimerRemainingSec = null, isSleepAtEndOfChapter = false)
      }
    } else {
      boundService?.startSleepTimer(minutes)
      _uiState.update { it.copy(isSleepAtEndOfChapter = false) }
    }
  }

  fun onSetSleepEndOfChapter() {
    if (!isServiceBound) {
      bindPlaybackService()
    }
    boundService?.startEndOfChapterTimer()
    _uiState.update {
      it.copy(sleepTimerRemainingSec = null, isSleepAtEndOfChapter = true)
    }
  }

  fun onBookmarkQuote() {
    val state = _uiState.value
    if (state.sentencesList.isEmpty()) return
    val idx = state.currentSentenceIndex
    val updated = state.bookmarkedIndices.toMutableSet()
    val added = updated.add(idx)
    if (!added) {
      updated.remove(idx)
    }
    val message =
      appContext.getString(if (added) R.string.quote_bookmarked else R.string.quote_unbookmarked)
    _uiState.update { it.copy(bookmarkedIndices = updated, statusMessage = message) }
  }

  fun onCropFractionsChanged(topFraction: Float, bottomFraction: Float) {
    val safeTop = topFraction.coerceIn(0f, 0.25f)
    val safeBottom = bottomFraction.coerceIn(0f, 0.25f)
    _uiState.update {
      it.copy(topCropFraction = safeTop, bottomCropFraction = safeBottom)
    }
    val docId = _uiState.value.documentId ?: return
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { repository.updateCropFractions(docId, safeTop, safeBottom) }
    }
  }

  fun clearStatusMessage() {
    _uiState.update { it.copy(statusMessage = null) }
  }

  private fun updateCurrentSentenceIndex(
    index: Int,
    isPlaying: Boolean? = null,
    isBuffering: Boolean = false,
  ) {
    boundService?.updateActiveSentenceIndex(index)
    _uiState.update { current ->
      current.copy(
        currentSentenceIndex = index,
        isPlaying = isPlaying ?: current.isPlaying,
        isBuffering = isBuffering,
        statusMessage = if (isPlaying == true) null else current.statusMessage,
      )
    }
    persistProgressToRoom(index)
  }

  private fun persistProgressToRoom(index: Int) {
    val docId = _uiState.value.documentId ?: return
    val timestamp = System.currentTimeMillis()
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { repository.updateProgress(docId, index, timestamp) }
    }
  }

  private fun handleSleepFadeCompleted(preFadeSentenceIndex: Int, rewindSentences: Int) {
    playWhenSynthesized = false
    resetPlayerQueue()
    synthesisQueue.pause()

    val maxIndex = (_uiState.value.sentencesList.size - 1).coerceAtLeast(0)
    val targetIndex = (preFadeSentenceIndex - rewindSentences).coerceIn(0, maxIndex)

    boundService?.updateActiveSentenceIndex(targetIndex)
    _uiState.update {
      it.copy(
        currentSentenceIndex = targetIndex,
        isPlaying = false,
        isBuffering = false,
        sleepTimerRemainingSec = null,
        isSleepAtEndOfChapter = false,
        statusMessage = appContext.getString(R.string.sleep_timer_paused_recap),
      )
    }
    persistProgressToRoom(targetIndex)
  }

  private fun connectMediaController() {
    val token = SessionToken(appContext, ComponentName(appContext, PlaybackForegroundService::class.java))
    val future = MediaController.Builder(appContext, token).buildAsync()
    controllerFuture = future
    future.addListener(
      {
        runCatching { future.get() }.onSuccess { controller ->
          mediaController = controller
          controller.addListener(playerListener)
          controller.playbackParameters = PlaybackParameters(_uiState.value.playbackSpeed, 1.0f)
        }
      },
      ContextCompat.getMainExecutor(appContext),
    )
  }

  private fun bindPlaybackService() {
    val intent =
      Intent(appContext, PlaybackForegroundService::class.java).apply {
        action = PlaybackForegroundService.ACTION_LOCAL_BIND
      }
    appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
  }

  private fun observeActiveEngine() {
    viewModelScope.launch {
      launch {
        ttsEngineManager.activeEngine.collect { engine ->
          _uiState.update { it.copy(activeEngine = engine) }
        }
      }
      launch {
        ttsEngineManager.numSpeakers.collect { count ->
          _uiState.update { it.copy(availableSpeakersCount = count) }
        }
      }
      launch {
        ttsEngineManager.systemHindiVoiceStatus.collect { status ->
          _uiState.update { it.copy(systemHindiVoiceStatus = status) }
        }
      }
      launch {
        readerPreferences.prefsFlow.collect { prefs ->
          ttsEngineManager.setHindiVoiceEngine(prefs.hindiVoiceEngine, invalidateQueued = false)
          _uiState.update { it.copy(hindiVoiceEngine = prefs.hindiVoiceEngine) }
        }
      }
    }
  }

  private fun observeSynthesisQueue() {
    viewModelScope.launch {
      launch {
        synthesisQueue.state.collect { queueState ->
          when (queueState) {
            is QueueState.Buffering -> {
              if (playWhenSynthesized) {
                _uiState.update { it.copy(isBuffering = true) }
              }
            }
            is QueueState.Ready -> {
              val activeItem = queueState.currentItem
              val targetItemId = activeItem?.itemId ?: queueState.currentIndex.toString()
              updateCurrentSentenceIndex(queueState.currentIndex, isBuffering = false)
              if (playWhenSynthesized && loadedItemId != targetItemId) {
                val itemsToQueue =
                  if (activeItem != null) {
                    listOf(activeItem) + queueState.upcomingItems
                  } else {
                    listOf(
                      SynthesizedItem(
                        slotIndex = queueState.currentIndex,
                        itemId = targetItemId,
                        parentSentenceIndex = queueState.currentIndex,
                        chunkIndex = 0,
                        totalChunksInSentence = 1,
                        wavFile = queueState.wavFile,
                      ),
                    )
                  }
                startPlaylistWithItems(itemsToQueue)
              }
            }
            is QueueState.Error -> {
              playWhenSynthesized = false
              _uiState.update {
                it.copy(
                  isBuffering = false,
                  isPlaying = false,
                  statusMessage = queueState.message,
                )
              }
            }
          }
        }
      }
      launch {
        synthesisQueue.itemReadyEvents.collect { readyItem ->
          if (!playWhenSynthesized) return@collect
          val anchor = loadedItemId ?: return@collect
          appendContiguousReadyItems(mediaItemIdAnchor = anchor, hint = readyItem)
        }
      }
    }
  }

  private fun startPlaylistWithItems(items: List<SynthesizedItem>) {
    val controller = mediaController ?: return
    if (items.isEmpty()) return
    val mediaItems = items.map(::buildMediaItem)
    enqueuedItemIds.clear()
    items.forEach { enqueuedItemIds.add(it.itemId) }
    loadedItemId = items.first().itemId
    controller.playbackParameters = PlaybackParameters(_uiState.value.playbackSpeed, 1.0f)
    controller.setMediaItems(mediaItems, /* startIndex= */ 0, /* startPositionMs= */ 0L)
    controller.prepare()
    controller.play()
  }

  private fun appendContiguousReadyItems(
    mediaItemIdAnchor: String,
    hint: SynthesizedItem? = null,
  ) {
    val controller = mediaController ?: return
    val upcoming = synthesisQueue.getContiguousReadyFrom(mediaItemIdAnchor)
    for (item in upcoming) {
      if (enqueuedItemIds.add(item.itemId)) {
        controller.addMediaItem(buildMediaItem(item))
      }
    }
    if (hint != null && hint.itemId !in enqueuedItemIds && upcoming.isEmpty()) {
      // Only append hint if it directly follows the active anchor to keep order strictly gapless.
      val anchorParent = parseParentSentenceIndex(mediaItemIdAnchor) ?: return
      if (hint.parentSentenceIndex == anchorParent && hint.chunkIndex > 0) {
        if (enqueuedItemIds.add(hint.itemId)) {
          controller.addMediaItem(buildMediaItem(hint))
        }
      }
    }
  }

  private fun buildMediaItem(item: SynthesizedItem): MediaItem {
    val state = _uiState.value
    val sentenceText = state.sentencesList.getOrNull(item.parentSentenceIndex)?.text.orEmpty()
    val metadata =
      MediaMetadata.Builder()
        .setTitle(state.documentTitle.ifBlank { appContext.getString(R.string.app_name) })
        .setArtist(sentenceText)
        .build()
    return MediaItem.Builder()
      .setUri(Uri.fromFile(item.wavFile))
      .setMediaId(item.itemId)
      .setMediaMetadata(metadata)
      .build()
  }

  private fun pruneUpcomingMediaItems() {
    val controller = mediaController ?: return
    val keepUpTo = controller.currentMediaItemIndex
    if (keepUpTo >= 0 && controller.mediaItemCount > keepUpTo + 1) {
      val removedCount = controller.mediaItemCount - (keepUpTo + 1)
      val toDrop = enqueuedItemIds.toList().takeLast(removedCount)
      enqueuedItemIds.removeAll(toDrop.toSet())
      controller.removeMediaItems(keepUpTo + 1, controller.mediaItemCount)
    }
  }

  private fun resetPlayerQueue() {
    loadedItemId = null
    enqueuedItemIds.clear()
    mediaController?.stop()
    mediaController?.clearMediaItems()
  }

  private fun parseParentSentenceIndex(itemId: String): Int? =
    itemId.substringBefore('_').toIntOrNull()

  override fun onCleared() {
    stopVoicePreview()
    serviceCollectorsJob?.cancel()
    mediaController?.removeListener(playerListener)
    controllerFuture?.let { MediaController.releaseFuture(it) }
    controllerFuture = null
    mediaController = null
    if (isServiceBound) {
      boundService?.setSentenceNavigationCallbacks(onNext = null, onPrevious = null)
      runCatching { appContext.unbindService(serviceConnection) }
      isServiceBound = false
    }
    boundService = null
    ttsEngineManager.close()
    super.onCleared()
  }

  companion object {
    const val MIN_PLAYBACK_SPEED = 0.75f
    const val MAX_PLAYBACK_SPEED = 2.0f
  }
}
