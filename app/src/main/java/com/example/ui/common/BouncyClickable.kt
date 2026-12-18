package com.example.ui.common

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role

/**
 * Material 3 Expressive (M3X) tactile bouncy clickable modifier.
 *
 * Compresses to [pressedScale] (default 0.94f) on touch down with a bouncy spring,
 * and rebounds back to 1.0f with tactile haptic feedback on touch release / click.
 */
fun Modifier.bouncyClickable(
  enabled: Boolean = true,
  pressedScale: Float = 0.94f,
  onClickLabel: String? = null,
  role: Role? = null,
  hapticFeedbackType: HapticFeedbackType = HapticFeedbackType.TextHandleMove,
  onClick: () -> Unit,
): Modifier = composed {
  val haptic = LocalHapticFeedback.current
  val interactionSource = remember { MutableInteractionSource() }
  val isPressed by interactionSource.collectIsPressedAsState()

  val scale by
    animateFloatAsState(
      targetValue = if (isPressed && enabled) pressedScale else 1.0f,
      animationSpec =
        spring(
          dampingRatio = Spring.DampingRatioMediumBouncy,
          stiffness = Spring.StiffnessLow,
        ),
      label = "m3x_bouncy_scale",
    )

  this
    .graphicsLayer {
      scaleX = scale
      scaleY = scale
    }
    .clickable(
      interactionSource = interactionSource,
      indication = null,
      enabled = enabled,
      onClickLabel = onClickLabel,
      role = role,
      onClick = {
        haptic.performHapticFeedback(hapticFeedbackType)
        onClick()
      },
    )
}
