package com.example.ui.reader

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.example.BuildConfig
import com.example.ReaderApplication
import com.example.R
import com.example.SessionTraceLogger
import com.example.data.AppDatabase
import com.example.data.AudioBookmarkEntity
import com.example.data.HindiVoiceEngine
import com.example.data.LibraryRepository
import com.example.data.ListenLogEntry
import com.example.data.MixedVoiceMode
import com.example.data.PronunciationRuleEntity
import com.example.data.ReaderPreferences
import com.example.data.VoicePackManager
import com.example.ui.theme.AmbienceMode
import com.example.ui.theme.VoiceEqPreset
import com.example.engine.audio.ActiveTtsEngine
import com.example.engine.audio.AudioSynthesisQueue
import com.example.engine.audio.PlaybackForegroundService
import com.example.engine.audio.QueueState
import com.example.engine.audio.SynthesizedItem
import com.example.engine.audio.SystemHindiVoiceStatus
import com.example.engine.audio.TtsEngineManager
import com.example.engine.text.CastRole
import com.example.engine.text.CastVoiceConfig
import com.example.engine.text.CharacterCastEngine
import com.example.engine.text.EpubAndWebExtractor
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.LanguageAndProsodyRouter
import com.example.engine.text.PdfCleanExtractor
import com.example.engine.text.ReadingStyle
import com.example.engine.text.ReadingStyleEngine
import com.example.engine.text.SpeechChunk
import com.example.engine.text.SpeechChunkCodec
import com.example.engine.text.SpokenTextNormalizer
import com.example.engine.text.VoiceRole
import com.example.ui.library.LibraryViewModel
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
  val activeBlendKey: String? = null,
  val availableSpeakersCount: Int = 0,
  val isFullCastEnabled: Boolean = false,
  val isFullCastSuggested: Boolean = false,
  val castConfig: CastVoiceConfig = CastVoiceConfig(),
  val previewingCastRole: CastRole? = null,
  val previewingSpeakerId: Int? = null,
  val previewingBlendKey: String? = null,
  val hindiVoiceEngine: HindiVoiceEngine = HindiVoiceEngine.SYSTEM_HI_IN,
  val mixedVoiceMode: MixedVoiceMode = MixedVoiceMode.SEPARATE,
  val systemHindiVoiceStatus: SystemHindiVoiceStatus = SystemHindiVoiceStatus(),
  val isCurrentDocHindi: Boolean = false,
  val isMissingOfflineHindiVoice: Boolean = false,
  val hindiInstallBannerDismissed: Boolean = false,
  val studioVoiceBannerDismissed: Boolean = false,
  val hasCompletedPositiveMilestone: Boolean = false,
  val pronunciationRuleCount: Int = 0,
  val loopStartIndex: Int? = null,
  val loopEndIndex: Int? = null,
  val listenLog: List<ListenLogEntry> = emptyList(),
  val statusMessage: String? = null,
  val debugEngineNotice: String? = null,
)

enum class PlaybackErrorAction {
  RETRY_CURRENT,
  SKIP_TO_NEXT,
  STOP_WITH_ERROR,
}

@OptIn(UnstableApi::class)
class ReaderPlayerViewModel(application: Application) : AndroidViewModel(application) {

  private val appContext = application.applicationContext
  private val repository: LibraryRepository by lazy {
    val db = AppDatabase.getInstance(appContext)
    LibraryRepository(
      documentDao = db.documentDao(),
      bookmarkDao = db.audioBookmarkDao(),
      pronunciationRuleDao = db.pronunciationRuleDao(),
      context = appContext,
    )
  }
  val voicePackManager: VoicePackManager =
    (application as? ReaderApplication)?.voicePackManager ?: VoicePackManager(appContext)
  private val readerPreferences: ReaderPreferences =
    (application as? ReaderApplication)?.readerPreferences ?: ReaderPreferences(appContext)
  private val ttsEngineManager =
    TtsEngineManager(
      context = appContext,
      voicePackManager = voicePackManager,
      scope = viewModelScope,
      onInvalidateQueuedSession = ::resyncActiveSessionFromEngineChange,
      onCharacterVoicesChanged = ::onCharacterVoicesDiscovered,
    )
  private val synthesisQueue get() = ttsEngineManager.synthesisQueue

  private val _uiState = MutableStateFlow(ReaderUiState())
  val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

  private var controllerFuture: ListenableFuture<MediaController>? = null
  private var mediaController: MediaController? = null
  private var boundService: PlaybackForegroundService? = null
  private var isServiceBound = false
  private var serviceCollectorsJob: Job? = null

  private val activeSessionId = AtomicLong(0L)
  private var playWhenSynthesized = false
  private var loadedItemId: String? = null
  private val enqueuedItemIds = LinkedHashSet<String>()
  private var documentOpeningSample: String = ""
  private var previewPlayer: MediaPlayer? = null
  private var previewJob: Job? = null
  private var bookmarksObserverJob: Job? = null
  private var persistedBookmarksBySentence: Map<Int, List<AudioBookmarkEntity>> = emptyMap()
  private var hasLoadedPronunciationRules = false
  private var listeningTrackerJob: Job? = null
  private val listeningTrackerLock = Any()
  private var activePlaySegmentStartMs: Long = 0L
  private data class PendingPlaylistRequest(
    val items: List<SynthesizedItem>,
    val startIndex: Int,
    val startPositionMs: Long,
    val autoPlay: Boolean,
    val sessionId: Long,
  )

  private var loadingDocumentId: Long? = null
  private var loadingDocumentJob: Job? = null
  private var pendingAutoPlayDocumentId: Long? = null
  private var pendingPlaylistRequest: PendingPlaylistRequest? = null
  private var pendingWakeSeekSentenceIndex: Int? = null
  private var pendingWakeSeekPositionMs: Long = 0L
  private var lastPausedAtMs: Long = 0L
  private var pauseRewindAppliedForPause: Boolean = false
  private var sessionListenedTransitions: Int = 0
  private var retriedErrorSentenceIndex: Int? = null
  private var existingPronunciationWords: Set<String> = emptySet()
  private var latestListenLogByBook: Map<String, List<ListenLogEntry>> = emptyMap()
  private var latestVoiceEqPreset: VoiceEqPreset = VoiceEqPreset.NATURAL
  private var latestAmbienceMode: AmbienceMode = AmbienceMode.OFF
  private var latestAmbienceVolume: Float = com.example.data.ReaderPrefs.DEFAULT_AMBIENCE_VOLUME
  private var latestShakeToExtendSleep: Boolean = false
  private var activeBookLogKey: String? = null

  val activeCacheSessionId: Long
    get() = activeSessionId.get()

  private val playerListener =
    object : Player.Listener {
      override fun onIsPlayingChanged(isPlaying: Boolean) {
        SessionTraceLogger.play("is_playing", "playing" to isPlaying)
        if (isPlaying) {
          retriedErrorSentenceIndex = null
          _uiState.update { it.copy(isPlaying = true, isBuffering = false) }
          startListeningTracker()
        } else {
          stopAndFlushListeningTracker()
          if (!playWhenSynthesized) {
            _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
          }
        }
      }

      override fun onPlayerError(error: PlaybackException) {
        SessionTraceLogger.error("Media3", error, detail = "code=${error.errorCodeName}")
        SessionTraceLogger.play("player_error", "code" to error.errorCodeName)
        val state = _uiState.value
        val failedIdx = state.currentSentenceIndex
        val action =
          decidePlaybackErrorAction(
            failedIndex = failedIdx,
            totalSentences = state.sentencesList.size,
            alreadyRetriedIndex = retriedErrorSentenceIndex,
          )
        when (action) {
          PlaybackErrorAction.RETRY_CURRENT -> {
            retriedErrorSentenceIndex = failedIdx
            val newSessionId = advanceAndHardStopSession()
            playWhenSynthesized = true
            _uiState.update {
              it.copy(
                isBuffering = true,
                statusMessage = "Playback hiccup — retrying sentence…",
              )
            }
            synthesisQueue.playSentence(failedIdx, sessionId = newSessionId, fastStart = true)
          }
          PlaybackErrorAction.SKIP_TO_NEXT -> {
            retriedErrorSentenceIndex = null
            val nextIdx = (failedIdx + 1).coerceIn(0, state.sentencesList.lastIndex)
            val newSessionId = advanceAndHardStopSession()
            playWhenSynthesized = true
            updateCurrentSentenceIndex(nextIdx, isPlaying = true, isBuffering = true, sessionId = newSessionId)
            _uiState.update {
              it.copy(statusMessage = "Skipped an unreadable sentence to keep playing.")
            }
            synthesisQueue.playSentence(nextIdx, sessionId = newSessionId, fastStart = true)
          }
          PlaybackErrorAction.STOP_WITH_ERROR -> {
            retriedErrorSentenceIndex = null
            playWhenSynthesized = false
            _uiState.update {
              it.copy(
                isPlaying = false,
                isBuffering = false,
                statusMessage = "Couldn't play audio. Tap play to try again.",
              )
            }
          }
        }
      }

      override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
        // Keep _uiState.playbackSpeed as the user's speed preference; style multipliers apply per item.
      }

      override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (mediaItem == null || !playWhenSynthesized) return
        val currentSession = activeSessionId.get()
        val itemSession = extractSessionId(mediaItem)
        if (itemSession == null || itemSession != currentSession) return
        val itemId = mediaItem.mediaId.takeIf { it.isNotBlank() } ?: return
        val parentIdx = AudioSynthesisQueue.parseParentSentenceIndex(itemId) ?: return
        loadedItemId = itemId

