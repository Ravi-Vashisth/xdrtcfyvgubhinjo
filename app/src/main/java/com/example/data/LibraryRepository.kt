package com.example.data

import kotlinx.coroutines.flow.Flow

class LibraryRepository(
  private val documentDao: DocumentDao,
  private val bookmarkDao: AudioBookmarkDao,
  private val pronunciationRuleDao: PronunciationRuleDao,
) {
  val allDocuments: Flow<List<DocumentEntity>> = documentDao.observeAllDocuments()
  val allPronunciationRules: Flow<List<PronunciationRuleEntity>> =
    pronunciationRuleDao.observeAllRules()

  fun observeBookmarks(documentId: Long): Flow<List<AudioBookmarkEntity>> =
    bookmarkDao.observeBookmarksForDocument(documentId)

  suspend fun getDocumentById(documentId: Long): DocumentEntity? =
    documentDao.getDocumentById(documentId)

  suspend fun upsertDocument(document: DocumentEntity): Long =
    documentDao.upsertDocument(document)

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
  ) = documentDao.updateCleanedContent(documentId, cachedText, cleanedSentences, totalSentences)

  suspend fun deleteDocument(documentId: Long) = documentDao.deleteDocumentById(documentId)

  suspend fun addBookmark(bookmark: AudioBookmarkEntity): Long = bookmarkDao.insertBookmark(bookmark)

  suspend fun deleteBookmark(bookmarkId: Long) = bookmarkDao.deleteBookmarkById(bookmarkId)

  suspend fun upsertPronunciationRule(rule: PronunciationRuleEntity): Long =
    pronunciationRuleDao.upsertRule(rule)

  suspend fun deletePronunciationRule(ruleId: Long) = pronunciationRuleDao.deleteRuleById(ruleId)
}
