package com.example.ui.reader

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.R
import com.example.data.HindiVoiceEngine
import com.example.data.VoicePackState
import com.example.engine.audio.ActiveTtsEngine
import com.example.engine.speech.contract.VoiceProfile
import com.example.engine.text.CastRole
import com.example.engine.text.ReadingStyle
import com.example.engine.text.SpeechChunk
import com.example.engine.text.VoiceRole
import com.example.ui.common.bouncyClickable
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.LocalAppTheme
import com.example.ui.theme.ReaderFontFamily
import com.example.ui.theme.ReaderMargin
import com.example.ui.voices.ReaderStudioVoiceStrip
import com.example.ui.voices.launchInstallHindiTtsData
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val AUTO_SCROLL_PAUSE_MS = 5_000L

enum class ReaderLineHeight(@StringRes val labelRes: Int, val multiplier: Float) {
  COMPACT(R.string.line_height_compact, 1.2f),
  NORMAL(R.string.line_height_normal, 1.45f),
  RELAXED(R.string.line_height_relaxed, 1.75f),
  ;

  companion object {
    fun fromNameOrNormal(raw: String?): ReaderLineHeight =
      entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: NORMAL
  }
}

data class ReadingAppearance(
  val fontScale: Float = 1.0f,
  val lineHeight: ReaderLineHeight = ReaderLineHeight.NORMAL,
  val fontFamily: ReaderFontFamily = ReaderFontFamily.SANS,
  val margin: ReaderMargin = ReaderMargin.NORMAL,
  val isSimpleMode: Boolean = false,
)

internal const val CHUNK_INDEX_ANNOTATION_TAG = "CHUNK_IDX"
private const val MAX_CHUNKS_PER_PARAGRAPH = 12

internal data class ReaderChunkSpan(
  val chunkIndex: Int,
  val start: Int,
  val end: Int,
  val voiceRole: VoiceRole,
)

internal data class ReaderParagraphBlock(
  val paragraphIndex: Int,
  val firstChunkIndex: Int,
  val lastChunkIndex: Int,
  val isHeading: Boolean,
  val hasSceneBreakBefore: Boolean,
  val spans: List<ReaderChunkSpan>,
  val fullText: String,
)

internal data class ReaderParagraphLayout(
  val paragraphs: List<ReaderParagraphBlock>,
  val paragraphIndexForSentence: IntArray,
)

/**
 * View-only paragraph grouping over flat sentence-level [SpeechChunk]s so the Reader displays
 * cohesive book paragraphs while audio synthesis, seeking, bookmarks, and Full Cast stay sentence-based.
 */
internal fun buildReaderParagraphs(sentences: List<SpeechChunk>): ReaderParagraphLayout {
  if (sentences.isEmpty()) {
    return ReaderParagraphLayout(emptyList(), IntArray(0))
  }

  val paragraphs = mutableListOf<ReaderParagraphBlock>()
  val paragraphIndexForSentence = IntArray(sentences.size)
  val bufferText = StringBuilder()
  val bufferSpans = mutableListOf<ReaderChunkSpan>()
  var bufferFirstIdx = 0
  var bufferIsHeading = false
  var bufferHasSceneBreakBefore = false
  var pendingSceneBreakBefore = false

  fun flushBuffer() {
    if (bufferSpans.isEmpty()) return
    val pIdx = paragraphs.size
    paragraphs.add(
      ReaderParagraphBlock(
        paragraphIndex = pIdx,
        firstChunkIndex = bufferFirstIdx,
        lastChunkIndex = bufferSpans.last().chunkIndex,
        isHeading = bufferIsHeading,
        hasSceneBreakBefore = bufferHasSceneBreakBefore,
        spans = bufferSpans.toList(),
        fullText = bufferText.toString(),
      ),
    )
    bufferText.clear()
    bufferSpans.clear()
    bufferIsHeading = false
    bufferHasSceneBreakBefore = false
  }

  for (index in sentences.indices) {
    val chunk = sentences[index]
    val chunkIsHeading = chunk.isHeading || chunk.voiceRole == VoiceRole.HEADING

    if (bufferSpans.isNotEmpty() && (chunkIsHeading || bufferSpans.size >= MAX_CHUNKS_PER_PARAGRAPH)) {
      flushBuffer()
    }

    if (bufferSpans.isEmpty()) {
      bufferFirstIdx = index
      bufferIsHeading = chunkIsHeading
      bufferHasSceneBreakBefore = pendingSceneBreakBefore
      pendingSceneBreakBefore = false
    } else if (shouldInsertSpaceBetweenChunks(bufferText, chunk.text)) {
      bufferText.append(' ')
    }

    val startOffset = bufferText.length
    bufferText.append(chunk.text)
    val endOffset = bufferText.length
    bufferSpans.add(
      ReaderChunkSpan(
        chunkIndex = index,
        start = startOffset,
        end = endOffset,
        voiceRole = chunk.voiceRole,
      ),
    )
    paragraphIndexForSentence[index] = paragraphs.size

    if (chunk.isParagraphEnd || chunkIsHeading || chunk.isSceneOrChapterBreak) {
      val setSceneBreakAfter = chunk.isSceneOrChapterBreak && !chunkIsHeading
      flushBuffer()
      if (setSceneBreakAfter) {
        pendingSceneBreakBefore = true
      }
    }
  }
  flushBuffer()

  return ReaderParagraphLayout(paragraphs, paragraphIndexForSentence)
}

private fun shouldInsertSpaceBetweenChunks(
  existingText: CharSequence,
  nextChunkText: String,
): Boolean {
  if (existingText.isEmpty() || nextChunkText.isEmpty()) return false
  val prevChar = existingText[existingText.length - 1]
  val nextChar = nextChunkText[0]
  if (prevChar.isWhitespace() || nextChar.isWhitespace()) return false
  if (prevChar in charArrayOf('(', '[', '\u201C', '\u2018')) return false
  if (nextChar in charArrayOf('.', ',', ';', ':', '!', '?', '।', '॥', ')', ']', '\u201D', '\u2019')) return false
  return true
}

