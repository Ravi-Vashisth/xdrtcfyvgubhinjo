package com.example.ui.library

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.DocumentEntity
import com.example.data.DocumentFileType
import com.example.data.DocumentSummary
import com.example.data.LibraryRepository
import com.example.engine.text.EpubAndWebExtractor
import com.example.engine.text.ExtractedPdfPage
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.LanguageAndProsodyRouter
import com.example.engine.text.OcrPageExtractor
import com.example.engine.text.PdfCleanExtractor
import com.example.engine.text.SpeechChunkCodec
import com.example.engine.text.SpokenTextNormalizer
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.UnknownServiceException
import javax.net.ssl.SSLException
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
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
data class PendingScannedPdfPrompt(
  val title: String,
  val sourceUri: String,
  val scannedPageCount: Int,
  val totalPageCount: Int,
)

@Immutable
data class LibraryUiState(
  val documents: List<DocumentSummary> = emptyList(),
  val isSimpleMode: Boolean = false,
  val isLoading: Boolean = true,
  val isImporting: Boolean = false,
  val importProgressMessage: String? = null,
  val pendingScannedPdfPrompt: PendingScannedPdfPrompt? = null,
  val statusMessage: String? = null,
)

private data class PendingScannedPdfData(
  val uri: Uri,
  val rawName: String?,
  val title: String,
  val pages: List<ExtractedPdfPage>,
  val scannedCount: Int,
)

