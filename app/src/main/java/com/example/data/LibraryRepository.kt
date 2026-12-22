package com.example.data

import android.content.Context
import kotlinx.coroutines.flow.Flow

class LibraryRepository(
  private val documentDao: DocumentDao,
  private val bookmarkDao: AudioBookmarkDao,
  private val pronunciationRuleDao: PronunciationRuleDao,
  context: Context,
) {
  private val appContext: Context = context.applicationContext

  val allDocumentSummaries: Flow<List<DocumentSummary>> = documentDao.observeDocumentSummaries()
  val allPronunciationRules: Flow<List<PronunciationRuleEntity>> =
    pronunciationRuleDao.observeAllRules()

  fun observeBookmarks(documentId: Long): Flow<List<AudioBookmarkEntity>> =
    bookmarkDao.observeBookmarksForDocument(documentId)

  suspend fun getDocumentById(documentId: Long): DocumentEntity? {
    val entity = documentDao.getDocumentById(documentId) ?: return null
    return entity.copy(
      cachedText = DocumentContentStore.resolve(appContext, entity.cachedText),
      cleanedSentences = DocumentContentStore.resolve(appContext, entity.cleanedSentences),
    )
  }

  suspend fun hasMissingContentFile(documentId: Long): Boolean {
    val refs = documentDao.getContentFileRefs(documentId) ?: return false
    return DocumentContentStore.hasMissingFileRef(appContext, refs.cachedText) ||
      DocumentContentStore.hasMissingFileRef(appContext, refs.cleanedSentences)
  }

  suspend fun upsertDocument(document: DocumentEntity): Long {
    val oldRefs = if (document.id > 0L) documentDao.getContentFileRefs(document.id) else null
    val storedText = DocumentContentStore.storeIfLarge(appContext, document.cachedText, "text")
    val storedChunks =
      try {
        DocumentContentStore.storeIfLarge(appContext, document.cleanedSentences, "chunks")
      } catch (error: Throwable) {
        if (storedText != document.cachedText) {
          DocumentContentStore.deleteIfFileRef(appContext, storedText)
        }
        throw error
      }
    val rowId =
      try {
        documentDao.upsertDocument(
          document.copy(
            cachedText = storedText,
            cleanedSentences = storedChunks,
          ),
        )
      } catch (error: Throwable) {
        if (storedText != document.cachedText) {
          DocumentContentStore.deleteIfFileRef(appContext, storedText)
        }
        if (storedChunks != document.cleanedSentences) {
          DocumentContentStore.deleteIfFileRef(appContext, storedChunks)
        }
        throw error
      }
    if (oldRefs != null) {
      if (oldRefs.cachedText != storedText) {
        DocumentContentStore.deleteIfFileRef(appContext, oldRefs.cachedText)
      }
      if (oldRefs.cleanedSentences != storedChunks) {
        DocumentContentStore.deleteIfFileRef(appContext, oldRefs.cleanedSentences)
      }
    }
    return rowId
  }

  suspend fun updateProgress(
    documentId: Long,
    sentenceIndex: Int,
    timestamp: Long = System.currentTimeMillis(),
  ) = documentDao.updateProgress(documentId, sentenceIndex, timestamp)

  suspend fun updateTotalSentences(documentId: Long, totalSentences: Int) =
    documentDao.updateTotalSentences(documentId, totalSentences)

  suspend fun updateCropFractions(documentId: Long, topFraction: Float, bottomFraction: Float) =
    documentDao.updateCropFractions(documentId, topFraction, bottomFraction)

  suspend fun updateVoicePreferences(
    documentId: Long,
    readingStyle: String,
    speakerId: Int?,
    playbackSpeed: Float,
  ) = documentDao.updateVoicePreferences(documentId, readingStyle, speakerId, playbackSpeed)

  suspend fun updateFullCastPreferences(
    documentId: Long,
    isFullCastEnabled: Boolean,
    castVoiceConfig: String?,
  ) = documentDao.updateFullCastPreferences(documentId, isFullCastEnabled, castVoiceConfig)

  suspend fun updateCleanedContent(
    documentId: Long,
    cachedText: String?,
    cleanedSentences: String?,
    totalSentences: Int,
  ) {
    val oldRefs = documentDao.getContentFileRefs(documentId)
    val storedText = DocumentContentStore.storeIfLarge(appContext, cachedText, "text")
    val storedChunks =
      try {
        DocumentContentStore.storeIfLarge(appContext, cleanedSentences, "chunks")
      } catch (error: Throwable) {
        if (storedText != cachedText) {
          DocumentContentStore.deleteIfFileRef(appContext, storedText)
        }
        throw error
      }
    try {
      documentDao.updateCleanedContent(documentId, storedText, storedChunks, totalSentences)
    } catch (error: Throwable) {
      if (storedText != cachedText) {
        DocumentContentStore.deleteIfFileRef(appContext, storedText)
      }
      if (storedChunks != cleanedSentences) {
        DocumentContentStore.deleteIfFileRef(appContext, storedChunks)
      }
      throw error
    }
    if (oldRefs != null) {
      if (oldRefs.cachedText != storedText) {
        DocumentContentStore.deleteIfFileRef(appContext, oldRefs.cachedText)
      }
      if (oldRefs.cleanedSentences != storedChunks) {
        DocumentContentStore.deleteIfFileRef(appContext, oldRefs.cleanedSentences)
      }
    }
  }

  suspend fun deleteDocument(documentId: Long) {
    val oldRefs = documentDao.getContentFileRefs(documentId)
    documentDao.deleteDocumentById(documentId)
    if (oldRefs != null) {
      DocumentContentStore.deleteIfFileRef(appContext, oldRefs.cachedText)
      DocumentContentStore.deleteIfFileRef(appContext, oldRefs.cleanedSentences)
    }
  }

  suspend fun addBookmark(bookmark: AudioBookmarkEntity): Long = bookmarkDao.insertBookmark(bookmark)

  suspend fun deleteBookmark(bookmarkId: Long) = bookmarkDao.deleteBookmarkById(bookmarkId)

  suspend fun upsertPronunciationRule(rule: PronunciationRuleEntity): Long =
    pronunciationRuleDao.upsertRule(rule)

  suspend fun deletePronunciationRule(ruleId: Long) = pronunciationRuleDao.deleteRuleById(ruleId)
}
