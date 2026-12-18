package com.example.ui.library

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.DocumentEntity
import com.example.data.DocumentFileType
import com.example.data.LibraryRepository
import com.example.engine.text.EpubAndWebExtractor
import com.example.engine.text.LanguageAndProsodyRouter
import com.example.engine.text.PdfCleanExtractor
import com.example.engine.text.SpokenTextNormalizer
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class LibraryUiState(
  val documents: List<DocumentEntity> = emptyList(),
  val isSimpleMode: Boolean = false,
  val isLoading: Boolean = true,
  val isImporting: Boolean = false,
  val statusMessage: String? = null,
)

class LibraryViewModel(application: Application) : AndroidViewModel(application) {

  private val appContext = application.applicationContext
  private val repository: LibraryRepository

  init {
    val db = AppDatabase.getInstance(appContext)
    repository =
      LibraryRepository(
        documentDao = db.documentDao(),
        bookmarkDao = db.audioBookmarkDao(),
        pronunciationRuleDao = db.pronunciationRuleDao(),
      )
    seedSampleDocumentsIfEmpty()
  }

  private val simpleMode = MutableStateFlow(false)
  private val isImporting = MutableStateFlow(false)
  private val statusMessage = MutableStateFlow<String?>(null)
  private val seedingCompleted = MutableStateFlow(false)

  val uiState: StateFlow<LibraryUiState> =
    combine(
        repository.allDocuments.catch { emit(SAMPLE_DOCUMENTS) },
        simpleMode,
        isImporting,
        statusMessage,
        seedingCompleted,
      ) { docs, isSimple, importing, status, seeded ->
        val displayDocs = if (docs.isEmpty() && !seeded) SAMPLE_DOCUMENTS else docs
        LibraryUiState(
          documents = displayDocs,
          isSimpleMode = isSimple,
          isLoading = false,
          isImporting = importing,
          statusMessage = status,
        )
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LibraryUiState(documents = SAMPLE_DOCUMENTS, isLoading = false),
      )

