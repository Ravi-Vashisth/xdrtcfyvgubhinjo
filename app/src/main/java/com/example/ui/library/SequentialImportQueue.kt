package com.example.ui.library

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class ImportQueueProgress(
  val currentNumber: Int,
  val totalCount: Int,
  val waitingCount: Int,
  val detail: String,
) {
  val displayMessage: String
    get() =
      if (totalCount > 1) {
        if (waitingCount > 0) {
          "Importing $currentNumber of $totalCount ($waitingCount waiting)… $detail"
        } else {
          "Importing $currentNumber of $totalCount… $detail"
        }
      } else {
        detail
      }
}

/**
 * FIFO sequential single-worker import queue.
 *
 * Never cancels an in-flight import when new files are added, isolates exceptions per item so one
 * corrupt file cannot fail or cancel remaining files, and publishes live batch progress.
 */
internal class SequentialImportQueue<T>(
  private val scope: CoroutineScope,
  private val dispatcher: CoroutineDispatcher,
  private val initialDetail: (T) -> String,
  private val executeItem: suspend (T, updateDetail: (String) -> Unit) -> Unit,
  private val onItemFailure: (T, Throwable) -> Unit,
) {
  private val lock = Any()
  private val pending = ArrayDeque<T>()
  private var workerJob: Job? = null
  private var batchCompleted = 0
  private var batchTotal = 0

  private val _progress = MutableStateFlow<ImportQueueProgress?>(null)
  val progress: StateFlow<ImportQueueProgress?> = _progress.asStateFlow()

  private val _isRunning = MutableStateFlow(false)
  val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

  fun enqueue(items: List<T>) {
    if (items.isEmpty()) return
    synchronized(lock) {
      for (item in items) pending.addLast(item)
      batchTotal += items.size
      if (workerJob?.isActive != true) {
        _isRunning.value = true
        val first = pending.first()
        _progress.value =
          ImportQueueProgress(
            currentNumber = 1,
            totalCount = batchTotal,
            waitingCount = (pending.size - 1).coerceAtLeast(0),
            detail = initialDetail(first),
          )
        workerJob = scope.launch(dispatcher) { runWorker() }
      } else {
        // Keep the active item running uninterrupted and immediately reflect newly queued files.
        _progress.value =
          _progress.value?.copy(
            totalCount = batchTotal,
            waitingCount = pending.size,
          )
      }
    }
  }

  fun cancelAll() {
    val jobToCancel: Job?
    synchronized(lock) {
      pending.clear()
      jobToCancel = workerJob
      workerJob = null
      batchCompleted = 0
      batchTotal = 0
      _isRunning.value = false
      _progress.value = null
    }
    jobToCancel?.cancel()
  }

  private suspend fun runWorker() {
    val myJob = coroutineContext[Job]
    try {
      while (true) {
        val next: T
        val currentNum: Int
        val total: Int
        val waiting: Int
        synchronized(lock) {
          if (workerJob !== myJob) return
          if (pending.isEmpty()) {
            workerJob = null
            batchCompleted = 0
            batchTotal = 0
            _isRunning.value = false
            _progress.value = null
            return
          }
          next = pending.removeFirst()
          currentNum = batchCompleted + 1
          total = batchTotal
          waiting = pending.size
          _progress.value =
            ImportQueueProgress(
              currentNumber = currentNum,
              totalCount = total,
              waitingCount = waiting,
              detail = initialDetail(next),
            )
        }

        val updateDetail: (String) -> Unit = { detail ->
          synchronized(lock) {
            if (workerJob === myJob) {
              _progress.value =
                ImportQueueProgress(
                  currentNumber = currentNum,
                  totalCount = batchTotal,
                  waitingCount = pending.size,
                  detail = detail,
                )
            }
          }
        }

        try {
          executeItem(next, updateDetail)
        } catch (ce: CancellationException) {
          throw ce
        } catch (error: Throwable) {
          onItemFailure(next, error)
        } finally {
          synchronized(lock) {
            if (workerJob === myJob) {
              batchCompleted++
            }
          }
        }
      }
    } catch (ce: CancellationException) {
      synchronized(lock) {
        if (workerJob === myJob) {
          workerJob = null
          pending.clear()
          batchCompleted = 0
          batchTotal = 0
          _isRunning.value = false
          _progress.value = null
        }
      }
      throw ce
    }
  }
}