private data class ImportUiSnapshot(
  val isImporting: Boolean,
  val importProgressMessage: String?,
  val pendingPrompt: PendingScannedPdfPrompt?,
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
        context = appContext,
      )
    seedSampleDocumentsIfEmpty()
  }

  private val simpleMode = MutableStateFlow(false)
  private val isImporting = MutableStateFlow(false)
  private val importProgressMessage = MutableStateFlow<String?>(null)
  private val pendingScannedPdfPrompt = MutableStateFlow<PendingScannedPdfPrompt?>(null)
  private val statusMessage = MutableStateFlow<String?>(null)
  private val seedingCompleted = MutableStateFlow(false)

  private var activeImportJob: Job? = null
  private var pendingScannedPdf: PendingScannedPdfData? = null

  private val importSnapshot =
    combine(isImporting, importProgressMessage, pendingScannedPdfPrompt) { importing, progress, prompt ->
      ImportUiSnapshot(
        isImporting = importing,
        importProgressMessage = progress,
        pendingPrompt = prompt,
      )
    }

  val uiState: StateFlow<LibraryUiState> =
    combine(
        repository.allDocumentSummaries.catch { error ->
          Log.e(TAG, "Failed to observe library documents", error)
          statusMessage.value =
            "Unable to load library: ${error.localizedMessage ?: "database error"}"
          emit(emptyList())
        },
        simpleMode,
        importSnapshot,
        statusMessage,
        seedingCompleted,
      ) { docs, isSimple, importState, status, seeded ->
        LibraryUiState(
          documents = docs,
          isSimpleMode = isSimple,
          isLoading = !seeded && docs.isEmpty(),
          isImporting = importState.isImporting,
          importProgressMessage = importState.importProgressMessage,
          pendingScannedPdfPrompt = importState.pendingPrompt,
          statusMessage = status,
        )
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LibraryUiState(documents = emptyList(), isLoading = true),
      )

  private fun seedSampleDocumentsIfEmpty() {
    viewModelScope.launch(Dispatchers.IO) {
      try {
        val prefs = appContext.getSharedPreferences(PREFS_LIBRARY, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_SAMPLES_SEEDED, false)) {
          val existing = repository.allDocumentSummaries.first()
          if (existing.isEmpty()) {
            for (sample in SAMPLE_DOCUMENTS) {
              repository.upsertDocument(sample)
            }
          }
          prefs.edit().putBoolean(KEY_SAMPLES_SEEDED, true).apply()
        }
      } catch (error: Throwable) {
        Log.e(TAG, "Failed to seed starter library documents", error)
      } finally {
        seedingCompleted.value = true
      }
    }
  }

  fun onToggleSimpleMode() {
    simpleMode.value = !simpleMode.value
  }

  fun setSimpleMode(enabled: Boolean) {
    simpleMode.value = enabled
  }

  fun onDeleteDocument(documentId: Long) {
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        repository.deleteDocument(documentId)
      }.onFailure { error ->
        Log.e(TAG, "Failed to delete document $documentId", error)
        statusMessage.value = error.message ?: "Unable to delete document"
      }
    }
  }

  fun onOpenDocument(documentId: Long) {
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        val existing = repository.getDocumentById(documentId) ?: return@launch
        repository.updateProgress(documentId, existing.lastReadIndex)
      }
    }
  }

  suspend fun getPreviewLine(documentId: Long, sentenceIndex: Int): String =
    withContext(Dispatchers.IO) {
      runCatching {
        val doc = repository.getDocumentById(documentId) ?: return@withContext ""
        doc.cleanedSentences
          ?.lineSequence()
          ?.filter { it.isNotEmpty() }
          ?.drop(sentenceIndex.coerceAtLeast(0))
          ?.firstOrNull()
          ?.let { SpeechChunkCodec.decode(it).firstOrNull()?.text }
          .orEmpty()
      }.getOrDefault("")
    }

  fun onCancelActiveImport() {
    activeImportJob?.cancel()
    activeImportJob = null
    isImporting.value = false
    importProgressMessage.value = null
    statusMessage.value = "Import cancelled"
  }

  fun onCancelScannedPdfPrompt() {
    pendingScannedPdf = null
    pendingScannedPdfPrompt.value = null
  }

  fun onConfirmScannedPdfOcr(limitToFirst50: Boolean) {
    val pending = pendingScannedPdf ?: return
    pendingScannedPdf = null
    pendingScannedPdfPrompt.value = null

    activeImportJob?.cancel()
    activeImportJob =
      viewModelScope.launch {
        isImporting.value = true
        importProgressMessage.value = "Preparing scanned pages…"
        try {
          withContext(Dispatchers.IO) {
            val maxPages = if (limitToFirst50) SCANNED_PDF_PARTIAL_LIMIT else null
            val ocrPages =
              PdfCleanExtractor.runOcrOnScannedPages(
                context = appContext,
                uri = pending.uri,
                pages = pending.pages,
                maxPagesToOcr = maxPages,
                onOcrProgress = { current, total ->
                  importProgressMessage.value = "Scanning page $current of $total…"
                },
              )
            val extractedText = ocrPages.joinToString("\n\n") { it.text }
            persistImportedFileDocument(
              uri = pending.uri,
              rawName = pending.rawName,
              resolvedType = DocumentFileType.PDF,
              extractedText = extractedText,
            )
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (error: Throwable) {
          statusMessage.value = error.message ?: "Unable to scan PDF pages"
        } finally {
          isImporting.value = false
          importProgressMessage.value = null
          activeImportJob = null
        }
      }
  }

  fun onImportDocumentUri(uri: Uri, fileType: DocumentFileType? = null) {
    activeImportJob?.cancel()
    activeImportJob =
      viewModelScope.launch {
        isImporting.value = true
        importProgressMessage.value = "Opening document…"
        try {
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

            when (resolvedType) {
              DocumentFileType.PDF -> {
                importProgressMessage.value = "Reading PDF pages…"
                val pages = PdfCleanExtractor.extractPages(context = appContext, uri = uri)
                val scannedCount = pages.count { it.isScannedImage }
                if (scannedCount > SCANNED_PDF_PROMPT_THRESHOLD) {
                  val title = cleanDocumentTitle(rawName, DocumentFileType.PDF) ?: "Scanned PDF"
                  pendingScannedPdf =
                    PendingScannedPdfData(
                      uri = uri,
                      rawName = rawName,
                      title = title,
                      pages = pages,
                      scannedCount = scannedCount,
                    )
                  pendingScannedPdfPrompt.value =
                    PendingScannedPdfPrompt(
                      title = title,
                      sourceUri = uri.toString(),
                      scannedPageCount = scannedCount,
                      totalPageCount = pages.size,
                    )
                  return@withContext
                }
                val finalPages =
                  if (scannedCount > 0) {
                    PdfCleanExtractor.runOcrOnScannedPages(
                      context = appContext,
                      uri = uri,
                      pages = pages,
                      onOcrProgress = { current, total ->
                        importProgressMessage.value = "Scanning page $current of $total…"
                      },
                    )
                  } else {
                    pages
                  }
                val extractedText = finalPages.joinToString("\n\n") { it.text }
                persistImportedFileDocument(
                  uri = uri,
                  rawName = rawName,
                  resolvedType = DocumentFileType.PDF,
                  extractedText = extractedText,
                )
              }

              DocumentFileType.EPUB -> {
                importProgressMessage.value = "Reading EPUB chapters…"
                val extractedText =
                  appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    EpubAndWebExtractor.parseEpub(stream).joinToString("\n\n")
                  }.orEmpty()
                persistImportedFileDocument(
                  uri = uri,
                  rawName = rawName,
                  resolvedType = DocumentFileType.EPUB,
                  extractedText = extractedText,
                )
              }

              else -> throw IllegalStateException("Unsupported document type")
            }
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (error: Throwable) {
          statusMessage.value = error.message ?: "Unable to import document"
        } finally {
          isImporting.value = false
          importProgressMessage.value = null
          activeImportJob = null
        }
      }
  }

  private suspend fun persistImportedFileDocument(
    uri: Uri,
    rawName: String?,
    resolvedType: DocumentFileType,
    extractedText: String,
  ) {
    val nonBlankText =
      requireNonBlankExtractedText(
        text = extractedText,
        errorMessage = "No readable text found in this document",
      )
    if (nonBlankText.length > PdfCleanExtractor.MAX_EXTRACTED_TEXT_CHARS) {
      throw IllegalStateException("This document exceeds the 15 MB text limit.")
    }

    importProgressMessage.value = "Preparing chapters for audio…"
    val preparedText =
      if (HindiDevanagariG2p.containsDevanagari(nonBlankText)) {
        SpokenTextNormalizer.cleanForSystemTts(nonBlankText)
      } else {
        SpokenTextNormalizer.normalize(nonBlankText)
      }
    val chunks = LanguageAndProsodyRouter.route(preparedText)
    if (chunks.isEmpty()) {
      throw IllegalStateException("No readable text found in this document")
    }
    val encodedSentences = SpeechChunkCodec.encode(chunks)
    val wordCount = countWords(nonBlankText)
    val headingTitle = extractLeadingHeadingTitle(nonBlankText)
    val cleanFileTitle = cleanDocumentTitle(rawName, resolvedType)
    val title = cleanFileTitle ?: headingTitle ?: "Untitled ${resolvedType.name}"

    repository.upsertDocument(
      DocumentEntity(
        title = title,
        sourceUri = uri.toString(),
        fileType = resolvedType,
        totalSentences = chunks.size,
        wordCount = wordCount,
        cachedText = nonBlankText,
        cleanedSentences = encodedSentences.ifEmpty { null },
      ),
    )

    val estMin = (wordCount / 150f).roundToInt().coerceAtLeast(1)
    statusMessage.value = "Imported \"$title\" (~$estMin min)"
  }

  fun onImportWebArticle(rawInput: String) {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) {
      statusMessage.value = "Please paste a web URL or article link"
      return
    }

    val normalizedUrl = EpubAndWebExtractor.normalizeWebArticleUrl(trimmed)

    activeImportJob?.cancel()
    activeImportJob =
      viewModelScope.launch {
        isImporting.value = true
        importProgressMessage.value = "Fetching web article…"
        try {
          withContext(Dispatchers.IO) {
            val fetched = fetchWebHtml(normalizedUrl)
            val html = fetched.html
            val finalUrl = fetched.finalUrl
            val extractedText =
              if (html.isNotBlank()) {
                EpubAndWebExtractor.parseWebUrl(html = html, baseUrl = finalUrl)
              } else {
                ""
              }
            val finalText =
              requireNonBlankExtractedText(
                text = extractedText,
                errorMessage = "Unable to extract readable article text from this link",
              )

            val fallbackTitle = deriveTitleFromUrl(finalUrl)
            val articleTitle = extractLeadingHeadingTitle(finalText) ?: fallbackTitle

            val preparedText =
              if (HindiDevanagariG2p.containsDevanagari(finalText)) {
                SpokenTextNormalizer.cleanForSystemTts(finalText)
              } else {
                SpokenTextNormalizer.normalize(finalText)
              }
            val chunks = LanguageAndProsodyRouter.route(preparedText)
            if (chunks.isEmpty()) {
              throw IllegalStateException("Unable to extract readable article text from this link")
            }
            val encodedSentences = SpeechChunkCodec.encode(chunks)
            val wordCount = countWords(finalText)

            repository.upsertDocument(
              DocumentEntity(
                title = articleTitle,
                sourceUri = finalUrl,
                fileType = DocumentFileType.WEB,
                totalSentences = chunks.size,
                wordCount = wordCount,
                cachedText = finalText,
                cleanedSentences = encodedSentences.ifEmpty { null },
              ),
            )

            val estMin = (wordCount / 150f).roundToInt().coerceAtLeast(1)
            statusMessage.value = "Saved \"$articleTitle\" (~$estMin min)"
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (error: Throwable) {
          statusMessage.value = error.message ?: "Unable to fetch web article"
        } finally {
          isImporting.value = false
          importProgressMessage.value = null
          activeImportJob = null
        }
      }
  }

  fun onImportPlainText(rawText: String, suggestedTitle: String? = null) {
    val cleaned = rawText.trim()
    if (cleaned.isEmpty()) {
      statusMessage.value = "Shared note is empty"
      return
    }
    viewModelScope.launch {
      isImporting.value = true
      importProgressMessage.value = "Saving note…"
      try {
        withContext(Dispatchers.IO) {
          val saved =
            persistTextDocument(
              rawText = cleaned,
              fileType = DocumentFileType.NOTE,
              sourceUri = "note://${System.currentTimeMillis()}",
              fallbackTitle = suggestedTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "Shared Note",
              readingStyle = "AUTO",
            )
          val estMin = (saved.wordCount / 150f).roundToInt().coerceAtLeast(1)
          statusMessage.value = "Saved \"${saved.title}\" (~$estMin min)"
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (error: Throwable) {
        statusMessage.value = error.message ?: "Unable to save shared text"
      } finally {
        isImporting.value = false
        importProgressMessage.value = null
      }
    }
  }

  /**
   * Persists camera OCR text directly into Room as a [DocumentFileType.OCR] record so scans
   * appear in the Library, survive leaving Reader, and support persistent bookmarks.
   */
  suspend fun saveCameraScanDocument(
    extractedText: String,
    defaultReadingStyle: String = "AUTO",
  ): DocumentEntity? =
    withContext(Dispatchers.IO) {
      val cleaned = extractedText.trim()
      if (cleaned.isEmpty()) return@withContext null
      persistTextDocument(
        rawText = cleaned,
        fileType = DocumentFileType.OCR,
        sourceUri = "ocr://${System.currentTimeMillis()}",
        fallbackTitle = "Scanned Page",
        readingStyle = defaultReadingStyle,
      )
    }

  /**
   * Imports one or more image URIs (from Photo Picker or Share sheet) offline in exact order,
   * stitching extracted text into a single [DocumentFileType.OCR] document with progress & cancel.
   */
  fun onImportImageUris(
    uris: List<Uri>,
    titleHint: String? = null,
    script: OcrPageExtractor.OcrScript = OcrPageExtractor.OcrScript.AUTO_HINDI_EN,
    defaultReadingStyle: String = "AUTO",
    onCompleted: ((DocumentEntity) -> Unit)? = null,
  ) {
    if (uris.isEmpty()) return
    activeImportJob?.cancel()
    lateinit var currentJob: Job
    currentJob =
      viewModelScope.launch {
        isImporting.value = true
        importProgressMessage.value = "Scanning image 1 of ${uris.size}…"
        try {
          val saved =
            withContext(Dispatchers.IO) {
              val pageTexts = ArrayList<String>(uris.size)
              OcrPageExtractor().use { extractor ->
                uris.forEachIndexed { index, uri ->
                  coroutineContext.ensureActive()
                  importProgressMessage.value = "Scanning image ${index + 1} of ${uris.size}…"
                  val text =
                    try {
                      extractor.extractTextFromImageUri(
                        context = appContext,
                        uri = uri,
                        script = script,
                      )
                    } catch (ce: CancellationException) {
                      throw ce
                    } catch (error: Throwable) {
                      Log.w(TAG, "Skipping unreadable image #${index + 1}", error)
                      ""
                    }
                  if (text.isNotBlank()) {
                    pageTexts.add(text)
                  }
                }
              }
              val combined = OcrPageExtractor.stitchOcrPages(pageTexts)
              if (combined.isBlank()) {
                return@withContext null
              }
              val fallbackTitle =
                titleHint?.trim()?.takeIf { it.isNotEmpty() }
                  ?: if (uris.size == 1) "Scanned Page" else "Scanned Pages (${uris.size})"
              persistTextDocument(
                rawText = combined,
                fileType = DocumentFileType.OCR,
                sourceUri = "ocr://${System.currentTimeMillis()}",
                fallbackTitle = fallbackTitle,
                readingStyle = defaultReadingStyle,
              )
            }
          if (saved == null) {
            statusMessage.value = "No readable text found in selected image(s)."
          } else {
            val estMin = (saved.wordCount / 150f).roundToInt().coerceAtLeast(1)
            statusMessage.value = "Saved \"${saved.title}\" (~$estMin min)"
            onCompleted?.invoke(saved)
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (error: Throwable) {
          statusMessage.value = error.message ?: "Unable to scan selected images"
        } finally {
          if (activeImportJob === currentJob) {
            isImporting.value = false
            importProgressMessage.value = null
            activeImportJob = null
          }
        }
      }
    activeImportJob = currentJob
  }

  private suspend fun persistTextDocument(
    rawText: String,
    fileType: DocumentFileType,
    sourceUri: String,
    fallbackTitle: String,
    readingStyle: String,
  ): DocumentEntity {
    val preparedText =
      if (HindiDevanagariG2p.containsDevanagari(rawText)) {
        SpokenTextNormalizer.cleanForSystemTts(rawText)
      } else {
        SpokenTextNormalizer.normalize(rawText)
      }
    val chunks = LanguageAndProsodyRouter.route(preparedText)
    val encodedSentences = SpeechChunkCodec.encode(chunks)
    val wordCount = countWords(rawText)
    val title =
      extractLeadingHeadingTitle(rawText)
        ?: deriveTitleFromFirstLine(rawText)
        ?: fallbackTitle

    val entity =
      DocumentEntity(
        title = title,
        sourceUri = sourceUri,
        fileType = fileType,
        totalSentences = chunks.size.coerceAtLeast(1),
        wordCount = wordCount,
        cachedText = rawText,
        cleanedSentences = encodedSentences.ifEmpty { null },
        readingStyle = readingStyle,
      )
    val id = repository.upsertDocument(entity)
    return entity.copy(id = id)
  }

  private fun deriveTitleFromFirstLine(text: String): String? {
    val line =
      text.lineSequence()
        .map { it.trim().trimStart('#').trim() }
        .firstOrNull { it.isNotEmpty() }
        ?: return null
    return if (line.length <= 48) line else line.take(48).substringBeforeLast(' ').ifBlank { line.take(48) } + "…"
  }

  fun clearStatusMessage() {
    statusMessage.value = null
  }

  private data class FetchedWebPage(
    val finalUrl: String,
    val html: String,
  )

  private fun fetchWebHtml(urlString: String): FetchedWebPage {
    var currentUrl = EpubAndWebExtractor.validatePublicWebUrl(urlString)
    for (hop in 0..MAX_WEB_REDIRECTS) {
      val connection = (currentUrl.openConnection() as? HttpURLConnection)
        ?: return FetchedWebPage(currentUrl.toString(), "")
      try {
        connection.connectTimeout = WEB_CONNECT_TIMEOUT_MS
        connection.readTimeout = WEB_READ_TIMEOUT_MS
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("User-Agent", "FolioVoice/1.0 (Offline Reader)")
        val code =
          try {
            connection.responseCode
          } catch (e: SSLException) {
            throw IllegalStateException(
              "This site rejected a secure HTTPS connection and cannot be imported.",
              e,
            )
          } catch (e: UnknownServiceException) {
            throw IllegalStateException(
              "Insecure HTTP connections are blocked; this site must support HTTPS.",
              e,
            )
          } catch (e: ConnectException) {
            throw IllegalStateException(
              "Unable to connect securely over HTTPS. This site may not support HTTPS.",
              e,
            )
          }
        if (code in REDIRECT_CODES) {
          if (hop == MAX_WEB_REDIRECTS) {
            throw IllegalStateException("Too many redirects while loading web link")
          }
          val location = connection.getHeaderField("Location")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("Web redirect missing Location header")
          val nextUrl = URL(currentUrl, location)
          if (nextUrl.protocol.equals("http", ignoreCase = true)) {
            throw IllegalStateException(
              "This site redirected to an insecure HTTP page, which is blocked.",
            )
          }
          currentUrl = EpubAndWebExtractor.validatePublicWebUrl(nextUrl.toString())
          continue
        }
        if (code !in 200..299) {
          throw IllegalStateException("Web page returned HTTP $code")
        }
        val html =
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
        return FetchedWebPage(currentUrl.toString(), html)
      } finally {
        connection.disconnect()
      }
    }
    throw IllegalStateException("Too many redirects while loading web link")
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
    private const val TAG = "LibraryViewModel"
    private const val PREFS_LIBRARY = "folio_library_prefs"
    private const val KEY_SAMPLES_SEEDED = "samples_seeded"
    private const val WEB_CONNECT_TIMEOUT_MS = 8_000
    private const val WEB_READ_TIMEOUT_MS = 10_000
    const val MAX_HTML_CHARS = 2_500_000
    const val SCANNED_PDF_PROMPT_THRESHOLD = 25
    const val SCANNED_PDF_PARTIAL_LIMIT = 50
    private const val MAX_WEB_REDIRECTS = 5
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    internal fun requireNonBlankExtractedText(text: String, errorMessage: String): String {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) {
        throw IllegalStateException(errorMessage)
      }
      return trimmed
    }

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

    val SAMPLE_SUMMARIES: List<DocumentSummary> =
      SAMPLE_DOCUMENTS.map { doc ->
        DocumentSummary(
          id = doc.id,
          title = doc.title,
          sourceUri = doc.sourceUri,
          fileType = doc.fileType,
          totalSentences = doc.totalSentences,
          wordCount = doc.wordCount,
          lastReadIndex = doc.lastReadIndex,
          lastReadTimestamp = doc.lastReadTimestamp,
          topCropFraction = doc.topCropFraction,
          bottomCropFraction = doc.bottomCropFraction,
          readingStyle = doc.readingStyle,
          speakerId = doc.speakerId,
          playbackSpeed = doc.playbackSpeed,
          isFullCastEnabled = doc.isFullCastEnabled,
          castVoiceConfig = doc.castVoiceConfig,
        )
      }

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
