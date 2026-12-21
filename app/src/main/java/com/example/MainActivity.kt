package com.example

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.AppDatabase
import com.example.data.DocumentEntity
import com.example.data.DocumentFileType
import com.example.data.DocumentSummary
import com.example.data.LibraryRepository
import com.example.data.ReaderPreferences
import com.example.data.ReaderPrefs
import com.example.engine.text.CastVoiceConfig
import com.example.engine.text.EpubAndWebExtractor
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.LanguageAndProsodyRouter
import com.example.engine.text.PdfCleanExtractor
import com.example.engine.text.ReadingStyle
import com.example.engine.text.SpeechChunk
import com.example.engine.text.SpeechChunkCodec
import com.example.engine.text.SpokenTextNormalizer
import com.example.engine.text.VoiceRole
import com.example.ui.library.LibraryScreen
import com.example.ui.library.LibraryViewModel
import com.example.ui.library.MiniPlayerState
import com.example.ui.ocr.CameraScanScreen
import com.example.ui.reader.ReaderPlayerScreen
import com.example.ui.reader.ReaderPlayerViewModel
import com.example.ui.settings.SettingsPaywallScreen
import com.example.ui.theme.ReaderTheme
import com.example.ui.theme.ThemeState
import com.example.ui.voices.VoicePackScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface IncomingSource {
  data class DocumentUri(val uri: Uri, val fileType: DocumentFileType? = null) : IncomingSource
  data class WebLink(val url: String) : IncomingSource
  data class PlainText(val text: String, val subject: String? = null) : IncomingSource
}

internal fun classifySharedText(rawText: String, subject: String? = null): IncomingSource? {
  val trimmed = rawText.trim()
  if (trimmed.isEmpty()) return null
  val httpUrl = extractFirstHttpUrl(trimmed)
  return if (httpUrl != null && (trimmed.equals(httpUrl, ignoreCase = true) || trimmed.length <= 240)) {
    IncomingSource.WebLink(httpUrl)
  } else {
    IncomingSource.PlainText(text = trimmed, subject = subject?.trim()?.takeIf { it.isNotEmpty() })
  }
}

private val sharedHttpUrlRegex = Regex("""https?://[^\s<>()\[\]"']+""", RegexOption.IGNORE_CASE)
private val trailingUrlPunctRegex = Regex("""[.,;:!?]+$""")

internal fun extractFirstHttpUrl(text: String): String? {
  val match = sharedHttpUrlRegex.find(text) ?: return null
  return match.value.replace(trailingUrlPunctRegex, "").takeIf { it.length > "http://x".length }
}

private sealed interface AppScreen {
  data object Library : AppScreen
  data class Reader(
    val documentId: Long?,
    val title: String,
    val chunks: List<SpeechChunk>,
    val initialSentenceIndex: Int = 0,
    val readingStyle: ReadingStyle = ReadingStyle.AUTO,
    val speakerId: Int? = null,
    val playbackSpeed: Float = 1.0f,
    val isFullCastEnabled: Boolean = false,
    val castConfig: CastVoiceConfig = CastVoiceConfig(),
    val openingText: String = "",
  ) : AppScreen
  data object CameraScan : AppScreen
  data object VoicePacks : AppScreen
  data object Settings : AppScreen
}

class MainActivity : ComponentActivity() {

  private val incomingSource = MutableStateFlow<IncomingSource?>(null)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    runCatching { enableEdgeToEdge() }
    extractIncomingSource(intent)?.let { incomingSource.value = it }

    val readerPrefs = (application as ReaderApplication).readerPreferences
    // Emit null until DataStore completes its initial disk read so we never flash or overwrite the saved theme.
    val persistedPrefs =
      readerPrefs.prefsFlow.stateIn(
        scope = lifecycleScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
      )