  private fun seedSampleDocumentsIfEmpty() {
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        val prefs = appContext.getSharedPreferences(PREFS_LIBRARY, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_SAMPLES_SEEDED, false)) {
          val existing = repository.allDocuments.first()
          if (existing.isEmpty()) {
            for (sample in SAMPLE_DOCUMENTS) {
              repository.upsertDocument(sample)
            }
          }
          prefs.edit().putBoolean(KEY_SAMPLES_SEEDED, true).apply()
        }
      }
      seedingCompleted.value = true
    }
  }

  fun onToggleSimpleMode() {
    simpleMode.value = !simpleMode.value
  }

  fun setSimpleMode(enabled: Boolean) {
    simpleMode.value = enabled
  }

  fun onDeleteDocument(documentId: Long) {
    viewModelScope.launch {
      repository.deleteDocument(documentId)
    }
  }

  fun onOpenDocument(documentId: Long) {
    viewModelScope.launch {
      val existing = repository.getDocumentById(documentId) ?: return@launch
      repository.updateProgress(documentId, existing.lastReadIndex)
    }
  }

  fun onImportDocumentUri(uri: Uri, fileType: DocumentFileType? = null) {
    viewModelScope.launch {
      isImporting.value = true
      runCatching {
          withContext(Dispatchers.IO) {
            runCatching {
              appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
              )
            }
            val rawName = resolveDisplayName(uri)
            val mimeType = appContext.contentResolver.getType(uri).orEmpty()
            val resolvedType =
              fileType
                ?: when {
                  mimeType.contains("epub", ignoreCase = true) ||
                    rawName?.endsWith(".epub", ignoreCase = true) == true -> DocumentFileType.EPUB
                  else -> DocumentFileType.PDF
                }

            val extractedText =
              when (resolvedType) {
                DocumentFileType.PDF ->
                  PdfCleanExtractor.extractPages(context = appContext, uri = uri)
                    .joinToString("\n\n") { it.text }
                DocumentFileType.EPUB ->
                  appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    EpubAndWebExtractor.parseEpub(stream).joinToString("\n\n")
                  }.orEmpty()
                else -> ""
              }

            val normalized = SpokenTextNormalizer.normalize(extractedText)
            val chunks = LanguageAndProsodyRouter.route(normalized)
            val wordCount = countWords(extractedText)
            val headingTitle = extractLeadingHeadingTitle(extractedText)
            val cleanFileTitle = cleanDocumentTitle(rawName, resolvedType)
            val title = cleanFileTitle ?: headingTitle ?: "Untitled ${resolvedType.name}"

            repository.upsertDocument(
              DocumentEntity(
                title = title,
                sourceUri = uri.toString(),
                fileType = resolvedType,
                totalSentences = chunks.size.coerceAtLeast(1),
                wordCount = wordCount,
              ),
            )

            val estMin = (wordCount / 150f).roundToInt().coerceAtLeast(1)
            statusMessage.value = "Imported \"$title\" (~$estMin min)"
          }
        }
        .onFailure { error ->
          statusMessage.value = error.message ?: "Unable to import document"
        }
      isImporting.value = false
    }
  }

  fun onImportWebArticle(rawInput: String) {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) {
      statusMessage.value = "Please paste a web URL or article link"
      return
    }

    val normalizedUrl =
      if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
      ) {
        trimmed
      } else {
        "https://$trimmed"
      }

    viewModelScope.launch {
      isImporting.value = true
      runCatching {
          withContext(Dispatchers.IO) {
            val html = fetchWebHtml(normalizedUrl)
            val extractedText =
              if (html.isNotBlank()) {
                EpubAndWebExtractor.parseWebUrl(html = html, baseUrl = normalizedUrl)
              } else {
                ""
              }

            val fallbackTitle = deriveTitleFromUrl(normalizedUrl)
            val articleTitle = extractLeadingHeadingTitle(extractedText) ?: fallbackTitle
            val finalText =
              extractedText.ifBlank {
                "# $articleTitle\n\nSaved offline link from $normalizedUrl."
              }

            val normalized = SpokenTextNormalizer.normalize(finalText)
            val chunks = LanguageAndProsodyRouter.route(normalized)
            val wordCount = countWords(finalText)

            repository.upsertDocument(
              DocumentEntity(
                title = articleTitle,
                sourceUri = normalizedUrl,
                fileType = DocumentFileType.WEB,
                totalSentences = chunks.size.coerceAtLeast(1),
                wordCount = wordCount,
                cachedText = finalText,
              ),
            )

            val estMin = (wordCount / 150f).roundToInt().coerceAtLeast(1)
            statusMessage.value = "Saved \"$articleTitle\" (~$estMin min)"
          }
        }
        .onFailure { error ->
          statusMessage.value = error.message ?: "Unable to fetch web article"
        }
      isImporting.value = false
    }
  }

  fun clearStatusMessage() {
    statusMessage.value = null
  }

  private fun fetchWebHtml(urlString: String): String {
    val connection = (URL(urlString).openConnection() as? HttpURLConnection) ?: return ""
    return try {
      connection.connectTimeout = WEB_CONNECT_TIMEOUT_MS
      connection.readTimeout = WEB_READ_TIMEOUT_MS
      connection.instanceFollowRedirects = true
      connection.setRequestProperty("User-Agent", "FolioVoice/1.0 (Offline Reader)")
      val code = connection.responseCode
      if (code !in 200..299) {
        throw IllegalStateException("Web page returned HTTP $code")
      }
      connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
        val buffer = CharArray(4096)
        val sb = StringBuilder()
        while (sb.length < MAX_HTML_CHARS) {
          val read = reader.read(buffer)
          if (read <= 0) break
          sb.append(buffer, 0, read)
        }
        sb.toString()
      }
    } finally {
      connection.disconnect()
    }
  }

  private fun resolveDisplayName(uri: Uri): String? {
    appContext.contentResolver
      .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
      ?.use { cursor ->
        if (cursor.moveToFirst()) {
          val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (index >= 0) {
            return cursor.getString(index)?.trim()?.takeIf { it.isNotEmpty() }
          }
        }
      }
    return uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
  }

  private fun cleanDocumentTitle(rawName: String?, type: DocumentFileType): String? {
    val name = rawName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val stripped =
      when (type) {
        DocumentFileType.PDF -> name.replace(Regex("""\.pdf$""", RegexOption.IGNORE_CASE), "")
        DocumentFileType.EPUB -> name.replace(Regex("""\.epub$""", RegexOption.IGNORE_CASE), "")
        else -> name
      }
    return stripped.replace('_', ' ').trim().takeIf { it.isNotEmpty() }
  }

  private fun extractLeadingHeadingTitle(text: String): String? {
    val firstLine = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
    return if (firstLine.startsWith("#")) {
      firstLine.trimStart('#').trim().takeIf { it.isNotEmpty() && it.length <= 120 }
    } else {
      null
    }
  }

  private fun deriveTitleFromUrl(normalizedUrl: String): String =
    runCatching {
        val parsed = URI(normalizedUrl)
        val host = parsed.host?.removePrefix("www.").orEmpty()
        val slug =
          parsed.path
            ?.trim('/')
            ?.substringAfterLast('/')
            ?.replace('-', ' ')
            ?.replace('_', ' ')
            ?.takeIf { it.isNotBlank() }
        listOfNotNull(slug, host.takeIf { it.isNotBlank() }).joinToString(" — ")
      }
      .getOrNull()
      ?.takeIf { it.isNotBlank() } ?: normalizedUrl.take(60)

  private fun countWords(text: String): Int {
    if (text.isBlank()) return 0
    var count = 0
    var inWord = false
    for (ch in text) {
      if (!ch.isWhitespace()) {
        if (!inWord) {
          count++
          inWord = true
        }
      } else {
        inWord = false
      }
    }
    return count
  }

  companion object {
    private const val PREFS_LIBRARY = "folio_library_prefs"
    private const val KEY_SAMPLES_SEEDED = "samples_seeded"
    private const val WEB_CONNECT_TIMEOUT_MS = 8_000
    private const val WEB_READ_TIMEOUT_MS = 10_000
    private const val MAX_HTML_CHARS = 1_500_000

    val SAMPLE_DOCUMENTS: List<DocumentEntity> =
      listOf(
        DocumentEntity(
          id = 1L,
          title = "The Craft of Deep Reading",
          sourceUri = "sample://deep-reading",
          fileType = DocumentFileType.EPUB,
          totalSentences = 4,
          wordCount = 50,
          lastReadIndex = 2,
        ),
        DocumentEntity(
          id = 2L,
          title = "Offline Neural Voices (Field Notes)",
          sourceUri = "sample://neural-voices",
          fileType = DocumentFileType.PDF,
          totalSentences = 4,
          wordCount = 46,
          lastReadIndex = 0,
        ),
        DocumentEntity(
          id = 3L,
          title = "Designing Calm Mobile Software",
          sourceUri = "sample://calm-software",
          fileType = DocumentFileType.WEB,
          totalSentences = 3,
          wordCount = 31,
          lastReadIndex = 1,
        ),
      )

    fun sampleProseFor(sourceUri: String): String =
      when (sourceUri) {
        "sample://deep-reading" ->
          """
          # The Craft of Deep Reading

          Listening without visual clutter turns long technical essays into calm, focused sessions.

          "Great narration leaves room to think," noted the editor during the 2026 design review.

          With on-device voice synthesis, chapters load instantaneously on flights, trains, and quiet walks.
          """.trimIndent()

        "sample://neural-voices" ->
          """
          # Offline Neural Voices

          Quantized acoustic models run smoothly within strict phone memory and thermal budgets.

          Numbers such as 24000 Hz or $19.99 are expanded into spoken words before synthesis starts.

          A subtle 5 millisecond fade at every sentence boundary keeps playback clean and pop-free.
          """.trimIndent()

        else ->
          """
          # Designing Calm Mobile Software

          Fast software starts in milliseconds because it never blocks the main thread on network checks.

          Local preferences, bookmarks, and reading positions stay private on your device.
          """.trimIndent()
      }
  }
}