@Composable
fun ReaderPlayerScreen(
  viewModel: ReaderPlayerViewModel,
  modifier: Modifier = Modifier,
  hasProAccess: Boolean = true,
  onOpenPaywall: () -> Unit = {},
  onNavigateBack: (() -> Unit)? = null,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val voicePackState by viewModel.voicePackManager.state.collectAsStateWithLifecycle()
  val justActivated by viewModel.voicePackManager.justActivated.collectAsStateWithLifecycle()

  val onPlayPause = remember(viewModel) { viewModel::onPlayPauseClicked }
  val onRewind10s = remember(viewModel) { viewModel::onRewind10SecondsClicked }
  val onSentenceClick = remember(viewModel) { viewModel::onSentenceClicked }
  val onSpeedChange = remember(viewModel) { viewModel::onSpeedChange }
  val onReadingStyleSelected = remember(viewModel) { viewModel::onReadingStyleSelected }
  val onSpeakerOverrideSelected = remember(viewModel) { viewModel::onSpeakerOverrideSelected }
  val onBlendSelected = remember(viewModel) { viewModel::onBlendSelected }
  val onPreviewBlend = remember(viewModel) { viewModel::onPreviewBlend }
  val onToggleFullCast = remember(viewModel) { viewModel::onToggleFullCast }
  val onCastVoiceSelected = remember(viewModel) { viewModel::onCastVoiceSelected }
  val onPreviewCastVoice = remember(viewModel) { viewModel::onPreviewCastVoice }
  val onPreviewVoiceBySpeakerId: (Int) -> Unit = remember(viewModel) {
    { sid -> viewModel.onPreviewVoiceBySpeakerId(sid) }
  }
  val onStopVoicePreview = remember(viewModel) { viewModel::onStopVoicePreview }
  val onHindiVoiceEngineSelected = remember(viewModel) { viewModel::onHindiVoiceEngineSelected }
  val onRefreshSystemHindiVoices = remember(viewModel) { viewModel::onRefreshSystemHindiVoices }
  val onDismissHindiInstallBanner = remember(viewModel) { viewModel::dismissHindiInstallBanner }
  val onSetSleepTimer = remember(viewModel) { viewModel::onSetSleepTimer }
  val onSetSleepEndOfChapter = remember(viewModel) { viewModel::onSetSleepEndOfChapter }
  val onBookmarkQuote = remember(viewModel) { viewModel::onBookmarkQuote }
  val onRemoveBookmark: (Int) -> Unit = remember(viewModel) { viewModel::removeBookmarkAt }
  val onSavePronunciationRule: (String, String, Boolean) -> Unit =
    remember(viewModel) { viewModel::savePronunciationRule }
  val onPreviewPronunciation: (String) -> Unit =
    remember(viewModel) { viewModel::previewPronunciation }
  val onCropFractionsChanged = remember(viewModel) { viewModel::onCropFractionsChanged }
  val onClearStatus = remember(viewModel) { viewModel::clearStatusMessage }
  val onSetLoopStart = remember(viewModel) { viewModel::onSetLoopStart }
  val onSetLoopEnd = remember(viewModel) { viewModel::onSetLoopEnd }
  val onClearLoop = remember(viewModel) { viewModel::onClearLoop }
  val onClearListenLog = remember(viewModel) { viewModel::clearListenLogForCurrentBook }
  val onDownloadVoice = remember(viewModel) { viewModel.voicePackManager::startDownload }
  val onCancelVoiceDownload = remember(viewModel) { viewModel.voicePackManager::cancelDownload }
  val onDismissStudioVoice = remember(viewModel) { viewModel::dismissStudioVoiceBanner }
  val onDismissVoiceActivated = remember(viewModel) { viewModel.voicePackManager::clearActivationNotice }
  val canSavePronunciation: (String) -> Boolean =
    remember(viewModel, hasProAccess) {
      { word -> viewModel.canSavePronunciationRuleWord(word, hasProAccess) }
    }

  ReaderPlayerContent(
    uiState = uiState,
    voicePackState = voicePackState,
    voiceJustActivated = justActivated,
    onPlayPauseClicked = onPlayPause,
    onRewind10SecondsClicked = onRewind10s,
    onSentenceClicked = onSentenceClick,
    onSpeedChange = onSpeedChange,
    onReadingStyleSelected = onReadingStyleSelected,
    onSpeakerOverrideSelected = onSpeakerOverrideSelected,
    onBlendSelected = onBlendSelected,
    onPreviewBlend = onPreviewBlend,
    onToggleFullCast = onToggleFullCast,
    onCastVoiceSelected = onCastVoiceSelected,
    onPreviewCastVoice = onPreviewCastVoice,
    onPreviewVoiceBySpeakerId = onPreviewVoiceBySpeakerId,
    onStopVoicePreview = onStopVoicePreview,
    onHindiVoiceEngineSelected = onHindiVoiceEngineSelected,
    onRefreshSystemHindiVoices = onRefreshSystemHindiVoices,
    onDismissHindiInstallBanner = onDismissHindiInstallBanner,
    onSetSleepTimer = onSetSleepTimer,
    onSetSleepEndOfChapter = onSetSleepEndOfChapter,
    onBookmarkQuote = onBookmarkQuote,
    onRemoveBookmark = onRemoveBookmark,
    onSavePronunciationRule = onSavePronunciationRule,
    onPreviewPronunciation = onPreviewPronunciation,
    onCropFractionsChanged = onCropFractionsChanged,
    onClearStatusMessage = onClearStatus,
    onSetLoopStart = onSetLoopStart,
    onSetLoopEnd = onSetLoopEnd,
    onClearLoop = onClearLoop,
    onClearListenLog = onClearListenLog,
    onDownloadVoice = onDownloadVoice,
    onCancelVoiceDownload = onCancelVoiceDownload,
    onDismissStudioVoice = onDismissStudioVoice,
    onDismissVoiceActivated = onDismissVoiceActivated,
    hasProAccess = hasProAccess,
    canSavePronunciationRule = canSavePronunciation,
    onOpenPaywall = onOpenPaywall,
    onClearDebugEngineNotice = viewModel::clearDebugEngineNotice,
    modifier = modifier,
    onNavigateBack = onNavigateBack,
  )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderPlayerContent(
  uiState: ReaderUiState,
  onPlayPauseClicked: () -> Unit,
  onRewind10SecondsClicked: () -> Unit,
  onSentenceClicked: (Int) -> Unit,
  onSpeedChange: (Float) -> Unit,
  onSetSleepTimer: (Int) -> Unit,
  onSetSleepEndOfChapter: () -> Unit,
  onBookmarkQuote: () -> Unit,
  onCropFractionsChanged: (Float, Float) -> Unit,
  onClearStatusMessage: () -> Unit,
  modifier: Modifier = Modifier,
  onRemoveBookmark: (Int) -> Unit = {},
  onSavePronunciationRule: (String, String, Boolean) -> Unit = { _, _, _ -> },
  onPreviewPronunciation: (String) -> Unit = {},
  onReadingStyleSelected: (ReadingStyle) -> Unit = {},
  onSpeakerOverrideSelected: (Int?) -> Unit = {},
  onBlendSelected: (VoiceProfile) -> Unit = {},
  onPreviewBlend: (VoiceProfile) -> Unit = {},
  onToggleFullCast: (Boolean) -> Unit = {},
  onCastVoiceSelected: (CastRole, Int?) -> Unit = { _, _ -> },
  onPreviewCastVoice: (CastRole) -> Unit = {},
  onPreviewVoiceBySpeakerId: (Int) -> Unit = {},
  onStopVoicePreview: () -> Unit = {},
  onHindiVoiceEngineSelected: (HindiVoiceEngine) -> Unit = {},
  onRefreshSystemHindiVoices: () -> Unit = {},
  onDismissHindiInstallBanner: () -> Unit = {},
  onSetLoopStart: () -> Unit = {},
  onSetLoopEnd: () -> Unit = {},
  onClearLoop: () -> Unit = {},
  onClearListenLog: () -> Unit = {},
  voicePackState: VoicePackState = VoicePackState.Ready,
  voiceJustActivated: Boolean = false,
  onDownloadVoice: () -> Unit = {},
  onCancelVoiceDownload: () -> Unit = {},
  onDismissStudioVoice: () -> Unit = {},
  onDismissVoiceActivated: () -> Unit = {},
  hasProAccess: Boolean = true,
  canSavePronunciationRule: (String) -> Boolean = { true },
  onOpenPaywall: () -> Unit = {},
  onClearDebugEngineNotice: () -> Unit = {},
  onNavigateBack: (() -> Unit)? = null,
) {
  if (onNavigateBack != null) {
    BackHandler(onBack = onNavigateBack)
  }
  val docKey = uiState.documentId ?: uiState.documentTitle
  val paragraphLayout = remember(uiState.sentencesList) { buildReaderParagraphs(uiState.sentencesList) }
  val activeParagraphIndex =
    if (paragraphLayout.paragraphs.isEmpty()) {
      0
    } else if (uiState.currentSentenceIndex in paragraphLayout.paragraphIndexForSentence.indices) {
      paragraphLayout.paragraphIndexForSentence[uiState.currentSentenceIndex]
        .coerceIn(0, paragraphLayout.paragraphs.lastIndex)
    } else {
      0
    }
  val listState =
    remember(docKey) {
      LazyListState(firstVisibleItemIndex = activeParagraphIndex.coerceAtLeast(0))
    }
  var initialSnappedDocKey by remember(docKey) { mutableStateOf<Any?>(null) }
  var isAutoScrollPaused by remember(docKey) { mutableStateOf(false) }
  var lastManualScrollTimeMs by remember(docKey) { mutableLongStateOf(0L) }
  val isUserDragging by listState.interactionSource.collectIsDraggedAsState()
  val uiScope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }
  val themeState = LocalAppTheme.current

  var showCropOverlay by remember { mutableStateOf(false) }
  var showSpeedSheet by remember { mutableStateOf(false) }
  var showSleepSheet by remember { mutableStateOf(false) }
  var showAppearanceSheet by remember { mutableStateOf(false) }
  var showChaptersSheet by remember { mutableStateOf(false) }
  var showBookmarksSheet by remember { mutableStateOf(false) }
  var showMoreMenu by remember { mutableStateOf(false) }
  var pronunciationTargetWord by remember(docKey) { mutableStateOf<String?>(null) }
  var lastSelectedWord by remember(docKey) { mutableStateOf("") }
  var pendingProFeaturePrompt by remember { mutableStateOf<com.example.security.ProFeature?>(null) }
  var pendingQuoteTextForPrompt by remember { mutableStateOf<String?>(null) }
  var jumpPillDismissed by remember(docKey) { mutableStateOf(false) }
  val chapterEntries = remember(uiState.sentencesList) { buildChapterIndex(uiState.sentencesList) }
  val bookmarkEntries =
    remember(uiState.bookmarkedIndices, uiState.sentencesList, chapterEntries) {
      uiState.bookmarkedIndices
        .sorted()
        .mapNotNull { idx ->
          val text = uiState.sentencesList.getOrNull(idx)?.text ?: return@mapNotNull null
          val chPos = findActiveChapterIndex(chapterEntries, idx)
          val chTitle = chapterEntries.getOrNull(chPos)?.title
          BookmarkListEntry(
            sentenceIndex = idx,
            quoteText = text,
            chapterTitle = chTitle,
          )
        }
    }
  val jumpToChapterTarget = remember(chapterEntries) {
    findFirstMainChapterTarget(chapterEntries, minChunkIndex = 8)
  }
  val view = LocalView.current
  DisposableEffect(view, themeState.keepScreenOn) {
    val previous = view.keepScreenOn
    view.keepScreenOn = themeState.keepScreenOn
    onDispose { view.keepScreenOn = previous }
  }
  val appearance =
    ReadingAppearance(
      fontScale = themeState.fontScale,
      lineHeight = ReaderLineHeight.fromNameOrNormal(themeState.lineSpacing),
      fontFamily = themeState.fontFamily,
      margin = themeState.readerMargin,
      isSimpleMode = themeState.isSimpleMode,
    )

  val toggleCropOverlay = remember { { showCropOverlay = !showCropOverlay } }
  val openSpeedSheet = remember { { showSpeedSheet = true } }
  val closeSpeedSheet = remember { { showSpeedSheet = false } }
  val openSleepSheet = remember { { showSleepSheet = true } }
  val closeSleepSheet = remember { { showSleepSheet = false } }
  val openAppearanceSheet = remember { { showAppearanceSheet = true } }
  val closeAppearanceSheet = remember { { showAppearanceSheet = false } }
  val openChaptersSheet = remember { { showChaptersSheet = true } }
  val closeChaptersSheet = remember { { showChaptersSheet = false } }
  val openBookmarksSheet = remember { { showBookmarksSheet = true } }
  val closeBookmarksSheet = remember { { showBookmarksSheet = false } }

  val haptic = LocalHapticFeedback.current

  val onSentenceClickWithHaptic = remember(onSentenceClicked, haptic) {
    { index: Int ->
      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
      onSentenceClicked(index)
    }
  }

  val context = LocalContext.current
  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
      // Non-blocking: playback proceeds regardless of notification permission outcome.
    }
  var requestedNotificationOnce by remember { mutableStateOf(false) }

  val onPlayPauseWithHaptic = remember(onPlayPauseClicked, haptic, context, uiState.isPlaying, notificationPermissionLauncher) {
    {
      if (
        !requestedNotificationOnce &&
          !uiState.isPlaying &&
          Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
          ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
      ) {
        requestedNotificationOnce = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
      }
      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
      onPlayPauseClicked()
    }
  }

  val onRewindWithHaptic = remember(onRewind10SecondsClicked, haptic) {
    {
      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
      onRewind10SecondsClicked()
    }
  }

  val onSpeedChangeWithHaptic: (Float) -> Unit = remember(onSpeedChange, haptic) {
    { newSpeed ->
      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
      onSpeedChange(newSpeed)
    }
  }

  val openSpeedSheetWithHaptic = remember(openSpeedSheet, haptic) {
    {
      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
      openSpeedSheet()
    }
  }

  val commuteTime =
    formatRemainingReadingTime(
      sentences = uiState.sentencesList,
      currentIndex = uiState.currentSentenceIndex,
      speed = uiState.playbackSpeed,
    )
  val (elapsedSec, remainingSec) =
    remember(uiState.sentencesList, uiState.currentSentenceIndex, uiState.playbackSpeed) {
      if (uiState.sentencesList.isEmpty()) {
        0 to 0
      } else {
        val safeIdx = uiState.currentSentenceIndex.coerceIn(0, uiState.sentencesList.size)
        var elapsedMs = 0L
        var remainingMs = 0L
        for (i in uiState.sentencesList.indices) {
          val dur =
            ReaderPlayerViewModel.estimateSentenceDurationMs(
              uiState.sentencesList[i],
              uiState.playbackSpeed,
            )
          if (i < safeIdx) {
            elapsedMs += dur
          } else {
            remainingMs += dur
          }
        }
        (elapsedMs / 1000L).toInt() to (remainingMs / 1000L).toInt()
      }
    }

  LaunchedEffect(uiState.statusMessage) {
    val msg = uiState.statusMessage ?: return@LaunchedEffect
    snackbarHostState.showSnackbar(msg)
    onClearStatusMessage()
  }

  LaunchedEffect(isUserDragging) {
    if (isUserDragging) {
      isAutoScrollPaused = true
      lastManualScrollTimeMs = System.currentTimeMillis()
    }
  }

  LaunchedEffect(lastManualScrollTimeMs, isUserDragging) {
    if (isAutoScrollPaused && !isUserDragging && lastManualScrollTimeMs > 0L) {
      delay(AUTO_SCROLL_PAUSE_MS)
      isAutoScrollPaused = false
    }
  }

  LaunchedEffect(docKey, activeParagraphIndex, paragraphLayout.paragraphs.size, isAutoScrollPaused) {
    if (paragraphLayout.paragraphs.isNotEmpty() && activeParagraphIndex in paragraphLayout.paragraphs.indices) {
      if (isAutoScrollPaused && initialSnappedDocKey == docKey) {
        return@LaunchedEffect
      }
      if (listState.layoutInfo.viewportSize.height == 0) {
        snapshotFlow { listState.layoutInfo.viewportSize.height }
          .filter { it > 0 }
          .first()
      }
      val shouldAnimate = initialSnappedDocKey == docKey
      centerActiveSentence(listState, activeParagraphIndex, animate = shouldAnimate)
      initialSnappedDocKey = docKey
    }
  }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = themeState.mode.backgroundColor,
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      TopAppBar(
        navigationIcon = {
          if (onNavigateBack != null) {
            IconButton(
              onClick = onNavigateBack,
              modifier = Modifier.testTag("reader_back_button"),
            ) {
              Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.cd_back_to_library),
                tint = themeState.mode.textColor,
              )
            }
          }
        },
        title = {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            AnimatedVisibility(visible = uiState.isPlaying) {
              AudioWaveIndicator(
                isPlaying = uiState.isPlaying,
                color = themeState.mode.accentColor,
              )
            }
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = uiState.documentTitle.ifBlank { stringResource(R.string.app_name) },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = themeState.mode.textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              val engineLabel =
                stringResource(
                  when (uiState.activeEngine) {
                    ActiveTtsEngine.KOKORO_AI -> R.string.engine_badge_ai
                    ActiveTtsEngine.LOADING_KOKORO -> R.string.engine_badge_loading
                    ActiveTtsEngine.SYSTEM_TTS -> R.string.engine_badge_system
                  },
                )
              val styleTag = uiState.effectiveReadingStyle.label
              val castTag =
                if (uiState.isFullCastEnabled) " • ${stringResource(R.string.full_cast_badge)}" else ""
              val subtitleText =
                if (commuteTime.isNotEmpty()) "$engineLabel • $styleTag$castTag • $commuteTime"
                else "$engineLabel • $styleTag$castTag"
              Text(
                text = subtitleText,
                style =
                  MaterialTheme.typography.labelSmall.copy(
                    fontFeatureSettings = "tnum",
                    fontWeight = FontWeight.Medium,
                  ),
                color =
                  if (uiState.activeEngine == ActiveTtsEngine.KOKORO_AI) {
                    themeState.mode.accentColor
                  } else {
                    themeState.mode.textColor.copy(alpha = 0.72f)
                  },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        },
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = themeState.mode.backgroundColor,
            titleContentColor = themeState.mode.textColor,
          ),
        actions = {
          IconButton(
            onClick = openChaptersSheet,
            modifier = Modifier.testTag("reader_chapters_index_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.FormatListBulleted,
              contentDescription = stringResource(R.string.cd_chapters_index),
              tint =
                if (showChaptersSheet) themeState.mode.accentColor
                else themeState.mode.textColor,
            )
          }
          IconButton(
            onClick = openBookmarksSheet,
            modifier = Modifier.testTag("reader_bookmarks_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Bookmark,
              contentDescription = "Bookmarks",
              tint =
                if (showBookmarksSheet || uiState.bookmarkedIndices.isNotEmpty()) themeState.mode.accentColor
                else themeState.mode.textColor,
            )
          }
          IconButton(
            onClick = openAppearanceSheet,
            modifier = Modifier.testTag("reading_appearance_button"),
          ) {
            Surface(
              shape = RoundedCornerShape(8.dp),
              color = themeState.mode.surfaceColor,
              border = BorderStroke(1.dp, themeState.mode.textColor.copy(alpha = 0.25f)),
            ) {
              Text(
                text = "Aa",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = themeState.mode.textColor,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
              )
            }
          }
          Box {
            IconButton(
              onClick = { showMoreMenu = true },
              modifier = Modifier.testTag("reader_more_menu_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.MoreHoriz,
                contentDescription = stringResource(R.string.cd_reader_more_options),
                tint =
                  if (showCropOverlay) themeState.mode.accentColor
                  else themeState.mode.textColor,
              )
            }
            DropdownMenu(
              expanded = showMoreMenu,
              onDismissRequest = { showMoreMenu = false },
            ) {
              DropdownMenuItem(
                text = { Text(stringResource(R.string.reader_menu_fix_pronunciation)) },
                leadingIcon = {
                  Icon(
                    imageVector = Icons.Rounded.RecordVoiceOver,
                    contentDescription = null,
                  )
                },
                onClick = {
                  showMoreMenu = false
                  pronunciationTargetWord = lastSelectedWord
                },
                modifier = Modifier.testTag("reader_menu_fix_pronunciation"),
              )
              DropdownMenuItem(
                text = {
                  Text(
                    text = stringResource(R.string.reader_menu_crop_guides),
                    color =
                      if (showCropOverlay) themeState.mode.accentColor
                      else MaterialTheme.colorScheme.onSurface,
                  )
                },
                leadingIcon = {
                  Icon(
                    imageVector = Icons.Outlined.ContentCut,
                    contentDescription = null,
                    tint =
                      if (showCropOverlay) themeState.mode.accentColor
                      else MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                },
                trailingIcon =
                  if (showCropOverlay) {
                    {
                      Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = themeState.mode.accentColor,
                      )
                    }
                  } else {
                    null
                  },
                onClick = {
                  showMoreMenu = false
                  toggleCropOverlay()
                },
                modifier = Modifier.testTag("toggle_crop_overlay_button"),
              )
              if (uiState.sentencesList.isNotEmpty()) {
                HorizontalDivider()
                val currentNum = uiState.currentSentenceIndex + 1
                DropdownMenuItem(
                  text = { Text(stringResource(R.string.ab_loop_set_a, currentNum)) },
                  leadingIcon = {
                    Icon(
                      imageVector = Icons.Rounded.Repeat,
                      contentDescription = null,
                      tint =
                        if (uiState.loopStartIndex != null) themeState.mode.accentColor
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  },
                  onClick = {
                    showMoreMenu = false
                    onSetLoopStart()
                  },
                  modifier = Modifier.testTag("ab_loop_set_a_button"),
                )
                DropdownMenuItem(
                  text = { Text(stringResource(R.string.ab_loop_set_b, currentNum)) },
                  leadingIcon = {
                    Icon(
                      imageVector = Icons.Rounded.Repeat,
                      contentDescription = null,
                      tint =
                        if (uiState.loopEndIndex != null) themeState.mode.accentColor
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  },
                  onClick = {
                    showMoreMenu = false
                    onSetLoopEnd()
                  },
                  modifier = Modifier.testTag("ab_loop_set_b_button"),
                )
                if (uiState.loopStartIndex != null || uiState.loopEndIndex != null) {
                  DropdownMenuItem(
                    text = { Text(stringResource(R.string.ab_loop_clear)) },
                    leadingIcon = {
                      Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                      )
                    },
                    onClick = {
                      showMoreMenu = false
                      onClearLoop()
                    },
                    modifier = Modifier.testTag("ab_loop_clear_button"),
                  )
                }
              }
            }
          }
        },
      )
    },
    bottomBar = {
      val currentQuoteText =
        uiState.sentencesList.getOrNull(uiState.currentSentenceIndex)?.text.orEmpty().trim()
      val bookTitle = uiState.documentTitle.ifBlank { stringResource(R.string.app_name) }
      BottomPlayerBar(
        isPlaying = uiState.isPlaying,
        isBuffering = uiState.isBuffering,
        playbackSpeed = uiState.playbackSpeed,
        sleepTimerRemainingSec = uiState.sleepTimerRemainingSec,
        isSleepAtEndOfChapter = uiState.isSleepAtEndOfChapter,
        isCurrentBookmarked = uiState.currentSentenceIndex in uiState.bookmarkedIndices,
        currentSentenceIndex = uiState.currentSentenceIndex,
        totalSentences = uiState.sentencesList.size,
        elapsedSeconds = elapsedSec,
        remainingSeconds = remainingSec,
        surfaceColor = themeState.mode.surfaceColor,
        textColor = themeState.mode.textColor,
        accentColor = themeState.mode.accentColor,
        onAccentColor = themeState.mode.backgroundColor,
        onPlayPauseClicked = onPlayPauseWithHaptic,
        onRewind10SecondsClicked = onRewindWithHaptic,
        onSeekToSentence = onSentenceClickWithHaptic,
        onOpenSpeedSheet = openSpeedSheetWithHaptic,
        onOpenSleepSheet = openSleepSheet,
        onBookmarkQuote = onBookmarkQuote,
        canShareQuote = currentQuoteText.isNotEmpty(),
        onShareQuote = {
          if (hasProAccess) {
            uiScope.launch {
              QuoteCardSharer.shareQuote(context, bookTitle, currentQuoteText, themeState.mode)
            }
          } else {
            pendingQuoteTextForPrompt = currentQuoteText
            pendingProFeaturePrompt = com.example.security.ProFeature.QUOTE_CARD_EXPORT
          }
        },
      )
    },
  ) { innerPadding ->
    Column(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      ReaderStudioVoiceStrip(
        state = voicePackState,
        justActivated = voiceJustActivated,
        isDismissed = uiState.studioVoiceBannerDismissed,
        onDownload = onDownloadVoice,
        onCancel = onCancelVoiceDownload,
        onDismiss = onDismissStudioVoice,
        onDismissActivated = onDismissVoiceActivated,
        containerColor = themeState.mode.surfaceColor,
        contentColor = themeState.mode.textColor,
        accentColor = themeState.mode.accentColor,
        modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
      )

      if (BuildConfig.DEBUG && !uiState.debugEngineNotice.isNullOrBlank()) {
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = themeState.mode.surfaceColor,
          border = BorderStroke(1.dp, themeState.mode.accentColor.copy(alpha = 0.4f)),
          modifier = Modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("reader_debug_engine_notice"),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = uiState.debugEngineNotice,
              style = MaterialTheme.typography.bodySmall,
              color = themeState.mode.textColor,
              modifier = Modifier.weight(1f),
            )
            IconButton(
              onClick = onClearDebugEngineNotice,
              modifier = Modifier.testTag("reader_debug_engine_notice_dismiss"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Dismiss notice",
                tint = themeState.mode.textColor.copy(alpha = 0.65f),
                modifier = Modifier.size(18.dp),
              )
            }
          }
        }
      }

      AnimatedVisibility(
        visible = uiState.isCurrentDocHindi && uiState.isMissingOfflineHindiVoice && !uiState.hindiInstallBannerDismissed,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
      ) {
        Surface(
          shape = RoundedCornerShape(14.dp),
          color = themeState.mode.surfaceColor,
          border = BorderStroke(1.dp, themeState.mode.accentColor.copy(alpha = 0.35f)),
          modifier = Modifier.fillMaxWidth().testTag("reader_hindi_install_banner"),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = Icons.Rounded.Download,
              contentDescription = null,
              tint = themeState.mode.accentColor,
              modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = stringResource(R.string.hindi_reader_banner_title),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = themeState.mode.textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text = stringResource(R.string.hindi_reader_banner_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = themeState.mode.textColor.copy(alpha = 0.72f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
            TextButton(
              onClick = {
                val launched = launchInstallHindiTtsData(context)
                if (!launched) {
                  uiScope.launch {
                    snackbarHostState.showSnackbar(context.getString(R.string.hindi_system_install_unavailable))
                  }
                }
              },
              colors = ButtonDefaults.textButtonColors(contentColor = themeState.mode.accentColor),
              modifier = Modifier.heightIn(min = 48.dp).testTag("reader_install_hindi_button"),
            ) {
              Text(
                text = stringResource(R.string.hindi_system_install_button),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
              )
            }
            IconButton(
              onClick = onDismissHindiInstallBanner,
              modifier = Modifier.testTag("reader_dismiss_hindi_banner_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.cd_dismiss_hindi_banner),
                tint = themeState.mode.textColor.copy(alpha = 0.6f),
                modifier = Modifier.size(18.dp),
              )
            }
          }
        }
      }

      AnimatedVisibility(
        visible = uiState.loopStartIndex != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.padding(top = 4.dp),
      ) {
        val startNum = (uiState.loopStartIndex ?: 0) + 1
        val endIdx = uiState.loopEndIndex
        val loopLabel =
          if (endIdx != null) {
            stringResource(R.string.ab_loop_badge_full, startNum, endIdx + 1)
          } else {
            stringResource(R.string.ab_loop_badge_a_only, startNum)
          }
        Surface(
          shape = RoundedCornerShape(999.dp),
          color = themeState.mode.surfaceColor,
          border = BorderStroke(1.dp, themeState.mode.accentColor.copy(alpha = 0.5f)),
          modifier = Modifier.testTag("ab_loop_active_pill"),
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 12.dp, end = 2.dp),
          ) {
            Icon(
              imageVector = Icons.Rounded.Repeat,
              contentDescription = null,
              tint = themeState.mode.accentColor,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = loopLabel,
              style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
              fontWeight = FontWeight.SemiBold,
              color = themeState.mode.accentColor,
            )
            IconButton(
              onClick = onClearLoop,
              modifier = Modifier.testTag("ab_loop_pill_clear"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.ab_loop_clear),
                tint = themeState.mode.textColor.copy(alpha = 0.7f),
                modifier = Modifier.size(16.dp),
              )
            }
          }
        }
      }

      Box(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        contentAlignment = Alignment.TopCenter,
      ) {
        if (uiState.sentencesList.isEmpty()) {
          EmptyReaderState(
            modifier = Modifier.align(Alignment.Center),
            textColor = themeState.mode.textColor,
            accentColor = themeState.mode.accentColor,
          )
        } else {
          LazyColumn(
            state = listState,
            modifier = Modifier.widthIn(max = appearance.margin.maxWidthDp.dp).fillMaxSize().testTag("reader_sentence_list"),
            contentPadding = PaddingValues(horizontal = appearance.margin.horizontalPaddingDp.dp, vertical = 48.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            itemsIndexed(
              items = paragraphLayout.paragraphs,
              key = { _, block -> block.firstChunkIndex },
              contentType = { _, block -> block.isHeading },
            ) { _, block ->
              val isActiveParagraph = block.paragraphIndex == activeParagraphIndex
              val hasBookmark =
                (block.firstChunkIndex..block.lastChunkIndex).any { it in uiState.bookmarkedIndices }
              ParagraphBlockRow(
                block = block,
                isActiveParagraph = isActiveParagraph,
                activeSentenceIndex = if (isActiveParagraph) uiState.currentSentenceIndex else -1,
                hasBookmark = hasBookmark,
                appearance = appearance,
                themeMode = themeState.mode,
                onChunkClick = onSentenceClickWithHaptic,
                onWordLongPress = { word ->
                  lastSelectedWord = word
                  pronunciationTargetWord = word
                },
              )
            }
          }
        }

        androidx.compose.animation.AnimatedVisibility(
          visible =
            jumpToChapterTarget != null &&
              !jumpPillDismissed &&
              uiState.currentSentenceIndex < 5 &&
              uiState.sentencesList.isNotEmpty(),
          enter = fadeIn(),
          exit = fadeOut(),
          modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp, start = 16.dp, end = 16.dp),
        ) {
          val target = jumpToChapterTarget
          if (target != null) {
            Surface(
              shape = RoundedCornerShape(999.dp),
              color = themeState.mode.surfaceColor,
              border = BorderStroke(1.dp, themeState.mode.accentColor.copy(alpha = 0.45f)),
              shadowElevation = 6.dp,
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 16.dp, end = 2.dp),
              ) {
                Box(
                  contentAlignment = Alignment.CenterStart,
                  modifier =
                    Modifier.weight(1f, fill = false)
                      .heightIn(min = 48.dp)
                      .clip(RoundedCornerShape(999.dp))
                      .bouncyClickable(role = Role.Button) {
                        jumpPillDismissed = true
                        isAutoScrollPaused = false
                        onSentenceClickWithHaptic(target.chunkIndex)
                      }
                      .padding(end = 4.dp)
                      .testTag("jump_to_chapter_pill"),
                ) {
                  Text(
                    text = stringResource(R.string.jump_to_chapter_pill, target.title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = themeState.mode.accentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                }
                IconButton(
                  onClick = { jumpPillDismissed = true },
                  modifier = Modifier.testTag("dismiss_jump_to_chapter_button"),
                ) {
                  Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.cd_dismiss_jump_pill),
                    tint = themeState.mode.textColor.copy(alpha = 0.65f),
                    modifier = Modifier.size(16.dp),
                  )
                }
              }
            }
          }
        }

        ReaderOverlays(
          showCropOverlay = showCropOverlay,
          showReturnToAudio = isAutoScrollPaused && uiState.sentencesList.isNotEmpty(),
          topCropFraction = uiState.topCropFraction,
          bottomCropFraction = uiState.bottomCropFraction,
          accentColor = themeState.mode.accentColor,
          onAccentColor = themeState.mode.backgroundColor,
          onCropFractionsChanged = onCropFractionsChanged,
          onReturnToAudio = {
            isAutoScrollPaused = false
            lastManualScrollTimeMs = 0L
            if (paragraphLayout.paragraphs.isNotEmpty()) {
              val targetParagraphIndex =
                activeParagraphIndex.coerceIn(0, paragraphLayout.paragraphs.lastIndex)
              uiScope.launch {
                centerActiveSentence(listState, targetParagraphIndex, animate = true)
              }
            }
          },
          modifier = Modifier.matchParentSize(),
        )
      }
    }
  }

  if (showChaptersSheet) {
    ChaptersIndexSheet(
      chapters = chapterEntries,
      currentSentenceIndex = uiState.currentSentenceIndex,
      surfaceColor = themeState.mode.surfaceColor,
      textColor = themeState.mode.textColor,
      accentColor = themeState.mode.accentColor,
      onAccentColor = themeState.mode.backgroundColor,
      onSelectChapter = { targetIdx ->
        closeChaptersSheet()
        isAutoScrollPaused = false
        lastManualScrollTimeMs = 0L
        onSentenceClickWithHaptic(targetIdx)
      },
      onDismiss = closeChaptersSheet,
    )
  }

  if (showBookmarksSheet) {
    val bookTitle = uiState.documentTitle.ifBlank { stringResource(R.string.app_name) }
    BookmarksBottomSheet(
      bookTitle = bookTitle,
      bookmarks = bookmarkEntries,
      listenLog = uiState.listenLog,
      surfaceColor = themeState.mode.surfaceColor,
      textColor = themeState.mode.textColor,
      accentColor = themeState.mode.accentColor,
      onSelectBookmark = { targetIdx ->
        closeBookmarksSheet()
        isAutoScrollPaused = false
        lastManualScrollTimeMs = 0L
        onSentenceClickWithHaptic(targetIdx)
      },
      onRemoveBookmark = onRemoveBookmark,
      onSelectLogEntry = { targetIdx ->
        closeBookmarksSheet()
        isAutoScrollPaused = false
        lastManualScrollTimeMs = 0L
        onSentenceClickWithHaptic(targetIdx)
      },
      onClearListenLog = onClearListenLog,
      onShareQuote = { quote ->
        if (hasProAccess) {
          uiScope.launch {
            QuoteCardSharer.shareQuote(context, bookTitle, quote, themeState.mode)
          }
        } else {
          pendingQuoteTextForPrompt = quote
          pendingProFeaturePrompt = com.example.security.ProFeature.QUOTE_CARD_EXPORT
        }
      },
      onDismiss = closeBookmarksSheet,
    )
  }

  val targetWord = pronunciationTargetWord
  if (targetWord != null) {
    FixPronunciationDialog(
      initialWord = targetWord,
      onPreview = onPreviewPronunciation,
      onSave = { word, speakAs ->
        if (canSavePronunciationRule(word)) {
          onSavePronunciationRule(word, speakAs, false)
          pronunciationTargetWord = null
        } else {
          pronunciationTargetWord = null
          pendingProFeaturePrompt =
            com.example.security.ProFeature.UNLIMITED_PRONUNCIATION_RULES
        }
      },
      onDismiss = { pronunciationTargetWord = null },
    )
  }

  if (showAppearanceSheet) {
    AppearanceBottomSheet(
      themeState = themeState,
      appearance = appearance,
      selectedReadingStyle = uiState.selectedReadingStyle,
      effectiveReadingStyle = uiState.effectiveReadingStyle,
      manualSpeakerId = uiState.manualSpeakerId,
      activeBlendKey = uiState.activeBlendKey,
      previewingBlendKey = uiState.previewingBlendKey,
      availableSpeakersCount = uiState.availableSpeakersCount,
      isFullCastEnabled = uiState.isFullCastEnabled,
      isFullCastSuggested = uiState.isFullCastSuggested,
      castConfig = uiState.castConfig,
      previewingCastRole = uiState.previewingCastRole,
      previewingSpeakerId = uiState.previewingSpeakerId,
      onAppearanceChange = { updated ->
        themeState.updateFontScale(updated.fontScale)
        themeState.updateLineSpacing(updated.lineHeight.name)
      },
      onReadingStyleSelected = { style ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onReadingStyleSelected(style)
      },
      onSpeakerOverrideSelected = { speakerId ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onSpeakerOverrideSelected(speakerId)
      },
      onBlendSelected = { blend ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onBlendSelected(blend)
      },
      onPreviewBlend = { blend ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onPreviewBlend(blend)
      },
      onToggleFullCast = { enabled ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onToggleFullCast(enabled)
      },
      onCastVoiceSelected = { role, sid ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onCastVoiceSelected(role, sid)
      },
      onPreviewCastVoice = { role ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onPreviewCastVoice(role)
      },
      onPreviewVoiceBySpeakerId = { sid ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onPreviewVoiceBySpeakerId(sid)
      },
      onStopVoicePreview = onStopVoicePreview,
      hindiVoiceEngine = uiState.hindiVoiceEngine,
      systemHindiVoiceStatus = uiState.systemHindiVoiceStatus,
      onHindiVoiceEngineSelected = { engine ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onHindiVoiceEngineSelected(engine)
      },
      onRefreshSystemHindiVoices = onRefreshSystemHindiVoices,
      onShowMessage = { msg -> uiScope.launch { snackbarHostState.showSnackbar(msg) } },
      onDismiss = closeAppearanceSheet,
      hasProAccess = hasProAccess,
      onRequestProFeature = { feature ->
        pendingQuoteTextForPrompt = null
        pendingProFeaturePrompt = feature
      },
    )
  }

  val promptedFeature = pendingProFeaturePrompt
  if (promptedFeature != null) {
    val bookTitleForShare = uiState.documentTitle.ifBlank { stringResource(R.string.app_name) }
    val quoteToShare = pendingQuoteTextForPrompt
    com.example.ui.common.ProUpgradeDialog(
      feature = promptedFeature,
      onOpenPaywall = {
        closeAppearanceSheet()
        closeBookmarksSheet()
        onOpenPaywall()
      },
      onDismiss = {
        pendingProFeaturePrompt = null
        pendingQuoteTextForPrompt = null
      },
      secondaryActionLabel =
        if (promptedFeature == com.example.security.ProFeature.QUOTE_CARD_EXPORT && !quoteToShare.isNullOrBlank()) {
          stringResource(R.string.share_plain_text)
        } else {
          null
        },
      onSecondaryAction =
        if (promptedFeature == com.example.security.ProFeature.QUOTE_CARD_EXPORT && !quoteToShare.isNullOrBlank()) {
          { QuoteCardSharer.sharePlainTextQuote(context, bookTitleForShare, quoteToShare) }
        } else {
          null
        },
    )
  }

  if (showSpeedSheet) {
    SpeedPickerBottomSheet(
      currentSpeed = uiState.playbackSpeed,
      onSpeedChange = onSpeedChangeWithHaptic,
      onDismiss = closeSpeedSheet,
    )
  }

  if (showSleepSheet) {
    SleepTimerBottomSheet(
      remainingSec = uiState.sleepTimerRemainingSec,
      isEndOfChapter = uiState.isSleepAtEndOfChapter,
      shakeToExtendEnabled = themeState.shakeToExtendSleep,
      onToggleShakeToExtend = { enabled -> themeState.updateShakeToExtendSleep(enabled) },
      onSelectMinutes = { minutes ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onSetSleepTimer(minutes)
        closeSleepSheet()
      },
      onSelectEndOfChapter = {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onSetSleepEndOfChapter()
        closeSleepSheet()
      },
      onDismiss = closeSleepSheet,
    )
  }
}

