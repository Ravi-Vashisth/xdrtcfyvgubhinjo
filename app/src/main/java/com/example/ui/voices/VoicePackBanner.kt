package com.example.ui.voices

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.VoicePackState
import kotlinx.coroutines.delay

/**
 * Sleek, non-blocking Material 3 banner for one-tap offline Kokoro-82M voice installation.
 * Transitions seamlessly between Download, live linear progress, Extracting, and brief
 * "Studio AI Voice Active" confirmation before hiding automatically.
 */
@Composable
fun StudioVoiceDownloadBanner(
  state: VoicePackState,
  justActivated: Boolean,
  onDownload: () -> Unit,
  onCancel: () -> Unit,
  onDismissActivated: () -> Unit,
  modifier: Modifier = Modifier,
  containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
  contentColor: Color = MaterialTheme.colorScheme.onSurface,
  accentColor: Color = MaterialTheme.colorScheme.primary,
  accentContentColor: Color = MaterialTheme.colorScheme.onPrimary,
) {
  val context = LocalContext.current
  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      // Non-blocking: start download regardless of notification preference
      onDownload()
    }

  val requestDownload = {
    if (
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
          PackageManager.PERMISSION_GRANTED
    ) {
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      onDownload()
    }
  }

  LaunchedEffect(state, justActivated) {
    if (state is VoicePackState.Ready && justActivated) {
      delay(3_500L)
      onDismissActivated()
    }
  }

  val shouldShow = state !is VoicePackState.Ready || justActivated

  AnimatedVisibility(
    visible = shouldShow,
    enter = fadeIn() + expandVertically(),
    exit = fadeOut() + shrinkVertically(),
    modifier = modifier,
  ) {
    val borderColor =
      when {
        state is VoicePackState.Error -> MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
        state is VoicePackState.Ready -> accentColor.copy(alpha = 0.45f)
        else -> accentColor.copy(alpha = 0.25f)
      }

    Surface(
      shape = RoundedCornerShape(18.dp),
      color =
        if (state is VoicePackState.Error) {
          MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.9f)
        } else {
          containerColor
        },
      border = BorderStroke(1.dp, borderColor),
      tonalElevation = 2.dp,
      modifier = Modifier.fillMaxWidth().testTag("studio_voice_banner"),
    ) {
      AnimatedContent(
        targetState = state,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        label = "studio_voice_banner_state",
      ) { current ->
        when (current) {
          is VoicePackState.NotInstalled -> {
            Column(
              modifier = Modifier.fillMaxWidth().padding(14.dp),
              verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Icon(
                  imageVector = Icons.Rounded.AutoAwesome,
                  contentDescription = null,
                  tint = accentColor,
                  modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = stringResource(R.string.studio_voice_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                  )
                  Text(
                    text = stringResource(R.string.studio_voice_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.72f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                  )
                }
              }

              Button(
                onClick = requestDownload,
                shape = RoundedCornerShape(12.dp),
                colors =
                  ButtonDefaults.buttonColors(
                    containerColor = accentColor,
                    contentColor = accentContentColor,
                  ),
                modifier =
                  Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("studio_voice_download_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Download,
                  contentDescription = null,
                  modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  text = stringResource(R.string.studio_voice_download_activate),
                  style = MaterialTheme.typography.labelLarge,
                  fontWeight = FontWeight.SemiBold,
                )
              }
            }
          }

          is VoicePackState.Downloading -> {
            val pct = current.percent
            Column(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Text(
                  text = stringResource(R.string.studio_voice_downloading, pct),
                  style = MaterialTheme.typography.labelLarge,
                  fontWeight = FontWeight.Medium,
                  color = contentColor,
                  modifier = Modifier.weight(1f),
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                  onClick = onCancel,
                  modifier = Modifier.heightIn(min = 48.dp).testTag("studio_voice_cancel_button"),
                ) {
                  Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = contentColor.copy(alpha = 0.8f),
                    modifier = Modifier.size(16.dp),
                  )
                  Spacer(modifier = Modifier.width(4.dp))
                  Text(
                    text = stringResource(R.string.voice_pack_cancel),
                    color = contentColor.copy(alpha = 0.85f),
                  )
                }
              }
              LinearProgressIndicator(
                progress = { current.progress.coerceIn(0f, 1f) },
                color = accentColor,
                trackColor = contentColor.copy(alpha = 0.14f),
                modifier = Modifier.fillMaxWidth().testTag("studio_voice_progress_bar"),
              )
            }
          }

          is VoicePackState.Extracting -> {
            Column(
              modifier = Modifier.fillMaxWidth().padding(14.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Icon(
                  imageVector = Icons.Rounded.AutoAwesome,
                  contentDescription = null,
                  tint = accentColor,
                  modifier = Modifier.size(18.dp),
                )
                Text(
                  text = stringResource(R.string.studio_voice_extracting),
                  style = MaterialTheme.typography.labelLarge,
                  fontWeight = FontWeight.Medium,
                  color = contentColor,
                )
              }
              LinearProgressIndicator(
                color = accentColor,
                trackColor = contentColor.copy(alpha = 0.14f),
                modifier = Modifier.fillMaxWidth().testTag("studio_voice_extracting_bar"),
              )
            }
          }

          is VoicePackState.Error -> {
            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(20.dp),
              )
              Text(
                text = current.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
              TextButton(
                onClick = requestDownload,
                modifier = Modifier.heightIn(min = 48.dp).testTag("studio_voice_retry_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Refresh,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.onErrorContainer,
                  modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                  text = stringResource(R.string.studio_voice_retry),
                  color = MaterialTheme.colorScheme.onErrorContainer,
                  fontWeight = FontWeight.SemiBold,
                )
              }
            }
          }

          is VoicePackState.Ready -> {
            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(20.dp),
              )
              Text(
                text = stringResource(R.string.studio_voice_active),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
              )
            }
          }
        }
      }
    }
  }
}
