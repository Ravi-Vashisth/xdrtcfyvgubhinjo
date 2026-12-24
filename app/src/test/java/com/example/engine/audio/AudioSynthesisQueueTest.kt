package com.example.engine.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.example.data.VoicePackManager
import com.example.engine.text.ScriptType
import com.example.engine.text.SpeechChunk
import com.example.engine.text.SpokenTextNormalizer
import com.example.engine.text.VoiceRole
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioSynthesisQueueTest {

  private fun chunk(text: String, script: ScriptType = ScriptType.LATIN): SpeechChunk =
    SpeechChunk(
      text = text,
      speedFactor = 1.0f,
      prePauseMs = 0L,
      postPauseMs = 250L,
      voiceRole = VoiceRole.NARRATION,
      script = script,
    )

  private fun writeDummyWav(target: File): File {
    target.parentFile?.mkdirs()
    val silence = AudioDspProcessor.generateSilenceWav(durationMs = 40L, sampleRate = 24000)
    target.writeBytes(silence)
    return target
  }

  private suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (predicate()) return
      delay(15L)
    }
    assertTrue("Timed out waiting for condition", predicate())
  }

  @Test
  fun `switching books cancels stale synthesis deletes old files and never emits stale items`() =
    runBlocking {
      val context: Context = ApplicationProvider.getApplicationContext()
      val cacheFolder = File(context.cacheDir, AudioSynthesisQueue.CACHE_FOLDER_NAME)
      cacheFolder.mkdirs()
      cacheFolder.listFiles()?.forEach { it.delete() }

      val stopCalls = AtomicInteger(0)
      val emittedItems = CopyOnWriteArrayList<SynthesizedItem>()
      val bookAStarted = CompletableDeferred<Unit>()
      val releaseBookA = CompletableDeferred<Unit>()
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

      val queue =
        AudioSynthesisQueue(
          context = context,
          voiceRouter = VoiceEngineRouter(context, KokoroOrtEngine(context)),
          parentScope = scope,
          slotSynthesizer = { bookId, sessionId, sentenceIdx, chunkIdx, _, targetFile, tmpFile, _, isActive ->
            if (bookId == "bookA") {
              if (sentenceIdx == 0 && chunkIdx == 0) {
                // Write a stale .tmp artifact to prove it is cleaned up on switch
                tmpFile.parentFile?.mkdirs()
                tmpFile.writeText("partial")
                bookAStarted.complete(Unit)
                try {
                  releaseBookA.await()
                } finally {
                  if (!isActive(sessionId)) {
                    tmpFile.delete()
                  }
                }
              }
              writeDummyWav(targetFile)
            } else {
              writeDummyWav(targetFile)
            }
          },
          onStopExternalSynthesis = { stopCalls.incrementAndGet() },
        )

      val collectJob =
        scope.launch {
          queue.itemReadyEvents.collect { item -> emittedItems.add(item) }
        }

      try {
        // Seed a stale legacy file AND a stale session directory s_1
        val collidingStaleFile = File(cacheFolder, "tts_bookA_1_2_0.wav")
        writeDummyWav(collidingStaleFile)
        val staleSessionDir = File(cacheFolder, "s_1")
        writeDummyWav(File(staleSessionDir, "tts_bookA_1_0_0.wav"))

        // Start Book A on session 1
        queue.setChunks(
          listOf(
            chunk("First slow sentence from book A."),
            chunk("Second sentence from book A."),
          ),
          bookId = "bookA",
          sessionId = 1L,
        )
        queue.playSentence(0, sessionId = 1L, fastStart = false)
        bookAStarted.await()

        val stopCountBeforeSwitch = stopCalls.get()

        // Immediately switch to Book B on session 2 while Book A is blocked mid-synthesis
        queue.setChunks(
          listOf(
            chunk("Opening line from book B."),
            chunk("Follow up line from book B."),
          ),
          bookId = "bookB",
          sessionId = 2L,
        )
        queue.playSentence(0, sessionId = 2L, fastStart = false)

        // Release blocked Book A coroutine after switch to simulate late completion
        releaseBookA.complete(Unit)

        awaitCondition {
          val state = queue.state.value
          state is QueueState.Ready && state.sessionId == 2L && state.bookId == "bookB"
        }

        // Allow any late coroutines and cancelAndJoin cleanup to settle
        delay(120L)

        assertTrue("Expected external synthesis stop on book switch", stopCalls.get() > stopCountBeforeSwitch)
        assertFalse(
          "Stale Book A file whose sentenceIdx matches keepSessionId must be deleted",
          collidingStaleFile.exists(),
        )
        assertFalse(
          "Stale Book A session directory s_1 must be deleted",
          staleSessionDir.exists(),
        )

        val readyState = queue.state.value as QueueState.Ready
        assertEquals(2L, readyState.sessionId)
        assertEquals("bookB", readyState.bookId)
        assertEquals("2:0:0", readyState.currentItem?.itemId)
        assertEquals(
          "tts_bookB_2_0_0.wav",
          readyState.wavFile.name,
        )
        val expectedSessionDir = File(cacheFolder, "s_2")
        assertEquals(expectedSessionDir.canonicalPath, readyState.wavFile.parentFile?.canonicalPath)

        // Ensure zero stale Book A items ever emitted after switching to Book B
        assertTrue(
          "Expected no Book A emitted items, got: $emittedItems",
          emittedItems.none { it.bookId == "bookA" || it.sessionId != 2L },
        )

        // Ensure only s_2 session directory remains inside cacheDir/tts_cache/
        val remainingDirs = cacheFolder.listFiles()?.map { it.name }.orEmpty()
        assertEquals(listOf("s_2"), remainingDirs)
        val remainingSessionFiles = expectedSessionDir.listFiles()?.map { it.name }.orEmpty()
        assertTrue("Expected at least one Book B wav file", remainingSessionFiles.isNotEmpty())
        assertTrue(
          "Found stale files inside s_2: $remainingSessionFiles",
          remainingSessionFiles.all { it.startsWith("tts_bookB_2_") },
        )
      } finally {
        collectJob.cancel()
        queue.clear()
        scope.cancel()
      }
    }

  @Test
  fun `cache file names and item ids encode sessionId sentenceIndex and chunkIndex`() {
    assertEquals(
      "tts_doc-42test_7_12_3",
      AudioSynthesisQueue.buildCacheFileBaseName("doc-42/test!", 7L, 12, 3),
    )
    assertEquals(
      "tts_book42_7_12_3",
      AudioSynthesisQueue.buildCacheFileBaseName("book42", 7L, 12, 3),
    )
    val itemId = AudioSynthesisQueue.buildItemId("book42", 7L, 12, 3)
    assertEquals("7:12:3", itemId)
    assertEquals(7L, AudioSynthesisQueue.parseSessionId(itemId))
    assertEquals(12, AudioSynthesisQueue.parseParentSentenceIndex(itemId))
    assertEquals(null, AudioSynthesisQueue.parseSessionId("bad:id"))
    assertEquals(null, AudioSynthesisQueue.parseParentSentenceIndex("7:bad:0"))
  }

  @Test
  fun `whole sentence queueing keeps normal sentences intact and prefetches 5 full sentences`() =
    runBlocking {
      // Normal sentences stay completely unsplit regardless of length when fastStart is false
      val longNormal =
        "Quietly now, the evening train pulled into the misty mountain station while lanterns glowed softly along the platform."
      assertEquals(
        listOf(longNormal),
        AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(longNormal, fastStartFirstChunk = false),
      )

      // 12-word sentence stays intact even on cold-start (split only when > 12 words)
      val twelveWords = "One two three four five six seven eight nine ten eleven twelve."
      assertEquals(
        listOf(twelveWords),
        AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(twelveWords, fastStartFirstChunk = true),
      )

      // > 12 words on cold-start splits only chunk 0 and keeps the entire tail intact (2 chunks total)
      val fastParts = AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(longNormal, fastStartFirstChunk = true)
      assertEquals(2, fastParts.size)
      assertEquals("Quietly now,", fastParts[0])
      assertEquals(
        "the evening train pulled into the misty mountain station while lanterns glowed softly along the platform.",
        fastParts[1],
      )

      assertEquals(5, AudioSynthesisQueue.PREFETCH_AHEAD)

      val context: Context = ApplicationProvider.getApplicationContext()
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val synthesizedParents = CopyOnWriteArrayList<Int>()
      val queue =
        AudioSynthesisQueue(
          context = context,
          voiceRouter = VoiceEngineRouter(context, KokoroOrtEngine(context)),
          parentScope = scope,
          slotSynthesizer = { _, _, sentenceIdx, _, _, targetFile, _, _, _ ->
            synthesizedParents.add(sentenceIdx)
            writeDummyWav(targetFile)
          },
        )
      try {
        val sentences =
          (0 until 8).map { i ->
            chunk("Sentence number $i is a complete natural prose line without artificial chopping.")
          }
        queue.setChunks(sentences, bookId = "prefetchTest", sessionId = 1L)
        queue.playSentence(0, sessionId = 1L, fastStart = false)

        awaitCondition {
          synthesizedParents.size == 6
        }
        // Anchor sentence 0 + PREFETCH_AHEAD (5) full upcoming sentences = 0..5
        assertEquals(listOf(0, 1, 2, 3, 4, 5), synthesizedParents.toList())
        assertTrue(queue.hasNextSlotAfter("1:0:0", sessionId = 1L))
        assertTrue(queue.isNextSlotReadyAfter("1:0:0", sessionId = 1L))
      } finally {
        queue.clear()
        scope.cancel()
      }
    }

  @Test
  fun `right-to-left parsing and stale cleanup handle bookIds containing underscores safely`() =
    runBlocking {
      val context: Context = ApplicationProvider.getApplicationContext()
      val cacheFolder = File(context.cacheDir, AudioSynthesisQueue.CACHE_FOLDER_NAME)
      cacheFolder.mkdirs()
      cacheFolder.listFiles()?.forEach { it.delete() }

      assertEquals(
        42L,
        AudioSynthesisQueue.parseCacheFileSessionId("tts_my_book_with_underscores_42_18_2.wav"),
      )
      assertEquals(
        42L,
        AudioSynthesisQueue.parseCacheFileSessionId("tts_my_book_with_underscores_42_18_2.tmp"),
      )
      assertEquals(null, AudioSynthesisQueue.parseCacheFileSessionId("tts_42_notint_18_2.wav"))
      assertEquals(null, AudioSynthesisQueue.parseCacheFileSessionId("tts_only_three_42.wav"))
      assertEquals(7L, AudioSynthesisQueue.parseSessionId("my_underscore_book_7_12_3"))
      assertEquals(12, AudioSynthesisQueue.parseParentSentenceIndex("my_underscore_book_7_12_3"))

      val staleUnderscoreFile = File(cacheFolder, "tts_book_with_underscores_5_4_0.wav")
      val keepUnderscoreFile = File(cacheFolder, "tts_book_with_underscores_9_4_0.wav")
      writeDummyWav(staleUnderscoreFile)
      writeDummyWav(keepUnderscoreFile)

      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val queue = AudioSynthesisQueue(context, VoiceEngineRouter(context, KokoroOrtEngine(context)), scope)
      try {
        queue.startNewSession(bookId = "book_with_underscores", requestedSessionId = 9L)
        assertFalse("Stale underscore file must be removed", staleUnderscoreFile.exists())
        assertTrue("Current session underscore file must be kept", keepUnderscoreFile.exists())
      } finally {
        queue.clear()
        scope.cancel()
      }
    }

  @Test
  fun `pronunciation rule updates sync sessionId via ViewModel callback without desync`() =
    runBlocking {
      val context: Context = ApplicationProvider.getApplicationContext()
      if (!WorkManager.isInitialized()) {
        WorkManager.initialize(context, Configuration.Builder().build())
      }
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
      var vmSessionId = 10L
      val callbackCalls = AtomicInteger(0)
      lateinit var manager: TtsEngineManager
      manager =
        TtsEngineManager(
          context = context,
          voicePackManager = VoicePackManager(context),
          scope = scope,
          onInvalidateQueuedSession = {
            callbackCalls.incrementAndGet()
            vmSessionId += 1L
            manager.synthesisQueue.invalidateAheadFromNext(requestedSessionId = vmSessionId)
          },
        )
      try {
        manager.startNewSession(bookId = "doc1", requestedSessionId = vmSessionId)
        assertEquals(10L, manager.synthesisQueue.sessionId)

        val changed =
          manager.setPronunciationRules(
            rules = listOf(SpokenTextNormalizer.PronunciationRule("Folio", "foh-lee-oh", false)),
            invalidateQueued = true,
          )
        assertTrue(changed)
        assertEquals(1, callbackCalls.get())
        assertEquals(11L, vmSessionId)
        assertEquals(vmSessionId, manager.synthesisQueue.sessionId)
      } finally {
        manager.close()
        scope.cancel()
      }
    }

  @Test
  fun `pruneTtsCacheLru deletes oldest inactive session dirs and protects active session`() {
    val context: Context = ApplicationProvider.getApplicationContext()
    val cacheRoot = File(context.cacheDir, "tts_cache_lru_test").apply {
      deleteRecursively()
      mkdirs()
    }
    try {
      val oldest = File(cacheRoot, "s_1").apply { mkdirs() }
      File(oldest, "a.wav").writeBytes(ByteArray(40))
      oldest.setLastModified(1_000L)

      val middle = File(cacheRoot, "s_2").apply { mkdirs() }
      File(middle, "b.wav").writeBytes(ByteArray(40))
      middle.setLastModified(2_000L)

      val active = File(cacheRoot, "s_3").apply { mkdirs() }
      File(active, "c.wav").writeBytes(ByteArray(40))
      active.setLastModified(500L) // Even if active dir has oldest timestamp, it must never be deleted

      AudioSynthesisQueue.pruneTtsCacheLru(
        cacheRoot = cacheRoot,
        activeSessionId = 3L,
        maxBytes = 85L,
      )

      assertFalse("Oldest inactive dir s_1 must be pruned", oldest.exists())
      assertTrue("Newer inactive dir s_2 fits under cap and stays", middle.exists())
      assertTrue("Active session dir s_3 must never be deleted", active.exists())
    } finally {
      cacheRoot.deleteRecursively()
    }
  }

  @Test
  fun `pause cancels background prefetch synthesis promptly while preserving session for later resume`() =
    runBlocking {
      val context: Context = ApplicationProvider.getApplicationContext()
      val stopCalls = AtomicInteger(0)
      val startedSlots = CopyOnWriteArrayList<Int>()
      val releaseFirst = CompletableDeferred<Unit>()
      val firstCancelled = CompletableDeferred<Unit>()
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

      val queue =
        AudioSynthesisQueue(
          context = context,
          voiceRouter = VoiceEngineRouter(context, KokoroOrtEngine(context)),
          parentScope = scope,
          slotSynthesizer = { _, _, sentenceIdx, _, _, targetFile, _, _, _ ->
            startedSlots.add(sentenceIdx)
            if (sentenceIdx == 0 && !releaseFirst.isCompleted) {
              try {
                releaseFirst.await()
              } catch (ce: kotlinx.coroutines.CancellationException) {
                firstCancelled.complete(Unit)
                throw ce
              }
            }
            writeDummyWav(targetFile)
          },
          onStopExternalSynthesis = { stopCalls.incrementAndGet() },
        )
      try {
        val sentences = (0 until 5).map { i -> chunk("Prefetch sentence number $i stays intact.") }
        queue.setChunks(sentences, bookId = "leaveTest", sessionId = 1L)
        queue.playSentence(0, sessionId = 1L, fastStart = false)

        awaitCondition { startedSlots.contains(0) }
        val stopsBefore = stopCalls.get()
        queue.pause()
        firstCancelled.await()
        delay(50L)

        assertTrue("Expected external synthesis stop on pause()", stopCalls.get() > stopsBefore)
        assertEquals("Prefetch must not synthesize later sentences after pause()", listOf(0), startedSlots.toList())

        // Returning to Reader and tapping Play again resumes cleanly on the preserved session
        releaseFirst.complete(Unit)
        queue.playSentence(0, sessionId = 1L, fastStart = false)
        awaitCondition {
          val st = queue.state.value
          st is QueueState.Ready && st.currentIndex == 0 && st.sessionId == 1L
        }
      } finally {
        queue.clear()
        scope.cancel()
      }
    }
}
