package com.example.ui.reader

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.HindiVoiceEngine
import com.example.data.VoicePackState
import com.example.engine.audio.ActiveTtsEngine
import com.example.engine.audio.SystemHindiVoiceStatus
import com.example.engine.text.CastRole
import com.example.engine.text.CastVoiceConfig
import com.example.engine.text.CharacterCastEngine
import com.example.engine.text.ReadingStyle
import com.example.engine.text.ReadingStyleEngine
import com.example.engine.text.SpeechChunk
import com.example.engine.text.VoiceRole
import com.example.ui.common.bouncyClickable
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.LocalAppTheme
import com.example.ui.voices.AllStudioVoicesSheet
import com.example.ui.voices.HindiVoiceEngineSelector
import com.example.ui.voices.StudioVoiceDownloadBanner
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val SPEED_PRESETS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
private val SLEEP_TIMER_PRESETS_MIN = listOf(15, 30, 45)
private const val AUTO_SCROLL_PAUSE_MS = 5_000L

enum class ReaderLineHeight(val label: String, val multiplier: Float) {
  COMPACT("Compact", 1.2f),
  NORMAL("Normal", 1.45f),
  RELAXED("Relaxed", 1.75f),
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

  val commuteTime = remember(
    uiState.sentencesList,
    uiState.currentSentenceIndex,
    uiState.playbackSpeed,
  ) {
    formatRemainingReadingTime(
      sentences = uiState.sentencesList,
      currentIndex = uiState.currentSentenceIndex,
      speed = uiState.playbackSpeed,
    )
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
        visible = showCropOverlay,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.widthIn(max = 680.dp).fillMaxSize(),
      ) {
        ManualCropOverlay(
          topCropFraction = uiState.topCropFraction,
          bottomCropFraction = uiState.bottomCropFraction,
          onCropFractionsChanged = onCropFractionsChanged,
        )
      }

      androidx.compose.animation.AnimatedVisibility(
        visible = isAutoScrollPaused && uiState.sentencesList.isNotEmpty(),
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
      ) {
        Surface(
          shape = RoundedCornerShape(999.dp),
          color = themeState.mode.accentColor,
          shadowElevation = 6.dp,
          modifier =
            Modifier.heightIn(min = 48.dp)
              .clip(RoundedCornerShape(999.dp))
              .bouncyClickable(
                role = Role.Button,
                onClick = {
                  isAutoScrollPaused = false
                  lastManualScrollTimeMs = 0L
                  uiScope.launch {
                    centerActiveSentence(listState, uiState.currentSentenceIndex, animate = true)
                  }
                },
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
              tint = themeState.mode.backgroundColor,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text = stringResource(R.string.return_to_audio),
              style = MaterialTheme.typography.labelLarge,
              fontWeight = FontWeight.Bold,
              color = themeState.mode.backgroundColor,
            )
          }
        }
      }
    }
  }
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
fun AudioWaveIndicator(
  isPlaying: Boolean,
  modifier: Modifier = Modifier,
  color: Color = Color(0xFFFFB74D),
) {
  val infiniteTransition = rememberInfiniteTransition(label = "audio_wave_transition")

  val phase by
    infiniteTransition.animateFloat(
      initialValue = 0f,
      targetValue = (2f * Math.PI).toFloat(),
      animationSpec =
        infiniteRepeatable(
          animation = tween(durationMillis = 1100, easing = LinearEasing),
          repeatMode = RepeatMode.Restart,
        ),
      label = "wave_sine_phase",
    )

  val playProgress by
    animateFloatAsState(
      targetValue = if (isPlaying) 1f else 0f,
      animationSpec =
        spring(
          dampingRatio = Spring.DampingRatioMediumBouncy,
          stiffness = Spring.StiffnessLow,
        ),
      label = "wave_play_factor",
    )

  val density = LocalDensity.current
  val barWidthPx = with(density) { 3.dp.toPx() }
  val barSpacingPx = with(density) { 3.dp.toPx() }
  val minHeightPx = with(density) { 4.dp.toPx() }
  val maxHeightPx = with(density) { 18.dp.toPx() }

  Canvas(
    modifier =
      modifier
        .size(width = 22.dp, height = 24.dp)
        .testTag("audio_wave_indicator"),
  ) {
    val totalWaveWidth = (3 * barWidthPx) + (2 * barSpacingPx)
    val startX = (size.width - totalWaveWidth) / 2f
    val centerY = size.height / 2f
    val cornerRadius = CornerRadius(barWidthPx / 2f, barWidthPx / 2f)

    for (i in 0 until 3) {
      val barPhase = phase + (i * 1.85f)
      val sine1 = (kotlin.math.sin(barPhase) + 1f) / 2f
      val sine2 = (kotlin.math.sin(barPhase * 1.5f + 0.8f) + 1f) / 2f
      val waveFactor = (sine1 * 0.70f) + (sine2 * 0.30f)

      val dynamicHeightPx = minHeightPx + waveFactor * (maxHeightPx - minHeightPx)
      val barH = lerp(minHeightPx, dynamicHeightPx, playProgress).coerceIn(minHeightPx, maxHeightPx)

      val barX = startX + i * (barWidthPx + barSpacingPx)
      val topY = centerY - barH / 2f
      drawRoundRect(
        color = color,
        topLeft = Offset(barX, topY),
        size = Size(barWidthPx, barH),
        cornerRadius = cornerRadius,
      )
    }
  }
}