    setContent {
      val source by incomingSource.collectAsStateWithLifecycle()
      val loadedPrefs by persistedPrefs.collectAsStateWithLifecycle()
      val prefs = loadedPrefs ?: return@setContent

      val themeState =
        remember(readerPrefs) {
          ThemeState(
            initialMode = prefs.selectedTheme,
            initialSimpleMode = prefs.simpleLargeMode,
            initialFontScale = prefs.fontScale,
            initialLineSpacing = prefs.lineSpacing,
            initialDefaultReadingStyle = prefs.defaultReadingStyle,
            onPersistThemeMode = { mode ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setThemeMode(mode) }
            },
            onPersistSimpleMode = { enabled ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setSimpleLargeMode(enabled) }
            },
            onPersistFontScale = { scale ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setFontScale(scale) }
            },
            onPersistLineSpacing = { spacing ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setLineSpacing(spacing) }
            },
            onPersistDefaultReadingStyle = { styleName ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setDefaultReadingStyle(styleName) }
            },
          )
        }

      LaunchedEffect(prefs) {
        themeState.applyPersisted(
          newMode = prefs.selectedTheme,
          newSimpleMode = prefs.simpleLargeMode,
          newFontScale = prefs.fontScale,
          newLineSpacing = prefs.lineSpacing,
          newDefaultReadingStyle = prefs.defaultReadingStyle,
        )
      }

      ReaderTheme(themeState = themeState) {
        Surface(
          modifier = Modifier.fillMaxSize(),
          color = MaterialTheme.colorScheme.background,
        ) {
          FolioVoiceAppShell(
            incomingSource = source,
            persistedPrefs = prefs,
            onConsumeIncomingSource = { incomingSource.value = null },
          )
        }
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    extractIncomingSource(intent)?.let { incomingSource.value = it }
  }

  private fun extractIncomingSource(intent: Intent?): IncomingSource? {
    if (intent == null) return null
    return when (intent.action) {
      Intent.ACTION_VIEW -> {
        val data = intent.data ?: return null
        when {
          intent.type == "application/epub+zip" ->
            IncomingSource.DocumentUri(data, DocumentFileType.EPUB)
          intent.type == "application/pdf" || data.scheme in setOf("content", "file") ->
            IncomingSource.DocumentUri(data, detectDocumentFileType(intent.type, data))
          data.scheme in setOf("http", "https") -> IncomingSource.WebLink(data.toString())
          else -> null
        }
      }
      Intent.ACTION_SEND -> {
        when (intent.type) {
          "application/epub+zip" ->
            extractStreamUri(intent)?.let { IncomingSource.DocumentUri(it, DocumentFileType.EPUB) }
          "application/pdf" ->
            extractStreamUri(intent)?.let { IncomingSource.DocumentUri(it, DocumentFileType.PDF) }
          "text/plain" ->
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { shared ->
              classifySharedText(
                rawText = shared,
                subject = intent.getStringExtra(Intent.EXTRA_SUBJECT),
              )
            }
          else -> null
        }
      }
      else -> null
    }
  }

  private fun detectDocumentFileType(mimeType: String?, uri: Uri): DocumentFileType? {
    val mime = mimeType.orEmpty()
    val path = uri.lastPathSegment.orEmpty()
    return when {
      mime.contains("epub", ignoreCase = true) || path.endsWith(".epub", ignoreCase = true) ->
        DocumentFileType.EPUB
      mime.contains("pdf", ignoreCase = true) || path.endsWith(".pdf", ignoreCase = true) ->
        DocumentFileType.PDF
      else -> null
    }
  }

  private fun extractStreamUri(intent: Intent): Uri? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    } else {
      @Suppress("DEPRECATION")
      intent.getParcelableExtra(Intent.EXTRA_STREAM)
    }
}

