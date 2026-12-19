package com.example.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.IncomingSource
import com.example.classifySharedText
import com.example.engine.text.SpokenTextNormalizer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

  private lateinit var db: AppDatabase
  private lateinit var repository: LibraryRepository

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    db =
      Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    repository =
      LibraryRepository(
        documentDao = db.documentDao(),
        bookmarkDao = db.audioBookmarkDao(),
        pronunciationRuleDao = db.pronunciationRuleDao(),
      )
  }

  @After
  fun tearDown() {
    db.close()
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
}