private fun formatRemainingReadingTime(
  sentences: List<SpeechChunk>,
  currentIndex: Int,
  speed: Float,
): String {
  if (sentences.isEmpty()) return ""
  val safeIndex = currentIndex.coerceIn(0, sentences.size)
  val remainingSentences = sentences.drop(safeIndex)
  if (remainingSentences.isEmpty()) return "Finished"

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

  val finishTime = Calendar.getInstance().apply {
    add(Calendar.MINUTE, minutesRemaining)
  }
  val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
  val finishString = timeFormat.format(finishTime.time)

  return "$minutesRemaining min remaining • Finishes ~$finishString"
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

  val activeGlow = Color(0x33FFB74D)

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
private fun ManualCropOverlay(
  topCropFraction: Float,
  bottomCropFraction: Float,
  onCropFractionsChanged: (Float, Float) -> Unit,
) {
  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val density = LocalDensity.current
    val heightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
    val maxCropPx = heightPx * 0.25f

    var topPx by remember(topCropFraction, heightPx) { mutableFloatStateOf(topCropFraction * heightPx) }
    var bottomPx by
      remember(bottomCropFraction, heightPx) { mutableFloatStateOf(bottomCropFraction * heightPx) }
    var draggingTop by remember { mutableStateOf(false) }
    var draggingBottom by remember { mutableStateOf(false) }

    val guideColor = MaterialTheme.colorScheme.primary
    val shadeColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f)

    Box(
      modifier =
        Modifier.fillMaxWidth()
          .height(with(density) { topPx.toDp() })
          .background(shadeColor)
          .align(Alignment.TopCenter),
    )

    Box(
      modifier =
        Modifier.fillMaxWidth()
          .offset { IntOffset(0, (topPx - with(density) { 24.dp.toPx() }).roundToInt()) }
          .minimumInteractiveComponentSize()
          .height(48.dp)
          .pointerInput(heightPx, bottomPx) {
            detectVerticalDragGestures(
              onDragStart = { draggingTop = true },
              onDragEnd = {
                draggingTop = false
                onCropFractionsChanged(topPx / heightPx, bottomPx / heightPx)
              },
              onDragCancel = { draggingTop = false },
              onVerticalDrag = { _, dragAmount ->
                topPx = (topPx + dragAmount).coerceIn(0f, maxCropPx)
              },
            )
          }
          .testTag("top_crop_guideline"),
      contentAlignment = Alignment.Center,
    ) {
      HorizontalDivider(
        thickness = if (draggingTop) 2.dp else 1.dp,
        color = guideColor.copy(alpha = if (draggingTop) 0.9f else 0.42f),
      )
      Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (draggingTop) 0.95f else 0.72f),
        tonalElevation = 2.dp,
      ) {
        Text(
          text = stringResource(R.string.crop_top_label, ((topPx / heightPx) * 100).roundToInt()),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
      }
    }

    Box(
      modifier =
        Modifier.fillMaxWidth()
          .height(with(density) { bottomPx.toDp() })
          .background(shadeColor)
          .align(Alignment.BottomCenter),
    )

    Box(
      modifier =
        Modifier.fillMaxWidth()
          .align(Alignment.BottomCenter)
          .offset { IntOffset(0, (-bottomPx + with(density) { 24.dp.toPx() }).roundToInt()) }
          .minimumInteractiveComponentSize()
          .height(48.dp)
          .pointerInput(heightPx, topPx) {
            detectVerticalDragGestures(
              onDragStart = { draggingBottom = true },
              onDragEnd = {
                draggingBottom = false
                onCropFractionsChanged(topPx / heightPx, bottomPx / heightPx)
              },
              onDragCancel = { draggingBottom = false },
              onVerticalDrag = { _, dragAmount ->
                bottomPx = (bottomPx - dragAmount).coerceIn(0f, maxCropPx)
              },
            )
          }
          .testTag("bottom_crop_guideline"),
      contentAlignment = Alignment.Center,
    ) {
      HorizontalDivider(
        thickness = if (draggingBottom) 2.dp else 1.dp,
        color = guideColor.copy(alpha = if (draggingBottom) 0.9f else 0.42f),
      )
      Surface(
        shape = RoundedCornerShape(999.dp),
        color =
          MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (draggingBottom) 0.95f else 0.72f),
        tonalElevation = 2.dp,
      ) {
        Text(
          text =
            stringResource(R.string.crop_bottom_label, ((bottomPx / heightPx) * 100).roundToInt()),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
      }
    }
  }
}

