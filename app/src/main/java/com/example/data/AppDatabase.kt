package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import kotlinx.coroutines.flow.Flow

enum class DocumentFileType {
  PDF,
  EPUB,
  WEB,
  OCR,
  NOTE,
}

@Entity(tableName = "documents")
data class DocumentEntity(
  @androidx.room.PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val title: String,
  val sourceUri: String,
  val fileType: DocumentFileType,
  val totalSentences: Int = 0,
  val wordCount: Int = 0,
  val cachedText: String? = null,
  val lastReadIndex: Int = 0,
  val lastReadTimestamp: Long = System.currentTimeMillis(),
  val topCropFraction: Float = 0.08f,
  val bottomCropFraction: Float = 0.08f,
  val readingStyle: String = "AUTO",
  val speakerId: Int? = null,
  val playbackSpeed: Float = 1.0f,
  val isFullCastEnabled: Boolean = false,
  val castVoiceConfig: String? = null,
  val cleanedSentences: String? = null,
)

/**
 * Lightweight projection excluding [DocumentEntity.cachedText] and [DocumentEntity.cleanedSentences]
 * so the Library screen never triggers Android SQLite CursorWindow overflows on huge books.
 */
data class DocumentSummary(
  val id: Long,
  val title: String,
  val sourceUri: String,
  val fileType: DocumentFileType,
  val totalSentences: Int = 0,
  val wordCount: Int = 0,
  val lastReadIndex: Int = 0,
  val lastReadTimestamp: Long = System.currentTimeMillis(),
  val topCropFraction: Float = 0.08f,
  val bottomCropFraction: Float = 0.08f,
  val readingStyle: String = "AUTO",
  val speakerId: Int? = null,
  val playbackSpeed: Float = 1.0f,
  val isFullCastEnabled: Boolean = false,
  val castVoiceConfig: String? = null,
)

/**
 * Holds only `@file:` markers returned by SQL `CASE` projection so deleting or updating legacy
 * multi-MB rows never loads inline blobs into a CursorWindow.
 */
data class DocumentContentRefs(
  val cachedText: String?,
  val cleanedSentences: String?,
)

/**
 * Offloads large (> [MAX_INLINE_CHARS]) UTF-8 document text and TSV sentence caches to
 * `filesDir/doc_cache/` and stores `"@file:<filename>"` markers in Room (DB v5 compatible).
 */
object DocumentContentStore {
  const val MAX_INLINE_CHARS = 100_000
  const val FILE_PREFIX = "@file:"
  const val DOC_CACHE_DIR = "doc_cache"

  fun isFileRef(value: String?): Boolean = value != null && value.startsWith(FILE_PREFIX)

  fun storeIfLarge(context: Context, content: String?, prefix: String): String? {
    if (content == null) return null
    if (content.length <= MAX_INLINE_CHARS) return content

    val dir = File(context.applicationContext.filesDir, DOC_CACHE_DIR)
    if (!dir.exists() && !dir.mkdirs()) {
      throw IllegalStateException("Unable to create document cache directory")
    }
    val safePrefix = prefix.filter { it.isLetterOrDigit() || it == '_' }.ifEmpty { "doc" }
    val targetFile = File(dir, "${safePrefix}_${UUID.randomUUID()}.txt")
    val tempFile = File(dir, "${targetFile.name}.tmp")
    try {
      BufferedWriter(OutputStreamWriter(FileOutputStream(tempFile), Charsets.UTF_8)).use { writer ->
        writer.write(content)
      }
      if (!tempFile.renameTo(targetFile)) {
        tempFile.copyTo(targetFile, overwrite = true)
        tempFile.delete()
      }
      return "$FILE_PREFIX${targetFile.name}"
    } catch (error: Throwable) {
      tempFile.delete()
      targetFile.delete()
      throw error
    }
  }

  fun resolve(context: Context, value: String?): String? {
    if (value == null) return null
    if (!isFileRef(value)) return value
    val file = resolveSafeFile(context, value) ?: return null
    if (!file.isFile || !file.canRead()) return null
    return runCatching {
      BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { it.readText() }
    }.getOrNull()
  }