        applyStylePlaybackParameters(mediaController, parentIdx)

        val state = _uiState.value
        val loopStart = state.loopStartIndex
        val loopEnd = state.loopEndIndex
        if (
          loopStart != null &&
          loopEnd != null &&
          loopStart in state.sentencesList.indices &&
          loopEnd in state.sentencesList.indices &&
          loopStart <= loopEnd &&
          parentIdx > loopEnd
        ) {
          restartLoopAt(loopStart)
          return
        }
        if (parentIdx != state.currentSentenceIndex && parentIdx in state.sentencesList.indices) {
          sessionListenedTransitions++
          val nextChunk = state.sentencesList[parentIdx]
          val reachedChapterEnd =
            state.isSleepAtEndOfChapter &&
              (nextChunk.voiceRole == VoiceRole.HEADING || parentIdx == state.sentencesList.lastIndex)
          if (reachedChapterEnd) {
            boundService?.triggerEndOfChapterFade(sessionId = currentSession)
          }
          val finishedChapterHeading =
            sessionListenedTransitions >= 3 &&
              (nextChunk.voiceRole == VoiceRole.HEADING || nextChunk.isHeading)
          if (finishedChapterHeading && !state.hasCompletedPositiveMilestone) {
            _uiState.update { it.copy(hasCompletedPositiveMilestone = true) }
          }
          // Keep Spotlight strictly synced to the parent sentence index until all its sub-chunks finish.
          updateCurrentSentenceIndex(parentIdx, isBuffering = false, sessionId = currentSession)
        }
        synthesisQueue.onItemStarted(itemId, sessionId = currentSession)
        appendContiguousReadyItems(mediaItemIdAnchor = itemId, sessionId = currentSession)
      }

      private var lastLoggedPlaybackStateLabel: String? = null

      override fun onPlaybackStateChanged(playbackState: Int) {
        if (SessionTraceLogger.isEnabled) {
          val stateLabel =
            when (playbackState) {
              Player.STATE_IDLE -> "IDLE"
              Player.STATE_BUFFERING -> "BUFFERING"
              Player.STATE_READY -> "READY"
              Player.STATE_ENDED -> "ENDED"
              else -> playbackState.toString()
            }
          if (stateLabel != lastLoggedPlaybackStateLabel) {
            lastLoggedPlaybackStateLabel = stateLabel
            SessionTraceLogger.play("state", "state" to stateLabel)
          }
        }
        if (playbackState == Player.STATE_ENDED && playWhenSynthesized) {
          val currentSession = activeSessionId.get()
          val controller = mediaController
          val activeItem = controller?.currentMediaItem
          val activeItemSession = activeItem?.let(::extractSessionId)
          if (activeItemSession != null && activeItemSession != currentSession) return

          val loopState = _uiState.value
          val lStart = loopState.loopStartIndex
          val lEnd = loopState.loopEndIndex
          if (
            lStart != null &&
            lEnd != null &&
            lStart in loopState.sentencesList.indices &&
            lEnd in loopState.sentencesList.indices &&
            lStart <= lEnd &&
            loopState.currentSentenceIndex >= lEnd
          ) {
            restartLoopAt(lStart)
            return
          }

          val lastItem = loadedItemId
          if (lastItem != null) {
            if (AudioSynthesisQueue.parseSessionId(lastItem) != currentSession) return
            val hasNextSlot = synthesisQueue.hasNextSlotAfter(lastItem, sessionId = currentSession)
            val nextAlreadyReady = synthesisQueue.isNextSlotReadyAfter(lastItem, sessionId = currentSession)
            if (!hasNextSlot) {
              playWhenSynthesized = false
              val finishedBook =
                _uiState.value.sentencesList.size >= 3 && sessionListenedTransitions >= 2
              _uiState.update {
                it.copy(
                  isPlaying = false,
                  isBuffering = false,
                  hasCompletedPositiveMilestone = it.hasCompletedPositiveMilestone || finishedBook,
                )
              }
              return
            }
            if (!nextAlreadyReady) {
              _uiState.update { it.copy(isBuffering = true) }
            }
            synthesisQueue.onItemCompleted(lastItem, sessionId = currentSession)
            val nextParent = synthesisQueue.parentIndexOfActiveSlot()
            val state = _uiState.value
            if (nextParent in state.sentencesList.indices && nextParent != state.currentSentenceIndex) {
              updateCurrentSentenceIndex(nextParent, isBuffering = !nextAlreadyReady, sessionId = currentSession)
            }
          } else {
            val state = _uiState.value
            val finishedIndex = state.currentSentenceIndex
            val nextIndex = finishedIndex + 1
            if (nextIndex in state.sentencesList.indices) {
              val nextReady = synthesisQueue.getCachedFile(nextIndex) != null
              updateCurrentSentenceIndex(nextIndex, isBuffering = !nextReady, sessionId = currentSession)
              synthesisQueue.onSentenceCompleted(finishedIndex)
            } else {
              playWhenSynthesized = false
              val finishedBook = state.sentencesList.size >= 3 && sessionListenedTransitions >= 2
              _uiState.update {
                it.copy(
                  isPlaying = false,
                  isBuffering = false,
                  hasCompletedPositiveMilestone = it.hasCompletedPositiveMilestone || finishedBook,
                )
              }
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
        service.setActiveSessionId(activeSessionId.get())
        service.setPlaybackSpeed(_uiState.value.playbackSpeed)
        service.setVoiceEqPreset(latestVoiceEqPreset)
        service.setAmbience(latestAmbienceMode, latestAmbienceVolume)
        service.setShakeToExtendSleepEnabled(latestShakeToExtendSleep)
        service.updateActiveSentenceIndex(
          index = _uiState.value.currentSentenceIndex,
          sessionId = activeSessionId.get(),
          documentId = _uiState.value.documentId,
        )
        service.setSentenceNavigationCallbacks(
          onNext = { onStepSentence(+1) },
          onPrevious = { onStepSentence(-1) },
        )
        service.setWakeTargetResolver { preFadeIdx, currentPosMs ->
          val snapshot = _uiState.value
          computeSleepWakeTarget(
            sentences = snapshot.sentencesList,
            playbackSpeed = snapshot.playbackSpeed,
            preFadeSentenceIndex = preFadeIdx,
            currentPositionMs = currentPosMs,
          )
        }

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
                  handleSleepFadeCompleted(event.wakeSentenceIndex)
                  service.clearSleepCompletionEvent()
                }
              }
            }
            launch {
              service.sleepExtendedEvent.collect { eventTs ->
                if (eventTs != null) {
                  _uiState.update {
                    it.copy(statusMessage = appContext.getString(R.string.sleep_extended_shake))
                  }
                  service.clearSleepExtendedEvent()
                }
              }
            }
          }
      }

      override fun onServiceDisconnected(name: ComponentName?) {
        serviceCollectorsJob?.cancel()
        boundService?.setSentenceNavigationCallbacks(onNext = null, onPrevious = null)
        boundService?.setWakeTargetResolver(null)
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

  /** Warms Kokoro (if installed) and Android hi-IN TTS off the critical cold-start path. */
  fun prewarmEngines() {
    ttsEngineManager.prewarmEngines()
  }

  fun openBook(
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
    loadDocument(
      title = title,
      sentences = sentences,
      documentId = documentId,
      initialSentenceIndex = initialSentenceIndex,
      topCropFraction = topCropFraction,
      bottomCropFraction = bottomCropFraction,
      readingStyle = readingStyle,
      speakerId = speakerId,
      playbackSpeed = playbackSpeed,
      isFullCastEnabled = isFullCastEnabled,
      castConfig = castConfig,
      openingText = openingText,
    )
  }

  /**
   * Restores a document and all of its saved voice/cast/speed settings plus cached sentences
   * directly from Room when reopening from the mini-player or after process recreation.
   */
  fun openDocumentById(
    documentId: Long,
    autoPlay: Boolean = false,
    forceReload: Boolean = false,
  ) {
    val current = _uiState.value
    if (!forceReload && current.documentId == documentId && current.sentencesList.isNotEmpty()) {
      if (autoPlay && !current.isPlaying && !current.isBuffering && !playWhenSynthesized) {
        onPlayPauseClicked()
      }
      return
    }
    if (!forceReload && loadingDocumentId == documentId) {
      if (autoPlay) {
        pendingAutoPlayDocumentId = documentId
      }
      return
    }
    loadingDocumentJob?.cancel()
    loadingDocumentId = documentId
    pendingAutoPlayDocumentId = if (autoPlay) documentId else null

    loadingDocumentJob =
      viewModelScope.launch {
        try {
        val doc = withContext(Dispatchers.IO) { repository.getDocumentById(documentId) }
        if (doc == null) {
          stopAndReleaseSession()
          _uiState.update {
            it.copy(
              documentId = null,
              documentTitle = "",
              sentencesList = emptyList(),
              isPlaying = false,
              isBuffering = false,
            )
          }
          return@launch
        }
        val (chunks, opening) =
          withContext(Dispatchers.IO) {
            val fromCache =
              doc.cleanedSentences
                ?.takeIf { it.isNotBlank() }
                ?.let { SpeechChunkCodec.decode(it) }
                .orEmpty()
            if (fromCache.isNotEmpty()) {
              val open =
                doc.cachedText?.take(1500)
                  ?: fromCache.take(15).joinToString(" ") { it.text }.take(1500)
              fromCache to open
            } else {
              val rawText =
                when {
                  !doc.cachedText.isNullOrBlank() -> doc.cachedText
                  doc.sourceUri.startsWith("sample://") -> LibraryViewModel.sampleProseFor(doc.sourceUri)
                  doc.fileType == com.example.data.DocumentFileType.PDF ->
                    runCatching {
                        PdfCleanExtractor.extractPagesWithOcrFallback(
                          context = appContext,
                          uri = Uri.parse(doc.sourceUri),
                          topCropFraction = doc.topCropFraction,
                          bottomCropFraction = doc.bottomCropFraction,
                        ).joinToString("\n\n") { it.text }
                      }
                      .getOrDefault("")
                  doc.fileType == com.example.data.DocumentFileType.EPUB ->
                    runCatching {
                        appContext.contentResolver.openInputStream(Uri.parse(doc.sourceUri))?.use { stream ->
                          EpubAndWebExtractor.parseEpub(stream).joinToString("\n\n")
                        }.orEmpty()
                      }
                      .getOrDefault("")
                  else -> ""
                }
              if (rawText.isBlank()) {
                emptyList<SpeechChunk>() to ""
              } else {
                val prepared =
                  if (HindiDevanagariG2p.containsDevanagari(rawText)) {
                    SpokenTextNormalizer.cleanForSystemTts(rawText)
                  } else {
                    SpokenTextNormalizer.normalize(rawText, preserveQuotes = true)
                  }
                val routed = LanguageAndProsodyRouter.route(prepared)
                if (doc.id > 0L && !doc.sourceUri.startsWith("sample://") && routed.isNotEmpty()) {
                  runCatching {
                    repository.updateCleanedContent(
                      documentId = doc.id,
                      cachedText = rawText,
                      cleanedSentences = SpeechChunkCodec.encode(routed),
                      totalSentences = routed.size,
                    )
                  }
                }
                routed to rawText.take(1500)
              }
            }
          }
        if (chunks.isEmpty()) {
          val hasMissingRef =
            withContext(Dispatchers.IO) {
              runCatching { repository.hasMissingContentFile(documentId) }.getOrDefault(false)
            }
          stopAndReleaseSession()
          _uiState.update {
            it.copy(
              documentId = doc.id,
              documentTitle = doc.title,
              sentencesList = emptyList(),
              isPlaying = false,
              isBuffering = false,
              statusMessage =
                if (hasMissingRef) "This document needs to be re-imported after restore."
                else it.statusMessage,
            )
          }
          return@launch
        }
        val savedStyle = ReadingStyle.fromNameOrAuto(doc.readingStyle)
        val castCfg = CastVoiceConfig.fromStorageString(doc.castVoiceConfig)
        loadDocument(
          title = doc.title,
          sentences = chunks,
          documentId = doc.id,
          initialSentenceIndex = doc.lastReadIndex,
          topCropFraction = doc.topCropFraction,
          bottomCropFraction = doc.bottomCropFraction,
          readingStyle = savedStyle,
          speakerId = doc.speakerId,
          playbackSpeed = doc.playbackSpeed,
          isFullCastEnabled = doc.isFullCastEnabled,
          castConfig = castCfg,
          openingText = opening,
        )
        val shouldAutoPlay = autoPlay || (pendingAutoPlayDocumentId == documentId)
        if (pendingAutoPlayDocumentId == documentId) {
          pendingAutoPlayDocumentId = null
        }
        if (shouldAutoPlay) {
          onPlayPauseClicked()
        }
      } finally {
        if (loadingDocumentId == documentId) {
          loadingDocumentId = null
        }
        if (pendingAutoPlayDocumentId == documentId) {
          pendingAutoPlayDocumentId = null
        }
      }
    }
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
    val bookKey = documentId?.toString() ?: "title${title.hashCode()}"

    documentOpeningSample =
      openingText.ifBlank { sentences.take(15).joinToString(" ") { it.text } }.take(1500)
    val resolvedStyle = ReadingStyleEngine.resolveEffectiveStyle(readingStyle, documentOpeningSample)
    val safeSpeed = playbackSpeed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)

    // Pre-warm both Kokoro OfflineTts and Android hi-IN TextToSpeech silently.
    if (BuildConfig.DEBUG) {
      ttsEngineManager.syncDebugEngineSelectionIfChanged()
    }
    ttsEngineManager.prewarmEngines()

    stopVoicePreview()
    playWhenSynthesized = false
    retriedErrorSentenceIndex = null
    sessionListenedTransitions = 0
    val newSessionId = advanceAndHardStopSession()

    ttsEngineManager.configureStyleAndVoice(
      selected = readingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = speakerId,
      isFullCastEnabled = isFullCastEnabled,
      castConfig = castConfig,
      resetCastMemory = true,
      invalidateQueued = false,
    )
    synthesisQueue.setChunks(
      newChunks = sentences,
      bookId = bookKey,
      sessionId = newSessionId,
    )
    val isHindiDoc =
      HindiDevanagariG2p.containsDevanagari(documentOpeningSample) ||
        sentences.take(25).any { HindiDevanagariG2p.containsDevanagari(it.text) }
    val missingHindiVoice =
      _uiState.value.systemHindiVoiceStatus.let { it.isChecked && !it.hasOfflineVoice }

    boundService?.updateActiveSentenceIndex(safeStartIndex, newSessionId, documentId)
    bookmarksObserverJob?.cancel()
    persistedBookmarksBySentence = emptyMap()
    activeBookLogKey = bookKey
    val bookListenLog = latestListenLogByBook[bookKey].orEmpty()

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
        isCurrentDocHindi = isHindiDoc,
        isMissingOfflineHindiVoice = missingHindiVoice,
        hindiInstallBannerDismissed = false,
        loopStartIndex = null,
        loopEndIndex = null,
        listenLog = bookListenLog,
        statusMessage = null,
      )
    }
    applyStylePlaybackParameters(mediaController, safeStartIndex)

    if (documentId != null) {
      observeBookmarksForDocument(documentId)
      viewModelScope.launch(Dispatchers.IO) {
        runCatching { readerPreferences.setLastActiveDocumentId(documentId) }
        if (sentences.isNotEmpty()) {
          runCatching { repository.updateTotalSentences(documentId, sentences.size) }
        }
      }
    }
  }

  fun stopAndReleaseSession() {
    SessionTraceLogger.play("hard_stop")
    stopAndFlushListeningTracker()
    stopVoicePreview()
    playWhenSynthesized = false
    val newSessionId = advanceAndHardStopSession()
    synthesisQueue.startNewSession(requestedSessionId = newSessionId, deleteAllFiles = true)
    _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
  }

  /**
   * Cancels idle/paused prefetch synthesis and voice preview when leaving the Reader screen
   * so CPU/RAM stay cool, while leaving active background playback completely untouched.
   */
  fun onLeaveReader() {
    val state = _uiState.value
    val activelyPlaying =
      state.isPlaying || playWhenSynthesized || (mediaController?.isPlaying == true)
    if (activelyPlaying) return
    stopVoicePreview()
    pendingPlaylistRequest = null
    ttsEngineManager.voiceRouter.stopActiveSynthesis()
    synthesisQueue.pause()
    if (state.isBuffering) {
      _uiState.update { it.copy(isBuffering = false) }
    }
    SessionTraceLogger.play("leave_reader_cancel_prefetch", "idx" to state.currentSentenceIndex)
  }

  fun onPlayPauseClicked() {
    val state = _uiState.value
    if (state.sentencesList.isEmpty()) return

    val controller = mediaController
    val isCurrentlyActive = state.isPlaying || playWhenSynthesized || (controller?.isPlaying == true)

    if (isCurrentlyActive) {
      SessionTraceLogger.ui("tap_pause", "idx" to state.currentSentenceIndex)
      SessionTraceLogger.play("pause_requested", "idx" to state.currentSentenceIndex)
      playWhenSynthesized = false
      pendingPlaylistRequest = null
      lastPausedAtMs = android.os.SystemClock.elapsedRealtime()
      pauseRewindAppliedForPause = false
      stopAndFlushListeningTracker()
      controller?.pause()
      ttsEngineManager.voiceRouter.stopActiveSynthesis()
      synthesisQueue.pause()
      _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
      recordListenLogEvent(sentenceIndex = state.currentSentenceIndex, reason = "PAUSE")
    } else {
      SessionTraceLogger.ui("tap_play", "idx" to state.currentSentenceIndex)
      SessionTraceLogger.play("play_requested", "idx" to state.currentSentenceIndex, "controllerReady" to (controller != null))
      stopVoicePreview()
      val savedWake = PlaybackForegroundService.getSavedWakePosition(appContext, state.documentId)
      if (savedWake != null) {
        lastPausedAtMs = 0L
        pauseRewindAppliedForPause = true
        val wakeSentenceIdx = savedWake.first.coerceIn(0, state.sentencesList.lastIndex)
        val wakeOffsetMs = savedWake.second.coerceAtLeast(0L)
        PlaybackForegroundService.clearSavedWakePosition(appContext)
        val recallNotice = appContext.getString(R.string.recalled_60s_back)
        playWhenSynthesized = true
        val newSessionId = advanceAndHardStopSession()
        pendingWakeSeekSentenceIndex = wakeSentenceIdx
        pendingWakeSeekPositionMs = wakeOffsetMs
        updateCurrentSentenceIndex(
          index = wakeSentenceIdx,
          isPlaying = true,
          isBuffering = true,
          sessionId = newSessionId,
        )
        _uiState.update { it.copy(statusMessage = recallNotice) }
        recordListenLogEvent(sentenceIndex = wakeSentenceIdx, reason = "PLAY")
        synthesisQueue.playSentence(
          index = wakeSentenceIdx,
          sessionId = newSessionId,
          fastStart = (wakeOffsetMs <= 0L),
        )
        return
      }

      if (BuildConfig.DEBUG) {
        ttsEngineManager.syncDebugEngineSelectionIfChanged()
      }
      playWhenSynthesized = true
      _uiState.update { it.copy(isPlaying = true, isBuffering = true, statusMessage = null) }
      recordListenLogEvent(sentenceIndex = state.currentSentenceIndex, reason = "PLAY")
      val currentSession = activeSessionId.get()
      val currentParent = loadedItemId?.let(AudioSynthesisQueue::parseParentSentenceIndex)
      val loadedSession = loadedItemId?.let(AudioSynthesisQueue::parseSessionId)
      if (
        controller != null &&
          loadedSession == currentSession &&
          currentParent == state.currentSentenceIndex &&
          controller.currentMediaItem != null &&
          controller.playbackState != Player.STATE_ENDED
      ) {
        val pausedDurationMs =
          if (lastPausedAtMs > 0L) {
            (android.os.SystemClock.elapsedRealtime() - lastPausedAtMs).coerceAtLeast(0L)
          } else {
            0L
          }
        val rewindTargetMs =
          computeSmartPauseRewindMs(
            pausedDurationMs = pausedDurationMs,
            currentPositionMs = controller.currentPosition,
            alreadyRewound = pauseRewindAppliedForPause,
          )
        lastPausedAtMs = 0L
        if (rewindTargetMs != null) {
          pauseRewindAppliedForPause = true
          controller.seekTo(rewindTargetMs)
        }
        controller.play()
        loadedItemId?.let { synthesisQueue.onItemStarted(it, sessionId = currentSession) }
      } else {
        lastPausedAtMs = 0L
        pauseRewindAppliedForPause = false
        val newSessionId = advanceAndHardStopSession()
        synthesisQueue.playSentence(state.currentSentenceIndex, sessionId = newSessionId, fastStart = true)
      }
    }
  }

  @Volatile private var lastTapSentenceIndex: Int = -1
  @Volatile private var lastTapSentenceElapsedMs: Long = 0L

  fun onSentenceClicked(index: Int) {
    val state = _uiState.value
    val sentences = state.sentencesList
    if (index !in sentences.indices) return
    val nowMs = SystemClock.elapsedRealtime()
    if (
      index == lastTapSentenceIndex &&
        nowMs - lastTapSentenceElapsedMs < 350L &&
        (state.isPlaying || state.isBuffering || playWhenSynthesized)
    ) {
      return
    }
    lastTapSentenceIndex = index
    lastTapSentenceElapsedMs = nowMs

    SessionTraceLogger.ui("tap_sentence", "idx" to index)
    stopVoicePreview()
    retriedErrorSentenceIndex = null
    val newSessionId = advanceAndHardStopSession()
    playWhenSynthesized = true
    updateCurrentSentenceIndex(index, isPlaying = true, isBuffering = true, sessionId = newSessionId)
    synthesisQueue.playSentence(
      index = index,
      sessionId = newSessionId,
      fastStart = false,
      preserveReusableCache = true,
    )
  }

  fun onSeekToSentence(index: Int) {
    val state = _uiState.value
    val sentences = state.sentencesList
    if (index !in sentences.indices) return
    if (index == state.currentSentenceIndex) return

    SessionTraceLogger.play("seek_sentence", "from" to state.currentSentenceIndex, "to" to index)
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    if (wasPlaying) {
      playWhenSynthesized = true
      updateCurrentSentenceIndex(index, isPlaying = true, isBuffering = true, sessionId = newSessionId)
      synthesisQueue.playSentence(
        index = index,
        sessionId = newSessionId,
        fastStart = false,
        preserveReusableCache = true,
      )
    } else {
      playWhenSynthesized = false
      synthesisQueue.startNewSession(requestedSessionId = newSessionId, preserveReusableCache = true)
      updateCurrentSentenceIndex(index, isPlaying = false, isBuffering = false, sessionId = newSessionId)
    }
  }

  fun onSeekRelativeSeconds(deltaSeconds: Int) {
    val state = _uiState.value
    val sentences = state.sentencesList
    if (sentences.isEmpty() || deltaSeconds == 0) return
    SessionTraceLogger.play("seek_relative", "deltaSec" to deltaSeconds)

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
        playWhenSynthesized = false
        val newSessionId = advanceAndHardStopSession()
        synthesisQueue.startNewSession(requestedSessionId = newSessionId)
        updateCurrentSentenceIndex(
          index = targetIdx,
          isPlaying = false,
          isBuffering = false,
          sessionId = newSessionId,
        )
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
    SessionTraceLogger.ui(if (delta > 0) "tap_next" else "tap_prev", "to" to targetIdx)
    val wasPlaying = state.isPlaying || playWhenSynthesized
    if (wasPlaying) {
      onSentenceClicked(targetIdx)
    } else {
      playWhenSynthesized = false
      val newSessionId = advanceAndHardStopSession()
      synthesisQueue.startNewSession(requestedSessionId = newSessionId)
      updateCurrentSentenceIndex(
        index = targetIdx,
        isPlaying = false,
        isBuffering = false,
        sessionId = newSessionId,
      )
    }
  }

  fun onSpeedChange(speed: Float) {
    val clamped = speed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
    SessionTraceLogger.ui("speed_change", "speed" to clamped)
    _uiState.update { it.copy(playbackSpeed = clamped) }
    applyStylePlaybackParameters(mediaController, _uiState.value.currentSentenceIndex)
    persistVoicePreferencesToRoom(
      readingStyle = _uiState.value.selectedReadingStyle,
      speakerId = _uiState.value.manualSpeakerId,
      playbackSpeed = clamped,
    )
  }

  fun onReadingStyleSelected(style: ReadingStyle) {
    SessionTraceLogger.ui("style_change", "style" to style.name)
    val state = _uiState.value
    val effective = ReadingStyleEngine.resolveEffectiveStyle(style, documentOpeningSample)
    val currentSpeaker = state.manualSpeakerId
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    ttsEngineManager.configureStyleAndVoice(
      selected = style,
      documentOpeningText = documentOpeningSample,
      speakerId = currentSpeaker,
      invalidateQueued = true,
      sessionId = newSessionId,
    )
    _uiState.update {
      it.copy(
        selectedReadingStyle = style,
        effectiveReadingStyle = effective,
        isFullCastSuggested = CharacterCastEngine.isFullCastSuggested(effective),
        isBuffering = wasPlaying && it.sentencesList.isNotEmpty(),
      )
    }
    applyStylePlaybackParameters(mediaController, state.currentSentenceIndex)
    if (wasPlaying && state.sentencesList.isNotEmpty()) {
      playWhenSynthesized = true
      synthesisQueue.playSentence(
        state.currentSentenceIndex,
        sessionId = newSessionId,
        fastStart = state.activeEngine != ActiveTtsEngine.KOKORO_AI,
      )
    }
    persistVoicePreferencesToRoom(
      readingStyle = style,
      speakerId = currentSpeaker,
      playbackSpeed = state.playbackSpeed,
    )
  }

  fun onSpeakerOverrideSelected(speakerId: Int?) {
    SessionTraceLogger.ui("voice_change", "speakerId" to (speakerId ?: "auto"))
    val state = _uiState.value
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    ttsEngineManager.setActiveBlendKey(null, invalidateQueued = false)
    ttsEngineManager.configureStyleAndVoice(
      selected = state.selectedReadingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = speakerId,
      invalidateQueued = true,
      sessionId = newSessionId,
    )
    _uiState.update {
      it.copy(
        manualSpeakerId = speakerId,
        activeBlendKey = null,
        isBuffering = wasPlaying && it.sentencesList.isNotEmpty(),
      )
    }
    if (wasPlaying && state.sentencesList.isNotEmpty()) {
      playWhenSynthesized = true
      synthesisQueue.playSentence(
        state.currentSentenceIndex,
        sessionId = newSessionId,
        fastStart = state.activeEngine != ActiveTtsEngine.KOKORO_AI,
      )
    }
    persistVoicePreferencesToRoom(
      readingStyle = state.selectedReadingStyle,
      speakerId = speakerId,
      playbackSpeed = state.playbackSpeed,
    )
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { readerPreferences.setActiveBlendKey(null) }
    }
  }

  fun onBlendSelected(blend: com.example.engine.speech.contract.VoiceProfile) {
    val state = _uiState.value
    val validated = ttsEngineManager.setActiveBlendKey(blend.id, invalidateQueued = false)
    val fallbackSid =
      com.example.engine.audio.KokoroVoiceCatalog.primarySpeakerIdForBlend(
        validated,
        resolveEffectiveSpeakerCount(state.availableSpeakersCount),
      )
    SessionTraceLogger.ui("voice_blend_change", "blend" to (validated ?: "fallback_default"))
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    ttsEngineManager.configureStyleAndVoice(
      selected = state.selectedReadingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = fallbackSid,
      invalidateQueued = true,
      sessionId = newSessionId,
    )
    _uiState.update {
      it.copy(
        manualSpeakerId = fallbackSid,
        activeBlendKey = validated,
        isBuffering = wasPlaying && it.sentencesList.isNotEmpty(),
      )
    }
    if (wasPlaying && state.sentencesList.isNotEmpty()) {
      playWhenSynthesized = true
      synthesisQueue.playSentence(
        state.currentSentenceIndex,
        sessionId = newSessionId,
        fastStart = false,
      )
    }
    persistVoicePreferencesToRoom(
      readingStyle = state.selectedReadingStyle,
      speakerId = fallbackSid,
      playbackSpeed = state.playbackSpeed,
    )
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { readerPreferences.setActiveBlendKey(validated) }
    }
  }

  fun onToggleFullCast(enabled: Boolean) {
    val state = _uiState.value
    if (state.isFullCastEnabled == enabled) return
    SessionTraceLogger.ui("full_cast_toggle", "enabled" to enabled)
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    ttsEngineManager.configureStyleAndVoice(
      selected = state.selectedReadingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = state.manualSpeakerId,
      isFullCastEnabled = enabled,
      castConfig = state.castConfig,
      resetCastMemory = true,
      invalidateQueued = true,
      sessionId = newSessionId,
    )
    _uiState.update {
      it.copy(
        isFullCastEnabled = enabled,
        isBuffering = wasPlaying && it.sentencesList.isNotEmpty(),
      )
    }
    if (wasPlaying && state.sentencesList.isNotEmpty()) {
      playWhenSynthesized = true
      synthesisQueue.playSentence(
        state.currentSentenceIndex,
        sessionId = newSessionId,
        fastStart = state.activeEngine != ActiveTtsEngine.KOKORO_AI,
      )
    }
    persistFullCastPreferencesToRoom(enabled, state.castConfig)
  }

  fun onCastVoiceSelected(role: CastRole, speakerId: Int?) {
    SessionTraceLogger.ui("cast_voice_change", "role" to role.name, "speakerId" to (speakerId ?: "auto"))
    val state = _uiState.value
    val updatedConfig = state.castConfig.withRoleSid(role, speakerId)
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    ttsEngineManager.configureStyleAndVoice(
      selected = state.selectedReadingStyle,
      documentOpeningText = documentOpeningSample,
      speakerId = state.manualSpeakerId,
      isFullCastEnabled = state.isFullCastEnabled,
      castConfig = updatedConfig,
      resetCastMemory = true,
      invalidateQueued = true,
      sessionId = newSessionId,
    )
    _uiState.update {
      it.copy(
        castConfig = updatedConfig,
        isBuffering = wasPlaying && it.sentencesList.isNotEmpty(),
      )
    }
    if (wasPlaying && state.sentencesList.isNotEmpty()) {
      playWhenSynthesized = true
      synthesisQueue.playSentence(
        state.currentSentenceIndex,
        sessionId = newSessionId,
        fastStart = state.activeEngine != ActiveTtsEngine.KOKORO_AI,
      )
    }
    persistFullCastPreferencesToRoom(state.isFullCastEnabled, updatedConfig)
  }

  fun onPreviewCastVoice(role: CastRole) {
    val state = _uiState.value
    val speakerCount = resolveEffectiveSpeakerCount(state.availableSpeakersCount)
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
    val state = _uiState.value
    if (state.hindiVoiceEngine == engine) return
    SessionTraceLogger.ui("hindi_engine_change", "engine" to engine.name)
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    ttsEngineManager.setHindiVoiceEngine(engine, invalidateQueued = true, sessionId = newSessionId)
    _uiState.update {
      it.copy(
        hindiVoiceEngine = engine,
        isBuffering = wasPlaying && it.sentencesList.isNotEmpty(),
      )
    }
    if (wasPlaying && state.sentencesList.isNotEmpty()) {
      playWhenSynthesized = true
      synthesisQueue.playSentence(
        state.currentSentenceIndex,
        sessionId = newSessionId,
        fastStart = state.activeEngine != ActiveTtsEngine.KOKORO_AI,
      )
    }
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { readerPreferences.setHindiVoiceEngine(engine) }
    }
  }

  fun onMixedVoiceModeSelected(mode: MixedVoiceMode) {
    val state = _uiState.value
    if (state.mixedVoiceMode == mode) return
    SessionTraceLogger.ui("mixed_voice_mode", "mode" to mode.name)
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    ttsEngineManager.setMixedVoiceMode(mode, invalidateQueued = true, sessionId = newSessionId)
    _uiState.update {
      it.copy(
        mixedVoiceMode = mode,
        isBuffering = wasPlaying && it.sentencesList.isNotEmpty(),
      )
    }
    if (wasPlaying && state.sentencesList.isNotEmpty()) {
      playWhenSynthesized = true
      synthesisQueue.playSentence(
        state.currentSentenceIndex,
        sessionId = newSessionId,
        fastStart = state.activeEngine != ActiveTtsEngine.KOKORO_AI,
      )
    }
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { readerPreferences.setMixedVoiceMode(mode) }
    }
  }

  fun onRefreshSystemHindiVoices() {
    ttsEngineManager.refreshSystemHindiVoices()
  }

  fun dismissHindiInstallBanner() {
    _uiState.update { it.copy(hindiInstallBannerDismissed = true) }
  }

  fun dismissStudioVoiceBanner() {
    _uiState.update { it.copy(studioVoiceBannerDismissed = true) }
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { readerPreferences.setStudioVoiceBannerDismissed(true) }
    }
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
    _uiState.update { it.copy(previewingSpeakerId = speakerId, previewingBlendKey = null, previewingCastRole = null) }
    launchPreviewPlayback(speakerId, line, forceKokoro = isHindiKokoro)
  }

  fun onPreviewBlend(blend: com.example.engine.speech.contract.VoiceProfile) {
    val line =
      if (blend.language.startsWith("hi")) {
        "नमस्ते, मैं आपके लिए यह किताब शांति और स्पष्टता से पढ़ रहा हूँ।"
      } else {
        "The evening train slipped quietly past the lantern-lit station."
      }
    pauseBookForPreview()
    stopVoicePreview()
    _uiState.update { it.copy(previewingBlendKey = blend.id, previewingSpeakerId = null, previewingCastRole = null) }
    previewJob =
      viewModelScope.launch {
        val wavFile = ttsEngineManager.synthesizeBlendPreview(blend.id, line)
        if (wavFile == null || !wavFile.isFile) {
          _uiState.update {
            it.copy(
              previewingCastRole = null,
              previewingSpeakerId = null,
              previewingBlendKey = null,
              statusMessage = appContext.getString(R.string.full_cast_preview_failed),
            )
          }
          return@launch
        }
        runCatching {
          val player = MediaPlayer()
          previewPlayer = player
          player.setDataSource(wavFile.absolutePath)
          player.setOnCompletionListener { stopVoicePreview() }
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

  fun onStopVoicePreview() {
    stopVoicePreview()
  }

  fun canSavePronunciationRuleWord(originalWord: String, hasProAccess: Boolean): Boolean {
    val clean = originalWord.trim().lowercase(java.util.Locale.ROOT)
    val isUpdating = clean in existingPronunciationWords
    return com.example.security.EntitlementPolicy.canAddPronunciationRule(
      existingRuleCount = _uiState.value.pronunciationRuleCount,
      hasPro = hasProAccess,
      isUpdatingExisting = isUpdating,
    )
  }

  fun savePronunciationRule(
    originalWord: String,
    replacementWord: String,
    isRegex: Boolean = false,
  ) {
    val cleanWord = originalWord.trim()
    val cleanSound = replacementWord.trim()
    if (cleanWord.isEmpty() || cleanSound.isEmpty()) return
    SessionTraceLogger.ui("fix_pronunciation", "isRegex" to isRegex)
    viewModelScope.launch(Dispatchers.IO) {
      repository.upsertPronunciationRule(
        PronunciationRuleEntity(
          originalWord = cleanWord,
          replacementWord = cleanSound,
          isRegex = isRegex,
        ),
      )
      _uiState.update { it.copy(statusMessage = "Saved pronunciation for \"$cleanWord\"") }
    }
  }

  fun previewPronunciation(phrase: String) {
    val cleanPhrase = phrase.trim()
    if (cleanPhrase.isEmpty()) return
    val state = _uiState.value
    val speakerId =
      ReadingStyleEngine.resolveSpeakerId(
        style = state.effectiveReadingStyle,
        manualSpeakerId = state.manualSpeakerId,
        numSpeakers = resolveEffectiveSpeakerCount(state.availableSpeakersCount),
      )
    onPreviewVoiceBySpeakerId(speakerId, cleanPhrase)
  }

  private fun pauseBookForPreview() {
    val state = _uiState.value
    if (state.isPlaying || playWhenSynthesized) {
      playWhenSynthesized = false
      mediaController?.pause()
      ttsEngineManager.voiceRouter.stopActiveSynthesis()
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
      if (it.previewingCastRole != null || it.previewingSpeakerId != null || it.previewingBlendKey != null) {
        it.copy(previewingCastRole = null, previewingSpeakerId = null, previewingBlendKey = null)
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

  private fun onCharacterVoicesDiscovered(updatedVoices: Map<String, Int>) {
    if (updatedVoices.isEmpty()) return
    val current = _uiState.value
    if (current.castConfig.characterVoices == updatedVoices) return
    val mergedConfig = current.castConfig.copy(characterVoices = updatedVoices)
    _uiState.update { it.copy(castConfig = mergedConfig) }
    persistFullCastPreferencesToRoom(current.isFullCastEnabled, mergedConfig)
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
    if (idx !in state.sentencesList.indices) return
    SessionTraceLogger.ui("tap_bookmark", "idx" to idx)
    val docId = state.documentId
    val quoteText = state.sentencesList[idx].text

    val updated = state.bookmarkedIndices.toMutableSet()
    val added = updated.add(idx)
    if (!added) {
      updated.remove(idx)
    }
    val message =
      appContext.getString(if (added) R.string.quote_bookmarked else R.string.quote_unbookmarked)
    _uiState.update { it.copy(bookmarkedIndices = updated, statusMessage = message) }

    if (docId != null && docId > 0L) {
      val existingForSentence = persistedBookmarksBySentence[idx].orEmpty()
      viewModelScope.launch(Dispatchers.IO) {
        runCatching {
          if (added) {
            repository.addBookmark(
              AudioBookmarkEntity(
                documentId = docId,
                sentenceIndex = idx,
                quoteText = quoteText,
              ),
            )
          } else {
            for (bookmark in existingForSentence) {
              repository.deleteBookmark(bookmark.id)
            }
          }
        }
      }
    }
  }

  fun removeBookmarkAt(sentenceIndex: Int) {
    val state = _uiState.value
    if (sentenceIndex !in state.bookmarkedIndices) return
    val docId = state.documentId
    val updated = state.bookmarkedIndices - sentenceIndex
    _uiState.update {
      it.copy(
        bookmarkedIndices = updated,
        statusMessage = appContext.getString(R.string.quote_unbookmarked),
      )
    }
    if (docId != null && docId > 0L) {
      val existingForSentence = persistedBookmarksBySentence[sentenceIndex].orEmpty()
      viewModelScope.launch(Dispatchers.IO) {
        runCatching {
          for (bookmark in existingForSentence) {
            repository.deleteBookmark(bookmark.id)
          }
        }
      }
    }
  }

  private fun observeBookmarksForDocument(documentId: Long) {
    bookmarksObserverJob?.cancel()
    bookmarksObserverJob =
      viewModelScope.launch {
        repository.observeBookmarks(documentId).collect { bookmarks ->
          if (_uiState.value.documentId != documentId) return@collect
          persistedBookmarksBySentence = bookmarks.groupBy { it.sentenceIndex }
          val indices = persistedBookmarksBySentence.keys
          _uiState.update { it.copy(bookmarkedIndices = indices) }
        }
      }
  }

  fun onCropFractionsChanged(topFraction: Float, bottomFraction: Float) {
    val safeTop = topFraction.coerceIn(0f, 0.25f)
    val safeBottom = bottomFraction.coerceIn(0f, 0.25f)
    _uiState.update {
      it.copy(topCropFraction = safeTop, bottomCropFraction = safeBottom)
    }
    val docId = _uiState.value.documentId ?: return
    val totalSentences = _uiState.value.sentencesList.size
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        repository.updateCropFractions(docId, safeTop, safeBottom)
        // Invalidate cached cleanedSentences so next open re-extracts with the new crop margins.
        repository.updateCleanedContent(docId, null, null, totalSentences)
      }
    }
  }

  fun clearStatusMessage() {
    _uiState.update { it.copy(statusMessage = null) }
  }

  fun clearDebugEngineNotice() {
    ttsEngineManager.clearDebugEngineNotice()
    _uiState.update { it.copy(debugEngineNotice = null) }
  }

  fun onSetLoopStart() {
    val state = _uiState.value
    if (state.sentencesList.isEmpty()) return
    val idx = state.currentSentenceIndex.coerceIn(0, state.sentencesList.lastIndex)
    val currentEnd = state.loopEndIndex
    val (newStart, newEnd) =
      if (currentEnd != null && idx > currentEnd) currentEnd to idx else idx to currentEnd
    _uiState.update {
      it.copy(
        loopStartIndex = newStart,
        loopEndIndex = newEnd,
        statusMessage = appContext.getString(R.string.ab_loop_point_a_set, newStart + 1),
      )
    }
  }

  fun onSetLoopEnd() {
    val state = _uiState.value
    if (state.sentencesList.isEmpty()) return
    val idx = state.currentSentenceIndex.coerceIn(0, state.sentencesList.lastIndex)
    val currentStart = state.loopStartIndex
    if (currentStart == null) {
      _uiState.update {
        it.copy(
          loopStartIndex = idx,
          loopEndIndex = null,
          statusMessage = appContext.getString(R.string.ab_loop_point_a_set, idx + 1),
        )
      }
      return
    }
    val (newStart, newEnd) = if (idx < currentStart) idx to currentStart else currentStart to idx
    _uiState.update {
      it.copy(
        loopStartIndex = newStart,
        loopEndIndex = newEnd,
        statusMessage = appContext.getString(R.string.ab_loop_active_range, newStart + 1, newEnd + 1),
      )
    }
  }

  fun onClearLoop() {
    _uiState.update {
      it.copy(
        loopStartIndex = null,
        loopEndIndex = null,
        statusMessage = appContext.getString(R.string.ab_loop_cleared),
      )
    }
  }

  fun clearListenLogForCurrentBook() {
    val key = activeBookLogKey ?: return
    _uiState.update { it.copy(listenLog = emptyList()) }
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { readerPreferences.clearListenLogForBook(key) }
    }
  }

  private fun restartLoopAt(startIndex: Int) {
    val state = _uiState.value
    if (startIndex !in state.sentencesList.indices) return
    val newSessionId = advanceAndHardStopSession()
    playWhenSynthesized = true
    updateCurrentSentenceIndex(startIndex, isPlaying = true, isBuffering = true, sessionId = newSessionId)
    synthesisQueue.playSentence(startIndex, sessionId = newSessionId, fastStart = true)
  }

  private fun recordListenLogEvent(sentenceIndex: Int, reason: String) {
    val state = _uiState.value
    val key = activeBookLogKey ?: return
    val safeIdx = sentenceIndex.coerceIn(0, (state.sentencesList.size - 1).coerceAtLeast(0))
    val snippet = state.sentencesList.getOrNull(safeIdx)?.text.orEmpty()
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        readerPreferences.appendListenLog(
          bookKey = key,
          sentenceIndex = safeIdx,
          snippet = snippet,
          reason = reason,
        )
      }
    }
  }

  private fun updateCurrentSentenceIndex(
    index: Int,
    isPlaying: Boolean? = null,
    isBuffering: Boolean = false,
    sessionId: Long = activeSessionId.get(),
  ) {
    if (sessionId != activeSessionId.get()) return
    boundService?.updateActiveSentenceIndex(index, sessionId, _uiState.value.documentId)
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

  private fun handleSleepFadeCompleted(wakeSentenceIndex: Int) {
    playWhenSynthesized = false
    val newSessionId = advanceAndHardStopSession()
    synthesisQueue.startNewSession(requestedSessionId = newSessionId)

    val maxIndex = (_uiState.value.sentencesList.size - 1).coerceAtLeast(0)
    val targetIndex = wakeSentenceIndex.coerceIn(0, maxIndex)

    boundService?.updateActiveSentenceIndex(targetIndex, newSessionId, _uiState.value.documentId)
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
    recordListenLogEvent(sentenceIndex = targetIndex, reason = "SLEEP")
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
          applyStylePlaybackParameters(controller, _uiState.value.currentSentenceIndex)
          val pending = pendingPlaylistRequest
          SessionTraceLogger.play("controller_connected", "pendingRequest" to (pending != null))
          pendingPlaylistRequest = null
          if (pending != null && pending.sessionId == activeSessionId.get() && (!pending.autoPlay || playWhenSynthesized)) {
            executePlaylistRequest(
              controller = controller,
              items = pending.items,
              startIndex = pending.startIndex,
              startPositionMs = pending.startPositionMs,
              autoPlay = pending.autoPlay,
              sessionId = pending.sessionId,
            )
          }
        }.onFailure { error ->
          SessionTraceLogger.error("Media3", error, detail = "controller_connect")
        }
      },
      ContextCompat.getMainExecutor(appContext),
    )
  }

  private fun applyStylePlaybackParameters(
    controller: MediaController?,
    sentenceIndex: Int,
  ) {
    val state = _uiState.value
    val chunkSpeed = state.sentencesList.getOrNull(sentenceIndex)?.speedFactor ?: 1.0f
    val (effectiveSpeed, stylePitch) =
      ReadingStyleEngine.computePlaybackParameters(
        userPlaybackSpeed = state.playbackSpeed,
        effectiveStyle = state.effectiveReadingStyle,
        chunkSpeedFactor = chunkSpeed,
      )
    val desired = PlaybackParameters(effectiveSpeed, stylePitch)
    if (controller != null) {
      val current = controller.playbackParameters
      val differs =
        kotlin.math.abs(current.speed - desired.speed) > 0.001f ||
          kotlin.math.abs(current.pitch - desired.pitch) > 0.001f
      if (differs) {
        controller.playbackParameters = desired
        boundService?.setPlaybackParameters(effectiveSpeed, stylePitch)
      }
    } else {
      boundService?.setPlaybackParameters(effectiveSpeed, stylePitch)
    }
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
          SessionTraceLogger.setActiveVoicePackInfo(voicePackManager.state.value, count)
        }
      }
      launch {
        voicePackManager.state.collect { packState ->
          SessionTraceLogger.setActiveVoicePackInfo(packState, ttsEngineManager.numSpeakers.value)
        }
      }
      launch {
        ttsEngineManager.systemHindiVoiceStatus.collect { status ->
          _uiState.update {
            it.copy(
              systemHindiVoiceStatus = status,
              isMissingOfflineHindiVoice = status.isChecked && !status.hasOfflineVoice,
            )
          }
        }
      }
      if (BuildConfig.DEBUG) {
        launch {
          ttsEngineManager.debugEngineNotice.collect { notice ->
            _uiState.update { it.copy(debugEngineNotice = notice) }
          }
        }
      }
      launch {
        readerPreferences.prefsFlow.collect { prefs ->
          ttsEngineManager.setHindiVoiceEngine(prefs.hindiVoiceEngine, invalidateQueued = false)
          ttsEngineManager.setMixedVoiceMode(prefs.mixedVoiceMode, invalidateQueued = false)
          val safeBlend = ttsEngineManager.setActiveBlendKey(prefs.activeBlendKey, invalidateQueued = false)
          val alignedSpeakerForBlend =
            if (safeBlend != null) {
              val blendProfile = com.example.engine.audio.KokoroVoiceCatalog.blendByKey(safeBlend)
              val currentSpeaker = _uiState.value.manualSpeakerId
              if (
                blendProfile != null &&
                  blendProfile.language.startsWith("hi") &&
                  (currentSpeaker == null || currentSpeaker !in 31..34)
              ) {
                com.example.engine.audio.KokoroVoiceCatalog.primarySpeakerIdForBlend(
                  safeBlend,
                  resolveEffectiveSpeakerCount(_uiState.value.availableSpeakersCount),
                ).also { fallbackSid ->
                  ttsEngineManager.configureStyleAndVoice(
                    selected = _uiState.value.selectedReadingStyle,
                    documentOpeningText = documentOpeningSample,
                    speakerId = fallbackSid,
                    invalidateQueued = false,
                  )
                }
              } else {
                currentSpeaker
              }
            } else {
              _uiState.value.manualSpeakerId
            }
          latestListenLogByBook = prefs.listenLogByBook
          latestVoiceEqPreset = prefs.voiceEqPreset
          latestAmbienceMode = prefs.ambienceMode
          latestAmbienceVolume = prefs.ambienceVolume
          latestShakeToExtendSleep = prefs.shakeToExtendSleep

          boundService?.setVoiceEqPreset(prefs.voiceEqPreset)
          boundService?.setAmbience(prefs.ambienceMode, prefs.ambienceVolume)
          boundService?.setShakeToExtendSleepEnabled(prefs.shakeToExtendSleep)

          val currentLog = activeBookLogKey?.let { prefs.listenLogByBook[it] }.orEmpty()
          _uiState.update {
            it.copy(
              hindiVoiceEngine = prefs.hindiVoiceEngine,
              mixedVoiceMode = prefs.mixedVoiceMode,
              activeBlendKey = safeBlend,
              manualSpeakerId = alignedSpeakerForBlend,
              studioVoiceBannerDismissed = prefs.studioVoiceBannerDismissed,
              listenLog = currentLog,
            )
          }
        }
      }
      launch {
        repository.allPronunciationRules.collect { entities ->
          val rules =
            entities.map { entity ->
              SpokenTextNormalizer.PronunciationRule(
                pattern = entity.originalWord,
                replacement = entity.replacementWord,
                isRegex = entity.isRegex,
              )
            }
          existingPronunciationWords =
            entities.map { it.originalWord.trim().lowercase(java.util.Locale.ROOT) }.toSet()
          _uiState.update { it.copy(pronunciationRuleCount = entities.size) }
          val changed =
            ttsEngineManager.setPronunciationRules(
              rules = rules,
              invalidateQueued = false,
            )
          if (changed && hasLoadedPronunciationRules) {
            resyncActiveSessionFromEngineChange()
          }
          hasLoadedPronunciationRules = true
        }
      }
    }
  }

  private fun resyncActiveSessionFromEngineChange() {
    val state = _uiState.value
    if (state.sentencesList.isEmpty()) return
    val wasPlaying = state.isPlaying || playWhenSynthesized
    val newSessionId = advanceAndHardStopSession()
    if (wasPlaying) {
      playWhenSynthesized = true
      _uiState.update { it.copy(isBuffering = true) }
      synthesisQueue.playSentence(
        index = state.currentSentenceIndex,
        sessionId = newSessionId,
        fastStart = true,
      )
    } else {
      synthesisQueue.invalidateAheadFromNext(requestedSessionId = newSessionId)
    }
  }

  private fun startListeningTracker() {
    synchronized(listeningTrackerLock) {
      if (listeningTrackerJob?.isActive == true) return
      activePlaySegmentStartMs = SystemClock.elapsedRealtime()
      listeningTrackerJob =
        viewModelScope.launch(Dispatchers.IO) {
          while (isActive) {
            delay(LISTENING_TICK_MS)
            val deltaSec =
              synchronized(listeningTrackerLock) {
                val now = SystemClock.elapsedRealtime()
                val elapsedSec =
                  if (activePlaySegmentStartMs > 0L) {
                    ((now - activePlaySegmentStartMs) / 1000L).toInt()
                  } else {
                    0
                  }
                if (elapsedSec >= 1) {
                  activePlaySegmentStartMs = now
                }
                elapsedSec
              }
            if (deltaSec >= 1) {
              val speed = _uiState.value.playbackSpeed
              runCatching {
                readerPreferences.recordListeningSeconds(
                  deltaSeconds = deltaSec,
                  playbackSpeed = speed,
                )
              }
            }
          }
        }
    }
  }

  private fun stopAndFlushListeningTracker() {
    val (deltaSec, speed) =
      synchronized(listeningTrackerLock) {
        val wasActive = listeningTrackerJob?.isActive == true
        listeningTrackerJob?.cancel()
        listeningTrackerJob = null
        val elapsedSec =
          if (wasActive && activePlaySegmentStartMs > 0L) {
            ((SystemClock.elapsedRealtime() - activePlaySegmentStartMs) / 1000L).toInt()
          } else {
            0
          }
        activePlaySegmentStartMs = 0L
        elapsedSec to _uiState.value.playbackSpeed
      }
    if (deltaSec >= 1) {
      viewModelScope.launch(Dispatchers.IO) {
        runCatching {
          readerPreferences.recordListeningSeconds(
            deltaSeconds = deltaSec,
            playbackSpeed = speed,
          )
        }
      }
    }
  }

  private fun observeSynthesisQueue() {
    viewModelScope.launch {
      launch {
        synthesisQueue.state.collect { queueState ->
          val currentSession = activeSessionId.get()
          when (queueState) {
            is QueueState.Buffering -> {
              if (playWhenSynthesized) {
                _uiState.update { it.copy(isBuffering = true) }
              }
            }
            is QueueState.Ready -> {
              // Drop stale emissions from previous books, seeks, or voice switches.
              if (queueState.sessionId != currentSession) return@collect
              val activeItem = queueState.currentItem
              if (activeItem != null && activeItem.sessionId != currentSession) return@collect
              val targetItemId = activeItem?.itemId ?: return@collect
              updateCurrentSentenceIndex(queueState.currentIndex, isBuffering = false, sessionId = currentSession)
              if (playWhenSynthesized) {
                val controller = mediaController
                val anchor = loadedItemId
                if (
                  anchor != null &&
                    AudioSynthesisQueue.parseSessionId(anchor) == currentSession &&
                    controller != null &&
                    controller.currentMediaItem != null &&
                    controller.playbackState != Player.STATE_ENDED
                ) {
                  appendContiguousReadyItems(
                    mediaItemIdAnchor = anchor,
                    sessionId = currentSession,
                    hint = activeItem,
                  )
                } else if (loadedItemId != targetItemId) {
                  val itemsToQueue =
                    (listOf(activeItem) + queueState.upcomingItems)
                      .filter { it.sessionId == currentSession && it.wavFile.isFile }
                  startPlaylistWithItems(itemsToQueue, sessionId = currentSession)
                }
              }
            }
            is QueueState.Error -> {
              if (queueState.sessionId != currentSession) return@collect
              SessionTraceLogger.errorMessage(
                area = "Media3",
                className = "QueueError",
                message = queueState.message,
                detail = "idx=${queueState.failedIndex}",
              )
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
          val currentSession = activeSessionId.get()
          if (!playWhenSynthesized || readyItem.sessionId != currentSession) return@collect
          val anchor = loadedItemId ?: return@collect
          if (AudioSynthesisQueue.parseSessionId(anchor) != currentSession) return@collect
          appendContiguousReadyItems(
            mediaItemIdAnchor = anchor,
            sessionId = currentSession,
            hint = readyItem,
          )
        }
      }
    }
  }

  private fun startPlaylistWithItems(items: List<SynthesizedItem>, sessionId: Long) {
    if (sessionId != activeSessionId.get()) return
    val validItems = items.filter { it.sessionId == sessionId && it.wavFile.isFile }
    if (validItems.isEmpty()) return
    val startPositionMs =
      if (pendingWakeSeekSentenceIndex == validItems.first().parentSentenceIndex && pendingWakeSeekPositionMs > 0L) {
        pendingWakeSeekPositionMs
      } else {
        0L
      }
    val controller = mediaController
    if (controller == null) {
      pendingPlaylistRequest =
        PendingPlaylistRequest(
          items = validItems,
          startIndex = 0,
          startPositionMs = startPositionMs,
          autoPlay = playWhenSynthesized,
          sessionId = sessionId,
        )
      return
    }
    pendingPlaylistRequest = null
    executePlaylistRequest(
      controller = controller,
      items = validItems,
      startIndex = 0,
      startPositionMs = startPositionMs,
      autoPlay = playWhenSynthesized,
      sessionId = sessionId,
    )
  }

  private fun executePlaylistRequest(
    controller: MediaController,
    items: List<SynthesizedItem>,
    startIndex: Int,
    startPositionMs: Long,
    autoPlay: Boolean,
    sessionId: Long,
  ) {
    if (sessionId != activeSessionId.get()) return
    val validItems = items.filter { it.sessionId == sessionId && it.wavFile.isFile }
    if (validItems.isEmpty()) return
    val mediaItems = validItems.map(::buildMediaItem)
    val safeStartIndex = startIndex.coerceIn(0, mediaItems.lastIndex)
    enqueuedItemIds.clear()
    validItems.forEach { enqueuedItemIds.add(it.itemId) }
    loadedItemId = validItems[safeStartIndex].itemId
    pendingWakeSeekSentenceIndex = null
    pendingWakeSeekPositionMs = 0L
    applyStylePlaybackParameters(controller, validItems[safeStartIndex].parentSentenceIndex)
    controller.setMediaItems(mediaItems, /* startIndex= */ safeStartIndex, /* startPositionMs= */ startPositionMs)
    controller.prepare()
    if (autoPlay) {
      controller.play()
    }
    appendContiguousReadyItems(mediaItemIdAnchor = validItems.first().itemId, sessionId = sessionId)
  }

  private fun appendContiguousReadyItems(
    mediaItemIdAnchor: String,
    sessionId: Long,
    hint: SynthesizedItem? = null,
  ) {
    if (sessionId != activeSessionId.get()) return
    val controller = mediaController ?: return
    val upcoming = synthesisQueue.getContiguousReadyFrom(mediaItemIdAnchor, sessionId = sessionId)
    for (item in upcoming) {
      if (item.sessionId != sessionId) continue
      if (enqueuedItemIds.add(item.itemId)) {
        controller.addMediaItem(buildMediaItem(item))
      }
    }
    if (hint != null && hint.sessionId == sessionId && hint.itemId !in enqueuedItemIds && upcoming.isEmpty()) {
      val anchorParent = AudioSynthesisQueue.parseParentSentenceIndex(mediaItemIdAnchor) ?: return
      if (hint.parentSentenceIndex == anchorParent && hint.chunkIndex > 0 && hint.wavFile.isFile) {
        if (enqueuedItemIds.add(hint.itemId)) {
          controller.addMediaItem(buildMediaItem(hint))
        }
      }
    }
  }

  private fun buildMediaItem(item: SynthesizedItem): MediaItem {
    val state = _uiState.value
    val sentenceText = state.sentencesList.getOrNull(item.parentSentenceIndex)?.text.orEmpty()
    val extras = Bundle().apply { putLong(KEY_SESSION_ID, item.sessionId) }
    val metadata =
      MediaMetadata.Builder()
        .setTitle(state.documentTitle.ifBlank { appContext.getString(R.string.app_name) })
        .setArtist(sentenceText)
        .setExtras(extras)
        .build()
    return MediaItem.Builder()
      .setUri(Uri.fromFile(item.wavFile))
      .setMediaId(item.itemId)
      .setMediaMetadata(metadata)
      .build()
  }

  private fun extractSessionId(mediaItem: MediaItem): Long? {
    val fromExtras = mediaItem.mediaMetadata.extras?.getLong(KEY_SESSION_ID, -1L)
    if (fromExtras != null && fromExtras >= 0L) return fromExtras
    return AudioSynthesisQueue.parseSessionId(mediaItem.mediaId)
  }

  private fun advanceAndHardStopSession(): Long {
    val newSessionId = activeSessionId.incrementAndGet()
    loadedItemId = null
    pendingPlaylistRequest = null
    enqueuedItemIds.clear()
    pendingWakeSeekSentenceIndex = null
    pendingWakeSeekPositionMs = 0L
    lastPausedAtMs = 0L
    pauseRewindAppliedForPause = false
    val resetArgs = Bundle().apply { putLong(PlaybackForegroundService.EXTRA_SESSION_ID, newSessionId) }
    mediaController?.sendCustomCommand(
      SessionCommand(PlaybackForegroundService.CMD_RESET_SESSION, Bundle.EMPTY),
      resetArgs,
    )
    mediaController?.stop()
    mediaController?.clearMediaItems()
    boundService?.stopAndClearSession(newSessionId)
    ttsEngineManager.voiceRouter.stopActiveSynthesis()
    return newSessionId
  }

  override fun onCleared() {
    loadingDocumentJob?.cancel()
    loadingDocumentJob = null
    pendingAutoPlayDocumentId = null
    pendingPlaylistRequest = null
    stopAndFlushListeningTracker()
    bookmarksObserverJob?.cancel()
    bookmarksObserverJob = null
    stopAndReleaseSession()
    serviceCollectorsJob?.cancel()
    mediaController?.removeListener(playerListener)
    controllerFuture?.let { MediaController.releaseFuture(it) }
    controllerFuture = null
    mediaController = null
    if (isServiceBound) {
      boundService?.setSentenceNavigationCallbacks(onNext = null, onPrevious = null)
      boundService?.setWakeTargetResolver(null)
      runCatching { appContext.unbindService(serviceConnection) }
      isServiceBound = false
    }
    boundService = null
    ttsEngineManager.close()
    super.onCleared()
  }

  companion object {
    const val MIN_PLAYBACK_SPEED = PlaybackForegroundService.MIN_SPEED
    const val MAX_PLAYBACK_SPEED = PlaybackForegroundService.MAX_SPEED
    const val SMART_PAUSE_MIN_MS = 5_000L
    const val SMART_PAUSE_REWIND_MS = 2_500L
    private const val KEY_SESSION_ID = "folio_session_id"
    private const val LISTENING_TICK_MS = 10_000L
    private val whitespaceRegex = Regex("""\s+""")

    /** Preserves real speaker count once loaded; falls back to V1 default count (53) before cold-start load, never 1. */
    internal fun resolveEffectiveSpeakerCount(availableSpeakersCount: Int): Int =
      if (availableSpeakersCount > 0) availableSpeakersCount
      else com.example.engine.audio.KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT

    internal fun decidePlaybackErrorAction(
      failedIndex: Int,
      totalSentences: Int,
      alreadyRetriedIndex: Int?,
    ): PlaybackErrorAction {
      if (totalSentences <= 0 || failedIndex !in 0 until totalSentences) {
        return PlaybackErrorAction.STOP_WITH_ERROR
      }
      if (alreadyRetriedIndex != failedIndex) {
        return PlaybackErrorAction.RETRY_CURRENT
      }
      return if (failedIndex + 1 < totalSentences) {
        PlaybackErrorAction.SKIP_TO_NEXT
      } else {
        PlaybackErrorAction.STOP_WITH_ERROR
      }
    }

    internal fun computeSmartPauseRewindMs(
      pausedDurationMs: Long,
      currentPositionMs: Long,
      alreadyRewound: Boolean = false,
    ): Long? {
      if (alreadyRewound || pausedDurationMs < SMART_PAUSE_MIN_MS) return null
      val safePos = currentPositionMs.coerceAtLeast(0L)
      if (safePos <= 0L) return null
      return (safePos - SMART_PAUSE_REWIND_MS).coerceAtLeast(0L)
    }

    internal fun computeSleepWakeTarget(
      sentences: List<SpeechChunk>,
      playbackSpeed: Float,
      preFadeSentenceIndex: Int,
      currentPositionMs: Long,
      targetRewindMs: Long = PlaybackForegroundService.SLEEP_REWIND_MS,
    ): Pair<Int, Long> {
      if (sentences.isEmpty()) return 0 to 0L
      val clampedIdx = preFadeSentenceIndex.coerceIn(0, sentences.lastIndex)
      val safePosMs = currentPositionMs.coerceAtLeast(0L)
      if (safePosMs >= targetRewindMs) {
        return clampedIdx to (safePosMs - targetRewindMs).coerceAtLeast(0L)
      }
      var remainingMs = targetRewindMs - safePosMs
      for (idx in (clampedIdx - 1) downTo 0) {
        val dur = estimateSentenceDurationMs(sentences[idx], playbackSpeed)
        if (remainingMs <= dur) {
          val offsetInSentence = (dur - remainingMs).coerceAtLeast(0L)
          return idx to if (offsetInSentence < 2_000L) 0L else offsetInSentence
        }
        remainingMs -= dur
      }
      return 0 to 0L
    }

    internal fun estimateSentenceDurationMs(chunk: SpeechChunk, playbackSpeed: Float): Long {
      val wordCount = chunk.text.trim().split(whitespaceRegex).count { it.isNotEmpty() }
      val effectiveRate = (playbackSpeed * chunk.speedFactor).coerceIn(0.5f, 2.5f)
      val speechMs = ((wordCount * 400f) / effectiveRate).toLong().coerceAtLeast(1_200L)
      val pausesMs = ((chunk.prePauseMs + chunk.postPauseMs) / playbackSpeed.coerceIn(0.5f, 2.5f)).toLong()
      return (speechMs + pausesMs).coerceAtLeast(1_500L)
    }
  }
}