@Composable
private fun WavyProgressScrubber(
  currentSentenceIndex: Int,
  totalSentences: Int,
  isPlaying: Boolean,
  accentColor: Color,
  textColor: Color,
  onSeek: (Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  val safeTotal = totalSentences.coerceAtLeast(1)
  val targetProgress =
    if (safeTotal > 1) {
      (currentSentenceIndex.toFloat() / (safeTotal - 1)).coerceIn(0f, 1f)
    } else {
      0f
    }

  var isDragging by remember { mutableStateOf(false) }
  var dragProgress by remember { mutableFloatStateOf(0f) }
  val activeProgress = if (isDragging) dragProgress else targetProgress

  val infiniteTransition = rememberInfiniteTransition(label = "wavy_scrubber_transition")
  val wavePhase by
    infiniteTransition.animateFloat(
      initialValue = 0f,
      targetValue = (2f * Math.PI).toFloat(),
      animationSpec =
        infiniteRepeatable(
          animation = tween(durationMillis = 1800, easing = LinearEasing),
          repeatMode = RepeatMode.Restart,
        ),
      label = "wavy_scrubber_phase",
    )

  val density = LocalDensity.current
  val amplitudePx = with(density) { 3.dp.toPx() }
  val thumbRadiusPx = with(density) { 6.dp.toPx() }
  val strokeWidthPx = with(density) { 3.5.dp.toPx() }
  val haptic = LocalHapticFeedback.current

  Canvas(
    modifier =
      modifier
        .fillMaxWidth()
        .height(30.dp)
        .pointerInput(safeTotal) {
          detectHorizontalDragGestures(
            onDragStart = { offset ->
              isDragging = true
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              val startX = thumbRadiusPx + 4f
              val endX = size.width - thumbRadiusPx - 4f
              val trackW = (endX - startX).coerceAtLeast(1f)
              dragProgress = ((offset.x - startX) / trackW).coerceIn(0f, 1f)
            },
            onDragEnd = {
              isDragging = false
              val newIndex = (dragProgress * (safeTotal - 1)).roundToInt().coerceIn(0, safeTotal - 1)
              onSeek(newIndex)
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            },
            onDragCancel = { isDragging = false },
            onHorizontalDrag = { change, _ ->
              val startX = thumbRadiusPx + 4f
              val endX = size.width - thumbRadiusPx - 4f
              val trackW = (endX - startX).coerceAtLeast(1f)
              val p = ((change.position.x - startX) / trackW).coerceIn(0f, 1f)
              val oldIdx = (dragProgress * (safeTotal - 1)).roundToInt()
              val newIdx = (p * (safeTotal - 1)).roundToInt()
              if (oldIdx != newIdx) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              }
              dragProgress = p
            },
          )
        }
        .pointerInput(safeTotal) {
          detectTapGestures { offset ->
            val startX = thumbRadiusPx + 4f
            val endX = size.width - thumbRadiusPx - 4f
            val trackW = (endX - startX).coerceAtLeast(1f)
            val p = ((offset.x - startX) / trackW).coerceIn(0f, 1f)
            val newIdx = (p * (safeTotal - 1)).roundToInt().coerceIn(0, safeTotal - 1)
            onSeek(newIdx)
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
          }
        }
        .testTag("wavy_progress_scrubber"),
  ) {
    val startX = thumbRadiusPx + 4f
    val endX = size.width - thumbRadiusPx - 4f
    val trackWidth = (endX - startX).coerceAtLeast(1f)
    val currentX = (startX + activeProgress * trackWidth).coerceIn(startX, endX)
    val centerY = size.height / 2f

    // 1. Unplayed progress line (flat)
    if (currentX < endX) {
      drawLine(
        color = textColor.copy(alpha = 0.20f),
        start = Offset(currentX, centerY),
        end = Offset(endX, centerY),
        strokeWidth = strokeWidthPx,
        cap = StrokeCap.Round,
      )
    }

    // 2. Played active progress line (animated smooth sine wave when isPlaying)
    if (currentX > startX) {
      val playedDist = currentX - startX
      if (isPlaying && playedDist > 8f) {
        val path =
          Path().apply {
            moveTo(startX, centerY)
            val waveCycles = lerp(2.0f, 5.0f, activeProgress)
            val frequency = (waveCycles * 2f * Math.PI.toFloat()) / playedDist
            val stepPx = 3f
            var x = startX
            while (x < currentX) {
              val relX = x - startX
              val envelope = kotlin.math.sin((relX / playedDist).coerceIn(0f, 1f) * Math.PI.toFloat())
              val y = centerY + kotlin.math.sin(relX * frequency - wavePhase) * amplitudePx * envelope
              lineTo(x, y)
              x += stepPx
            }
            lineTo(currentX, centerY)
          }
        drawPath(
          path = path,
          color = accentColor,
          style = Stroke(width = strokeWidthPx, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
      } else {
        drawLine(
          color = accentColor,
          start = Offset(startX, centerY),
          end = Offset(currentX, centerY),
          strokeWidth = strokeWidthPx,
          cap = StrokeCap.Round,
        )
      }
    }

    // 3. Tactile circular thumb scrubber with haptic feel
    val thumbGlowRadius = if (isDragging) thumbRadiusPx * 2.2f else thumbRadiusPx * 1.6f
    drawCircle(
      color = accentColor.copy(alpha = if (isDragging) 0.35f else 0.16f),
      radius = thumbGlowRadius,
      center = Offset(currentX, centerY),
    )
    val thumbCoreRadius = if (isDragging) thumbRadiusPx * 1.2f else thumbRadiusPx
    drawCircle(
      color = accentColor,
      radius = thumbCoreRadius,
      center = Offset(currentX, centerY),
    )
    drawCircle(
      color = Color.White,
      radius = thumbRadiusPx * 0.45f,
      center = Offset(currentX, centerY),
    )
  }
}

@Composable
private fun BottomPlayerBar(
  isPlaying: Boolean,
  isBuffering: Boolean,
  playbackSpeed: Float,
  sleepTimerRemainingSec: Long?,
  isSleepAtEndOfChapter: Boolean,
  isCurrentBookmarked: Boolean,
  currentSentenceIndex: Int,
  totalSentences: Int,
  surfaceColor: Color,
  textColor: Color,
  accentColor: Color,
  onPlayPauseClicked: () -> Unit,
  onRewind10SecondsClicked: () -> Unit,
  onSeekToSentence: (Int) -> Unit,
  onOpenSpeedSheet: () -> Unit,
  onOpenSleepSheet: () -> Unit,
  onBookmarkQuote: () -> Unit,
) {
  Box(
    modifier =
      Modifier.fillMaxWidth()
        .drawBehind {
          // Ambient aura background glow behind the floating island
          drawRect(
            brush =
              Brush.radialGradient(
                colors = listOf(accentColor.copy(alpha = 0.20f), Color.Transparent),
                center = Offset(size.width / 2f, size.height * 0.70f),
                radius = (size.width * 0.55f).coerceAtLeast(180f),
              ),
          )
        }
        .windowInsetsPadding(
          WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
        )
        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp, top = 6.dp),
    contentAlignment = Alignment.Center,
  ) {
    Surface(
      shape = RoundedCornerShape(36.dp),
      color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f),
      shadowElevation = 12.dp,
      tonalElevation = 6.dp,
      border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
      modifier =
        Modifier.widthIn(max = 560.dp)
          .fillMaxWidth()
          .testTag("floating_pill_player_bar"),
    ) {
      Column(
        modifier =
          Modifier.fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        // Expressive Wavy Progress Scrubber
        WavyProgressScrubber(
          currentSentenceIndex = currentSentenceIndex,
          totalSentences = totalSentences,
          isPlaying = isPlaying,
          accentColor = accentColor,
          textColor = textColor,
          onSeek = onSeekToSentence,
        )

        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Surface(
            shape = RoundedCornerShape(999.dp),
            color = textColor.copy(alpha = 0.10f),
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .clip(RoundedCornerShape(999.dp))
                .bouncyClickable(
                  role = Role.Button,
                  onClick = onOpenSpeedSheet,
                )
                .testTag("speed_pill_button"),
          ) {
            Text(
              text = String.format(Locale.US, "%.1fx", playbackSpeed),
              style =
                MaterialTheme.typography.labelLarge.copy(
                  fontFeatureSettings = "tnum",
                  fontWeight = FontWeight.Bold,
                ),
              color = textColor,
              modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
          }

          Surface(
            shape = CircleShape,
            color = Color.Transparent,
            modifier =
              Modifier.size(48.dp)
                .clip(CircleShape)
                .bouncyClickable(
                  role = Role.Button,
                  onClick = onRewind10SecondsClicked,
                )
                .testTag("rewind_10s_button"),
          ) {
            Box(contentAlignment = Alignment.Center) {
              Icon(
                imageVector = Icons.Rounded.Replay10,
                contentDescription = stringResource(R.string.cd_rewind_10s),
                tint = textColor,
                modifier = Modifier.size(26.dp),
              )
            }
          }

          // Center Play/Pause button: Oversized 68dp rounded squircle with vibrant accent container & spring-scale press physics
          Surface(
            shape = RoundedCornerShape(24.dp),
            color = accentColor,
            shadowElevation = 6.dp,
            modifier =
              Modifier.size(68.dp)
                .clip(RoundedCornerShape(24.dp))
                .bouncyClickable(
                  pressedScale = 0.90f,
                  role = Role.Button,
                  onClick = onPlayPauseClicked,
                )
                .testTag("play_pause_button"),
          ) {
            Box(contentAlignment = Alignment.Center) {
              if (isBuffering) {
                CircularProgressIndicator(
                  strokeWidth = 3.dp,
                  color = MaterialTheme.colorScheme.surface,
                  modifier = Modifier.size(28.dp),
                )
              } else {
                Icon(
                  imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                  contentDescription =
                    stringResource(if (isPlaying) R.string.cd_pause else R.string.cd_play),
                  tint = MaterialTheme.colorScheme.surface,
                  modifier = Modifier.size(36.dp),
                )
              }
            }
          }

          val sleepActive = sleepTimerRemainingSec != null || isSleepAtEndOfChapter
          Surface(
            shape = CircleShape,
            color = Color.Transparent,
            modifier =
              Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(CircleShape)
                .bouncyClickable(
                  role = Role.Button,
                  onClick = onOpenSleepSheet,
                )
                .testTag("sleep_timer_button"),
          ) {
            Column(
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.Center,
              modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Bedtime,
                contentDescription = stringResource(R.string.cd_sleep_timer),
                tint = if (sleepActive) accentColor else textColor,
                modifier = Modifier.size(22.dp),
              )
              if (sleepTimerRemainingSec != null) {
                val mins = sleepTimerRemainingSec / 60L
                val secs = sleepTimerRemainingSec % 60L
                Text(
                  text = String.format(Locale.US, "%d:%02d", mins, secs),
                  style =
                    MaterialTheme.typography.labelSmall.copy(
                      fontFeatureSettings = "tnum",
                      fontWeight = FontWeight.Bold,
                    ),
                  color = accentColor,
                )
              } else if (isSleepAtEndOfChapter) {
                Text(
                  text = stringResource(R.string.sleep_timer_end_of_chapter_short),
                  style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                  color = accentColor,
                )
              }
            }
          }

          Surface(
            shape = CircleShape,
            color = Color.Transparent,
            modifier =
              Modifier.size(48.dp)
                .clip(CircleShape)
                .bouncyClickable(
                  role = Role.Button,
                  onClick = onBookmarkQuote,
                )
                .testTag("bookmark_quote_button"),
          ) {
            Box(contentAlignment = Alignment.Center) {
              Icon(
                imageVector =
                  if (isCurrentBookmarked) Icons.Rounded.Bookmark
                  else Icons.Outlined.BookmarkBorder,
                contentDescription = stringResource(R.string.cd_bookmark_quote),
                tint = if (isCurrentBookmarked) accentColor else textColor,
                modifier = Modifier.size(24.dp),
              )
            }
          }
        }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppearanceBottomSheet(
  themeState: com.example.ui.theme.ThemeState,
  appearance: ReadingAppearance,
  selectedReadingStyle: ReadingStyle,
  effectiveReadingStyle: ReadingStyle,
  manualSpeakerId: Int?,
  availableSpeakersCount: Int,
  isFullCastEnabled: Boolean,
  isFullCastSuggested: Boolean,
  castConfig: CastVoiceConfig,
  previewingCastRole: CastRole?,
  previewingSpeakerId: Int?,
  onAppearanceChange: (ReadingAppearance) -> Unit,
  onReadingStyleSelected: (ReadingStyle) -> Unit,
  onSpeakerOverrideSelected: (Int?) -> Unit,
  onToggleFullCast: (Boolean) -> Unit,
  onCastVoiceSelected: (CastRole, Int?) -> Unit,
  onPreviewCastVoice: (CastRole) -> Unit,
  onPreviewVoiceBySpeakerId: (Int) -> Unit,
  onStopVoicePreview: () -> Unit,
  hindiVoiceEngine: HindiVoiceEngine,
  systemHindiVoiceStatus: SystemHindiVoiceStatus,
  onHindiVoiceEngineSelected: (HindiVoiceEngine) -> Unit,
  onRefreshSystemHindiVoices: () -> Unit,
  onShowMessage: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  var isCastExpanded by remember { mutableStateOf(false) }
  var showAllVoicesForRole by remember { mutableStateOf<Pair<Boolean, CastRole?>?>(null) }
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = themeState.mode.surfaceColor,
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 24.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
      Text(
        text = stringResource(R.string.reading_appearance_title),
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        color = themeState.mode.textColor,
      )

      // 0. 1-Tap Reading Style & Voice Selector (Persisted per book in Room)
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val styleHeader =
          if (selectedReadingStyle == ReadingStyle.AUTO) {
            stringResource(R.string.reading_style_auto_detected, effectiveReadingStyle.label)
          } else {
            selectedReadingStyle.label
          }
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = stringResource(R.string.reading_style_label),
            style = MaterialTheme.typography.labelMedium,
            color = themeState.mode.textColor.copy(alpha = 0.7f),
          )
          Text(
            text = styleHeader,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = themeState.mode.accentColor,
          )
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          items(ReadingStyle.entries, key = { it.name }) { style ->
            val selected = selectedReadingStyle == style
            FilterChip(
              selected = selected,
              onClick = { onReadingStyleSelected(style) },
              label = { Text(style.label, maxLines = 1) },
              modifier =
                Modifier.heightIn(min = 48.dp)
                  .testTag("reading_style_chip_${style.name.lowercase()}"),
            )
          }
        }

        val effectiveSpeakerCount = availableSpeakersCount.takeIf { it > 0 } ?: 53
        Row(
          modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = stringResource(R.string.voice_override_label),
            style = MaterialTheme.typography.labelMedium,
            color = themeState.mode.textColor.copy(alpha = 0.7f),
          )
          TextButton(
            onClick = { showAllVoicesForRole = false to null },
            modifier = Modifier.heightIn(min = 48.dp).testTag("reader_view_all_voices_button"),
          ) {
            Text(
              text = stringResource(R.string.view_all_voices_button, effectiveSpeakerCount),
              style = MaterialTheme.typography.labelMedium,
              fontWeight = FontWeight.SemiBold,
              color = themeState.mode.accentColor,
            )
          }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          item(key = "voice_auto") {
            FilterChip(
              selected = manualSpeakerId == null,
              onClick = { onSpeakerOverrideSelected(null) },
              label = { Text(stringResource(R.string.voice_override_auto), maxLines = 1) },
              modifier = Modifier.heightIn(min = 48.dp).testTag("voice_chip_auto"),
            )
          }
          items(ReadingStyleEngine.VOICE_OPTIONS, key = { it.key }) { option ->
            val targetId = option.speakerIdFor(effectiveSpeakerCount)
            val selected = manualSpeakerId == targetId
            FilterChip(
              selected = selected,
              onClick = { onSpeakerOverrideSelected(targetId) },
              label = { Text(option.label, maxLines = 1) },
              modifier = Modifier.heightIn(min = 48.dp).testTag("voice_chip_${option.key}"),
            )
          }
        }

        // Full Cast (Multi-Voice Characters) Switch & Expandable Voice Mapper
        Surface(
          shape = RoundedCornerShape(14.dp),
          color = themeState.mode.backgroundColor.copy(alpha = 0.55f),
          border =
            BorderStroke(
              width = 1.dp,
              color =
                if (isFullCastEnabled) themeState.mode.accentColor.copy(alpha = 0.45f)
                else themeState.mode.textColor.copy(alpha = 0.14f),
            ),
          modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(
                modifier = Modifier.weight(1f).padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
              ) {
                Text(
                  text = stringResource(R.string.full_cast_title),
                  style = MaterialTheme.typography.titleSmall,
                  fontWeight = FontWeight.SemiBold,
                  color = themeState.mode.textColor,
                )
                Text(
                  text =
                    if (isFullCastSuggested && !isFullCastEnabled) {
                      stringResource(R.string.full_cast_suggested_badge)
                    } else {
                      stringResource(R.string.full_cast_subtitle)
                    },
                  style = MaterialTheme.typography.bodySmall,
                  color =
                    if (isFullCastSuggested && !isFullCastEnabled) {
                      themeState.mode.accentColor
                    } else {
                      themeState.mode.textColor.copy(alpha = 0.68f)
                    },
                )
              }
              Switch(
                checked = isFullCastEnabled,
                onCheckedChange = onToggleFullCast,
                modifier = Modifier.testTag("full_cast_switch"),
              )
            }

            Row(
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .clip(RoundedCornerShape(10.dp))
                  .clickable { isCastExpanded = !isCastExpanded }
                  .padding(horizontal = 4.dp)
                  .testTag("customize_cast_toggle"),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = stringResource(R.string.customize_cast_title),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = themeState.mode.accentColor,
              )
              Icon(
                imageVector =
                  if (isCastExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = stringResource(R.string.customize_cast_title),
                tint = themeState.mode.accentColor,
              )
            }

            AnimatedVisibility(visible = isCastExpanded) {
              Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CastRole.entries.forEach { role ->
                  CastRoleVoiceRow(
                    role = role,
                    castConfig = castConfig,
                    manualNarratorSid = manualSpeakerId,
                    numSpeakers = effectiveSpeakerCount,
                    isPreviewing = previewingCastRole == role,
                    textColor = themeState.mode.textColor,
                    accentColor = themeState.mode.accentColor,
                    onSelectSpeakerId = { sid -> onCastVoiceSelected(role, sid) },
                    onPreview = { onPreviewCastVoice(role) },
                    onBrowseAll = { showAllVoicesForRole = true to role },
                  )
                }
              }
            }
          }
        }

        HindiVoiceEngineSelector(
          selectedEngine = hindiVoiceEngine,
          systemHindiStatus = systemHindiVoiceStatus,
          onSelectEngine = onHindiVoiceEngineSelected,
          onRefreshStatus = onRefreshSystemHindiVoices,
          onShowMessage = onShowMessage,
          contentColor = themeState.mode.textColor,
          secondaryColor = themeState.mode.textColor.copy(alpha = 0.7f),
          accentColor = themeState.mode.accentColor,
          optionSurfaceColor = themeState.mode.backgroundColor.copy(alpha = 0.55f),
          modifier = Modifier.padding(top = 6.dp),
        )
      }

      // 1. Color Theme Swatches (Updates Global ThemeState + DataStore immediately)
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = stringResource(R.string.theme_palette_label),
          style = MaterialTheme.typography.labelMedium,
          color = themeState.mode.textColor.copy(alpha = 0.7f),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          AppThemeMode.entries.forEach { appTheme ->
            val isSelected = themeState.mode == appTheme
            Surface(
              shape = RoundedCornerShape(12.dp),
              color = appTheme.backgroundColor,
              border =
                BorderStroke(
                  width = if (isSelected) 2.5.dp else 1.dp,
                  color = if (isSelected) appTheme.accentColor else appTheme.textColor.copy(alpha = 0.3f),
                ),
              modifier =
                Modifier.weight(1f)
                  .heightIn(min = 52.dp)
                  .clip(RoundedCornerShape(12.dp))
                  .clickable { themeState.setThemeMode(appTheme) }
                  .testTag("theme_swatch_${appTheme.name.lowercase()}"),
            ) {
              Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
              ) {
                Text(
                  text = appTheme.label,
                  style = MaterialTheme.typography.labelMedium,
                  fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                  color = appTheme.textColor,
                )
              }
            }
          }
        }
      }

      // 2. Font Size Control
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = stringResource(R.string.text_size_label),
            style = MaterialTheme.typography.labelMedium,
            color = themeState.mode.textColor.copy(alpha = 0.7f),
          )
          Text(
            text = "${(appearance.fontScale * 100).roundToInt()}%",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = themeState.mode.accentColor,
          )
        }

        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.fillMaxWidth(),
        ) {
          IconButton(
            onClick = {
              val newScale = (appearance.fontScale - 0.05f).coerceIn(0.85f, 1.35f)
              onAppearanceChange(appearance.copy(fontScale = newScale))
            },
            modifier = Modifier.testTag("font_size_decrease"),
          ) {
            Text(
              text = "A-",
              style = MaterialTheme.typography.bodyLarge,
              fontWeight = FontWeight.Bold,
              color = themeState.mode.textColor,
            )
          }

          Slider(
            value = appearance.fontScale,
            onValueChange = { onAppearanceChange(appearance.copy(fontScale = it)) },
            valueRange = 0.85f..1.35f,
            steps = 9,
            modifier = Modifier.weight(1f).testTag("font_size_slider"),
          )

          IconButton(
            onClick = {
              val newScale = (appearance.fontScale + 0.05f).coerceIn(0.85f, 1.35f)
              onAppearanceChange(appearance.copy(fontScale = newScale))
            },
            modifier = Modifier.testTag("font_size_increase"),
          ) {
            Text(
              text = "A+",
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.Bold,
              color = themeState.mode.textColor,
            )
          }
        }
      }

      // 3. Line Height Toggle
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = stringResource(R.string.line_height_label),
          style = MaterialTheme.typography.labelMedium,
          color = themeState.mode.textColor.copy(alpha = 0.7f),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          ReaderLineHeight.entries.forEach { lh ->
            val selected = appearance.lineHeight == lh
            FilterChip(
              selected = selected,
              onClick = { onAppearanceChange(appearance.copy(lineHeight = lh)) },
              label = {
                Text(
                  text = lh.label,
                  style = MaterialTheme.typography.labelMedium,
                  fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
              },
              modifier = Modifier.weight(1f).testTag("line_height_${lh.name.lowercase()}"),
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(16.dp))
    }
  }

  val allVoicesRequest = showAllVoicesForRole
  if (allVoicesRequest != null) {
    val (isCastTarget, targetRole) = allVoicesRequest
    val effectiveSpeakerCount = availableSpeakersCount.takeIf { it > 0 } ?: 53
    val targetLabel =
      if (isCastTarget && targetRole != null) {
        stringResource(
          when (targetRole) {
            CastRole.NARRATOR -> R.string.cast_role_narrator
            CastRole.FEMALE_LEAD -> R.string.cast_role_female_lead
            CastRole.MALE_LEAD -> R.string.cast_role_male_lead
            CastRole.SUPPORTING_FEMALE -> R.string.cast_role_supporting_female
            CastRole.SUPPORTING_MALE -> R.string.cast_role_supporting_male
          },
        )
      } else {
        stringResource(R.string.all_voices_target_narrator)
      }
    val currentSid =
      if (isCastTarget && targetRole != null) {
        CharacterCastEngine.effectiveSidForRole(
          role = targetRole,
          castConfig = castConfig,
          numSpeakers = effectiveSpeakerCount,
          manualNarratorSid = manualSpeakerId,
        )
      } else {
        manualSpeakerId
      }

    AllStudioVoicesSheet(
      numSpeakers = effectiveSpeakerCount,
      selectedSpeakerId = currentSid,
      previewingSpeakerId = previewingSpeakerId,
      targetLabel = targetLabel,
      containerColor = themeState.mode.surfaceColor,
      contentColor = themeState.mode.textColor,
      accentColor = themeState.mode.accentColor,
      onSelectVoice = { sid ->
        if (isCastTarget && targetRole != null) {
          onCastVoiceSelected(targetRole, sid)
        } else {
          onSpeakerOverrideSelected(sid)
        }
        onStopVoicePreview()
        showAllVoicesForRole = null
      },
      onPreviewVoice = onPreviewVoiceBySpeakerId,
      onStopPreview = onStopVoicePreview,
      onDismiss = { showAllVoicesForRole = null },
    )
  }
}

