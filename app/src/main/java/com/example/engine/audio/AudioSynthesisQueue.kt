package com.example.engine.audio

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.engine.text.CastSegment
import com.example.engine.text.SpeechChunk
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SynthesizedItem(
  val slotIndex: Int,
  val itemId: String,
  val parentSentenceIndex: Int,
  val chunkIndex: Int,
  val totalChunksInSentence: Int,
  val wavFile: File,
  val bookId: String = "0",
  val sessionId: Long = 0L,
)

sealed interface QueueState {
  data object Buffering : QueueState
  data class Ready(
    val currentIndex: Int,
    val wavFile: File,
    val bufferedAhead: Int,
    val currentItem: SynthesizedItem? = null,
    val upcomingItems: List<SynthesizedItem> = emptyList(),
    val sessionId: Long = 0L,
    val bookId: String = "0",
  ) : QueueState
  data class Error(
    val message: String,
    val failedIndex: Int? = null,
    val sessionId: Long = 0L,
  ) : QueueState
}

/**
 * Producer-consumer rolling TTS buffer using Kotlin Coroutines and [Channel].
 *
 * Enforces strict `(bookId, sessionId)` isolation across book switches, seeks, and voice changes:
 * - Every temporary WAV lives inside `cacheDir/tts_cache/s_${sessionId}/` named
 *   `tts_${bookId}_${sessionId}_${sentenceIdx}_${chunkIdx}.wav`.
 * - Starting a new session cancels and joins the active producer job, drains/recreates the
 *   channel, stops in-flight Android TTS synthesis, and immediately deletes older `s_*` dirs.
 * - Keeps normal sentences intact as one complete WAV and prefetches [PREFETCH_AHEAD] full
 *   sentences ahead. Only on cold start for the first sentence (`> 12` words) does it split off
 *   a short opening clause for chunk 0 while leaving the rest of the sentence as one tail chunk.
 */
