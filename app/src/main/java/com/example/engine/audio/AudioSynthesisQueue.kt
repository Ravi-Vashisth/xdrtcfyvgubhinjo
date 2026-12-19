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
)

sealed interface QueueState {
  data object Buffering : QueueState
  data class Ready(
    val currentIndex: Int,
    val wavFile: File,
    val bufferedAhead: Int,
    val currentItem: SynthesizedItem? = null,
    val upcomingItems: List<SynthesizedItem> = emptyList(),
  ) : QueueState
  data class Error(val message: String, val failedIndex: Int? = null) : QueueState
}

/**
 * Producer-consumer rolling TTS buffer using Kotlin Coroutines and [Channel].
 *
 * Keeps parent sentences intact for UI/Spotlight, while transparently sub-splitting sentences
 * longer than 10 words at natural clause breaks into ~6–12 word synthesis chunks so chunk 0
 * starts in under a second while chunks 1..N (up to 3 items ahead) pre-synthesize into `cacheDir`.
 * Evicts played `.wav` files 5 parent sentences behind to protect storage on budget devices.
 */
class AudioSynthesisQueue(
  context: Context,
  val voiceRouter: VoiceEngineRouter,
  parentScope: CoroutineScope,
  private val speakerIdForChunk: (SpeechChunk) -> Int = { 0 },
  private val pauseMsForChunk: (SpeechChunk) -> Long = { it.postPauseMs },
  private val segmentsForChunk: (Int, List<SpeechChunk>) -> List<CastSegment>? = { _, _ -> null },
  private val isFullCastEnabled: () -> Boolean = { false },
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
  private val generationId = AtomicLong(0L)
  private val cachedItems = ConcurrentHashMap<Int, SynthesizedItem>()
  private val pendingSlots = ConcurrentHashMap.newKeySet<Int>()

  private val _state = MutableStateFlow<QueueState>(QueueState.Buffering)
  val state: StateFlow<QueueState> = _state.asStateFlow()

  private val _itemReadyEvents = MutableSharedFlow<SynthesizedItem>(extraBufferCapacity = 24)
  val itemReadyEvents: SharedFlow<SynthesizedItem> = _itemReadyEvents.asSharedFlow()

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

  private var synthesisChannel: Channel<Int>? = null
  private var workerJob: Job? = null

  fun setChunks(newChunks: List<SpeechChunk>) {
    clear()
    chunks = newChunks
    rebuildSlotsLocked()
    activeSlotIndex = 0
  }

  fun playSentence(index: Int) {
    val snapshot = chunks
    if (snapshot.isEmpty()) {
      _state.value = QueueState.Error("No sentences loaded in synthesis queue")
      return
    }
    if (index !in snapshot.indices) {
      _state.value = QueueState.Error("Sentence index out of bounds: $index", index)
      return
    }

    val startSlot = firstSlotForSentence.getOrNull(index) ?: return
    activeSlotIndex = startSlot
    isPaused = false
    evictBehind(index)

    val existing = cachedItems[startSlot]?.takeIf { it.wavFile.isFile }
    if (existing != null) {
      _state.value =
        QueueState.Ready(
          currentIndex = index,
          wavFile = existing.wavFile,
          bufferedAhead = countBufferedAhead(startSlot),
          currentItem = existing,
          upcomingItems = collectContiguousUpcoming(startSlot),
        )
    } else {
      _state.value = QueueState.Buffering
    }

    ensureWorkerRunning()
    enqueueWindow(startSlot)
  }

  /**
   * Called by ExoPlayer `onMediaItemTransition` as playback moves seamlessly between items.
   * Shifts the rolling 3-item lookahead window forward immediately without interrupting playback.
   */
  fun onItemStarted(itemId: String) {
    val targetSlot = slots.firstOrNull { it.itemId == itemId } ?: return
    activeSlotIndex = targetSlot.slotIndex
    evictBehind(targetSlot.parentSentenceIndex)
    if (!isPaused) {
      ensureWorkerRunning()
      enqueueWindow(targetSlot.slotIndex)
    }
  }

  /**
   * Fallback advance if ExoPlayer reaches `STATE_ENDED` before the next sub-chunk finishes.
   */
  fun onItemCompleted(itemId: String) {
    val completedSlot = slots.firstOrNull { it.itemId == itemId }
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
      val existing = cachedItems[nextSlotIdx]?.takeIf { it.wavFile.isFile }
      if (existing != null) {
        _state.value =
          QueueState.Ready(
            currentIndex = nextSlot.parentSentenceIndex,
            wavFile = existing.wavFile,
            bufferedAhead = countBufferedAhead(nextSlotIdx),
            currentItem = existing,
            upcomingItems = collectContiguousUpcoming(nextSlotIdx),
          )
      } else {
        _state.value = QueueState.Buffering
      }
      ensureWorkerRunning()
      enqueueWindow(nextSlotIdx)
    } else {
      evictBehind(completedSlot.parentSentenceIndex + EVICT_BEHIND)
      isPaused = true
    }
  }

  fun onSentenceCompleted(completedIndex: Int) {
    val nextIndex = completedIndex + 1
    if (nextIndex in chunks.indices) {
      playSentence(nextIndex)
    } else {
      evictBehind(completedIndex + EVICT_BEHIND)
      isPaused = true
    }
  }

  fun parentIndexOfActiveSlot(): Int =
    slots.getOrNull(activeSlotIndex)?.parentSentenceIndex ?: 0

  fun getCachedFile(index: Int): File? {
    val slotIdx = firstSlotForSentence.getOrNull(index) ?: return null
    return cachedItems[slotIdx]?.wavFile?.takeIf { it.isFile }
  }

  fun getContiguousReadyFrom(itemId: String): List<SynthesizedItem> {
    val slot = slots.firstOrNull { it.itemId == itemId } ?: return emptyList()
    return collectContiguousUpcoming(slot.slotIndex)
  }

  fun pause() {
    isPaused = true
    stopWorker()
  }

  /**
   * Invalidates cached items strictly ahead of the currently playing item so voice/style/engine
   * switches take effect cleanly on the next sentence without cutting off active audio.
   */
  fun invalidateAheadFromNext() {
    val anchorParent = parentIndexOfActiveSlot()
    val anchorSlot = activeSlotIndex
    generationId.incrementAndGet()
    val dropFromSlot = if (isPaused) anchorSlot else anchorSlot + 1
    val iterator = cachedItems.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (entry.key >= dropFromSlot) {
        runCatching { entry.value.wavFile.delete() }
        iterator.remove()
      }
    }
    pendingSlots.clear()
    if (chunks.isNotEmpty()) {
      rebuildSlotsLocked()
      val refreshedStart = firstSlotForSentence.getOrNull(anchorParent) ?: 0
      activeSlotIndex = refreshedStart.coerceIn(0, (slots.size - 1).coerceAtLeast(0))
      if (!isPaused) {
        ensureWorkerRunning()
        enqueueWindow(activeSlotIndex)
      }
    }
  }

  fun clear() {
    isPaused = true
    generationId.incrementAndGet()
    stopWorker()
    cachedItems.values.forEach { item -> runCatching { item.wavFile.delete() } }
    cachedItems.clear()
    pendingSlots.clear()
    deleteCacheFolderContents()
    activeSlotIndex = 0
    _state.value = QueueState.Buffering
  }

  private fun rebuildSlotsLocked() {
    val allChunks = chunks
    val builtSlots = mutableListOf<SynthSlot>()
    val firstSlots = IntArray(allChunks.size)

    val fullCastActive = isFullCastEnabled()
    for ((parentIdx, chunk) in allChunks.withIndex()) {
      firstSlots[parentIdx] = builtSlots.size
      val hasMultiSegments =
        fullCastActive &&
          (hasMixedQuotedDialogue(chunk.text) || chunk.voiceRole == com.example.engine.text.VoiceRole.DIALOGUE)
      val subTexts =
        if (hasMultiSegments) {
          listOf(chunk.text)
        } else {
          splitSentenceIntoSynthesisChunks(chunk.text)
        }

      val isFullCastRouted = hasMultiSegments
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
            itemId = "${parentIdx}_${subIdx}",
            parentSentenceIndex = parentIdx,
            chunkIndex = subIdx,
            totalChunksInSentence = totalSubs,
            chunk = subChunk,
            useFullCastParentSegments = isFullCastRouted && isFirst,
          ),
        )
      }
    }

    slots = builtSlots
    firstSlotForSentence = firstSlots
  }

  private fun ensureWorkerRunning() {
    if (workerJob?.isActive == true && synthesisChannel != null) return

    val activeGeneration = generationId.incrementAndGet()
    val channel = Channel<Int>(capacity = Channel.UNLIMITED)
    synthesisChannel = channel

    workerJob =
      queueScope.launch(Dispatchers.IO) {
        try {
          for (targetSlotIdx in channel) {
            if (isPaused || activeGeneration != generationId.get()) break
            pendingSlots.remove(targetSlotIdx)

            val anchor = activeSlotIndex
            if (targetSlotIdx < anchor || targetSlotIdx > anchor + PREFETCH_AHEAD) {
              continue
            }

            val cached = cachedItems[targetSlotIdx]?.takeIf { it.wavFile.isFile }
            if (cached != null) {
              if (targetSlotIdx == anchor) {
                emitReady(cached)
              }
              continue
            }

            val slot = slots.getOrNull(targetSlotIdx) ?: continue
            val wavFile = synthesizeSlotToWav(slot, activeGeneration)
            if (activeGeneration != generationId.get()) {
              wavFile?.delete()
              continue
            }

            if (wavFile == null) {
              if (targetSlotIdx == activeSlotIndex) {
                _state.value =
                  QueueState.Error(
                    "Failed to synthesize sentence ${slot.parentSentenceIndex}",
                    slot.parentSentenceIndex,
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
              )
            cachedItems[targetSlotIdx] = item

            if (!isPaused) {
              if (targetSlotIdx == activeSlotIndex) {
                emitReady(item)
              }
              _itemReadyEvents.tryEmit(item)
            }
          }
        } catch (_: CancellationException) {
          // Normal cancellation on pause/seek/clear
        } catch (t: Throwable) {
          _state.value =
            QueueState.Error(
              t.message ?: "Audio synthesis queue failure",
              parentIndexOfActiveSlot(),
            )
        }
      }
  }

  private fun emitReady(item: SynthesizedItem) {
    _state.value =
      QueueState.Ready(
        currentIndex = item.parentSentenceIndex,
        wavFile = item.wavFile,
        bufferedAhead = countBufferedAhead(item.slotIndex),
        currentItem = item,
        upcomingItems = collectContiguousUpcoming(item.slotIndex),
      )
  }

  private fun stopWorker() {
    workerJob?.cancel()
    workerJob = null
    synthesisChannel?.close()
    synthesisChannel = null
    pendingSlots.clear()
  }

  private fun enqueueWindow(anchorSlotIndex: Int) {
    val channel = synthesisChannel ?: return
    val currentSlots = slots
    if (currentSlots.isEmpty()) return
    val maxSlot = minOf(anchorSlotIndex + PREFETCH_AHEAD, currentSlots.lastIndex)
    for (idx in anchorSlotIndex..maxSlot) {
      val alreadyCached = cachedItems[idx]?.wavFile?.isFile == true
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

  private fun countBufferedAhead(anchorSlotIndex: Int): Int {
    var count = 0
    val maxSlot = minOf(anchorSlotIndex + PREFETCH_AHEAD, slots.lastIndex)
    for (idx in (anchorSlotIndex + 1)..maxSlot) {
      if (cachedItems[idx]?.wavFile?.isFile == true) count++
    }
    return count
  }

  private fun collectContiguousUpcoming(anchorSlotIndex: Int): List<SynthesizedItem> {
    val upcoming = mutableListOf<SynthesizedItem>()
    val maxSlot = minOf(anchorSlotIndex + PREFETCH_AHEAD, slots.lastIndex)
    for (idx in (anchorSlotIndex + 1)..maxSlot) {
      val item = cachedItems[idx]?.takeIf { it.wavFile.isFile } ?: break
      upcoming.add(item)
    }
    return upcoming
  }

  private suspend fun synthesizeSlotToWav(
    slot: SynthSlot,
    generation: Long,
  ): File? {
    val tmpFile = File(cacheDir, "tts_${generation}_${slot.itemId}.tmp")
    val finalFile = File(cacheDir, "tts_${generation}_${slot.itemId}.wav")

    return try {
      val isLastSub = slot.chunkIndex == slot.totalChunksInSentence - 1
      val pauseMs = if (isLastSub) pauseMsForChunk(slot.chunk) else SUB_CHUNK_PAUSE_MS
      val segments =
        if (slot.useFullCastParentSegments) {
          segmentsForChunk(slot.parentSentenceIndex, chunks)
        } else {
          null
        }
      val generated =
        if (!segments.isNullOrEmpty()) {
          voiceRouter.synthesizeSegments(
            chunk = slot.chunk,
            segments = segments,
            index = slot.parentSentenceIndex,
            targetFile = finalFile,
            tmpFile = tmpFile,
            postPauseMsOverride = pauseMs,
          )
        } else {
          voiceRouter.synthesizeChunk(
            chunk = slot.chunk,
            index = slot.parentSentenceIndex,
            targetFile = finalFile,
            tmpFile = tmpFile,
            speakerId = speakerIdForChunk(slot.chunk),
            postPauseMsOverride = pauseMs,
          )
        }
      if (generated.isFile && generated.length() > 44L) {
        generated
      } else {
        voiceRouter.generateFallbackSentenceWav(
          slot.chunk,
          finalFile,
          postPauseMsOverride = pauseMs,
        )
      }
    } catch (_: Throwable) {
      runCatching { tmpFile.delete() }
      runCatching { finalFile.delete() }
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

  private fun deleteCacheFolderContents() {
    cacheDir.listFiles()?.forEach { file ->
      if (file.isFile) runCatching { file.delete() }
    }
  }

  companion object {
    const val PREFETCH_AHEAD = 3
    const val EVICT_BEHIND = 5
    const val SUB_SPLIT_WORD_THRESHOLD = 10
    const val MIN_CLAUSE_WORDS = 6
    const val MAX_CLAUSE_WORDS = 12
    private const val SUB_CHUNK_PAUSE_MS = 45L
    private const val CACHE_FOLDER_NAME = "tts_wav_cache"

    private val clauseBreakRegex = Regex("""(?<=[,;:—–])\s+""")
    private val whitespaceSplitRegex = Regex("""\s+""")
    private val mixedQuoteCheckRegex =
      Regex("""("[^"\n]{2,}"|\u201C[^\u201D\n]{2,}\u201D|\u2018[^\u2019\n]{2,}\u2019)""")

    private fun hasMixedQuotedDialogue(text: String): Boolean =
      mixedQuoteCheckRegex.containsMatchIn(text)

    /**
     * Sub-splits sentences longer than 10 words at natural clause breaks (`,`, `;`, `:`, `—`, `–`)
     * into ~6–12 word synthesis chunks for sub-second time-to-first-audio while keeping the full
     * sentence intact in the Reader UI and Spotlight.
     */
    fun splitSentenceIntoSynthesisChunks(text: String): List<String> {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) return emptyList()
      val words = trimmed.split(whitespaceSplitRegex).filter { it.isNotEmpty() }
      if (words.size <= SUB_SPLIT_WORD_THRESHOLD) return listOf(trimmed)

      val rawClauses =
        clauseBreakRegex.split(trimmed).map { it.trim() }.filter { it.isNotEmpty() }

      // Break any single unbroken clause > MAX_CLAUSE_WORDS into balanced whitespace-aligned pieces.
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

      // Merge tiny adjacent clauses (< MIN_CLAUSE_WORDS) when combined length stays <= MAX_CLAUSE_WORDS.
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

    private fun wordCount(text: String): Int =
      text.trim().split(whitespaceSplitRegex).count { it.isNotEmpty() }
  }
}
