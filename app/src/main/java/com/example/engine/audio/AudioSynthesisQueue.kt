package com.example.engine.audio

import android.content.Context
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
 * - Every temporary WAV lives inside `cacheDir/tts_cache/` named
 *   `tts_${bookId}_${sessionId}_${sentenceIdx}_${chunkIdx}.wav`.
 * - Starting a new session cancels the active producer job, drains/recreates the channel, stops
 *   in-flight Android TTS synthesis, and immediately deletes files from older sessions.
 * - On cold start (first unbuffered sentence after Play/Seek), splits sentences `>= 5` words at
 *   the earliest comma/conjunction/breath boundary for chunk 0 while prefetching chunks `1..N`
 *   and upcoming sentences `i+1..i+3` smoothly in larger natural chunks.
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
    ttsWrapper: SherpaTtsWrapper,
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
  private val cachedItems = ConcurrentHashMap<Int, SynthesizedItem>()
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

  val sessionId: Long
    get() = activeSessionId.get()

  /**
   * Advances `activeSessionId` monotonically, cancels & clears the previous producer job, drains
   * and closes the previous channel, stops in-flight synthesis, and deletes stale session files.
   */
  fun startNewSession(
    bookId: String? = null,
    requestedSessionId: Long? = null,
    deleteAllFiles: Boolean = false,
  ): Long {
    val nextSession =
      if (requestedSessionId != null) {
        activeSessionId.updateAndGet { current -> maxOf(current + 1L, requestedSessionId) }
      } else {
        activeSessionId.incrementAndGet()
      }
    if (bookId != null) {
      currentBookId = sanitizeBookId(bookId)
    }

    isPaused = true
    onStopExternalSynthesis()
    stopAndDrainWorker()
    cachedItems.clear()
    pendingSlots.clear()
    activeSlotIndex = 0
    currentFastStartSentenceIndex = null
    if (deleteAllFiles) {
      deleteCacheFolderContents()
    } else {
      deleteStaleSessionFiles(keepSessionId = nextSession)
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
        startNewSession(bookId = currentBookId, requestedSessionId = sessionId, deleteAllFiles = false)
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
   * Shifts the rolling 3-item lookahead window forward immediately without interrupting playback.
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

    val channel = Channel<Int>(capacity = Channel.UNLIMITED)
    synthesisChannel = channel

    workerJob =
      queueScope.launch(Dispatchers.IO) {
        try {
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

  private fun stopAndDrainWorker() {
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
    cacheDir.mkdirs()
    val baseName = buildCacheFileBaseName(slot.bookId, sessionId, slot.parentSentenceIndex, slot.chunkIndex)
    val tmpFile = File(cacheDir, "$baseName.tmp")
    val finalFile = File(cacheDir, "$baseName.wav")
    val isActive: (Long) -> Boolean = { sid -> sid == activeSessionId.get() }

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
        runCatching { tmpFile.delete() }
        runCatching { finalFile.delete() }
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
    } catch (_: Throwable) {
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

  private fun deleteStaleSessionFiles(keepSessionId: Long) {
    val files = cacheDir.listFiles() ?: return
    val keepSessionToken = keepSessionId.toString()
    for (file in files) {
      if (!file.isFile) continue
      val name = file.name
      val belongsToCurrent =
        when {
          name.startsWith("tts_") -> parseCacheFileSessionId(name) == keepSessionId
          name.startsWith("raw_") -> name.startsWith("raw_${keepSessionToken}_")
          else -> false
        }
      if (!belongsToCurrent) {
        runCatching { file.delete() }
      }
    }
  }

  private fun deleteCacheFolderContents() {
    cacheDir.listFiles()?.forEach { file ->
      if (file.isFile) runCatching { file.delete() }
    }
  }

  companion object {
    const val PREFETCH_AHEAD = 3
    const val EVICT_BEHIND = 5
    const val SUB_SPLIT_WORD_THRESHOLD = 10
    const val FAST_START_WORD_THRESHOLD = 5
    const val MIN_CLAUSE_WORDS = 6
    const val MAX_CLAUSE_WORDS = 12
    const val CACHE_FOLDER_NAME = "tts_cache"
    private const val SUB_CHUNK_PAUSE_MS = 45L

    private val clauseBreakRegex = Regex("""(?<=[,;:—–])\s+""")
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

    fun buildItemId(
      bookId: String,
      sessionId: Long,
      sentenceIndex: Int,
      chunkIndex: Int,
    ): String = "${sanitizeBookId(bookId)}_${sessionId}_${sentenceIndex}_$chunkIndex"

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
     * Sub-splits sentences into synthesis chunks while keeping the full sentence intact in UI.
     *
     * When [fastStartFirstChunk] is `true` (cold start on the first unbuffered sentence after
     * Play/Seek), splits sentences `>= 5` words at the earliest natural comma, conjunction, or
     * breath boundary for chunk 0 so first audio starts in sub-second time, while keeping the
     * remaining tail in larger natural clause chunks.
     */
    fun splitSentenceIntoSynthesisChunks(
      text: String,
      fastStartFirstChunk: Boolean = false,
    ): List<String> {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) return emptyList()
      val words = trimmed.split(whitespaceSplitRegex).filter { it.isNotEmpty() }

      if (fastStartFirstChunk && words.size >= FAST_START_WORD_THRESHOLD) {
        val fastSplitWordIdx = findFastStartSplitWordIndex(words)
        if (fastSplitWordIdx in 2 until words.size) {
          val head = words.subList(0, fastSplitWordIdx).joinToString(" ")
          val tail = words.subList(fastSplitWordIdx, words.size).joinToString(" ")
          return listOf(head) + splitSentenceIntoSynthesisChunks(tail, fastStartFirstChunk = false)
        }
      }

      if (words.size <= SUB_SPLIT_WORD_THRESHOLD) return listOf(trimmed)

      val rawClauses =
        clauseBreakRegex.split(trimmed).map { it.trim() }.filter { it.isNotEmpty() }

      val sizedPieces = mutableListOf<String>()
      for (clause in rawClauses) {
        val clauseWords = clause.split(whitespaceSplitRegex).filter { it.isNotEmpty() }
        if (clauseWords.size <= MAX_CLAUSE_WORDS) {
          sizedPieces.add(clause)
        } else {
          var cursor = 0
          while (cursor < clauseWords.size) {
            val remaining = clauseWords.size - cursor
            val takeCount =
              when {
                remaining <= MAX_CLAUSE_WORDS -> remaining
                remaining - MAX_CLAUSE_WORDS < 4 -> (remaining + 1) / 2
                else -> 9
              }
            sizedPieces.add(clauseWords.subList(cursor, cursor + takeCount).joinToString(" "))
            cursor += takeCount
          }
        }
      }

      if (sizedPieces.size <= 1) return sizedPieces

      val merged = mutableListOf<String>()
      for (piece in sizedPieces) {
        if (merged.isEmpty()) {
          merged.add(piece)
          continue
        }
        val prevWords = wordCount(merged.last())
        val curWords = wordCount(piece)
        if ((prevWords < MIN_CLAUSE_WORDS || curWords < 4) && prevWords + curWords <= MAX_CLAUSE_WORDS) {
          merged[merged.lastIndex] = "${merged.last()} $piece"
        } else {
          merged.add(piece)
        }
      }

      return merged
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

    private fun wordCount(text: String): Int =
      text.trim().split(whitespaceSplitRegex).count { it.isNotEmpty() }
  }
}
