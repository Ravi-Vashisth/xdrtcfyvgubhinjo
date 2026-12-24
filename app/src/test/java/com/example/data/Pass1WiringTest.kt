package com.example.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.IncomingSource
import com.example.classifySharedText
import com.example.engine.audio.PlaybackForegroundService
import com.example.engine.text.SpeechChunk
import com.example.engine.text.SpokenTextNormalizer
import com.example.engine.text.VoiceRole
import com.example.ui.library.LibraryViewModel
import com.example.ui.reader.QuoteCardSharer
import com.example.ui.reader.ReaderPlayerViewModel
import com.example.ui.theme.AppThemeMode
import android.content.Intent
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pass1WiringTest {

  private lateinit var appContext: Context
  private lateinit var db: AppDatabase
  private lateinit var repository: LibraryRepository

  @Before
  fun setUp() {
    appContext = ApplicationProvider.getApplicationContext()
    File(appContext.filesDir, DocumentContentStore.DOC_CACHE_DIR).deleteRecursively()
    db =
      Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    repository =
      LibraryRepository(
        documentDao = db.documentDao(),
        bookmarkDao = db.audioBookmarkDao(),
        pronunciationRuleDao = db.pronunciationRuleDao(),
        context = appContext,
      )
  }

  @After
  fun tearDown() {
    db.close()
    File(appContext.filesDir, DocumentContentStore.DOC_CACHE_DIR).deleteRecursively()
  }

  @Test
  fun `bookmarks persist observe delete and cascade with parent document`() = runBlocking {
    val docId =
      repository.upsertDocument(
        DocumentEntity(
          title = "Test Book",
          sourceUri = "note://test-book",
          fileType = DocumentFileType.NOTE,
          totalSentences = 3,
        ),
      )

    val savedDoc = repository.getDocumentById(docId)
    assertEquals(DocumentFileType.NOTE, savedDoc?.fileType)

    val bm1Id =
      repository.addBookmark(
        AudioBookmarkEntity(
          documentId = docId,
          sentenceIndex = 0,
          quoteText = "Opening sentence.",
          timestamp = 1_000L,
        ),
      )
    repository.addBookmark(
      AudioBookmarkEntity(
        documentId = docId,
        sentenceIndex = 2,
        quoteText = "Closing sentence.",
        timestamp = 2_000L,
      ),
    )

    val initial = repository.observeBookmarks(docId).first()
    assertEquals(2, initial.size)
    assertEquals(listOf(2, 0), initial.map { it.sentenceIndex })

    repository.deleteBookmark(bm1Id)
    val afterDelete = repository.observeBookmarks(docId).first()
    assertEquals(1, afterDelete.size)
    assertEquals(2, afterDelete.first().sentenceIndex)

    repository.deleteDocument(docId)
    assertTrue(repository.observeBookmarks(docId).first().isEmpty())
  }

  @Test
  fun `pronunciation rules saved in Room apply to SpokenTextNormalizer`() = runBlocking {
    repository.upsertPronunciationRule(
      PronunciationRuleEntity(
        originalWord = "Kubernetes",
        replacementWord = "koo-ber-net-eez",
        isRegex = false,
      ),
    )
    repository.upsertPronunciationRule(
      PronunciationRuleEntity(
        originalWord = "API",
        replacementWord = "A P I",
        isRegex = false,
      ),
    )

    val rules =
      repository.allPronunciationRules.first().map { entity ->
        SpokenTextNormalizer.PronunciationRule(
          pattern = entity.originalWord,
          replacement = entity.replacementWord,
          isRegex = entity.isRegex,
        )
      }

    val applied = SpokenTextNormalizer.applyPronunciationRules("Kubernetes exposes an API.", rules)
    assertEquals("koo-ber-net-eez exposes an A P I.", applied)
  }

  @Test
  fun `resolveTodayStreak handles same day consecutive day and missed day rollover`() {
    val today = 20_000L

    val sameDay =
      ReaderPreferences.resolveTodayStreak(
        ReaderPrefs(dailyListeningSeconds = 420, streakDays = 5, lastActiveEpochDay = today),
        todayEpochDay = today,
      )
    assertEquals(420 to 5, sameDay)

    val yesterday =
      ReaderPreferences.resolveTodayStreak(
        ReaderPrefs(dailyListeningSeconds = 900, streakDays = 5, lastActiveEpochDay = today - 1L),
        todayEpochDay = today,
      )
    assertEquals(0 to 5, yesterday)

    val missedDay =
      ReaderPreferences.resolveTodayStreak(
        ReaderPrefs(dailyListeningSeconds = 900, streakDays = 5, lastActiveEpochDay = today - 2L),
        todayEpochDay = today,
      )
    assertEquals(0 to 0, missedDay)
  }

  @Test
  fun `classifySharedText distinguishes web links from plain text notes`() {
    assertEquals(
      IncomingSource.WebLink("https://example.com/article"),
      classifySharedText("https://example.com/article"),
    )
    assertEquals(
      IncomingSource.WebLink("https://example.com/post"),
      classifySharedText("Check this out: https://example.com/post!"),
    )
    assertEquals(
      IncomingSource.PlainText(text = "Buy milk and review notes.", subject = "Todo"),
      classifySharedText("Buy milk and review notes.", subject = "Todo"),
    )

    val longNote =
      "Meeting notes: " + "We discussed offline audio reader milestones and privacy guarantees. ".repeat(6) +
        "Reference: https://example.com/docs"
    val classifiedLong = classifySharedText(longNote, subject = "Notes")
    assertTrue(classifiedLong is IncomingSource.PlainText)
    assertEquals("Notes", (classifiedLong as IncomingSource.PlainText).subject)

    assertNull(classifySharedText("   "))
  }

  @Test
  fun `resolveViewIncomingSource supports txt and html and rejects unknown MIME types`() {
    val pdfUri = android.net.Uri.parse("content://docs/book.pdf")
    val epubUri = android.net.Uri.parse("content://docs/book.epub")
    val txtUri = android.net.Uri.parse("file:///storage/notes.txt")
    val htmlUri = android.net.Uri.parse("content://docs/article.html")
    val imgUri = android.net.Uri.parse("content://docs/photo.png")

    assertEquals(IncomingSource.DocumentUri(pdfUri, DocumentFileType.PDF), com.example.resolveViewIncomingSource(pdfUri, "application/pdf"))
    assertEquals(IncomingSource.DocumentUri(epubUri, DocumentFileType.EPUB), com.example.resolveViewIncomingSource(epubUri, "application/epub+zip"))
    assertEquals(IncomingSource.TextFileUri(txtUri, isHtml = false), com.example.resolveViewIncomingSource(txtUri, "text/plain"))
    assertEquals(IncomingSource.TextFileUri(htmlUri, isHtml = true), com.example.resolveViewIncomingSource(htmlUri, "text/html"))
    assertNull(com.example.resolveViewIncomingSource(imgUri, "image/png"))
    assertNull(com.example.resolveViewIncomingSource(imgUri, null))
  }

  @Test
  fun `drift and recall wake prefs are readable via Context without bound service`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    PlaybackForegroundService.clearSavedWakePosition(context)
    assertNull(PlaybackForegroundService.getSavedWakePosition(context, 42L))

    context
      .getSharedPreferences("folio_playback_prefs", Context.MODE_PRIVATE)
      .edit()
      .putLong("wake_document_id", 42L)
      .putInt("wake_media_index", 14)
      .putLong("wake_position_ms", 3_250L)
      .commit()

    assertEquals(14 to 3_250L, PlaybackForegroundService.getSavedWakePosition(context, 42L))
    assertNull(PlaybackForegroundService.getSavedWakePosition(context, 99L))

    PlaybackForegroundService.clearSavedWakePosition(context)
    assertNull(PlaybackForegroundService.getSavedWakePosition(context, 42L))
  }

  @Test
  fun `computeSleepWakeTarget walks back ~60s across sentence durations and intra-sentence offsets`() {
    // 10 words per sentence * 400ms/word = 4000ms + 500ms pause = 4500ms per sentence
    val tenWordChunk =
      SpeechChunk(
        text = "One two three four five six seven eight nine ten.",
        speedFactor = 1.0f,
        prePauseMs = 0L,
        postPauseMs = 500L,
        voiceRole = VoiceRole.NARRATION,
      )
    val book = List(30) { tenWordChunk }

    val (wakeIdx, wakeOffsetMs) =
      ReaderPlayerViewModel.computeSleepWakeTarget(
        sentences = book,
        playbackSpeed = 1.0f,
        preFadeSentenceIndex = 20,
        currentPositionMs = 2_000L,
        targetRewindMs = 60_000L,
      )
    // Remaining rewind = 58_000ms; 12 * 4500ms = 54_000ms; sentence 7 absorbs last 4000ms -> ~500ms (snapped to 0ms)
    assertEquals(7, wakeIdx)
    assertEquals(0L, wakeOffsetMs)

    // Intra-sentence rewind when inside a single long clip (> 60s position)
    val (sameIdx, offsetMs) =
      ReaderPlayerViewModel.computeSleepWakeTarget(
        sentences = book,
        playbackSpeed = 1.0f,
        preFadeSentenceIndex = 10,
        currentPositionMs = 75_000L,
        targetRewindMs = 60_000L,
      )
    assertEquals(10, sameIdx)
    assertEquals(15_000L, offsetMs)
  }

  @Test
  fun `computeSmartPauseRewindMs handles short pause normal pause start boundary and double rewind`() {
    // Short pause (< 5s): no rewind
    assertNull(ReaderPlayerViewModel.computeSmartPauseRewindMs(pausedDurationMs = 4_999L, currentPositionMs = 8_000L))
    // Normal pause (>= 5s): step back 2.5s
    assertEquals(7_500L, ReaderPlayerViewModel.computeSmartPauseRewindMs(pausedDurationMs = 5_000L, currentPositionMs = 10_000L))
    // Near start of active chunk/chapter (< 2.5s): clamp to 0ms, never jump to previous chapter
    assertEquals(0L, ReaderPlayerViewModel.computeSmartPauseRewindMs(pausedDurationMs = 12_000L, currentPositionMs = 1_200L))
    // Already at start of chunk: no redundant seek
    assertNull(ReaderPlayerViewModel.computeSmartPauseRewindMs(pausedDurationMs = 12_000L, currentPositionMs = 0L))
    // Guard against double-rewinding
    assertNull(
      ReaderPlayerViewModel.computeSmartPauseRewindMs(
        pausedDurationMs = 12_000L,
        currentPositionMs = 10_000L,
        alreadyRewound = true,
      ),
    )
  }

  @Test
  fun `observeDocumentSummaries excludes large text columns and orders by lastReadTimestamp`() =
    runBlocking {
      val hugeText = "Chapter prose for a very large book. ".repeat(3_500)
      assertTrue(hugeText.length > DocumentContentStore.MAX_INLINE_CHARS)

      val olderId =
        repository.upsertDocument(
          DocumentEntity(
            title = "Older Huge Novel",
            sourceUri = "content://books/older.epub",
            fileType = DocumentFileType.EPUB,
            totalSentences = 200,
            wordCount = 21_000,
            cachedText = hugeText,
            lastReadTimestamp = 1_000L,
          ),
        )
      val newerId =
        repository.upsertDocument(
          DocumentEntity(
            title = "Newer Article",
            sourceUri = "https://example.com/post",
            fileType = DocumentFileType.WEB,
            totalSentences = 12,
            wordCount = 180,
            cachedText = "Short article body.",
            lastReadTimestamp = 2_000L,
          ),
        )

      val summaries = repository.allDocumentSummaries.first()
      assertEquals(listOf(newerId, olderId), summaries.map { it.id })
      assertEquals(listOf("Newer Article", "Older Huge Novel"), summaries.map { it.title })
      assertEquals(21_000, summaries.last().wordCount)
      val summaryFields = DocumentSummary::class.java.declaredFields.map { it.name }.toSet()
      assertFalse(summaryFields.contains("cachedText"))
      assertFalse(summaryFields.contains("cleanedSentences"))
    }

  @Test
  fun `large document text and chunks roundtrip via @file store and delete cleanly`() = runBlocking {
    val largeText = "Offline narration paragraph with Unicode नमस्ते. ".repeat(2_800)
    val largeChunks = "1.0\t0\t220\tNARRATION\tLATIN\t1\t0\t0\tSentence chunk line.\n".repeat(2_200)
    assertTrue(largeText.length > DocumentContentStore.MAX_INLINE_CHARS)
    assertTrue(largeChunks.length > DocumentContentStore.MAX_INLINE_CHARS)

    val docId =
      repository.upsertDocument(
        DocumentEntity(
          title = "Giant Textbook",
          sourceUri = "content://books/giant.pdf",
          fileType = DocumentFileType.PDF,
          totalSentences = 2_200,
          wordCount = 16_800,
          cachedText = largeText,
          cleanedSentences = largeChunks,
        ),
      )

    // Raw DAO row must store @file: markers rather than >100k inline blobs.
    val rawRow = db.documentDao().getDocumentById(docId)!!
    assertTrue(DocumentContentStore.isFileRef(rawRow.cachedText))
    assertTrue(DocumentContentStore.isFileRef(rawRow.cleanedSentences))

    val cacheDir = File(appContext.filesDir, DocumentContentStore.DOC_CACHE_DIR)
    val textFile = File(cacheDir, rawRow.cachedText!!.removePrefix(DocumentContentStore.FILE_PREFIX))
    val chunksFile = File(cacheDir, rawRow.cleanedSentences!!.removePrefix(DocumentContentStore.FILE_PREFIX))
    assertTrue(textFile.isFile)
    assertTrue(chunksFile.isFile)

    // Repository getDocumentById must resolve full content transparently.
    val resolved = repository.getDocumentById(docId)!!
    assertEquals(largeText, resolved.cachedText)
    assertEquals(largeChunks, resolved.cleanedSentences)

    // Updating to inline/null content must remove orphaned backing files.
    repository.updateCleanedContent(docId, "Small text", null, 1)
    assertFalse(textFile.exists())
    assertFalse(chunksFile.exists())

    // Re-save large content and verify deleteDocument removes backing files too.
    repository.updateCleanedContent(docId, largeText, largeChunks, 2_200)
    val updatedRefs = db.documentDao().getContentFileRefs(docId)!!
    val newTextFile = File(cacheDir, updatedRefs.cachedText!!.removePrefix(DocumentContentStore.FILE_PREFIX))
    val newChunksFile = File(cacheDir, updatedRefs.cleanedSentences!!.removePrefix(DocumentContentStore.FILE_PREFIX))
    assertTrue(newTextFile.isFile)
    assertTrue(newChunksFile.isFile)

    repository.deleteDocument(docId)
    assertFalse(newTextFile.exists())
    assertFalse(newChunksFile.exists())
    assertNull(repository.getDocumentById(docId))
  }

  @Test
  fun `requireNonBlankExtractedText rejects blank PDF and web text`() {
    val blankPdfFailed =
      runCatching {
        LibraryViewModel.requireNonBlankExtractedText(
          text = "   \n\t  ",
          errorMessage = "No readable text found in this document",
        )
      }.exceptionOrNull()
    assertEquals("No readable text found in this document", blankPdfFailed?.message)

    val blankWebFailed =
      runCatching {
        LibraryViewModel.requireNonBlankExtractedText(
          text = "",
          errorMessage = "Unable to extract readable article text from this link",
        )
      }.exceptionOrNull()
    assertEquals("Unable to extract readable article text from this link", blankWebFailed?.message)

    assertEquals(
      "Readable content.",
      LibraryViewModel.requireNonBlankExtractedText("  Readable content.  ", "err"),
    )
  }

  @Test
  fun `in-app review gating blocks first launch active playback and repeat prompts`() = runBlocking {
    val day1 = 20_500L
    val day2 = 20_501L

    // Day 1 / first launch: blocked even with 30m+ listened or chapter completion
    assertFalse(
      ReaderPreferences.shouldTriggerInAppReview(
        prefs = ReaderPrefs(totalListeningSeconds = 2_000L, firstLaunchEpochDay = day1),
        hasCompletedChapterOrBook = true,
        isPlaybackActive = false,
        todayEpochDay = day1,
      ),
    )

    // Active playback: blocked even on Day 2
    assertFalse(
      ReaderPreferences.shouldTriggerInAppReview(
        prefs = ReaderPrefs(totalListeningSeconds = 2_000L, firstLaunchEpochDay = day1),
        hasCompletedChapterOrBook = true,
        isPlaybackActive = true,
        todayEpochDay = day2,
      ),
    )

    // Day 2, idle, <30m and no chapter completion: blocked
    assertFalse(
      ReaderPreferences.shouldTriggerInAppReview(
        prefs = ReaderPrefs(totalListeningSeconds = 600L, firstLaunchEpochDay = day1),
        hasCompletedChapterOrBook = false,
        isPlaybackActive = false,
        todayEpochDay = day2,
      ),
    )

    // Day 2, idle, >= 30 min listened: allowed
    assertTrue(
      ReaderPreferences.shouldTriggerInAppReview(
        prefs = ReaderPrefs(totalListeningSeconds = 1_800L, firstLaunchEpochDay = day1),
        hasCompletedChapterOrBook = false,
        isPlaybackActive = false,
        todayEpochDay = day2,
      ),
    )

    // Day 2, idle, chapter/book finished: allowed
    assertTrue(
      ReaderPreferences.shouldTriggerInAppReview(
        prefs = ReaderPrefs(totalListeningSeconds = 120L, firstLaunchEpochDay = day1),
        hasCompletedChapterOrBook = true,
        isPlaybackActive = false,
        todayEpochDay = day2,
      ),
    )

    // Already prompted: permanently blocked & atomic claim succeeds once only
    val prefsStore = ReaderPreferences(appContext)
    assertTrue(prefsStore.tryClaimInAppReviewPrompt())
    assertFalse(prefsStore.tryClaimInAppReviewPrompt())
    assertFalse(
      ReaderPreferences.shouldTriggerInAppReview(
        prefs = ReaderPrefs(totalListeningSeconds = 3_600L, firstLaunchEpochDay = day1, hasPromptedInAppReview = true),
        hasCompletedChapterOrBook = true,
        isPlaybackActive = false,
        todayEpochDay = day2,
      ),
    )
  }

  @Test
  fun `quote card sharer renders themed Canvas PNG and shares via FileProvider`() {
    val bitmap =
      QuoteCardSharer.renderQuoteCardBitmap(
        bookTitle = "Meditations",
        quoteText = "You have power over your mind - not outside events. Realize this, and you will find strength.",
        themeMode = AppThemeMode.WARM_PARCHMENT,
      )
    assertTrue(bitmap.width > 0 && bitmap.height > 0)
    bitmap.recycle()

    val savedPng =
      QuoteCardSharer.saveQuoteCardPng(
        context = appContext,
        bookTitle = "Meditations",
        quoteText = "Realize this, and you will find strength.",
        themeMode = AppThemeMode.OBSIDIAN,
      )
    assertTrue(savedPng != null && savedPng.isFile && savedPng.length() > 0L)

    // FileProvider is configured in AndroidManifest.xml, so buildShareIntent shares the rendered PNG.
    val intent =
      QuoteCardSharer.buildShareIntent(
        context = appContext,
        bookTitle = "Meditations",
        quoteText = "Realize this, and you will find strength.",
        themeMode = AppThemeMode.OBSIDIAN,
      )
    assertEquals(Intent.ACTION_SEND, intent.action)
    assertEquals("image/png", intent.type)
    assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
    val sharedBody = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
    assertTrue(sharedBody.contains("Realize this, and you will find strength."))
    assertTrue(sharedBody.contains("Listened offline on Folio Voice"))
  }
}