@Composable
private fun FolioVoiceAppShell(
  incomingSource: IncomingSource?,
  persistedPrefs: ReaderPrefs,
  onConsumeIncomingSource: () -> Unit,
) {
  val context = LocalContext.current
  val app = context.applicationContext as? ReaderApplication
  val application = context.applicationContext as Application
  val viewModelFactory =
    remember(application) { ViewModelProvider.AndroidViewModelFactory.getInstance(application) }
  val coroutineScope = rememberCoroutineScope()
  val libraryViewModel: LibraryViewModel = viewModel(factory = viewModelFactory)
  val libraryUiState by libraryViewModel.uiState.collectAsStateWithLifecycle()
  val readerViewModel: ReaderPlayerViewModel = viewModel(factory = viewModelFactory)
  val readerUiState by readerViewModel.uiState.collectAsStateWithLifecycle()

  var currentScreen by remember { mutableStateOf<AppScreen>(AppScreen.Library) }

  val coldRestoreDoc =
    remember(
      readerUiState.sentencesList,
      persistedPrefs.lastActiveDocumentId,
      libraryUiState.documents,
    ) {
      if (readerUiState.sentencesList.isNotEmpty()) {
        null
      } else {
        persistedPrefs.lastActiveDocumentId?.let { lastId ->
          libraryUiState.documents.firstOrNull { it.id == lastId }
        }
      }
    }

  var coldRestorePreviewLine by remember { mutableStateOf("") }
  LaunchedEffect(coldRestoreDoc?.id, coldRestoreDoc?.lastReadIndex) {
    coldRestorePreviewLine =
      if (coldRestoreDoc != null) {
        libraryViewModel.getPreviewLine(coldRestoreDoc.id, coldRestoreDoc.lastReadIndex)
      } else {
        ""
      }
  }

  val miniPlayerState =
    remember(
      readerUiState,
      coldRestoreDoc,
      coldRestorePreviewLine,
      persistedPrefs.lastActiveDocumentId,
    ) {
      when {
        readerUiState.sentencesList.isNotEmpty() &&
          (readerUiState.isPlaying ||
            readerUiState.isBuffering ||
            readerUiState.currentSentenceIndex > 0 ||
            persistedPrefs.lastActiveDocumentId == readerUiState.documentId) -> {
          val total = readerUiState.sentencesList.size.toFloat()
          val fraction =
            if (total > 0f) {
              (readerUiState.currentSentenceIndex.toFloat() / total).coerceIn(0f, 1f)
            } else 0f
          MiniPlayerState(
            title = readerUiState.documentTitle.ifBlank { "Folio Voice" },
            currentSentenceText =
              readerUiState.sentencesList
                .getOrNull(readerUiState.currentSentenceIndex)
                ?.text
                .orEmpty(),
            isPlaying = readerUiState.isPlaying,
            isBuffering = readerUiState.isBuffering,
            progressFraction = fraction,
            onPlayPause = { readerViewModel.onPlayPauseClicked() },
            onOpenReader = {
              currentScreen =
                AppScreen.Reader(
                  documentId = readerUiState.documentId,
                  title = readerUiState.documentTitle,
                  chunks = readerUiState.sentencesList,
                  initialSentenceIndex = readerUiState.currentSentenceIndex,
                  readingStyle = readerUiState.selectedReadingStyle,
                  speakerId = readerUiState.manualSpeakerId,
                  playbackSpeed = readerUiState.playbackSpeed,
                  isFullCastEnabled = readerUiState.isFullCastEnabled,
                  castConfig = readerUiState.castConfig,
                )
            },
          )
        }

        coldRestoreDoc != null -> {
          val total = coldRestoreDoc.totalSentences.coerceAtLeast(1).toFloat()
          val fraction = (coldRestoreDoc.lastReadIndex.toFloat() / total).coerceIn(0f, 1f)
          val savedStyle = ReadingStyle.fromNameOrAuto(coldRestoreDoc.readingStyle)
          val savedCast = CastVoiceConfig.fromStorageString(coldRestoreDoc.castVoiceConfig)
          MiniPlayerState(
            title = coldRestoreDoc.title.ifBlank { "Folio Voice" },
            currentSentenceText = coldRestorePreviewLine,
            isPlaying = false,
            isBuffering = false,
            progressFraction = fraction,
            onPlayPause = { readerViewModel.openDocumentById(coldRestoreDoc.id, autoPlay = true) },
            onOpenReader = {
              readerViewModel.openDocumentById(coldRestoreDoc.id)
              currentScreen =
                AppScreen.Reader(
                  documentId = coldRestoreDoc.id,
                  title = coldRestoreDoc.title,
                  chunks = emptyList(),
                  initialSentenceIndex = coldRestoreDoc.lastReadIndex,
                  readingStyle = savedStyle,
                  speakerId = coldRestoreDoc.speakerId,
                  playbackSpeed = coldRestoreDoc.playbackSpeed,
                  isFullCastEnabled = coldRestoreDoc.isFullCastEnabled,
                  castConfig = savedCast,
                )
            },
          )
        }

        else -> null
      }
    }

  val (todayListeningSeconds, activeStreakDays) =
    remember(persistedPrefs.dailyListeningSeconds, persistedPrefs.streakDays, persistedPrefs.lastActiveEpochDay) {
      ReaderPreferences.resolveTodayStreak(persistedPrefs)
    }

  LaunchedEffect(incomingSource) {
    when (incomingSource) {
      is IncomingSource.DocumentUri -> {
        libraryViewModel.onImportDocumentUri(incomingSource.uri, incomingSource.fileType)
        onConsumeIncomingSource()
      }
      is IncomingSource.WebLink -> {
        libraryViewModel.onImportWebArticle(incomingSource.url)
        onConsumeIncomingSource()
      }
      is IncomingSource.PlainText -> {
        libraryViewModel.onImportPlainText(incomingSource.text, incomingSource.subject)
        onConsumeIncomingSource()
      }
      null -> Unit
    }
  }

  when (val screen = currentScreen) {
    AppScreen.Library -> {
      LibraryScreen(
        viewModel = libraryViewModel,
        miniPlayerState = miniPlayerState,
        dailyListeningSeconds = todayListeningSeconds,
        streakDays = activeStreakDays,
        onOpenDocument = { doc ->
          coroutineScope.launch {
            val loaded = loadDocumentChunks(context, doc)
            if (loaded.chunks.isEmpty()) {
              readerViewModel.stopAndReleaseSession()
              return@launch
            }
            val savedStyle =
              if (doc.readingStyle.equals("AUTO", ignoreCase = true) &&
                !persistedPrefs.defaultReadingStyle.equals("AUTO", ignoreCase = true)
              ) {
                ReadingStyle.fromNameOrAuto(persistedPrefs.defaultReadingStyle)
              } else {
                ReadingStyle.fromNameOrAuto(doc.readingStyle)
              }
            val castCfg = CastVoiceConfig.fromStorageString(doc.castVoiceConfig)
            readerViewModel.openBook(
              title = doc.title,
              sentences = loaded.chunks,
              documentId = doc.id,
              initialSentenceIndex = doc.lastReadIndex,
              topCropFraction = doc.topCropFraction,
              bottomCropFraction = doc.bottomCropFraction,
              readingStyle = savedStyle,
              speakerId = doc.speakerId,
              playbackSpeed = doc.playbackSpeed,
              isFullCastEnabled = doc.isFullCastEnabled,
              castConfig = castCfg,
              openingText = loaded.openingText,
            )
            currentScreen =
              AppScreen.Reader(
                documentId = doc.id,
                title = doc.title,
                chunks = loaded.chunks,
                initialSentenceIndex = doc.lastReadIndex,
                readingStyle = savedStyle,
                speakerId = doc.speakerId,
                playbackSpeed = doc.playbackSpeed,
                isFullCastEnabled = doc.isFullCastEnabled,
                castConfig = castCfg,
                openingText = loaded.openingText,
              )
          }
        },
        onCameraScanRequested = { currentScreen = AppScreen.CameraScan },
        onOpenVoicePacks = { currentScreen = AppScreen.VoicePacks },
        onOpenSettings = { currentScreen = AppScreen.Settings },
        modifier = Modifier.fillMaxSize(),
      )
    }

    is AppScreen.Reader -> {
      LaunchedEffect(screen.documentId, screen.title, screen.chunks) {
        if (screen.chunks.isEmpty() && screen.documentId != null) {
          readerViewModel.openDocumentById(screen.documentId)
        } else {
          readerViewModel.loadDocument(
            title = screen.title,
            sentences = screen.chunks,
            documentId = screen.documentId,
            initialSentenceIndex = screen.initialSentenceIndex,
            readingStyle = screen.readingStyle,
            speakerId = screen.speakerId,
            playbackSpeed = screen.playbackSpeed,
            isFullCastEnabled = screen.isFullCastEnabled,
            castConfig = screen.castConfig,
            openingText = screen.openingText,
          )
        }
      }
      ReaderPlayerScreen(
        viewModel = readerViewModel,
        onNavigateBack = { currentScreen = AppScreen.Library },
        modifier = Modifier.fillMaxSize(),
      )
    }

    AppScreen.CameraScan -> {
      CameraScanScreen(
        onTextExtracted = { extracted ->
          coroutineScope.launch {
            val savedDoc =
              libraryViewModel.saveCameraScanDocument(
                extractedText = extracted,
                defaultReadingStyle = persistedPrefs.defaultReadingStyle,
              )
            val defaultStyle = ReadingStyle.fromNameOrAuto(persistedPrefs.defaultReadingStyle)
            val chunks =
              savedDoc?.cleanedSentences
                ?.takeIf { it.isNotBlank() }
                ?.let { SpeechChunkCodec.decode(it) }
                .orEmpty()
                .ifEmpty {
                  val prepared =
                    if (HindiDevanagariG2p.containsDevanagari(extracted)) {
                      SpokenTextNormalizer.cleanForSystemTts(extracted)
                    } else {
                      SpokenTextNormalizer.normalize(extracted)
                    }
                  LanguageAndProsodyRouter.route(prepared)
                }
            val title = savedDoc?.title ?: "Scanned Page"
            val docId = savedDoc?.id
            val opening = extracted.take(1500)
            readerViewModel.openBook(
              title = title,
              sentences = chunks,
              documentId = docId,
              readingStyle = defaultStyle,
              openingText = opening,
            )
            currentScreen =
              AppScreen.Reader(
                documentId = docId,
                title = title,
                chunks = chunks,
                readingStyle = defaultStyle,
                openingText = opening,
              )
          }
        },
        onNavigateBack = { currentScreen = AppScreen.Library },
        modifier = Modifier.fillMaxSize(),
      )
    }

    AppScreen.VoicePacks -> {
      VoicePackScreen(
        voicePackManager = app?.voicePackManager,
        selectedSpeakerId = readerUiState.manualSpeakerId,
        previewingSpeakerId = readerUiState.previewingSpeakerId,
        onSelectNarratorVoice = readerViewModel::onSpeakerOverrideSelected,
        onPreviewVoice = { sid -> readerViewModel.onPreviewVoiceBySpeakerId(sid) },
        onStopPreview = readerViewModel::onStopVoicePreview,
        hindiVoiceEngine = readerUiState.hindiVoiceEngine,
        systemHindiVoiceStatus = readerUiState.systemHindiVoiceStatus,
        onSelectHindiVoiceEngine = readerViewModel::onHindiVoiceEngineSelected,
        onRefreshSystemHindiVoices = readerViewModel::onRefreshSystemHindiVoices,
        onNavigateBack = { currentScreen = AppScreen.Library },
        modifier = Modifier.fillMaxSize(),
      )
    }

    AppScreen.Settings -> {
      SettingsPaywallScreen(
        billingManager = app?.billingManager,
        voicePackManager = app?.voicePackManager,
        hindiVoiceEngine = readerUiState.hindiVoiceEngine,
        systemHindiVoiceStatus = readerUiState.systemHindiVoiceStatus,
        onSelectHindiVoiceEngine = readerViewModel::onHindiVoiceEngineSelected,
        onRefreshSystemHindiVoices = readerViewModel::onRefreshSystemHindiVoices,
        onNavigateBack = { currentScreen = AppScreen.Library },
        modifier = Modifier.fillMaxSize(),
      )
    }
  }
}

