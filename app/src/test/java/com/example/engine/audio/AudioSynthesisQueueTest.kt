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
          voiceRouter = VoiceEngineRouter(context, SherpaTtsWrapper()),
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
        // Seed a stale file whose sentenceIndex (2) intentionally equals the upcoming Book B sessionId (2)
        val collidingStaleFile = File(cacheFolder, "tts_bookA_1_2_0.wav")
        writeDummyWav(collidingStaleFile)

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

        // Allow any late coroutines a moment to settle
        delay(80L)

        assertTrue("Expected external synthesis stop on book switch", stopCalls.get() > stopCountBeforeSwitch)
        assertFalse(
          "Stale Book A file whose sentenceIdx matches keepSessionId must be deleted",
          collidingStaleFile.exists(),
        )

        val readyState = queue.state.value as QueueState.Ready
        assertEquals(2L, readyState.sessionId)
        assertEquals("bookB", readyState.bookId)
        assertEquals(
          "tts_bookB_2_0_0.wav",
          readyState.wavFile.name,
        )
        assertEquals(cacheFolder.canonicalPath, readyState.wavFile.parentFile?.canonicalPath)

        // Ensure zero stale Book A items ever emitted after switching to Book B
        assertTrue(
          "Expected no Book A emitted items, got: $emittedItems",
          emittedItems.none { it.bookId == "bookA" || it.sessionId != 2L },
        )

        // Ensure only session 2 files remain inside cacheDir/tts_cache/
        val remainingFiles = cacheFolder.listFiles()?.map { it.name }.orEmpty()
        assertTrue("Expected at least one Book B wav file", remainingFiles.isNotEmpty())
        assertTrue(
          "Found stale files from older session: $remainingFiles",
          remainingFiles.all { it.startsWith("tts_bookB_2_") },
        )
      } finally {
        collectJob.cancel()
        queue.clear()
        scope.cancel()
      }
    }

  @Test
  fun `cache file names and item ids encode bookId sessionId sentenceIndex and chunkIndex`() {
    assertEquals(
      "tts_doc-42test_7_12_3",
      AudioSynthesisQueue.buildCacheFileBaseName("doc-42/test!", 7L, 12, 3),
    )
    assertEquals(
      "tts_book42_7_12_3",
      AudioSynthesisQueue.buildCacheFileBaseName("book42", 7L, 12, 3),
    )
    val itemId = AudioSynthesisQueue.buildItemId("book42", 7L, 12, 3)
    assertEquals("book42_7_12_3", itemId)
    assertEquals(7L, AudioSynthesisQueue.parseSessionId(itemId))
    assertEquals(12, AudioSynthesisQueue.parseParentSentenceIndex(itemId))
  }

  @Test
  fun `fast-start splits sentences with 5 or more words at earliest comma or conjunction`() {
    // 4 words -> stays intact even on fast-start
    val fourWords = "Short crisp opening line."
    assertEquals(
      listOf(fourWords),
      AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(fourWords, fastStartFirstChunk = true),
    )

    // 7 words with comma -> splits cleanly after comma for chunk 0
    val withComma = "Quietly now, the train pulled into town."
    val commaParts = AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(withComma, fastStartFirstChunk = true)
    assertEquals(listOf("Quietly now,", "the train pulled into town."), commaParts)

    // 8 words with English conjunction -> splits at conjunction
    val withEnglishConj = "She waited patiently and watched the morning fog lift."
    val conjParts = AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(withEnglishConj, fastStartFirstChunk = true)
    assertEquals(listOf("She waited patiently", "and watched the morning fog lift."), conjParts)

    // 8 words with Hindi conjunction -> splits at Hindi conjunction
    val withHindiConj = "वह स्टेशन पहुँचा और ट्रेन समय पर आई।"
    val hindiParts = AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(withHindiConj, fastStartFirstChunk = true)
    assertEquals(listOf("वह स्टेशन पहुँचा", "और ट्रेन समय पर आई।"), hindiParts)

    // Normal mode keeps <= 10 word sentence unsplit
    assertEquals(
      listOf(withEnglishConj),
      AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(withEnglishConj, fastStartFirstChunk = false),
    )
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
      val queue = AudioSynthesisQueue(context, VoiceEngineRouter(context, SherpaTtsWrapper()), scope)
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
}
