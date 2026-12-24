package com.example.ui.reader

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.example.R
import com.example.ui.common.bouncyClickable
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Formats playback speeds consistently across pills, chips, and headers
 * (e.g., `0.75x`, `1x`, `1.25x`, `1.5x`, `1.75x`, `2x`).
 */
internal fun formatPlaybackSpeed(speed: Float): String {
  val formatted = String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
  return "${formatted}x"
}

internal fun formatPlayerTime(totalSeconds: Int): String {
  val safe = totalSeconds.coerceAtLeast(0)
  val hours = safe / 3600
  val mins = (safe % 3600) / 60
  val secs = safe % 60
  return if (hours > 0) {
    String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
  } else {
    String.format(Locale.US, "%d:%02d", mins, secs)
  }
}

@Composable
fun AudioWaveIndicator(
  isPlaying: Boolean,
  modifier: Modifier = Modifier,
  color: Color = MaterialTheme.colorScheme.primary,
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

@Composable
internal fun ManualCropOverlay(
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
internal fun WavyProgressScrubber(
  currentSentenceIndex: Int,
  totalSentences: Int,
  isPlaying: Boolean,
  accentColor: Color,
  textColor: Color,
  thumbInnerColor: Color = MaterialTheme.colorScheme.surface,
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
        .minimumInteractiveComponentSize()
        .height(48.dp)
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
      color = thumbInnerColor,
      radius = thumbRadiusPx * 0.45f,
      center = Offset(currentX, centerY),
    )
  }
}

@Composable
internal fun BottomPlayerBar(
  isPlaying: Boolean,
  isBuffering: Boolean,
  playbackSpeed: Float,
  sleepTimerRemainingSec: Long?,
  isSleepAtEndOfChapter: Boolean,
  isCurrentBookmarked: Boolean,
  currentSentenceIndex: Int,
  totalSentences: Int,
  elapsedSeconds: Int = 0,
  remainingSeconds: Int = 0,
  surfaceColor: Color,
  textColor: Color,
  accentColor: Color,
  onAccentColor: Color = MaterialTheme.colorScheme.surface,
  onPlayPauseClicked: () -> Unit,
  onRewind10SecondsClicked: () -> Unit,
  onSeekToSentence: (Int) -> Unit,
  onOpenSpeedSheet: () -> Unit,
  onOpenSleepSheet: () -> Unit,
  onBookmarkQuote: () -> Unit,
  onShareQuote: () -> Unit = {},
  canShareQuote: Boolean = false,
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
      color = surfaceColor.copy(alpha = 0.90f),
      shadowElevation = 12.dp,
      tonalElevation = 6.dp,
      border = BorderStroke(1.dp, textColor.copy(alpha = 0.12f)),
      modifier =
        Modifier.widthIn(max = 560.dp)
          .fillMaxWidth()
          .testTag("floating_pill_player_bar"),
    ) {
      Column(
        modifier =
          Modifier.fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        // Expressive Wavy Progress Scrubber + time labels + compact Share quote action
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Column(modifier = Modifier.weight(1f)) {
            WavyProgressScrubber(
              currentSentenceIndex = currentSentenceIndex,
              totalSentences = totalSentences,
              isPlaying = isPlaying,
              accentColor = accentColor,
              textColor = textColor,
              thumbInnerColor = onAccentColor,
              onSeek = onSeekToSentence,
              modifier = Modifier.fillMaxWidth(),
            )
            if (totalSentences > 0) {
              Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = formatPlayerTime(elapsedSeconds),
                  style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                  color = textColor.copy(alpha = 0.65f),
                  modifier = Modifier.testTag("player_elapsed_time"),
                )
                Text(
                  text = "${(currentSentenceIndex + 1).coerceIn(1, totalSentences)} / $totalSentences",
                  style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                  color = textColor.copy(alpha = 0.48f),
                  modifier = Modifier.testTag("player_chunk_progress"),
                )
                Text(
                  text = "-${formatPlayerTime(remainingSeconds)}",
                  style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                  color = textColor.copy(alpha = 0.65f),
                  modifier = Modifier.testTag("player_remaining_time"),
                )
              }
            }
          }
          if (canShareQuote) {
            IconButton(
              onClick = onShareQuote,
              modifier = Modifier.testTag("share_quote_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Share,
                contentDescription = stringResource(R.string.cd_share_quote),
                tint = textColor.copy(alpha = 0.72f),
                modifier = Modifier.size(18.dp),
              )
            }
          }
        }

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
              text = formatPlaybackSpeed(playbackSpeed),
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
                  color = onAccentColor,
                  modifier = Modifier.size(28.dp),
                )
              } else {
                Icon(
                  imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                  contentDescription =
                    stringResource(if (isPlaying) R.string.cd_pause else R.string.cd_play),
                  tint = onAccentColor,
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