@Composable
private fun ReaderOverlays(
  showCropOverlay: Boolean,
  showReturnToAudio: Boolean,
  topCropFraction: Float,
  bottomCropFraction: Float,
  accentColor: Color,
  onAccentColor: Color,
  onCropFractionsChanged: (Float, Float) -> Unit,
  onReturnToAudio: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(modifier = modifier, contentAlignment = Alignment.TopCenter) {
    AnimatedVisibility(
      visible = showCropOverlay,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier = Modifier.widthIn(max = 680.dp).fillMaxSize(),
    ) {
      ManualCropOverlay(
        topCropFraction = topCropFraction,
        bottomCropFraction = bottomCropFraction,
        onCropFractionsChanged = onCropFractionsChanged,
      )
    }

    AnimatedVisibility(
      visible = showReturnToAudio,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
    ) {
      Surface(
        shape = RoundedCornerShape(999.dp),
        color = accentColor,
        shadowElevation = 6.dp,
        modifier =
          Modifier.heightIn(min = 48.dp)
            .clip(RoundedCornerShape(999.dp))
            .bouncyClickable(
              role = Role.Button,
              onClick = onReturnToAudio,
            )
            .testTag("return_to_audio_pill"),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.PlayArrow,
            contentDescription = null,
            tint = onAccentColor,
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = stringResource(R.string.return_to_audio),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = onAccentColor,
          )
        }
      }
    }
  }
}

