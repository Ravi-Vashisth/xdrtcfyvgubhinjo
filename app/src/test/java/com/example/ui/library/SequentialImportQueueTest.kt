package com.example.ui.library

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SequentialImportQueueTest {

  @Test
  fun `queuing files 2 and 3 while file 1 runs processes all 3 in FIFO order even if file 1 fails`() =
    runTest {
      val dispatcher = StandardTestDispatcher(testScheduler)
      val file1Started = CompletableDeferred<Unit>()
      val releaseFile1 = CompletableDeferred<Unit>()

      val executedOrder = mutableListOf<String>()
      val succeeded = mutableListOf<String>()
      val failed = mutableListOf<Pair<String, String>>()
      val seenMessages = mutableListOf<String>()

      val queue =
        SequentialImportQueue<String>(
          scope = this,
          dispatcher = dispatcher,
          initialDetail = { name -> "Opening $name…" },
          executeItem = { name, _ ->
            executedOrder.add(name)
            if (name == "file1.pdf") {
              file1Started.complete(Unit)
              releaseFile1.await()
              throw IOException("corrupt header")
            }
            succeeded.add(name)
          },
          onItemFailure = { name, error ->
            failed.add(name to (error.message ?: "error"))
          },
        )

      queue.enqueue(listOf("file1.pdf"))
      testScheduler.runCurrent()
      assertTrue(file1Started.isCompleted)
      assertTrue(queue.isRunning.value)

      // Enqueue files 2 & 3 while file 1 is still in flight — must NOT cancel file 1!
      queue.enqueue(listOf("file2.pdf", "file3.epub"))
      queue.progress.value?.displayMessage?.let(seenMessages::add)

      assertEquals(1, queue.progress.value?.currentNumber)
      assertEquals(3, queue.progress.value?.totalCount)
      assertEquals(2, queue.progress.value?.waitingCount)
      assertTrue(seenMessages.first().contains("Importing 1 of 3 (2 waiting)"))

      releaseFile1.complete(Unit)
      advanceUntilIdle()

      assertEquals(listOf("file1.pdf", "file2.pdf", "file3.epub"), executedOrder)
      assertEquals(listOf("file2.pdf", "file3.epub"), succeeded)
      assertEquals(listOf("file1.pdf" to "corrupt header"), failed)
      assertFalse(queue.isRunning.value)
      assertNull(queue.progress.value)
    }

  @Test
  fun `cancelAll stops pending items and does not wipe a subsequent fresh batch`() =
    runTest {
      val dispatcher = StandardTestDispatcher(testScheduler)
      val firstGate = CompletableDeferred<Unit>()
      val executed = mutableListOf<String>()

      val queue =
        SequentialImportQueue<String>(
          scope = this,
          dispatcher = dispatcher,
          initialDetail = { it },
          executeItem = { item, _ ->
            executed.add(item)
            if (item == "old1") firstGate.await()
          },
          onItemFailure = { _, _ -> },
        )

      queue.enqueue(listOf("old1", "old2"))
      testScheduler.runCurrent()
      assertEquals(listOf("old1"), executed)

      queue.cancelAll()
      queue.enqueue(listOf("fresh1", "fresh2"))
      advanceUntilIdle()

      assertEquals(listOf("old1", "fresh1", "fresh2"), executed)
      assertFalse(queue.isRunning.value)
      assertNull(queue.progress.value)
    }
}