class AudioSynthesisQueue(
  context: Context,
  val voiceRouter: VoiceEngineRouter,
  parentScope: CoroutineScope,
  private val speakerIdForChunk: (SpeechChunk) -> Int = { 0 },
  private val pauseMsForChunk: (SpeechChunk) -> Long = { it.postPauseMs },
  private val segmentsForChunk: (Int, List<SpeechChunk>) -> List<CastSegment>? = { _, _ -> null },
  private val isFullCastEnabled: () -> Boolean = { false },
  private val slotSynthesizer: (
    suspend (
      bookId: String,
      sessionId: Long,
      parentSentenceIndex: Int,
      chunkIndex: Int,
      chunk: SpeechChunk,
      targetFile: File,
      tmpFile: File,
      pauseMs: Long,
      isSessionActive: (Long) -> Boolean,
    ) -> File?
  )? = null,
  private val onStopExternalSynthesis: () -> Unit = { voiceRouter.stopActiveSynthesis() },
) {

  constructor(
    context: Context,
    ttsWrapper: KokoroOrtEngine,
    parentScope: CoroutineScope,
    speakerIdForChunk: (SpeechChunk) -> Int = { 0 },
    pauseMsForChunk: (SpeechChunk) -> Long = { it.postPauseMs },
  ) : this(
    context = context,
    voiceRouter = VoiceEngineRouter(context, ttsWrapper),
    parentScope = parentScope,
    speakerIdForChunk = speakerIdForChunk,
    pauseMsForChunk = pauseMsForChunk,
  )

  private data class SynthSlot(
    val slotIndex: Int,
    val itemId: String,
    val bookId: String,
    val sessionId: Long,
    val parentSentenceIndex: Int,
    val chunkIndex: Int,
    val totalChunksInSentence: Int,
    val chunk: SpeechChunk,
    val useFullCastParentSegments: Boolean,
  )

  private val cacheDir = File(context.applicationContext.cacheDir, CACHE_FOLDER_NAME).apply {
    mkdirs()
  }
  private val queueScope =
    CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
  private val activeSessionId = AtomicLong(0L)
  private val cacheGeneration = AtomicLong(0L)
  private val cachedItems = ConcurrentHashMap<Int, SynthesizedItem>()
  private val reusableSentenceFiles = ConcurrentHashMap<Int, File>()
  private val pendingSlots = ConcurrentHashMap.newKeySet<Int>()

  private val _state = MutableStateFlow<QueueState>(QueueState.Buffering)
  val state: StateFlow<QueueState> = _state.asStateFlow()

  private val _itemReadyEvents = MutableSharedFlow<SynthesizedItem>(extraBufferCapacity = 32)
  val itemReadyEvents: SharedFlow<SynthesizedItem> = _itemReadyEvents.asSharedFlow()

  @Volatile
  private var currentBookId: String = "0"

  @Volatile
  private var chunks: List<SpeechChunk> = emptyList()

  @Volatile
  private var slots: List<SynthSlot> = emptyList()

  @Volatile
  private var firstSlotForSentence: IntArray = IntArray(0)

  @Volatile
  private var activeSlotIndex: Int = 0

  @Volatile
  private var isPaused: Boolean = true

  @Volatile
  private var currentFastStartSentenceIndex: Int? = null

  private var synthesisChannel: Channel<Int>? = null
  private var workerJob: Job? = null
  private var pendingStopAndCleanupJob: Job? = null

  val sessionId: Long
    get() = activeSessionId.get()

  fun sessionDirectory(sessionId: Long = activeSessionId.get()): File =
    File(cacheDir, "$SESSION_DIR_PREFIX$sessionId")

  /**
   * Advances `activeSessionId` monotonically, cancels and joins the previous producer job BEFORE
   * starting the next worker or deleting older `s_*` directories, drains/closes the previous
   * channel, and stops in-flight Android TTS synthesis.
   */
  fun startNewSession(
    bookId: String? = null,
    requestedSessionId: Long? = null,
    deleteAllFiles: Boolean = false,
    preserveReusableCache: Boolean = false,
  ): Long {
    val nextSession =
      if (requestedSessionId != null) {
        activeSessionId.updateAndGet { current -> maxOf(current + 1L, requestedSessionId) }
      } else {
        activeSessionId.incrementAndGet()
      }
    val bookChanged = bookId != null && sanitizeBookId(bookId) != currentBookId
    if (bookId != null) {
      currentBookId = sanitizeBookId(bookId)
    }

    val shouldPreserve = preserveReusableCache && !deleteAllFiles && !bookChanged
    if (shouldPreserve) {
      stashCachedItemsForReuse()
    } else {
      cacheGeneration.incrementAndGet()
      clearReusableSentenceFiles()
    }

    isPaused = true
    onStopExternalSynthesis()
    val previousWorker = stopAndDrainWorker()
    val previousCleanup = pendingStopAndCleanupJob
    cachedItems.clear()
    pendingSlots.clear()
    activeSlotIndex = 0
    currentFastStartSentenceIndex = null

    if (previousWorker == null || !previousWorker.isActive) {
      if (deleteAllFiles) {
        deleteCacheFolderContents()
      } else {
        deleteStaleSessionFiles(keepSessionId = nextSession)
        queueScope.launch(Dispatchers.IO) {
          pruneTtsCacheLru(cacheDir, activeSessionId = activeSessionId.get())
        }
      }
      pendingStopAndCleanupJob = null
    } else {
      pendingStopAndCleanupJob =
        queueScope.launch(Dispatchers.IO) {
          runCatching { previousCleanup?.join() }
          runCatching { previousWorker.cancelAndJoin() }
          val currentSession = activeSessionId.get()
          if (deleteAllFiles && currentSession == nextSession) {
            deleteCacheFolderContents()
          } else {
            deleteStaleSessionFiles(keepSessionId = currentSession)
            pruneTtsCacheLru(cacheDir, activeSessionId = currentSession)
          }
        }
    }
    _state.value = QueueState.Buffering
    return nextSession
  }

  fun setChunks(
    newChunks: List<SpeechChunk>,
    bookId: String = "0",
    sessionId: Long? = null,
  ) {
    val nextSession = startNewSession(bookId = bookId, requestedSessionId = sessionId, deleteAllFiles = false)
    chunks = newChunks
    rebuildSlotsLocked(sessionId = nextSession, fastStartSentenceIndex = null)
    activeSlotIndex = 0
  }

  fun playSentence(
    index: Int,
    sessionId: Long? = null,
    fastStart: Boolean = true,
    preserveReusableCache: Boolean = false,
  ) {
    val snapshot = chunks
    if (snapshot.isEmpty()) {
      _state.value = QueueState.Error("No sentences loaded in synthesis queue", sessionId = activeSessionId.get())
      return
    }
    if (index !in snapshot.indices) {
      _state.value = QueueState.Error("Sentence index out of bounds: $index", index, sessionId = activeSessionId.get())
      return
    }

    // If caller started a new seek/play session, tear down any stale worker/channel/files first.
    val effectiveSession =
      if (sessionId != null && sessionId != activeSessionId.get()) {
        startNewSession(
          bookId = currentBookId,
          requestedSessionId = sessionId,
          deleteAllFiles = false,
          preserveReusableCache = preserveReusableCache,
        )
      } else {
        activeSessionId.get()
      }

    // If the target sentence isn't already buffered and fastStart is requested, rebuild slots
    // so ONLY this cold-start sentence gets aggressive chunk-0 splitting (>= 5 words).
    val existingStartSlot = firstSlotForSentence.getOrNull(index)
    val isTargetBuffered =
      existingStartSlot != null && cachedItems[existingStartSlot]?.let {
        it.sessionId == effectiveSession && it.wavFile.isFile
      } == true
    val desiredFastStart = if (fastStart && !isTargetBuffered) index else null
    if (slots.isEmpty() || slots.firstOrNull()?.sessionId != effectiveSession ||
      (!isTargetBuffered && currentFastStartSentenceIndex != desiredFastStart)
    ) {
      rebuildSlotsLocked(sessionId = effectiveSession, fastStartSentenceIndex = desiredFastStart)
    }

    val startSlot = firstSlotForSentence.getOrNull(index) ?: return
    activeSlotIndex = startSlot
    isPaused = false
    evictBehind(index)

    val existing =
      cachedItems[startSlot]?.takeIf { it.sessionId == effectiveSession && it.wavFile.isFile }
        ?: slots.getOrNull(startSlot)?.let { slot ->
          tryPromoteReusableSlot(slot, effectiveSession)?.also { cachedItems[startSlot] = it }
        }
    if (existing != null) {
      _state.value =
        QueueState.Ready(
          currentIndex = index,
          wavFile = existing.wavFile,
          bufferedAhead = countBufferedAhead(startSlot, effectiveSession),
          currentItem = existing,
          upcomingItems = collectContiguousUpcoming(startSlot, effectiveSession),
          sessionId = effectiveSession,
          bookId = currentBookId,
        )
    } else {
      _state.value = QueueState.Buffering
    }

    ensureWorkerRunning(effectiveSession)
    enqueueWindow(startSlot)
  }

  /**
   * Called by ExoPlayer `onMediaItemTransition` as playback moves seamlessly between items.
   * Shifts the rolling 5-item lookahead window forward immediately without interrupting playback.
   */
  fun onItemStarted(itemId: String, sessionId: Long? = null) {
    val activeSession = activeSessionId.get()
    if (sessionId != null && sessionId != activeSession) return
    val targetSlot = slots.firstOrNull { it.itemId == itemId && it.sessionId == activeSession } ?: return
    activeSlotIndex = targetSlot.slotIndex
    evictBehind(targetSlot.parentSentenceIndex)
    if (!isPaused) {
      ensureWorkerRunning(activeSession)
      enqueueWindow(targetSlot.slotIndex)
    }
  }

  /**
   * Fallback advance if ExoPlayer reaches `STATE_ENDED` before the next sub-chunk finishes.
   */
  fun onItemCompleted(itemId: String, sessionId: Long? = null) {
    val activeSession = activeSessionId.get()
    if (sessionId != null && sessionId != activeSession) return
    val completedSlot = slots.firstOrNull { it.itemId == itemId && it.sessionId == activeSession }
    if (completedSlot == null) {
      onSentenceCompleted(parentIndexOfActiveSlot())
      return
    }
    val nextSlotIdx = completedSlot.slotIndex + 1
    if (nextSlotIdx in slots.indices) {
      activeSlotIndex = nextSlotIdx
      isPaused = false
      val nextSlot = slots[nextSlotIdx]
      evictBehind(nextSlot.parentSentenceIndex)
      val existing =
        cachedItems[nextSlotIdx]?.takeIf { it.sessionId == activeSession && it.wavFile.isFile }
      if (existing != null) {
        _state.value =
          QueueState.Ready(
            currentIndex = nextSlot.parentSentenceIndex,
            wavFile = existing.wavFile,
            bufferedAhead = countBufferedAhead(nextSlotIdx, activeSession),
            currentItem = existing,
            upcomingItems = collectContiguousUpcoming(nextSlotIdx, activeSession),
            sessionId = activeSession,
            bookId = currentBookId,
          )
      } else {
        _state.value = QueueState.Buffering
      }
      ensureWorkerRunning(activeSession)
      enqueueWindow(nextSlotIdx)
    } else {
      evictBehind(completedSlot.parentSentenceIndex + EVICT_BEHIND)
      isPaused = true
    }
  }

  fun onSentenceCompleted(completedIndex: Int) {
    val nextIndex = completedIndex + 1
    if (nextIndex in chunks.indices) {
      playSentence(nextIndex, sessionId = activeSessionId.get(), fastStart = false)
    } else {
      evictBehind(completedIndex + EVICT_BEHIND)
      isPaused = true
    }
  }

  fun parentIndexOfActiveSlot(): Int =
    slots.getOrNull(activeSlotIndex)?.parentSentenceIndex ?: 0

  fun getCachedFile(index: Int): File? {
    val activeSession = activeSessionId.get()
    val slotIdx = firstSlotForSentence.getOrNull(index) ?: return null
    return cachedItems[slotIdx]?.takeIf { it.sessionId == activeSession && it.wavFile.isFile }?.wavFile
  }

  fun getContiguousReadyFrom(itemId: String, sessionId: Long? = null): List<SynthesizedItem> {
    val activeSession = activeSessionId.get()
    if (sessionId != null && sessionId != activeSession) return emptyList()
    val slot = slots.firstOrNull { it.itemId == itemId && it.sessionId == activeSession } ?: return emptyList()
    return collectContiguousUpcoming(slot.slotIndex, activeSession)
  }

  fun hasNextSlotAfter(itemId: String, sessionId: Long? = null): Boolean {
    val activeSession = activeSessionId.get()
    if (sessionId != null && sessionId != activeSession) return false
    val slot = slots.firstOrNull { it.itemId == itemId && it.sessionId == activeSession } ?: return false
    return (slot.slotIndex + 1) in slots.indices
  }

  fun isNextSlotReadyAfter(itemId: String, sessionId: Long? = null): Boolean {
    val activeSession = activeSessionId.get()
    if (sessionId != null && sessionId != activeSession) return false
    val slot = slots.firstOrNull { it.itemId == itemId && it.sessionId == activeSession } ?: return false
    val nextSlotIdx = slot.slotIndex + 1
    if (nextSlotIdx !in slots.indices) return false
    return cachedItems[nextSlotIdx]?.let { it.sessionId == activeSession && it.wavFile.isFile } == true
  }

  fun pause() {
    isPaused = true
    onStopExternalSynthesis()
    stopAndDrainWorker()
  }

  /**
   * Invalidates cached items strictly under a fresh `sessionId` so voice/style/engine switches
   * never mix stale cached audio with the newly selected voice.
   */
  fun invalidateAheadFromNext(requestedSessionId: Long? = null) {
    val anchorParent = parentIndexOfActiveSlot()
    val wasPlaying = !isPaused
    val newSession =
      startNewSession(
        bookId = currentBookId,
        requestedSessionId = requestedSessionId,
        deleteAllFiles = false,
      )
    if (chunks.isNotEmpty()) {
      rebuildSlotsLocked(
        sessionId = newSession,
        fastStartSentenceIndex = if (wasPlaying) anchorParent else null,
      )
      val refreshedStart = firstSlotForSentence.getOrNull(anchorParent) ?: 0
      activeSlotIndex = refreshedStart.coerceIn(0, (slots.size - 1).coerceAtLeast(0))
      if (wasPlaying) {
        isPaused = false
        ensureWorkerRunning(newSession)
        enqueueWindow(activeSlotIndex)
      }
    }
  }

  fun clear() {
    startNewSession(bookId = currentBookId, deleteAllFiles = true)
  }

  private fun rebuildSlotsLocked(
    sessionId: Long,
    fastStartSentenceIndex: Int?,
  ) {
    val allChunks = chunks
    val builtSlots = mutableListOf<SynthSlot>()
    val firstSlots = IntArray(allChunks.size)
    val bookKey = currentBookId
    val fullCastActive = isFullCastEnabled()

    for ((parentIdx, chunk) in allChunks.withIndex()) {
      firstSlots[parentIdx] = builtSlots.size
      val hasMultiSegments =
        fullCastActive &&
          (hasMixedQuotedDialogue(chunk.text) || chunk.voiceRole == com.example.engine.text.VoiceRole.DIALOGUE)
      val isColdStartTarget = fastStartSentenceIndex == parentIdx
      val subTexts =
        if (hasMultiSegments) {
          listOf(chunk.text)
        } else {
          splitSentenceIntoSynthesisChunks(chunk.text, fastStartFirstChunk = isColdStartTarget)
        }

      val totalSubs = subTexts.size
      for ((subIdx, subText) in subTexts.withIndex()) {
        val isFirst = subIdx == 0
        val isLast = subIdx == totalSubs - 1
        val subChunk =
          if (totalSubs == 1) {
            chunk
          } else {
            chunk.copy(
              text = subText,
              prePauseMs = if (isFirst) chunk.prePauseMs else 0L,
              postPauseMs = if (isLast) chunk.postPauseMs else SUB_CHUNK_PAUSE_MS,
              isParagraphEnd = isLast && chunk.isParagraphEnd,
              isSceneOrChapterBreak = isLast && chunk.isSceneOrChapterBreak,
            )
          }
        val slotIndex = builtSlots.size
        builtSlots.add(
          SynthSlot(
            slotIndex = slotIndex,
            itemId = buildItemId(bookKey, sessionId, parentIdx, subIdx),
            bookId = bookKey,
            sessionId = sessionId,
            parentSentenceIndex = parentIdx,
            chunkIndex = subIdx,
            totalChunksInSentence = totalSubs,
            chunk = subChunk,
            useFullCastParentSegments = hasMultiSegments && isFirst,
          ),
        )
      }
    }

    currentFastStartSentenceIndex = fastStartSentenceIndex
    slots = builtSlots
    firstSlotForSentence = firstSlots
  }

  private fun ensureWorkerRunning(sessionForWorker: Long) {
    if (workerJob?.isActive == true && synthesisChannel != null) return

    val previousJob = workerJob
    val cleanupToAwait = pendingStopAndCleanupJob
    val channel = Channel<Int>(capacity = Channel.UNLIMITED)
    synthesisChannel = channel

    workerJob =
      queueScope.launch(Dispatchers.IO) {
        try {
          if (previousJob != null && previousJob.isActive) {
            runCatching { previousJob.cancelAndJoin() }
          }
          runCatching { cleanupToAwait?.join() }
          for (targetSlotIdx in channel) {
            if (isPaused || sessionForWorker != activeSessionId.get()) break
            pendingSlots.remove(targetSlotIdx)

            val anchor = activeSlotIndex
            if (targetSlotIdx < anchor || targetSlotIdx > anchor + PREFETCH_AHEAD) {
              continue
            }

            val cached =
              cachedItems[targetSlotIdx]?.takeIf {
                it.sessionId == sessionForWorker && it.wavFile.isFile
              }
            if (cached != null) {
              if (targetSlotIdx == anchor && sessionForWorker == activeSessionId.get()) {
                emitReady(cached)
              }
              continue
            }

            val slot = slots.getOrNull(targetSlotIdx) ?: continue
            if (slot.sessionId != sessionForWorker || sessionForWorker != activeSessionId.get()) {
              continue
            }

            val promoted = tryPromoteReusableSlot(slot, sessionForWorker)
            if (promoted != null) {
              cachedItems[targetSlotIdx] = promoted
              if (!isPaused && sessionForWorker == activeSessionId.get()) {
                if (targetSlotIdx == activeSlotIndex) emitReady(promoted)
                _itemReadyEvents.tryEmit(promoted)
              }
              continue
            }

            val wavFile = synthesizeSlotToWav(slot, sessionForWorker)
            if (sessionForWorker != activeSessionId.get()) {
              runCatching { wavFile?.delete() }
              break
            }

            if (wavFile == null || !wavFile.isFile) {
              if (targetSlotIdx == activeSlotIndex && sessionForWorker == activeSessionId.get()) {
                _state.value =
                  QueueState.Error(
                    message = "Failed to synthesize sentence ${slot.parentSentenceIndex}",
                    failedIndex = slot.parentSentenceIndex,
                    sessionId = sessionForWorker,
                  )
              }
              continue
            }

            val item =
              SynthesizedItem(
                slotIndex = slot.slotIndex,
                itemId = slot.itemId,
                parentSentenceIndex = slot.parentSentenceIndex,
                chunkIndex = slot.chunkIndex,
                totalChunksInSentence = slot.totalChunksInSentence,
                wavFile = wavFile,
                bookId = slot.bookId,
                sessionId = slot.sessionId,
              )
            cachedItems[targetSlotIdx] = item

            if (!isPaused && sessionForWorker == activeSessionId.get()) {
              if (targetSlotIdx == activeSlotIndex) {
                emitReady(item)
              }
              _itemReadyEvents.tryEmit(item)
            } else if (sessionForWorker != activeSessionId.get()) {
              cachedItems.remove(targetSlotIdx, item)
              runCatching { wavFile.delete() }
              break
            }
          }
        } catch (_: CancellationException) {
          // Normal cancellation on book switch/seek/voice switch/pause
        } catch (t: Throwable) {
          if (BuildConfig.DEBUG) {
            Log.w(TAG, "Queue worker error at sentence=${parentIndexOfActiveSlot()}: ${t::class.simpleName}")
          }
          if (sessionForWorker == activeSessionId.get()) {
            _state.value =
              QueueState.Error(
                message = t.message ?: "Audio synthesis queue failure",
                failedIndex = parentIndexOfActiveSlot(),
                sessionId = sessionForWorker,
              )
          }
        }
      }
  }

  private fun emitReady(item: SynthesizedItem) {
    if (item.sessionId != activeSessionId.get()) return
    _state.value =
      QueueState.Ready(
        currentIndex = item.parentSentenceIndex,
        wavFile = item.wavFile,
        bufferedAhead = countBufferedAhead(item.slotIndex, item.sessionId),
        currentItem = item,
        upcomingItems = collectContiguousUpcoming(item.slotIndex, item.sessionId),
        sessionId = item.sessionId,
        bookId = item.bookId,
      )
  }

  private fun stopAndDrainWorker(): Job? {
    val oldJob = workerJob
    workerJob = null
    oldJob?.cancel()

    val oldChannel = synthesisChannel
    synthesisChannel = null
    if (oldChannel != null) {
      while (oldChannel.tryReceive().isSuccess) {
        // Drain stale slot indices before closing
      }
      oldChannel.close()
    }
    pendingSlots.clear()
    return oldJob
  }

  private fun enqueueWindow(anchorSlotIndex: Int) {
    val channel = synthesisChannel ?: return
    val currentSlots = slots
    if (currentSlots.isEmpty()) return
    val activeSession = activeSessionId.get()
    val maxSlot = minOf(anchorSlotIndex + PREFETCH_AHEAD, currentSlots.lastIndex)
    for (idx in anchorSlotIndex..maxSlot) {
      val alreadyCached =
        cachedItems[idx]?.let { it.sessionId == activeSession && it.wavFile.isFile } == true
      if (!alreadyCached && pendingSlots.add(idx)) {
        val sent = channel.trySend(idx)
        if (sent.isFailure) {
          pendingSlots.remove(idx)
        }
      }
    }
  }

  private fun evictBehind(anchorParentIndex: Int) {
    val cutoffParent = anchorParentIndex - EVICT_BEHIND
    if (cutoffParent < 0) return

    val iterator = cachedItems.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (entry.value.parentSentenceIndex <= cutoffParent) {
        runCatching { entry.value.wavFile.delete() }
        iterator.remove()
      }
    }
  }

  private fun countBufferedAhead(anchorSlotIndex: Int, sessionId: Long): Int {
    var count = 0
    val maxSlot = minOf(anchorSlotIndex + PREFETCH_AHEAD, slots.lastIndex)
    for (idx in (anchorSlotIndex + 1)..maxSlot) {
      val item = cachedItems[idx]
      if (item != null && item.sessionId == sessionId && item.wavFile.isFile) count++
    }
    return count
  }

  private fun collectContiguousUpcoming(anchorSlotIndex: Int, sessionId: Long): List<SynthesizedItem> {
    val upcoming = mutableListOf<SynthesizedItem>()
    val maxSlot = minOf(anchorSlotIndex + PREFETCH_AHEAD, slots.lastIndex)
    for (idx in (anchorSlotIndex + 1)..maxSlot) {
      val item = cachedItems[idx]?.takeIf { it.sessionId == sessionId && it.wavFile.isFile } ?: break
      upcoming.add(item)
    }
    return upcoming
  }

  private suspend fun synthesizeSlotToWav(
    slot: SynthSlot,
    sessionId: Long,
  ): File? {
    val sessionDir = sessionDirectory(sessionId).apply { mkdirs() }
    val baseName = buildCacheFileBaseName(slot.bookId, sessionId, slot.parentSentenceIndex, slot.chunkIndex)
    val tmpFile = File(sessionDir, "$baseName.tmp")
    val finalFile = File(sessionDir, "$baseName.wav")
    val isActive: (Long) -> Boolean = { sid -> sid == activeSessionId.get() }
    val genAtStart = cacheGeneration.get()

    return try {
      val isLastSub = slot.chunkIndex == slot.totalChunksInSentence - 1
      val pauseMs = if (isLastSub) pauseMsForChunk(slot.chunk) else SUB_CHUNK_PAUSE_MS
      val generated =
        if (slotSynthesizer != null) {
          slotSynthesizer.invoke(
            slot.bookId,
            sessionId,
            slot.parentSentenceIndex,
            slot.chunkIndex,
            slot.chunk,
            finalFile,
            tmpFile,
            pauseMs,
            isActive,
          )
        } else {
          val segments =
            if (slot.useFullCastParentSegments) {
              segmentsForChunk(slot.parentSentenceIndex, chunks)
            } else {
              null
            }
          if (!segments.isNullOrEmpty()) {
            voiceRouter.synthesizeSegments(
              chunk = slot.chunk,
              segments = segments,
              index = slot.parentSentenceIndex,
              targetFile = finalFile,
              tmpFile = tmpFile,
              postPauseMsOverride = pauseMs,
              sessionId = sessionId,
              isSessionActive = isActive,
            )
          } else {
            voiceRouter.synthesizeChunk(
              chunk = slot.chunk,
              index = slot.parentSentenceIndex,
              targetFile = finalFile,
              tmpFile = tmpFile,
              speakerId = speakerIdForChunk(slot.chunk),
              postPauseMsOverride = pauseMs,
              sessionId = sessionId,
              isSessionActive = isActive,
            )
          }
        }
      if (sessionId != activeSessionId.get()) {
        if (
          genAtStart == cacheGeneration.get() &&
            slot.totalChunksInSentence == 1 &&
            generated != null &&
            generated.isFile &&
            generated.length() > 44L
        ) {
          stashReusableFile(slot.parentSentenceIndex, generated)
        } else {
          runCatching { tmpFile.delete() }
          runCatching { finalFile.delete() }
        }
        return null
      }
      if (generated != null && generated.isFile && generated.length() > 44L) {
        generated
      } else if (slotSynthesizer == null) {
        voiceRouter.generateFallbackSentenceWav(
          slot.chunk,
          finalFile,
          postPauseMsOverride = pauseMs,
        )
      } else {
        null
      }
    } catch (_: CancellationException) {
      runCatching { tmpFile.delete() }
      runCatching { finalFile.delete() }
      null
    } catch (t: Throwable) {
      if (BuildConfig.DEBUG) {
        Log.w(TAG, "Slot synthesis failed at sentence=${slot.parentSentenceIndex}; using fallback: ${t::class.simpleName}")
      }
      runCatching { tmpFile.delete() }
      runCatching { finalFile.delete() }
      if (sessionId != activeSessionId.get() || slotSynthesizer != null) {
        null
      } else {
        runCatching {
          val isLastSub = slot.chunkIndex == slot.totalChunksInSentence - 1
          val pauseMs = if (isLastSub) pauseMsForChunk(slot.chunk) else SUB_CHUNK_PAUSE_MS
          voiceRouter.generateFallbackSentenceWav(
            slot.chunk,
            finalFile,
            postPauseMsOverride = pauseMs,
          )
        }.getOrNull()
      }
    }
  }

  private fun reusableDirectory(): File = File(cacheDir, REUSABLE_DIR_NAME)

  private fun stashCachedItemsForReuse() {
    for (item in cachedItems.values) {
      if (item.totalChunksInSentence == 1 && item.wavFile.isFile && item.wavFile.length() > 44L) {
        stashReusableFile(item.parentSentenceIndex, item.wavFile)
      }
    }
  }

  private fun stashReusableFile(parentSentenceIndex: Int, sourceFile: File) {
    if (!sourceFile.isFile || sourceFile.length() <= 44L) return
    val dir = reusableDirectory().apply { mkdirs() }
    val dest = File(dir, "reuse_${cacheGeneration.get()}_${currentBookId}_$parentSentenceIndex.wav")
    if (dest.absolutePath == sourceFile.absolutePath) {
      reusableSentenceFiles[parentSentenceIndex] = dest
      return
    }
    val moved =
      runCatching {
        if (dest.exists()) dest.delete()
        sourceFile.renameTo(dest) ||
          sourceFile.copyTo(dest, overwrite = true).also { sourceFile.delete() }.exists()
      }.getOrDefault(false)
    if (moved && dest.isFile) {
      reusableSentenceFiles[parentSentenceIndex] = dest
      trimReusableMapIfNeeded()
    }
  }

  private fun trimReusableMapIfNeeded() {
    if (reusableSentenceFiles.size <= MAX_REUSABLE_FILES) return
    val extras =
      reusableSentenceFiles.entries
        .sortedBy { it.value.lastModified() }
        .take(reusableSentenceFiles.size - MAX_REUSABLE_FILES)
    for ((idx, file) in extras) {
      if (reusableSentenceFiles.remove(idx, file)) {
        runCatching { file.delete() }
      }
    }
  }

  private fun tryPromoteReusableSlot(slot: SynthSlot, sessionId: Long): SynthesizedItem? {
    if (slot.totalChunksInSentence != 1) return null
    val reused = reusableSentenceFiles.remove(slot.parentSentenceIndex) ?: return null
    if (!reused.isFile || reused.length() <= 44L) return null
    val sessionDir = sessionDirectory(sessionId).apply { mkdirs() }
    val baseName = buildCacheFileBaseName(slot.bookId, sessionId, slot.parentSentenceIndex, slot.chunkIndex)
    val finalFile = File(sessionDir, "$baseName.wav")
    val moved =
      runCatching {
        if (finalFile.exists()) finalFile.delete()
        reused.renameTo(finalFile) ||
          reused.copyTo(finalFile, overwrite = true).also { reused.delete() }.exists()
      }.getOrDefault(false)
    if (!moved || !finalFile.isFile || finalFile.length() <= 44L) return null
    return SynthesizedItem(
      slotIndex = slot.slotIndex,
      itemId = slot.itemId,
      parentSentenceIndex = slot.parentSentenceIndex,
      chunkIndex = slot.chunkIndex,
      totalChunksInSentence = slot.totalChunksInSentence,
      wavFile = finalFile,
      bookId = slot.bookId,
      sessionId = slot.sessionId,
    )
  }

  private fun clearReusableSentenceFiles() {
    reusableSentenceFiles.clear()
    runCatching { reusableDirectory().deleteRecursively() }
  }

  private fun deleteStaleSessionFiles(keepSessionId: Long) {
    val entries = cacheDir.listFiles() ?: return
    val keepDirName = "$SESSION_DIR_PREFIX$keepSessionId"
    for (entry in entries) {
      val name = entry.name
      if (entry.isDirectory) {
        if (name.startsWith(SESSION_DIR_PREFIX) && name != keepDirName) {
          runCatching { entry.deleteRecursively() }
        }
      } else if (entry.isFile) {
        val belongsToCurrent =
          when {
            name.startsWith("tts_") -> parseCacheFileSessionId(name) == keepSessionId
            name.startsWith("raw_") -> name.startsWith("raw_${keepSessionId}_")
            else -> false
          }
        if (!belongsToCurrent) {
          runCatching { entry.delete() }
        }
      }
    }
  }

  private fun deleteCacheFolderContents() {
    clearReusableSentenceFiles()
    cacheDir.listFiles()?.forEach { entry ->
      runCatching {
        if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
      }
    }
  }

  companion object {
    private const val TAG = "AudioSynthesisQueue"
    const val PREFETCH_AHEAD = 5
    const val EVICT_BEHIND = 5
    const val FAST_START_WORD_THRESHOLD = 13
    const val CACHE_FOLDER_NAME = "tts_cache"
    const val SESSION_DIR_PREFIX = "s_"
    private const val REUSABLE_DIR_NAME = "reusable"
    private const val MAX_REUSABLE_FILES = 16
    const val MAX_TTS_CACHE_BYTES = 150L * 1024L * 1024L
    private const val SUB_CHUNK_PAUSE_MS = 45L

    fun pruneTtsCacheLru(
      context: Context,
      activeSessionId: Long? = null,
      maxBytes: Long = MAX_TTS_CACHE_BYTES,
    ) {
      pruneTtsCacheLru(
        cacheRoot = File(context.applicationContext.cacheDir, CACHE_FOLDER_NAME),
        activeSessionId = activeSessionId,
        maxBytes = maxBytes,
      )
    }

    internal fun pruneTtsCacheLru(
      cacheRoot: File,
      activeSessionId: Long? = null,
      maxBytes: Long = MAX_TTS_CACHE_BYTES,
    ) {
      if (!cacheRoot.isDirectory) return
      val entries = cacheRoot.listFiles() ?: return
      val activeDirName = activeSessionId?.let { "$SESSION_DIR_PREFIX$it" }

      var totalBytes = 0L
      val prunable = mutableListOf<Triple<File, Long, Long>>()
      for (entry in entries) {
        val size = computeEntrySizeBytes(entry)
        totalBytes += size
        val isActive =
          (entry.isDirectory && activeDirName != null && entry.name == activeDirName) ||
            (entry.isFile && activeSessionId != null &&
              (parseCacheFileSessionId(entry.name) == activeSessionId ||
                entry.name.startsWith("raw_${activeSessionId}_")))
        if (!isActive && (entry.isDirectory && entry.name.startsWith(SESSION_DIR_PREFIX) || entry.isFile)) {
          prunable.add(Triple(entry, entry.lastModified(), size))
        }
      }

      if (totalBytes <= maxBytes) return
      prunable.sortBy { it.second }
      for ((entry, _, size) in prunable) {
        if (totalBytes <= maxBytes) break
        val deleted = runCatching {
          if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
        }.getOrDefault(false)
        if (deleted) {
          totalBytes -= size
        }
      }
    }

    private fun computeEntrySizeBytes(entry: File): Long {
      if (entry.isFile) return entry.length().coerceAtLeast(0L)
      if (!entry.isDirectory) return 0L
      var sum = 0L
      entry.walkTopDown().forEach { child ->
        if (child.isFile) sum += child.length().coerceAtLeast(0L)
      }
      return sum
    }

    private val whitespaceSplitRegex = Regex("""\s+""")
    private val nonSafeBookIdChars = Regex("""[^A-Za-z0-9-]""")
    private val mixedQuoteCheckRegex =
      Regex("""("[^"\n]{2,}"|\u201C[^\u201D\n]{2,}\u201D|\u2018[^\u2019\n]{2,}\u2019)""")

    private val fastStartConjunctions =
      setOf(
        "and", "but", "or", "so", "yet", "because", "while", "when", "where", "which", "that", "who",
        "if", "unless", "although", "though", "until", "since", "before", "after", "with", "without",
        "और", "लेकिन", "पर", "मगर", "किंतु", "परंतु", "क्योंकि", "जब", "जहाँ", "कि", "या", "तथा", "तो",
      )

    fun sanitizeBookId(rawBookId: String): String =
      rawBookId.trim().replace(nonSafeBookIdChars, "").ifEmpty { "0" }.take(24)

    fun buildCacheFileBaseName(
      bookId: String,
      sessionId: Long,
      sentenceIndex: Int,
      chunkIndex: Int,
    ): String = "tts_${sanitizeBookId(bookId)}_${sessionId}_${sentenceIndex}_$chunkIndex"

    /**
     * Builds the canonical MediaItem ID tagged as `"<sessionId>:<sentenceIndex>:<chunkIndex>"`.
     */
    fun buildItemId(
      sessionId: Long,
      sentenceIndex: Int,
      chunkIndex: Int,
    ): String = "$sessionId:$sentenceIndex:$chunkIndex"

    fun buildItemId(
      bookId: String,
      sessionId: Long,
      sentenceIndex: Int,
      chunkIndex: Int,
    ): String = buildItemId(sessionId = sessionId, sentenceIndex = sentenceIndex, chunkIndex = chunkIndex)

    /**
     * Parses `sessionId` strictly from the right of `tts_<bookId>_<sessionId>_<sentenceIdx>_<chunkIdx>.wav`
     * (or `.tmp`), validating numeric trailing segments so underscores in [bookId] never shift indices.
     */
    fun parseCacheFileSessionId(fileName: String): Long? {
      if (!fileName.startsWith("tts_")) return null
      val extDot = fileName.lastIndexOf('.')
      if (extDot <= 4) return null
      val ext = fileName.substring(extDot + 1)
      if (ext != "wav" && ext != "tmp") return null
      val body = fileName.substring(4, extDot)
      val parts = body.split('_')
      if (parts.size < 4) return null
      val chunkIdx = parts[parts.size - 1].toIntOrNull() ?: return null
      val sentenceIdx = parts[parts.size - 2].toIntOrNull() ?: return null
      val sessionId = parts[parts.size - 3].toLongOrNull() ?: return null
      if (chunkIdx < 0 || sentenceIdx < 0 || sessionId < 0L) return null
      return sessionId
    }

    fun parseParentSentenceIndex(itemId: String): Int? {
      if (itemId.contains(':')) {
        val parts = itemId.split(':')
        if (parts.size == 3) {
          val sessionId = parts[0].toLongOrNull() ?: return null
          val sentenceIdx = parts[1].toIntOrNull() ?: return null
          val chunkIdx = parts[2].toIntOrNull() ?: return null
          return if (sessionId >= 0L && sentenceIdx >= 0 && chunkIdx >= 0) sentenceIdx else null
        }
        return null
      }
      val parts = itemId.split('_')
      return when {
        parts.size >= 4 -> {
          val chunkIdx = parts[parts.size - 1].toIntOrNull() ?: return null
          val sentenceIdx = parts[parts.size - 2].toIntOrNull() ?: return null
          val sessionId = parts[parts.size - 3].toLongOrNull() ?: return null
          if (chunkIdx >= 0 && sentenceIdx >= 0 && sessionId >= 0L) sentenceIdx else null
        }
        parts.size >= 2 -> parts[0].toIntOrNull()
        else -> itemId.toIntOrNull()
      }
    }

    fun parseSessionId(itemId: String): Long? {
      if (itemId.contains(':')) {
        val parts = itemId.split(':')
        if (parts.size == 3) {
          val sessionId = parts[0].toLongOrNull() ?: return null
          val sentenceIdx = parts[1].toIntOrNull() ?: return null
          val chunkIdx = parts[2].toIntOrNull() ?: return null
          return if (sessionId >= 0L && sentenceIdx >= 0 && chunkIdx >= 0) sessionId else null
        }
        return null
      }
      val parts = itemId.split('_')
      if (parts.size < 4) return null
      val chunkIdx = parts[parts.size - 1].toIntOrNull() ?: return null
      val sentenceIdx = parts[parts.size - 2].toIntOrNull() ?: return null
      val sessionId = parts[parts.size - 3].toLongOrNull() ?: return null
      return if (chunkIdx >= 0 && sentenceIdx >= 0 && sessionId >= 0L) sessionId else null
    }

    private fun hasMixedQuotedDialogue(text: String): Boolean =
      mixedQuoteCheckRegex.containsMatchIn(text)

    /**
     * Synthesizes each normal sentence as one complete WAV so Kokoro and Android TTS produce
     * full-sentence intonation arcs and run far faster than real-time.
     *
     * Only when [fastStartFirstChunk] is `true` AND the very first sentence has `> 12` words does
     * this split off a short 3–7 word opening chunk for instant start, leaving the rest of the
     * sentence intact as one single tail chunk.
     */
    fun splitSentenceIntoSynthesisChunks(
      text: String,
      fastStartFirstChunk: Boolean = false,
    ): List<String> {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) return emptyList()
      if (!fastStartFirstChunk) return listOf(trimmed)

      val words = trimmed.split(whitespaceSplitRegex).filter { it.isNotEmpty() }
      if (words.size < FAST_START_WORD_THRESHOLD) return listOf(trimmed)

      val fastSplitWordIdx = findFastStartSplitWordIndex(words)
      if (fastSplitWordIdx in 2 until words.size) {
        val head = words.subList(0, fastSplitWordIdx).joinToString(" ")
        val tail = words.subList(fastSplitWordIdx, words.size).joinToString(" ")
        return listOf(head, tail)
      }
      return listOf(trimmed)
    }

    private fun findFastStartSplitWordIndex(words: List<String>): Int {
      val maxHead = minOf(words.size - 2, 7)
      // 1. Earliest punctuation/clause boundary within words 2..7
      for (i in 1 until maxHead) {
        val last = words[i].lastOrNull() ?: continue
        if (last == ',' || last == ';' || last == ':' || last == '—' || last == '–') {
          return i + 1
        }
      }
      // 2. Earliest conjunction/breath word between index 2..6
      for (i in 2..maxHead) {
        val token = words[i].trimStart('"', '\u201C', '(', '[').lowercase()
        if (token in fastStartConjunctions) {
          return i
        }
      }
      // 3. Otherwise take a crisp 3–4 word head chunk for long sentences
      return if (words.size >= 8) 4 else 3
    }
  }
}