private suspend fun centerActiveSentence(
  listState: LazyListState,
  targetIndex: Int,
  animate: Boolean,
) {
  val layoutInfo = listState.layoutInfo
  val viewportHeight = layoutInfo.viewportSize.height
  if (viewportHeight <= 0) return

  val avgItemHeight =
    layoutInfo.visibleItemsInfo.map { it.size }.average().takeIf { it > 0 } ?: 90.0
  val targetOffset = -((viewportHeight - avgItemHeight.toInt()) / 2).coerceAtLeast(0)

  if (animate) {
    listState.animateScrollToItem(index = targetIndex, scrollOffset = targetOffset)
  } else {
    listState.scrollToItem(index = targetIndex, scrollOffset = targetOffset)
  }

  val afterLayout = listState.layoutInfo
  val item = afterLayout.visibleItemsInfo.firstOrNull { it.index == targetIndex }
  if (item != null) {
    val viewportCenter =
      (afterLayout.viewportStartOffset + afterLayout.viewportEndOffset) / 2f
    val fineDelta = (item.offset + item.size / 2f) - viewportCenter
    if (abs(fineDelta) > 6f) {
      if (animate) {
        listState.animateScrollBy(fineDelta, animationSpec = spring())
      } else {
        val adjustedOffset = (targetOffset + fineDelta.roundToInt())
        listState.scrollToItem(index = targetIndex, scrollOffset = adjustedOffset)
      }
    }
  }
}