  fun hasMissingFileRef(context: Context, value: String?): Boolean {
    if (value == null || !isFileRef(value)) return false
    val file = resolveSafeFile(context, value) ?: return true
    return !file.isFile || !file.canRead()
  }

  fun deleteIfFileRef(context: Context, value: String?) {
    if (value == null || !isFileRef(value)) return
    val file = resolveSafeFile(context, value) ?: return
    runCatching { file.delete() }
  }

  private fun resolveSafeFile(context: Context, ref: String): File? {
    val fileName = ref.removePrefix(FILE_PREFIX).trim()
    if (fileName.isEmpty() ||
      fileName.contains('/') ||
      fileName.contains('\\') ||
      fileName.contains("..")
    ) {
      return null
    }
    val dir = File(context.applicationContext.filesDir, DOC_CACHE_DIR)
    val file = File(dir, fileName)
    return file.takeIf { it.parentFile?.canonicalPath == dir.canonicalPath }
  }
}

@Entity(
  tableName = "audio_bookmarks",
  foreignKeys = [
    ForeignKey(
      entity = DocumentEntity::class,
      parentColumns = ["id"],
      childColumns = ["documentId"],
      onDelete = ForeignKey.CASCADE,
    ),
  ],
  indices = [Index(value = ["documentId"])],
)
data class AudioBookmarkEntity(
  @androidx.room.PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val documentId: Long,
  val sentenceIndex: Int,
  val quoteText: String,
  val timestamp: Long = System.currentTimeMillis(),
)

@Entity(tableName = "pronunciation_rules")
data class PronunciationRuleEntity(
  @androidx.room.PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val originalWord: String,
  val replacementWord: String,
  val isRegex: Boolean = false,
)

class DocumentTypeConverters {
  @TypeConverter
  fun fromFileType(value: DocumentFileType): String = value.name

  @TypeConverter
  fun toFileType(raw: String): DocumentFileType =
    runCatching { DocumentFileType.valueOf(raw) }.getOrDefault(DocumentFileType.PDF)
}

@Dao
interface DocumentDao {
  @Query(
    "SELECT id, title, sourceUri, fileType, totalSentences, wordCount, lastReadIndex, " +
      "lastReadTimestamp, topCropFraction, bottomCropFraction, readingStyle, speakerId, " +
      "playbackSpeed, isFullCastEnabled, castVoiceConfig " +
      "FROM documents ORDER BY lastReadTimestamp DESC",
  )
  fun observeDocumentSummaries(): Flow<List<DocumentSummary>>

  @Query("SELECT * FROM documents WHERE id = :documentId LIMIT 1")
  suspend fun getDocumentById(documentId: Long): DocumentEntity?

  @Query(
    "SELECT " +
      "CASE WHEN cachedText LIKE '@file:%' THEN cachedText ELSE NULL END AS cachedText, " +
      "CASE WHEN cleanedSentences LIKE '@file:%' THEN cleanedSentences ELSE NULL END AS cleanedSentences " +
      "FROM documents WHERE id = :documentId LIMIT 1",
  )
  suspend fun getContentFileRefs(documentId: Long): DocumentContentRefs?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertDocument(document: DocumentEntity): Long

  @Query(
    "UPDATE documents SET lastReadIndex = :sentenceIndex, lastReadTimestamp = :timestamp WHERE id = :documentId",
  )
  suspend fun updateProgress(
    documentId: Long,
    sentenceIndex: Int,
    timestamp: Long = System.currentTimeMillis(),
  )

  @Query("UPDATE documents SET totalSentences = :totalSentences WHERE id = :documentId")
  suspend fun updateTotalSentences(documentId: Long, totalSentences: Int)

  @Query(
    "UPDATE documents SET topCropFraction = :topFraction, bottomCropFraction = :bottomFraction WHERE id = :documentId",
  )
  suspend fun updateCropFractions(
    documentId: Long,
    topFraction: Float,
    bottomFraction: Float,
  )

  @Query(
    "UPDATE documents SET readingStyle = :readingStyle, speakerId = :speakerId, playbackSpeed = :playbackSpeed WHERE id = :documentId",
  )
  suspend fun updateVoicePreferences(
    documentId: Long,
    readingStyle: String,
    speakerId: Int?,
    playbackSpeed: Float,
  )

