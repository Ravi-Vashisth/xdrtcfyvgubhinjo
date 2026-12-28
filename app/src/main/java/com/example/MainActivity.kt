package com.example

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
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
import androidx.compose.runtime.withFrameNanos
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
import com.example.security.EntitlementPolicy
import com.example.security.EntitlementUiState
import com.example.ui.library.LibraryScreen
import com.example.ui.library.LibraryViewModel
import com.example.ui.library.MiniPlayerState
import com.example.ui.ocr.CameraScanScreen
import com.example.ui.reader.ReaderPlayerScreen
import com.example.ui.reader.ReaderPlayerViewModel
import com.example.ui.settings.SettingsPaywallScreen
import com.example.ui.stats.ReadingStatsScreen
import com.example.ui.theme.ReaderTheme
import com.example.ui.theme.ThemeState
import com.example.ui.voices.VoicePackScreen
import com.google.android.play.core.review.ReviewManagerFactory
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface IncomingSource {
  data class DocumentUri(val uri: Uri, val fileType: DocumentFileType) : IncomingSource
  data class TextFileUri(val uri: Uri, val isHtml: Boolean) : IncomingSource
  data class ImageUris(
    val uris: List<Uri>,
    val subject: String? = null,
    val sourceTag: String = "SHARE",
  ) : IncomingSource
  data class WebLink(val url: String) : IncomingSource
  data class PlainText(val text: String, val subject: String? = null) : IncomingSource
}

internal fun normalizeMimeType(mimeType: String?): String =
  mimeType?.trim()?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()

internal fun resolveViewIncomingSource(
  data: Uri,
  mimeType: String?,
): IncomingSource? {
  val mime = normalizeMimeType(mimeType)
  val path = data.lastPathSegment.orEmpty().lowercase(Locale.ROOT)
  val isContentOrFile = data.scheme in setOf("content", "file")
  val allowExtensionFallback = mime.isEmpty() || mime == "application/octet-stream"
  return when {
    isContentOrFile && (mime == "application/epub+zip" || (allowExtensionFallback && path.endsWith(".epub"))) ->
      IncomingSource.DocumentUri(data, DocumentFileType.EPUB)
    isContentOrFile && (mime == "application/pdf" || (allowExtensionFallback && path.endsWith(".pdf"))) ->
      IncomingSource.DocumentUri(data, DocumentFileType.PDF)
    isContentOrFile && (mime == "text/html" || mime == "application/xhtml+xml" ||
      (allowExtensionFallback && (path.endsWith(".html") || path.endsWith(".htm")))) ->
      IncomingSource.TextFileUri(data, isHtml = true)
    isContentOrFile && (mime == "text/plain" || (allowExtensionFallback && path.endsWith(".txt"))) ->
      IncomingSource.TextFileUri(data, isHtml = false)
    data.scheme in setOf("http", "https") ->
      IncomingSource.WebLink(EpubAndWebExtractor.normalizeWebArticleUrl(data.toString()))
    else -> null
  }
}