@Composable
private fun CastRoleVoiceRow(
  role: CastRole,
  castConfig: CastVoiceConfig,
  manualNarratorSid: Int?,
  numSpeakers: Int,
  isPreviewing: Boolean,
  textColor: Color,
  accentColor: Color,
  onSelectSpeakerId: (Int?) -> Unit,
  onPreview: () -> Unit,
  onBrowseAll: () -> Unit = {},
) {
  var menuExpanded by remember { mutableStateOf(false) }
  val activeSid =
    CharacterCastEngine.effectiveSidForRole(
      role = role,
      castConfig = castConfig,
      numSpeakers = numSpeakers,
      manualNarratorSid = manualNarratorSid,
    )
  val activeLabel = CharacterCastEngine.labelForSpeakerId(activeSid, numSpeakers)
  val roleTitle =
    stringResource(
      when (role) {
        CastRole.NARRATOR -> R.string.cast_role_narrator
        CastRole.FEMALE_LEAD -> R.string.cast_role_female_lead
        CastRole.MALE_LEAD -> R.string.cast_role_male_lead
        CastRole.SUPPORTING_FEMALE -> R.string.cast_role_supporting_female
        CastRole.SUPPORTING_MALE -> R.string.cast_role_supporting_male
      },
    )

  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      text = roleTitle,
      style = MaterialTheme.typography.bodySmall,
      fontWeight = FontWeight.Medium,
      color = textColor,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f),
    )

    Box {
      OutlinedButton(
        onClick = { menuExpanded = true },
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = Modifier.heightIn(min = 48.dp).testTag("cast_picker_${role.name.lowercase()}"),
      ) {
        Text(
          text = activeLabel,
          style = MaterialTheme.typography.labelSmall,
          color = textColor,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      DropdownMenu(
        expanded = menuExpanded,
        onDismissRequest = { menuExpanded = false },
      ) {
        DropdownMenuItem(
          text = { Text(stringResource(R.string.cast_reset_default)) },
          onClick = {
            menuExpanded = false
            onSelectSpeakerId(null)
          },
        )
        CharacterCastEngine.CAST_VOICE_PRESETS.forEach { preset ->
          val sid = preset.speakerIdFor(numSpeakers)
          DropdownMenuItem(
            text = { Text(preset.label) },
            onClick = {
              menuExpanded = false
              onSelectSpeakerId(sid)
            },
          )
        }
        HorizontalDivider()
        DropdownMenuItem(
          text = {
            Text(
              text = stringResource(R.string.view_all_voices_button, numSpeakers),
              fontWeight = FontWeight.SemiBold,
              color = accentColor,
            )
          },
          onClick = {
            menuExpanded = false
            onBrowseAll()
          },
        )
      }
    }

    IconButton(
      onClick = onPreview,
      enabled = !isPreviewing,
      modifier = Modifier.testTag("cast_preview_${role.name.lowercase()}"),
    ) {
      if (isPreviewing) {
        CircularProgressIndicator(
          strokeWidth = 2.dp,
          color = accentColor,
          modifier = Modifier.size(18.dp),
        )
      } else {
        Icon(
          imageVector = Icons.Rounded.VolumeUp,
          contentDescription = stringResource(R.string.cd_preview_cast_voice, roleTitle),
          tint = accentColor,
          modifier = Modifier.size(20.dp),
        )
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedPickerBottomSheet(
  currentSpeed: Float,
  onSpeedChange: (Float) -> Unit,
  onDismiss: () -> Unit,
) {
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(R.string.speed_sheet_title),
          style = MaterialTheme.typography.titleLarge,
        )
        Text(
          text = String.format(Locale.US, "%.2fx", currentSpeed),
          style = MaterialTheme.typography.titleLarge,
          color = MaterialTheme.colorScheme.primary,
        )
      }

      Slider(
        value = currentSpeed.coerceIn(0.75f, 2.0f),
        onValueChange = onSpeedChange,
        valueRange = 0.75f..2.0f,
        steps = 9,
        modifier = Modifier.fillMaxWidth().testTag("speed_slider"),
      )

      SPEED_PRESETS.chunked(3).forEach { rowPresets ->
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          rowPresets.forEach { preset ->
            val selected = abs(currentSpeed - preset) < 0.05f
            val onPresetClick = remember(preset, onSpeedChange) { { onSpeedChange(preset) } }
            FilterChip(
              selected = selected,
              onClick = onPresetClick,
              label = {
                Text(
                  text = String.format(Locale.US, "%.1fx", preset),
                  maxLines = 1,
                )
              },
              modifier = Modifier.weight(1f).testTag("speed_chip_$preset"),
            )
          }
        }
      }
      Spacer(modifier = Modifier.height(12.dp))
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepTimerBottomSheet(
  remainingSec: Long?,
  isEndOfChapter: Boolean,
  onSelectMinutes: (Int) -> Unit,
  onSelectEndOfChapter: () -> Unit,
  onDismiss: () -> Unit,
) {
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Bedtime,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(24.dp),
        )
        Text(
          text = stringResource(R.string.sleep_timer_title),
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold,
        )
      }

      Text(
        text = stringResource(R.string.sleep_timer_subtitle),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        SLEEP_TIMER_PRESETS_MIN.forEach { mins ->
          val active = !isEndOfChapter && remainingSec != null && ((remainingSec + 59L) / 60L).toInt() == mins
          SleepPresetChip(
            label = stringResource(R.string.sleep_timer_minutes, mins),
            selected = active,
            onClick = { onSelectMinutes(mins) },
            modifier = Modifier.weight(1f).testTag("sleep_chip_$mins"),
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        SleepPresetChip(
          label = stringResource(R.string.sleep_timer_end_of_chapter),
          selected = isEndOfChapter,
          onClick = onSelectEndOfChapter,
          modifier = Modifier.weight(1f).testTag("sleep_chip_end_of_chapter"),
        )
        SleepPresetChip(
          label = stringResource(R.string.sleep_timer_off),
          selected = remainingSec == null && !isEndOfChapter,
          onClick = { onSelectMinutes(0) },
          modifier = Modifier.weight(1f).testTag("sleep_chip_0"),
        )
      }

      Spacer(modifier = Modifier.height(12.dp))
    }
  }
}

@Composable
private fun SleepPresetChip(
  label: String,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  FilterChip(
    selected = selected,
    onClick = onClick,
    label = {
      Text(
        text = label,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    },
    modifier = modifier.defaultMinSize(minHeight = 48.dp),
  )
}