@Composable
private fun formatRemainingReadingTime(
  sentences: List<SpeechChunk>,
  currentIndex: Int,
  speed: Float,
): String {
  if (sentences.isEmpty()) return ""
  val estimate =
    remember(sentences, currentIndex, speed) {
      val safeIndex = currentIndex.coerceIn(0, sentences.size)
      val remainingSentences = sentences.drop(safeIndex)
      if (remainingSentences.isEmpty()) {
        null
      } else {
        var wordCount = 0
        for (chunk in remainingSentences) {
          var inWord = false
          val text = chunk.text
          for (i in text.indices) {
            if (!text[i].isWhitespace()) {
              if (!inWord) {
                wordCount++
                inWord = true
              }
            } else {
              inWord = false
            }
          }
        }
        val safeSpeed =
          speed.coerceIn(
            ReaderPlayerViewModel.MIN_PLAYBACK_SPEED,
            ReaderPlayerViewModel.MAX_PLAYBACK_SPEED,
          )
        val wordsPerMinute = 150f * safeSpeed
        val minutesRemaining = (wordCount / wordsPerMinute).roundToInt().coerceAtLeast(1)
        val finishTime = Calendar.getInstance().apply { add(Calendar.MINUTE, minutesRemaining) }
        val finishString = SimpleDateFormat("h:mm a", Locale.getDefault()).format(finishTime.time)
        minutesRemaining to finishString
      }
    }
  return if (estimate == null) {
    stringResource(R.string.reader_finished)
  } else {
    stringResource(R.string.reader_remaining_time_finish, estimate.first, estimate.second)
  }
}