internal fun classifySharedText(rawText: String, subject: String? = null): IncomingSource? {
  val trimmed = rawText.trim()
  if (trimmed.isEmpty()) return null
  val httpUrl = extractFirstHttpUrl(trimmed)
  return if (httpUrl != null && (trimmed.equals(httpUrl, ignoreCase = true) || trimmed.length <= 240)) {
    IncomingSource.WebLink(EpubAndWebExtractor.normalizeWebArticleUrl(httpUrl))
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
  data object Stats : AppScreen
  data object VoicePacks : AppScreen
  data object Settings : AppScreen
}

class MainActivity : ComponentActivity() {

  private val incomingSources = MutableStateFlow<List<IncomingSource>>(emptyList())

  private fun enqueueIncomingSources(items: List<IncomingSource>) {
    if (items.isEmpty()) return
    SessionTraceLogger.importEvent("intent_enqueued", "count" to items.size)
    incomingSources.value = incomingSources.value + items
  }

  private fun consumeNextIncomingSource() {
    val current = incomingSources.value
    if (current.isNotEmpty()) {
      incomingSources.value = current.drop(1)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    runCatching { enableEdgeToEdge() }
    enqueueIncomingSources(extractIncomingSources(intent))

    val readerPrefs = (application as? ReaderApplication)?.readerPreferences ?: ReaderPreferences(this)
    lifecycleScope.launch(Dispatchers.IO) { runCatching { readerPrefs.ensureFirstLaunchEpochDay() } }
    // Emit null until DataStore completes its initial disk read so we never flash or overwrite the saved theme.
    val persistedPrefs =
      readerPrefs.prefsFlow.stateIn(
        scope = lifecycleScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
      )

    setContent {
      val sourceQueue by incomingSources.collectAsStateWithLifecycle()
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
            initialFontFamily = prefs.fontFamily,
            initialKeepScreenOn = prefs.keepScreenOn,
            initialReaderMargin = prefs.readerMargin,
            initialVoiceEqPreset = prefs.voiceEqPreset,
            initialAmbienceMode = prefs.ambienceMode,
            initialAmbienceVolume = prefs.ambienceVolume,
            initialShakeToExtendSleep = prefs.shakeToExtendSleep,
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
            onPersistFontFamily = { family ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setFontFamily(family) }
            },
            onPersistKeepScreenOn = { enabled ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setKeepScreenOn(enabled) }
            },
            onPersistReaderMargin = { margin ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setReaderMargin(margin) }
            },
            onPersistVoiceEqPreset = { preset ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setVoiceEqPreset(preset) }
            },
            onPersistAmbienceMode = { mode ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setAmbienceMode(mode) }
            },
            onPersistAmbienceVolume = { volume ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setAmbienceVolume(volume) }
            },
            onPersistShakeToExtendSleep = { enabled ->
              lifecycleScope.launch(Dispatchers.IO) { readerPrefs.setShakeToExtendSleep(enabled) }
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
          newFontFamily = prefs.fontFamily,
          newKeepScreenOn = prefs.keepScreenOn,
          newReaderMargin = prefs.readerMargin,
          newVoiceEqPreset = prefs.voiceEqPreset,
          newAmbienceMode = prefs.ambienceMode,
          newAmbienceVolume = prefs.ambienceVolume,
          newShakeToExtendSleep = prefs.shakeToExtendSleep,
        )
      }

      ReaderTheme(themeState = themeState) {
        Surface(
          modifier = Modifier.fillMaxSize(),
          color = MaterialTheme.colorScheme.background,
        ) {
          FolioVoiceAppShell(
            incomingSource = sourceQueue.firstOrNull(),
            persistedPrefs = prefs,
            onConsumeIncomingSource = ::consumeNextIncomingSource,
          )
        }
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    enqueueIncomingSources(extractIncomingSources(intent))
  }

  private fun extractIncomingSources(intent: Intent?): List<IncomingSource> {
    if (intent == null) return emptyList()
    return when (intent.action) {
      Intent.ACTION_VIEW -> {
        val data = intent.data ?: return emptyList()
        val resolved = resolveViewIncomingSource(data, intent.type)
        if (resolved == null) {
          android.widget.Toast.makeText(
            this,
            "Unsupported file type",
            android.widget.Toast.LENGTH_SHORT,
          ).show()
          emptyList()
        } else {
          listOf(resolved)
        }
      }
      Intent.ACTION_SEND -> {
        val mime = normalizeMimeType(intent.type)
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
        val streamUri = extractStreamUri(intent) ?: extractClipDataUris(intent).firstOrNull()
        when {
          mime == "application/epub+zip" ->
            listOfNotNull(streamUri?.let { IncomingSource.DocumentUri(it, DocumentFileType.EPUB) })
          mime == "application/pdf" ->
            listOfNotNull(streamUri?.let { IncomingSource.DocumentUri(it, DocumentFileType.PDF) })
          mime == "text/plain" -> {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            when {
              !sharedText.isNullOrBlank() ->
                listOfNotNull(classifySharedText(rawText = sharedText, subject = subject))
              streamUri != null ->
                listOf(IncomingSource.TextFileUri(streamUri, isHtml = false))
              else -> emptyList()
            }
          }
          mime == "text/html" || mime == "application/xhtml+xml" ->
            listOfNotNull(streamUri?.let { IncomingSource.TextFileUri(it, isHtml = true) })
          mime.startsWith("image/") ->
            listOfNotNull(streamUri?.let { IncomingSource.ImageUris(listOf(it), subject = subject) })
          streamUri != null ->
            listOfNotNull(resolveViewIncomingSource(streamUri, mime))
          else -> emptyList()
        }
      }
      Intent.ACTION_SEND_MULTIPLE -> {
        val mime = normalizeMimeType(intent.type)
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
        val uris = extractStreamUriList(intent).ifEmpty { extractClipDataUris(intent) }
        if (uris.isEmpty()) return emptyList()
        when {
          mime.startsWith("image/") ->
            listOf(IncomingSource.ImageUris(uris, subject = subject))
          else ->
            uris.mapNotNull { uri ->
              val resolvedMime = mime.ifEmpty { runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty() }
              resolveViewIncomingSource(uri, resolvedMime)
            }
        }
      }
      else -> emptyList()
    }
  }

  private fun extractStreamUri(intent: Intent): Uri? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    } else {
      @Suppress("DEPRECATION")
      intent.getParcelableExtra(Intent.EXTRA_STREAM)
    }

  private fun extractStreamUriList(intent: Intent): List<Uri> {
    val extras =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
      } else {
        @Suppress("DEPRECATION")
        intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
      }
    return extras.orEmpty().filterNotNull()
  }

  private fun extractClipDataUris(intent: Intent): List<Uri> {
    val clip = intent.clipData ?: return emptyList()
    return buildList(clip.itemCount) {
      for (i in 0 until clip.itemCount) {
        clip.getItemAt(i)?.uri?.let(::add)
      }
    }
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
  val billingStateFlow =
    remember(app) { app?.billingManager?.state ?: MutableStateFlow(EntitlementUiState()) }
  val entitlementState by billingStateFlow.collectAsStateWithLifecycle()
  val hasProAccess = EntitlementPolicy.hasProAccess(entitlementState.isPro)

  LaunchedEffect(readerViewModel) {
    // Wait until the first frame draws so TTS binder/file checks never contend with cold launch.
    withFrameNanos { }
    readerViewModel.prewarmEngines()
  }

  var currentScreen by remember { mutableStateOf<AppScreen>(AppScreen.Library) }
  var missingCacheDoc by remember { mutableStateOf<DocumentSummary?>(null) }
  var pendingSharedPreOcr by remember { mutableStateOf<IncomingSource.ImageUris?>(null) }
  var activeSharedPreOcrMeta by remember { mutableStateOf<Pair<String?, String>?>(null) }

  LaunchedEffect(currentScreen) {
    val label =
      when (val s = currentScreen) {
        AppScreen.Library -> "Library"
        is AppScreen.Reader -> "Reader(docId=${s.documentId ?: "none"},chunks=${s.chunks.size})"
        AppScreen.CameraScan -> "CameraScan"
        AppScreen.Stats -> "Stats"
        AppScreen.VoicePacks -> "VoicePacks"
        AppScreen.Settings -> "Settings"
      }
    SessionTraceLogger.ui("screen", "name" to label)
  }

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
              val alreadyLoaded =
                readerUiState.documentId == coldRestoreDoc.id && readerUiState.sentencesList.isNotEmpty()
              val preloadedChunks = if (alreadyLoaded) readerUiState.sentencesList else emptyList()
              if (!alreadyLoaded) {
                readerViewModel.openDocumentById(coldRestoreDoc.id)
              }
              currentScreen =
                AppScreen.Reader(
                  documentId = coldRestoreDoc.id,
                  title = coldRestoreDoc.title,
                  chunks = preloadedChunks,
                  initialSentenceIndex =
                    if (alreadyLoaded) readerUiState.currentSentenceIndex else coldRestoreDoc.lastReadIndex,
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

  LaunchedEffect(
    persistedPrefs.hasPromptedInAppReview,
    persistedPrefs.totalListeningSeconds,
    persistedPrefs.firstLaunchEpochDay,
    readerUiState.hasCompletedPositiveMilestone,
    readerUiState.isPlaying,
    readerUiState.isBuffering,
    currentScreen,
  ) {
    val isPlaybackActive = readerUiState.isPlaying || readerUiState.isBuffering
    if (
      ReaderPreferences.shouldTriggerInAppReview(
        prefs = persistedPrefs,
        hasCompletedChapterOrBook = readerUiState.hasCompletedPositiveMilestone,
        isPlaybackActive = isPlaybackActive,
      )
    ) {
      val activity = context.findActivity()
      if (activity != null && app != null) {
        val claimed =
          withContext(Dispatchers.IO) {
            runCatching { app.readerPreferences.tryClaimInAppReviewPrompt() }.getOrDefault(false)
          }
        if (claimed) {
          launchInAppReviewSilently(activity)
        }
      }
    }
  }

  val openOcrDocumentInReader =
    remember(readerViewModel, persistedPrefs.defaultReadingStyle) {
      { savedDoc: DocumentEntity?, fallbackText: String, fallbackTitle: String ->
        val defaultStyle = ReadingStyle.fromNameOrAuto(persistedPrefs.defaultReadingStyle)
        val chunks =
          savedDoc?.cleanedSentences
            ?.takeIf { it.isNotBlank() }
            ?.let { SpeechChunkCodec.decode(it) }
            .orEmpty()
            .ifEmpty {
              val prepared =
                if (HindiDevanagariG2p.containsDevanagari(fallbackText)) {
                  SpokenTextNormalizer.cleanForSystemTts(fallbackText)
                } else {
                  SpokenTextNormalizer.normalize(fallbackText, preserveQuotes = true)
                }
              LanguageAndProsodyRouter.route(prepared)
            }
        val title = savedDoc?.title ?: fallbackTitle
        val docId = savedDoc?.id
        val opening = fallbackText.take(1500)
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
    }

  LaunchedEffect(incomingSource) {
    when (incomingSource) {
      is IncomingSource.DocumentUri -> {
        libraryViewModel.onImportDocumentUri(incomingSource.uri, incomingSource.fileType)
        onConsumeIncomingSource()
      }
      is IncomingSource.TextFileUri -> {
        libraryViewModel.onImportTextFileUri(incomingSource.uri, incomingSource.isHtml)
        onConsumeIncomingSource()
      }
      is IncomingSource.ImageUris -> {
        if (incomingSource.uris.size >= 2) {
          pendingSharedPreOcr = incomingSource
          currentScreen = AppScreen.Library
        } else {
          libraryViewModel.onImportImageUris(
            uris = incomingSource.uris,
            titleHint = incomingSource.subject,
            defaultReadingStyle = persistedPrefs.defaultReadingStyle,
            traceSource = incomingSource.sourceTag,
          ) { savedDoc ->
            openOcrDocumentInReader(savedDoc, savedDoc.cachedText.orEmpty(), savedDoc.title)
          }
        }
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

  val openDocumentInReader: (DocumentSummary) -> Unit =
    remember(context, readerViewModel, libraryViewModel, persistedPrefs.defaultReadingStyle) {
      { doc ->
        libraryViewModel.onOpenDocument(doc.id)
        coroutineScope.launch {
          val loaded = loadDocumentChunks(context, doc)
          if (loaded.isMissingCacheFile) {
            readerViewModel.stopAndReleaseSession()
            missingCacheDoc = doc
            return@launch
          }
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
      }
    }

  when (val screen = currentScreen) {
    AppScreen.Library -> {
      LibraryScreen(
        viewModel = libraryViewModel,
        miniPlayerState = miniPlayerState,
        dailyListeningSeconds = todayListeningSeconds,
        streakDays = activeStreakDays,
        onOpenStats = {
          SessionTraceLogger.ui("tap_reading_stats")
          currentScreen = AppScreen.Stats
        },
        onOpenDocument = openDocumentInReader,
        onCameraScanRequested = {
          SessionTraceLogger.ui("tap_camera_scan")
          currentScreen = AppScreen.CameraScan
        },
        onImportImageUris = { uris ->
          SessionTraceLogger.ui("tap_gallery_pick", "count" to uris.size)
          libraryViewModel.onImportImageUris(
            uris = uris,
            defaultReadingStyle = persistedPrefs.defaultReadingStyle,
            traceSource = "GALLERY",
          ) { savedDoc ->
            openOcrDocumentInReader(savedDoc, savedDoc.cachedText.orEmpty(), savedDoc.title)
          }
        },
        onImportImagePages = { pages, script, autoContrast ->
          val sharedMeta = activeSharedPreOcrMeta ?: pendingSharedPreOcr?.let { it.subject to it.sourceTag }
          activeSharedPreOcrMeta = null
          pendingSharedPreOcr = null
          SessionTraceLogger.ui("confirm_pre_ocr", "count" to pages.size, "autoContrast" to autoContrast)
          libraryViewModel.onImportImagePages(
            pages = pages,
            titleHint = sharedMeta?.first,
            script = script,
            autoContrast = autoContrast,
            defaultReadingStyle = persistedPrefs.defaultReadingStyle,
            traceSource = sharedMeta?.second ?: "GALLERY",
          ) { savedDoc ->
            openOcrDocumentInReader(savedDoc, savedDoc.cachedText.orEmpty(), savedDoc.title)
          }
        },
        externalPreOcrUris = pendingSharedPreOcr?.uris,
        onConsumeExternalPreOcrUris = {
          pendingSharedPreOcr?.let { shared ->
            activeSharedPreOcrMeta = shared.subject to shared.sourceTag
          }
          pendingSharedPreOcr = null
        },
        onDismissPreOcrDialog = {
          activeSharedPreOcrMeta = null
          pendingSharedPreOcr = null
        },
        onOpenVoicePacks = {
          SessionTraceLogger.ui("tap_voice_packs")
          currentScreen = AppScreen.VoicePacks
        },
        onOpenSettings = {
          SessionTraceLogger.ui("tap_settings")
          currentScreen = AppScreen.Settings
        },
        modifier = Modifier.fillMaxSize(),
      )
    }

    is AppScreen.Reader -> {
      LaunchedEffect(screen.documentId, screen.title, screen.chunks) {
        if (screen.chunks.isEmpty() && screen.documentId != null) {
          readerViewModel.openDocumentById(screen.documentId)
        } else if (screen.chunks.isNotEmpty()) {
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
        hasProAccess = hasProAccess,
        onOpenPaywall = {
          SessionTraceLogger.ui("open_paywall", "from" to "Reader")
          readerViewModel.onLeaveReader()
          currentScreen = AppScreen.Settings
        },
        onNavigateBack = {
          SessionTraceLogger.ui("back", "from" to "Reader")
          readerViewModel.onLeaveReader()
          currentScreen = AppScreen.Library
        },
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
            openOcrDocumentInReader(savedDoc, extracted, "Scanned Page")
          }
        },
        onNavigateBack = {
          SessionTraceLogger.ui("back", "from" to "CameraScan")
          currentScreen = AppScreen.Library
        },
        modifier = Modifier.fillMaxSize(),
      )
    }

    AppScreen.Stats -> {
      ReadingStatsScreen(
        persistedPrefs = persistedPrefs,
        documents = libraryUiState.documents,
        onUpdateDailyGoalMinutes = { minutes ->
          val prefsStore = app?.readerPreferences ?: ReaderPreferences(context.applicationContext)
          coroutineScope.launch(Dispatchers.IO) {
            runCatching { prefsStore.setDailyGoalMinutes(minutes) }
          }
        },
        onOpenDocument = openDocumentInReader,
        onNavigateBack = {
          SessionTraceLogger.ui("back", "from" to "Stats")
          currentScreen = AppScreen.Library
        },
        modifier = Modifier.fillMaxSize(),
      )
    }

    AppScreen.VoicePacks -> {
      VoicePackScreen(
        voicePackManager = app?.voicePackManager,
        selectedSpeakerId = readerUiState.manualSpeakerId,
        previewingSpeakerId = readerUiState.previewingSpeakerId,
        selectedBlendKey = readerUiState.activeBlendKey,
        previewingBlendKey = readerUiState.previewingBlendKey,
        onSelectNarratorVoice = readerViewModel::onSpeakerOverrideSelected,
        onPreviewVoice = { sid -> readerViewModel.onPreviewVoiceBySpeakerId(sid) },
        onSelectBlend = readerViewModel::onBlendSelected,
        onPreviewBlend = readerViewModel::onPreviewBlend,
        onStopPreview = readerViewModel::onStopVoicePreview,
        hindiVoiceEngine = readerUiState.hindiVoiceEngine,
        systemHindiVoiceStatus = readerUiState.systemHindiVoiceStatus,
        onSelectHindiVoiceEngine = readerViewModel::onHindiVoiceEngineSelected,
        onRefreshSystemHindiVoices = readerViewModel::onRefreshSystemHindiVoices,
        mixedVoiceMode = readerUiState.mixedVoiceMode,
        onSelectMixedVoiceMode = readerViewModel::onMixedVoiceModeSelected,
        activeCacheSessionId =
          if (readerUiState.isPlaying || readerUiState.isBuffering || readerUiState.sentencesList.isNotEmpty()) {
            readerViewModel.activeCacheSessionId
          } else {
            null
          },
        onNavigateBack = {
          SessionTraceLogger.ui("back", "from" to "VoicePacks")
          currentScreen = AppScreen.Library
        },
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
        selectedSpeakerId = readerUiState.manualSpeakerId,
        previewingSpeakerId = readerUiState.previewingSpeakerId,
        activeBlendKey = readerUiState.activeBlendKey,
        previewingBlendKey = readerUiState.previewingBlendKey,
        onSelectNarratorVoice = readerViewModel::onSpeakerOverrideSelected,
        onPreviewVoice = { sid -> readerViewModel.onPreviewVoiceBySpeakerId(sid) },
        onSelectBlend = readerViewModel::onBlendSelected,
        onPreviewBlend = readerViewModel::onPreviewBlend,
        onStopPreview = readerViewModel::onStopVoicePreview,
        onNavigateBack = {
          SessionTraceLogger.ui("back", "from" to "Settings")
          currentScreen = AppScreen.Library
        },
        modifier = Modifier.fillMaxSize(),
      )
    }
  }
  missingCacheDoc?.let { doc ->
    androidx.compose.material3.AlertDialog(
      onDismissRequest = { missingCacheDoc = null },
      title = { androidx.compose.material3.Text("Re-import required") },
      text = {
        androidx.compose.material3.Text("This document needs to be re-imported after restore.")
      },
      confirmButton = {
        androidx.compose.material3.TextButton(
          onClick = { missingCacheDoc = null },
        ) {
          androidx.compose.material3.Text("OK")
        }
      },
      dismissButton = {
        androidx.compose.material3.TextButton(
          onClick = {
            libraryViewModel.onDeleteDocument(doc.id)
            missingCacheDoc = null
          },
        ) {
          androidx.compose.material3.Text("Remove")
        }
      },
    )
  }
}

private tailrec fun Context.findActivity(): Activity? =
  when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
  }

private fun launchInAppReviewSilently(activity: Activity) {
  runCatching {
    val manager = ReviewManagerFactory.create(activity)
    manager.requestReviewFlow().addOnCompleteListener { task ->
      if (task.isSuccessful) {
        runCatching {
          if (!activity.isFinishing && !activity.isDestroyed) {
            manager.launchReviewFlow(activity, task.result)
          }
        }
      }
    }
  }
}

private data class LoadedDocumentContent(
  val chunks: List<SpeechChunk>,
  val openingText: String,
  val isMissingCacheFile: Boolean = false,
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

    val hasMissingRef =
      if (summary.id > 0L) {
        runCatching { repository.hasMissingContentFile(summary.id) }.getOrDefault(false)
      } else {
        false
      }

    if (rawText.isBlank() && hasMissingRef) {
      return@withContext LoadedDocumentContent(
        chunks = emptyList(),
        openingText = "",
        isMissingCacheFile = true,
      )
    }

    val safeText =
      rawText.ifBlank {
        "Ready to read ${doc.title}. Import a local PDF, EPUB, or scan a page to begin listening."
      }
    val prepared =
      if (HindiDevanagariG2p.containsDevanagari(safeText)) {
        SpokenTextNormalizer.cleanForSystemTts(safeText)
      } else {
        SpokenTextNormalizer.normalize(safeText, preserveQuotes = true)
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
