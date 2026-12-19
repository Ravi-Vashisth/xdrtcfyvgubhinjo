package com.example.engine.audio

import android.content.Context
import com.example.engine.text.CastSegment
import com.example.engine.text.SpeechChunk
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface QueueState {
  data object Buffering : QueueState
  data class Ready(val currentIndex: Int, val wavFile: File, val bufferedAhead: Int) : QueueState
  data class Error(val message: String, val failedIndex: Int? = null) : QueueState
}

/**
 * Producer-consumer rolling TTS buffer using Kotlin Coroutines and [Channel].
 *
 * Pre-synthesizes up to 3 sentences ahead as cached `.wav` files in `context.cacheDir`,
 * and evicts played `.wav` chunks 5 sentences behind to protect storage on budget devices.
 */
class AudioSynthesisQueue(
  context: Context,
  val voiceRouter: VoiceEngineRouter,
  parentScope: CoroutineScope,
  private val speakerIdForChunk: (SpeechChunk) -> Int = { 0 },
  private val pauseMsForChunk: (SpeechChunk) -> Long = { it.postPauseMs },
  private val segmentsForChunk: (Int, List<SpeechChunk>) -> List<CastSegment>? = { _, _ -> null },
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

  private val cacheDir = File(context.applicationContext.cacheDir, CACHE_FOLDER_NAME).apply {
    mkdirs()
  }
  private val queueScope =
    CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
  private val generationId = AtomicLong(0L)
  private val cachedFiles = ConcurrentHashMap<Int, File>()
  private val pendingIndices = ConcurrentHashMap.newKeySet<Int>()

  private val _state = MutableStateFlow<QueueState>(QueueState.Buffering)
  val state: StateFlow<QueueState> = _state.asStateFlow()

  @Volatile
  private var chunks: List<SpeechChunk> = emptyList()

  @Volatile
  private var currentIndex: Int = 0

  @Volatile
  private var isPaused: Boolean = true

  private var synthesisChannel: Channel<Int>? = null
  private var workerJob: Job? = null

  fun setChunks(newChunks: List<SpeechChunk>) {
    clear()
    chunks = newChunks
    currentIndex = 0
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

    currentIndex = index
    isPaused = false
    evictBehind(index)

    val existing = cachedFiles[index]
    if (existing != null && existing.isFile) {
      _state.value = QueueState.Ready(index, existing, countBufferedAhead(index))
    } else {
      _state.value = QueueState.Buffering
    }

    ensureWorkerRunning()
    enqueueWindow(index)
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

  fun getCachedFile(index: Int): File? = cachedFiles[index]?.takeIf { it.isFile }

  fun pause() {
    isPaused = true
    stopWorker()
  }

  fun invalidateAheadFromNext() {
    val anchor = currentIndex
    val dropFrom = if (isPaused) anchor else anchor + 1
    generationId.incrementAndGet()
    val iterator = cachedFiles.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (entry.key >= dropFrom) {
        runCatching { entry.value.delete() }
        iterator.remove()
      }
    }
    pendingIndices.removeIf { it >= dropFrom }
    if (!isPaused && chunks.isNotEmpty()) {
      ensureWorkerRunning()
      enqueueWindow(anchor)
    }
  }

  fun clear() {
    isPaused = true
    generationId.incrementAndGet()
    stopWorker()
    cachedFiles.values.forEach { file -> runCatching { file.delete() } }
    cachedFiles.clear()
    pendingIndices.clear()
    deleteCacheFolderContents()
    currentIndex = 0
    _state.value = QueueState.Buffering
  }

  private fun ensureWorkerRunning() {
    if (workerJob?.isActive == true && synthesisChannel != null) return

    val activeGeneration = generationId.incrementAndGet()
    val channel = Channel<Int>(capacity = Channel.UNLIMITED)
    synthesisChannel = channel

    workerJob =
      queueScope.launch(Dispatchers.Default) {
        try {
          for (targetIndex in channel) {
            if (isPaused || activeGeneration != generationId.get()) break
            pendingIndices.remove(targetIndex)

            val anchor = currentIndex
            if (targetIndex < anchor || targetIndex > anchor + PREFETCH_AHEAD) {
              continue
            }
            if (cachedFiles[targetIndex]?.isFile == true) {
              if (targetIndex == anchor) {
                cachedFiles[targetIndex]?.let { file ->
                  _state.value = QueueState.Ready(anchor, file, countBufferedAhead(anchor))
                }
              }
              continue
            }

            val chunk = chunks.getOrNull(targetIndex) ?: continue
            val wavFile = synthesizeChunkToWav(targetIndex, chunk, activeGeneration)
            if (activeGeneration != generationId.get()) {
              wavFile?.delete()
              continue
            }

            if (wavFile == null) {
              if (targetIndex == currentIndex) {
                _state.value =
                  QueueState.Error("Failed to synthesize sentence $targetIndex", targetIndex)
              }
              continue
            }

            cachedFiles[targetIndex] = wavFile
            if (targetIndex == currentIndex && !isPaused) {
              _state.value = QueueState.Ready(targetIndex, wavFile, countBufferedAhead(targetIndex))
            }
          }
        } catch (_: CancellationException) {
          // Normal cancellation on pause/seek/clear
        } catch (t: Throwable) {
          _state.value = QueueState.Error(t.message ?: "Audio synthesis queue failure", currentIndex)
        }
      }
  }

  private fun stopWorker() {
    workerJob?.cancel()
    workerJob = null
    synthesisChannel?.close()
    synthesisChannel = null
    pendingIndices.clear()
  }

  private fun enqueueWindow(anchorIndex: Int) {
    val channel = synthesisChannel ?: return
    val maxIdx = minOf(anchorIndex + PREFETCH_AHEAD, chunks.lastIndex)
    for (idx in anchorIndex..maxIdx) {
      val alreadyCached = cachedFiles[idx]?.isFile == true
      if (!alreadyCached && pendingIndices.add(idx)) {
        val sent = channel.trySend(idx)
        if (sent.isFailure) {
          pendingIndices.remove(idx)
        }
      }
    }
  }

  private fun evictBehind(anchorIndex: Int) {
    val cutoff = anchorIndex - EVICT_BEHIND
    if (cutoff < 0) return

    val iterator = cachedFiles.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (entry.key <= cutoff) {
        runCatching { entry.value.delete() }
        iterator.remove()
      }
    }
  }

  private fun countBufferedAhead(anchorIndex: Int): Int {
    var count = 0
    val maxIdx = minOf(anchorIndex + PREFETCH_AHEAD, chunks.lastIndex)
    for (idx in (anchorIndex + 1)..maxIdx) {
      if (cachedFiles[idx]?.isFile == true) count++
    }
    return count
  }

  private suspend fun synthesizeChunkToWav(
    index: Int,
    chunk: SpeechChunk,
    generation: Long,
  ): File? {
    val tmpFile = File(cacheDir, "tts_${generation}_${index}.tmp")
    val finalFile = File(cacheDir, "tts_${generation}_${index}.wav")

    return try {
      val pauseMs = pauseMsForChunk(chunk)
      val segments = segmentsForChunk(index, chunks)
      val generated =
        if (!segments.isNullOrEmpty()) {
          voiceRouter.synthesizeSegments(
            chunk = chunk,
            segments = segments,
            index = index,
            targetFile = finalFile,
            tmpFile = tmpFile,
            postPauseMsOverride = pauseMs,
          )
        } else {
          voiceRouter.synthesizeChunk(
            chunk = chunk,
            index = index,
            targetFile = finalFile,
            tmpFile = tmpFile,
            speakerId = speakerIdForChunk(chunk),
            postPauseMsOverride = pauseMs,
          )
        }
      if (generated.isFile && generated.length() > 44L) {
        generated
      } else {
        voiceRouter.generateFallbackSentenceWav(chunk, finalFile, postPauseMsOverride = pauseMs)
      }
    } catch (_: Throwable) {
      runCatching { tmpFile.delete() }
      runCatching { finalFile.delete() }
      runCatching {
        voiceRouter.generateFallbackSentenceWav(
          chunk,
          finalFile,
          postPauseMsOverride = pauseMsForChunk(chunk),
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
    private const val CACHE_FOLDER_NAME = "tts_wav_cache"
    private const val IO_BUFFER_BYTES = 8192
    private const val MAX_SILENCE_BYTES = 24000L * 5L * 2L // cap individual pause at 5s
  }
}