@Composable
private fun ParagraphBlockRow(
  block: ReaderParagraphBlock,
  isActiveParagraph: Boolean,
  activeSentenceIndex: Int,
  hasBookmark: Boolean,
  appearance: ReadingAppearance,
  themeMode: AppThemeMode,
  onChunkClick: (Int) -> Unit,
  onWordLongPress: (String) -> Unit,
) {
  val haptic = LocalHapticFeedback.current
  val animatedOpacity by animateFloatAsState(
    targetValue = if (isActiveParagraph) 1.0f else 0.60f,
    animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
    label = "paragraph_opacity",
  )

  val activeGlow = themeMode.accentColor.copy(alpha = 0.08f)
  val rowBgColor by animateColorAsState(
    targetValue = if (isActiveParagraph) activeGlow else Color.Transparent,
    animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
    label = "paragraph_bg_glow",
  )

  val context = LocalContext.current
  val bodyFontFamily = remember(context, appearance.fontFamily) {
    appearance.fontFamily.toComposeFontFamily(context)
  }
  val baseStyle =
    if (block.isHeading) {
      MaterialTheme.typography.headlineSmall.copy(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = (-0.5).sp,
        color = themeMode.textColor,
      )
    } else {
      MaterialTheme.typography.bodyLarge.copy(fontFamily = bodyFontFamily)
    }

  val rawScaledSize = baseStyle.fontSize.value * appearance.fontScale
  val flooredSize =
    if (appearance.isSimpleMode) {
      maxOf(rawScaledSize, if (block.isHeading) 26f else 20f)
    } else {
      rawScaledSize
    }
  val scaledFontSize = flooredSize.sp
  val scaledLineHeight = (scaledFontSize.value * appearance.lineHeight.multiplier).sp
  val textStyle = baseStyle.copy(
    fontSize = scaledFontSize,
    lineHeight = scaledLineHeight,
  )

  val inlineHighlightBg = themeMode.accentColor.copy(alpha = 0.28f)
  val inactiveInActiveParagraphColor = themeMode.textColor.copy(alpha = 0.72f)
  val passiveParagraphColor = themeMode.textColor.copy(alpha = 0.88f)

  val annotatedText =
    remember(block, activeSentenceIndex, isActiveParagraph, themeMode) {
      buildAnnotatedString {
        append(block.fullText)
        for (span in block.spans) {
          val isSentenceActive = isActiveParagraph && span.chunkIndex == activeSentenceIndex
          if (span.voiceRole == VoiceRole.DIALOGUE) {
            addStyle(
              style = SpanStyle(fontStyle = FontStyle.Italic),
              start = span.start,
              end = span.end,
            )
          }
          val spanColor =
            when {
              isSentenceActive -> themeMode.textColor
              isActiveParagraph -> inactiveInActiveParagraphColor
              else -> passiveParagraphColor
            }
          addStyle(
            style =
              SpanStyle(
                color = spanColor,
                background = if (isSentenceActive) inlineHighlightBg else Color.Transparent,
                fontWeight =
                  when {
                    block.isHeading -> FontWeight.ExtraBold
                    isSentenceActive -> FontWeight.Medium
                    else -> FontWeight.Normal
                  },
              ),
            start = span.start,
            end = span.end,
          )
          addStringAnnotation(
            tag = CHUNK_INDEX_ANNOTATION_TAG,
            annotation = span.chunkIndex.toString(),
            start = span.start,
            end = span.end,
          )
        }
      }
    }

  var textLayoutResult by remember(block.firstChunkIndex, block.fullText) {
    mutableStateOf<TextLayoutResult?>(null)
  }

  Column(modifier = Modifier.fillMaxWidth()) {
    if (block.hasSceneBreakBefore && !block.isHeading) {
      HorizontalDivider(
        modifier = Modifier.padding(horizontal = 48.dp, vertical = 14.dp),
        color = themeMode.textColor.copy(alpha = 0.16f),
      )
    }

    val topGap = if (block.isHeading) 14.dp else 0.dp
    Surface(
      shape = RoundedCornerShape(12.dp),
      color = rowBgColor,
      modifier =
        Modifier.fillMaxWidth()
          .padding(top = topGap)
          .defaultMinSize(minHeight = 48.dp)
          .graphicsLayer { alpha = animatedOpacity }
          .clip(RoundedCornerShape(12.dp))
          .drawBehind {
            if (isActiveParagraph) {
              drawRect(
                brush =
                  Brush.radialGradient(
                    colors =
                      listOf(
                        themeMode.accentColor.copy(alpha = 0.12f),
                        Color.Transparent,
                      ),
                    center = Offset(size.width * 0.3f, size.height / 2f),
                    radius = (size.width * 0.7f).coerceAtLeast(120f),
                  ),
              )
            }
          }
          .clickable { onChunkClick(block.firstChunkIndex) }
          .testTag("paragraph_item_${block.paragraphIndex}"),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
      ) {
        if (isActiveParagraph) {
          Box(
            modifier =
              Modifier.padding(top = 4.dp)
                .width(3.dp)
                .height(22.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(themeMode.accentColor),
          )
          Spacer(modifier = Modifier.width(8.dp))
        }

        Text(
          text = annotatedText,
          style = textStyle,
          onTextLayout = { textLayoutResult = it },
          modifier =
            Modifier.weight(1f).pointerInput(block, annotatedText, onChunkClick, onWordLongPress) {
              detectTapGestures(
                onTap = { tapOffset ->
                  val layout = textLayoutResult
                  val targetChunk =
                    if (layout != null) {
                      val charOffset = layout.getOffsetForPosition(tapOffset).coerceIn(0, annotatedText.length)
                      annotatedText
                        .getStringAnnotations(CHUNK_INDEX_ANNOTATION_TAG, charOffset, charOffset)
                        .firstOrNull()
                        ?.item
                        ?.toIntOrNull()
                        ?: block.firstChunkIndex
                    } else {
                      block.firstChunkIndex
                    }
                  onChunkClick(targetChunk)
                },
                onLongPress = { pressOffset ->
                  val layout = textLayoutResult ?: return@detectTapGestures
                  val charOffset = layout.getOffsetForPosition(pressOffset).coerceIn(0, annotatedText.length)
                  val word = extractWordAtOffset(annotatedText, charOffset) ?: return@detectTapGestures
                  haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                  onWordLongPress(word)
                },
              )
            },
        )

        if (hasBookmark) {
          Spacer(modifier = Modifier.width(8.dp))
          Icon(
            imageVector = Icons.Rounded.Bookmark,
            contentDescription = stringResource(R.string.quote_bookmarked),
            tint = themeMode.accentColor,
            modifier = Modifier.padding(top = 3.dp).size(18.dp),
          )
        }
      }
    }
  }
}