  @Query(
    "UPDATE documents SET isFullCastEnabled = :isFullCastEnabled, castVoiceConfig = :castVoiceConfig WHERE id = :documentId",
  )
  suspend fun updateFullCastPreferences(
    documentId: Long,
    isFullCastEnabled: Boolean,
    castVoiceConfig: String?,
  )

  @Query(
    "UPDATE documents SET cachedText = :cachedText, cleanedSentences = :cleanedSentences, totalSentences = :totalSentences WHERE id = :documentId",
  )
  suspend fun updateCleanedContent(
    documentId: Long,
    cachedText: String?,
    cleanedSentences: String?,
    totalSentences: Int,
  )

  @Query("DELETE FROM documents WHERE id = :documentId")
  suspend fun deleteDocumentById(documentId: Long)
}

@Dao
interface AudioBookmarkDao {
  @Query("SELECT * FROM audio_bookmarks WHERE documentId = :documentId ORDER BY timestamp DESC")
  fun observeBookmarksForDocument(documentId: Long): Flow<List<AudioBookmarkEntity>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertBookmark(bookmark: AudioBookmarkEntity): Long

  @Query("DELETE FROM audio_bookmarks WHERE id = :bookmarkId")
  suspend fun deleteBookmarkById(bookmarkId: Long)
}

@Dao
interface PronunciationRuleDao {
  @Query("SELECT * FROM pronunciation_rules ORDER BY id DESC")
  fun observeAllRules(): Flow<List<PronunciationRuleEntity>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertRule(rule: PronunciationRuleEntity): Long

  @Query("DELETE FROM pronunciation_rules WHERE id = :ruleId")
  suspend fun deleteRuleById(ruleId: Long)
}

@Database(
  entities = [DocumentEntity::class, AudioBookmarkEntity::class, PronunciationRuleEntity::class],
  version = 5,
  exportSchema = false,
)
@TypeConverters(DocumentTypeConverters::class)
abstract class AppDatabase : RoomDatabase() {
  abstract fun documentDao(): DocumentDao
  abstract fun audioBookmarkDao(): AudioBookmarkDao
  abstract fun pronunciationRuleDao(): PronunciationRuleDao

  companion object {
    private const val DATABASE_NAME = "folio_voice.db"

    private val MIGRATION_1_2 =
      object : androidx.room.migration.Migration(1, 2) {
        override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
          db.execSQL("ALTER TABLE documents ADD COLUMN wordCount INTEGER NOT NULL DEFAULT 0")
          db.execSQL("ALTER TABLE documents ADD COLUMN cachedText TEXT")
        }
      }

    private val MIGRATION_2_3 =
      object : androidx.room.migration.Migration(2, 3) {
        override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
          db.execSQL("ALTER TABLE documents ADD COLUMN readingStyle TEXT NOT NULL DEFAULT 'AUTO'")
          db.execSQL("ALTER TABLE documents ADD COLUMN speakerId INTEGER")
          db.execSQL("ALTER TABLE documents ADD COLUMN playbackSpeed REAL NOT NULL DEFAULT 1.0")
        }
      }

    private val MIGRATION_3_4 =
      object : androidx.room.migration.Migration(3, 4) {
        override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
          db.execSQL("ALTER TABLE documents ADD COLUMN isFullCastEnabled INTEGER NOT NULL DEFAULT 0")
          db.execSQL("ALTER TABLE documents ADD COLUMN castVoiceConfig TEXT")
        }
      }

    private val MIGRATION_4_5 =
      object : androidx.room.migration.Migration(4, 5) {
        override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
          db.execSQL("ALTER TABLE documents ADD COLUMN cleanedSentences TEXT")
        }
      }

    @Volatile
    private var instance: AppDatabase? = null

    fun getInstance(context: Context): AppDatabase {
      return instance
        ?: synchronized(this) {
          instance
            ?: Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                DATABASE_NAME,
              )
              .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
              .build()
              .also { instance = it }
        }
    }
  }
}
