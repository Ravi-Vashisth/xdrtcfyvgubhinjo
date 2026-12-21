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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.HindiVoiceEngine
import com.example.data.VoicePackState
import com.example.engine.audio.ActiveTtsEngine
import com.example.engine.text.CastRole
import com.example.engine.text.ReadingStyle
import com.example.engine.text.SpeechChunk
import com.example.engine.text.VoiceRole
import com.example.ui.common.bouncyClickable
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.LocalAppTheme
import com.example.ui.voices.StudioVoiceDownloadBanner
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
)

@Composable
fun ReaderPlayerScreen(
  viewModel: ReaderPlayerViewModel,
  modifier: Modifier = Modifier,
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
  val onCropFractionsChanged = remember(viewModel) { viewModel::onCropFractionsChanged }
  val onClearStatus = remember(viewModel) { viewModel::clearStatusMessage }
  val onDownloadVoice = remember(viewModel) { viewModel.voicePackManager::startDownload }
  val onCancelVoiceDownload = remember(viewModel) { viewModel.voicePackManager::cancelDownload }
  val onDismissVoiceActivated = remember(viewModel) { viewModel.voicePackManager::clearActivationNotice }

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
    onCropFractionsChanged = onCropFractionsChanged,
    onClearStatusMessage = onClearStatus,
    onDownloadVoice = onDownloadVoice,
    onCancelVoiceDownload = onCancelVoiceDownload,
    onDismissVoiceActivated = onDismissVoiceActivated,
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
  onReadingStyleSelected: (ReadingStyle) -> Unit = {},
  onSpeakerOverrideSelected: (Int?) -> Unit = {},
  onToggleFullCast: (Boolean) -> Unit = {},
  onCastVoiceSelected: (CastRole, Int?) -> Unit = { _, _ -> },
  onPreviewCastVoice: (CastRole) -> Unit = {},
  onPreviewVoiceBySpeakerId: (Int) -> Unit = {},
  onStopVoicePreview: () -> Unit = {},
  onHindiVoiceEngineSelected: (HindiVoiceEngine) -> Unit = {},
  onRefreshSystemHindiVoices: () -> Unit = {},
  onDismissHindiInstallBanner: () -> Unit = {},
  voicePackState: VoicePackState = VoicePackState.Ready,
  voiceJustActivated: Boolean = false,
  onDownloadVoice: () -> Unit = {},
  onCancelVoiceDownload: () -> Unit = {},
  onDismissVoiceActivated: () -> Unit = {},
  onNavigateBack: (() -> Unit)? = null,
) {
  if (onNavigateBack != null) {
    BackHandler(onBack = onNavigateBack)
  }
  val docKey = uiState.documentId ?: uiState.documentTitle
  val listState =
    remember(docKey) {
      LazyListState(firstVisibleItemIndex = uiState.currentSentenceIndex.coerceAtLeast(0))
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
  var jumpPillDismissed by remember(docKey) { mutableStateOf(false) }
  val chapterEntries = remember(uiState.sentencesList) { buildChapterIndex(uiState.sentencesList) }
  val jumpToChapterTarget = remember(chapterEntries) {
    findFirstMainChapterTarget(chapterEntries, minChunkIndex = 8)
  }
  val appearance =
    ReadingAppearance(
      fontScale = themeState.fontScale,
      lineHeight = ReaderLineHeight.fromNameOrNormal(themeState.lineSpacing),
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

  LaunchedEffect(docKey, uiState.currentSentenceIndex, uiState.sentencesList.size, isAutoScrollPaused) {
    if (uiState.sentencesList.isNotEmpty() && uiState.currentSentenceIndex in uiState.sentencesList.indices) {
      if (isAutoScrollPaused && initialSnappedDocKey == docKey) {
        return@LaunchedEffect
      }
      if (listState.layoutInfo.viewportSize.height == 0) {
        snapshotFlow { listState.layoutInfo.viewportSize.height }
          .filter { it > 0 }
          .first()
      }
      val shouldAnimate = initialSnappedDocKey == docKey
      centerActiveSentence(listState, uiState.currentSentenceIndex, animate = shouldAnimate)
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
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            AudioWaveIndicator(
              isPlaying = uiState.isPlaying,
              color = themeState.mode.accentColor,
            )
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
          IconButton(
            onClick = toggleCropOverlay,
            modifier = Modifier.testTag("toggle_crop_overlay_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.ContentCut,
              contentDescription = stringResource(R.string.cd_toggle_crop_guides),
              tint =
                if (showCropOverlay) themeState.mode.accentColor
                else themeState.mode.textColor.copy(alpha = 0.5f),
            )
          }
        },
      )
    },
    bottomBar = {
      BottomPlayerBar(
        isPlaying = uiState.isPlaying,
        isBuffering = uiState.isBuffering,
        playbackSpeed = uiState.playbackSpeed,
        sleepTimerRemainingSec = uiState.sleepTimerRemainingSec,
        isSleepAtEndOfChapter = uiState.isSleepAtEndOfChapter,
        isCurrentBookmarked = uiState.currentSentenceIndex in uiState.bookmarkedIndices,
        currentSentenceIndex = uiState.currentSentenceIndex,
        totalSentences = uiState.sentencesList.size,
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
      )
    },
  ) { innerPadding ->
    Column(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      StudioVoiceDownloadBanner(
        state = voicePackState,
        justActivated = voiceJustActivated,
        onDownload = onDownloadVoice,
        onCancel = onCancelVoiceDownload,
        onDismissActivated = onDismissVoiceActivated,
        containerColor = themeState.mode.surfaceColor,
        contentColor = themeState.mode.textColor,
        accentColor = themeState.mode.accentColor,
        accentContentColor = themeState.mode.backgroundColor,
        modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
      )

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
            modifier = Modifier.widthIn(max = 680.dp).fillMaxSize().testTag("reader_sentence_list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 48.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            itemsIndexed(
              items = uiState.sentencesList,
              key = { index, _ -> index },
              contentType = { _, chunk -> chunk.voiceRole },
            ) { index, chunk ->
              SentenceRow(
                index = index,
                chunk = chunk,
                isActive = index == uiState.currentSentenceIndex,
                isBookmarked = index in uiState.bookmarkedIndices,
                appearance = appearance,
                themeMode = themeState.mode,
                onClick = onSentenceClickWithHaptic,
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
            uiScope.launch {
              centerActiveSentence(listState, uiState.currentSentenceIndex, animate = true)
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

  if (showAppearanceSheet) {
    AppearanceBottomSheet(
      themeState = themeState,
      appearance = appearance,
      selectedReadingStyle = uiState.selectedReadingStyle,
      effectiveReadingStyle = uiState.effectiveReadingStyle,
      manualSpeakerId = uiState.manualSpeakerId,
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
        themeState.updateDefaultReadingStyle(style.name)
      },
      onSpeakerOverrideSelected = { speakerId ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onSpeakerOverrideSelected(speakerId)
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
        val safeSpeed = speed.coerceIn(0.5f, 2.5f)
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
private fun SentenceRow(
  index: Int,
  chunk: SpeechChunk,
  isActive: Boolean,
  isBookmarked: Boolean,
  appearance: ReadingAppearance,
  themeMode: AppThemeMode,
  onClick: (Int) -> Unit,
) {
  val animatedOpacity by animateFloatAsState(
    targetValue = if (isActive) 1.0f else 0.45f,
    animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing),
    label = "sentence_opacity",
  )

  val activeGlow = themeMode.accentColor.copy(alpha = 0.20f)

  val rowBgColor by animateColorAsState(
    targetValue = if (isActive) activeGlow else Color.Transparent,
    animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing),
    label = "sentence_bg_glow",
  )

  val clickHandler = remember(index, onClick) { { onClick(index) } }

  val baseStyle =
    when (chunk.voiceRole) {
      VoiceRole.HEADING ->
        MaterialTheme.typography.headlineSmall.copy(
          fontFamily = FontFamily.Serif,
          fontWeight = FontWeight.ExtraBold,
          letterSpacing = (-0.5).sp,
          color = themeMode.textColor,
        )
      VoiceRole.DIALOGUE -> MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic)
      VoiceRole.NARRATION -> MaterialTheme.typography.bodyLarge
    }

  val scaledFontSize = (baseStyle.fontSize.value * appearance.fontScale).sp
  val scaledLineHeight = (scaledFontSize.value * appearance.lineHeight.multiplier).sp
  val textStyle = baseStyle.copy(
    fontSize = scaledFontSize,
    lineHeight = scaledLineHeight,
  )

  val textColor =
    if (isActive) themeMode.textColor
    else themeMode.textColor.copy(alpha = 0.85f)

  val topGap = if (chunk.voiceRole == VoiceRole.HEADING) 12.dp else 0.dp
  val startIndent = if (chunk.voiceRole == VoiceRole.DIALOGUE) 8.dp else 0.dp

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
          if (isActive) {
            drawRect(
              brush =
                Brush.radialGradient(
                  colors =
                    listOf(
                      themeMode.accentColor.copy(alpha = 0.18f),
                      Color.Transparent,
                    ),
                  center = Offset(size.width * 0.35f, size.height / 2f),
                  radius = (size.width * 0.65f).coerceAtLeast(100f),
                ),
            )
          }
        }
        .clickable(onClick = clickHandler)
        .testTag("sentence_item_$index"),
  ) {
    Row(
      modifier =
        Modifier.fillMaxWidth()
          .padding(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (isActive) {
        Box(
          modifier =
            Modifier.width(3.5.dp)
              .height(26.dp)
              .clip(RoundedCornerShape(2.dp))
              .background(themeMode.accentColor),
        )
        Spacer(modifier = Modifier.width(8.dp))
      }

      if (startIndent > 0.dp) {
        Spacer(modifier = Modifier.width(startIndent))
      }

      Text(
        text = chunk.text,
        style = textStyle,
        color = textColor,
        modifier = Modifier.weight(1f),
      )

      if (isBookmarked) {
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
          imageVector = Icons.Rounded.Bookmark,
          contentDescription = stringResource(R.string.quote_bookmarked),
          tint = themeMode.accentColor,
          modifier = Modifier.size(18.dp),
        )
      }
    }
  }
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