private fun isPronunciationWordChar(ch: Char): Boolean =
  ch.isLetterOrDigit() ||
    ch.category == CharCategory.NON_SPACING_MARK ||
    ch.category == CharCategory.COMBINING_SPACING_MARK

internal fun extractWordAtOffset(text: CharSequence, rawOffset: Int): String? {
  if (text.isEmpty()) return null
  var idx = rawOffset.coerceIn(0, text.lastIndex)
  if (text[idx].isWhitespace() && idx > 0) idx -= 1
  if (text[idx].isWhitespace()) return null
  var start = idx
  while (start > 0 && !text[start - 1].isWhitespace()) start--
  var end = idx + 1
  while (end < text.length && !text[end].isWhitespace()) end++
  while (start < end && !isPronunciationWordChar(text[start])) start++
  while (end > start && !isPronunciationWordChar(text[end - 1])) end--
  return if (start < end) text.subSequence(start, end).toString().trim().ifEmpty { null } else null
}

@Composable
private fun FixPronunciationDialog(
  initialWord: String,
  onPreview: (String) -> Unit,
  onSave: (String, String) -> Unit,
  onDismiss: () -> Unit,
) {
  var wordInput by remember(initialWord) { mutableStateOf(initialWord) }
  var soundInput by remember(initialWord) { mutableStateOf("") }
  val canPreview = soundInput.isNotBlank() || wordInput.isNotBlank()
  val canSave = wordInput.isNotBlank() && soundInput.isNotBlank()

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.reader_menu_fix_pronunciation)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          text = stringResource(R.string.fix_pronunciation_local_note),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
          value = wordInput,
          onValueChange = { wordInput = it },
          singleLine = true,
          label = { Text(stringResource(R.string.dictionary_word_label)) },
          modifier = Modifier.fillMaxWidth().testTag("fix_pronunciation_word_input"),
        )
        OutlinedTextField(
          value = soundInput,
          onValueChange = { soundInput = it },
          singleLine = true,
          label = { Text("Speak as") },
          modifier = Modifier.fillMaxWidth().testTag("fix_pronunciation_sound_input"),
        )
        TextButton(
          onClick = { onPreview(soundInput.ifBlank { wordInput }) },
          enabled = canPreview,
          modifier = Modifier.heightIn(min = 48.dp).testTag("fix_pronunciation_preview_button"),
        ) {
          Text("Preview")
        }
      }
    },
    confirmButton = {
      Button(
        onClick = { onSave(wordInput, soundInput) },
        enabled = canSave,
        modifier = Modifier.heightIn(min = 48.dp).testTag("fix_pronunciation_save_button"),
      ) {
        Text("Save")
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.heightIn(min = 48.dp).testTag("fix_pronunciation_cancel_button"),
      ) {
        Text("Cancel")
      }
    },
  )
}

@Composable
private fun EmptyReaderState(
  modifier: Modifier = Modifier,
  textColor: Color = Color.Unspecified,
  accentColor: Color = Color.Unspecified,
) {
  Column(
    modifier = modifier.padding(horizontal = 32.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Icon(
      imageVector = Icons.Rounded.AutoStories,
      contentDescription = null,
      tint = if (accentColor != Color.Unspecified) accentColor else MaterialTheme.colorScheme.primary,
      modifier = Modifier.size(48.dp),
    )
    Text(
      text = stringResource(R.string.empty_reader_message),
      style = MaterialTheme.typography.bodyLarge,
      color = if (textColor != Color.Unspecified) textColor.copy(alpha = 0.7f) else MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
  }
}