private data class LoadedDocumentContent(
  val chunks: List<SpeechChunk>,
  val openingText: String,
)

private suspend fun loadDocumentChunks(
  context: android.content.Context,
  summary: DocumentSummary,
): LoadedDocumentContent =
  withContext(Dispatchers.IO) {
    val appContext = context.applicationContext
    val db = AppDatabase.getInstance(appContext)
    val repository =
      LibraryRepository(
        documentDao = db.documentDao(),
        bookmarkDao = db.audioBookmarkDao(),
        pronunciationRuleDao = db.pronunciationRuleDao(),
        context = appContext,
      )
    val doc: DocumentEntity =
      if (summary.id > 0L) {
        runCatching { repository.getDocumentById(summary.id) }.getOrNull()
      } else {
        null
      } ?: DocumentEntity(
        id = summary.id,
        title = summary.title,
        sourceUri = summary.sourceUri,
        fileType = summary.fileType,
        totalSentences = summary.totalSentences,
        wordCount = summary.wordCount,
        lastReadIndex = summary.lastReadIndex,
        lastReadTimestamp = summary.lastReadTimestamp,
        topCropFraction = summary.topCropFraction,
        bottomCropFraction = summary.bottomCropFraction,
        readingStyle = summary.readingStyle,
        speakerId = summary.speakerId,
        playbackSpeed = summary.playbackSpeed,
        isFullCastEnabled = summary.isFullCastEnabled,
        castVoiceConfig = summary.castVoiceConfig,
      )

    // Fast path: load persisted cleaned sentences (resolving @file: transparently) with zero PDF extraction.
    if (!doc.cleanedSentences.isNullOrBlank()) {
      val cachedChunks = SpeechChunkCodec.decode(doc.cleanedSentences)
      if (cachedChunks.isNotEmpty()) {
        val opening =
          doc.cachedText?.take(1500)
            ?: cachedChunks.take(15).joinToString(" ") { it.text }.take(1500)
        return@withContext LoadedDocumentContent(chunks = cachedChunks, openingText = opening)
      }
    }

    val rawText =
      when {
        !doc.cachedText.isNullOrBlank() -> doc.cachedText
        doc.sourceUri.startsWith("sample://") -> LibraryViewModel.sampleProseFor(doc.sourceUri)
        else ->
          when (doc.fileType) {
            DocumentFileType.PDF ->
              runCatching {
                  PdfCleanExtractor.extractPagesWithOcrFallback(
                    context = appContext,
                    uri = Uri.parse(doc.sourceUri),
                    topCropFraction = doc.topCropFraction,
                    bottomCropFraction = doc.bottomCropFraction,
                  ).joinToString("\n\n") { it.text }
                }
                .getOrDefault("")

            DocumentFileType.EPUB ->
              runCatching {
                  val uri = Uri.parse(doc.sourceUri)
                  appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    EpubAndWebExtractor.parseEpub(stream).joinToString("\n\n")
                  }.orEmpty()
                }
                .getOrDefault("")

            DocumentFileType.WEB,
            DocumentFileType.OCR,
            DocumentFileType.NOTE -> ""
          }
      }

    val safeText =
      rawText.ifBlank {
        "Ready to read ${doc.title}. Import a local PDF, EPUB, or scan a page to begin listening."
      }
    val prepared =
      if (HindiDevanagariG2p.containsDevanagari(safeText)) {
        SpokenTextNormalizer.cleanForSystemTts(safeText)
      } else {
        SpokenTextNormalizer.normalize(safeText)
      }
    val chunks =
      LanguageAndProsodyRouter.route(prepared).ifEmpty {
        listOf(
          SpeechChunk(
            text = doc.title,
            speedFactor = 1.0f,
            prePauseMs = 0L,
            postPauseMs = 200L,
            voiceRole = VoiceRole.NARRATION,
          ),
        )
      }

    // Backfill persisted cleaned sentences via repository so >100k char payloads stay file-backed.
    if (doc.id > 0L && rawText.isNotBlank() && !doc.sourceUri.startsWith("sample://")) {
      runCatching {
        repository.updateCleanedContent(
          documentId = doc.id,
          cachedText = rawText,
          cleanedSentences = SpeechChunkCodec.encode(chunks),
          totalSentences = chunks.size,
        )
      }
    }

    LoadedDocumentContent(chunks = chunks, openingText = safeText.take(1500))
  }
