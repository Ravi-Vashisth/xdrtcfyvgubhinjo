package com.example.ui.voices

import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.example.R
import com.example.data.HindiVoiceEngine
import com.example.data.MixedVoiceMode
import com.example.engine.audio.SystemHindiVoiceStatus

/**
 * Reusable card wrapper for Settings and Voice Packs screens.
 */
@Composable
fun HindiVoiceEngineCard(
  selectedEngine: HindiVoiceEngine,
  systemHindiStatus: SystemHindiVoiceStatus,
  onSelectEngine: (HindiVoiceEngine) -> Unit,
  onRefreshStatus: () -> Unit,
  onShowMessage: (String) -> Unit = {},
  modifier: Modifier = Modifier,
) {
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = modifier.fillMaxWidth().testTag("hindi_voice_engine_card"),
  ) {
    HindiVoiceEngineSelector(
      selectedEngine = selectedEngine,
      systemHindiStatus = systemHindiStatus,
      onSelectEngine = onSelectEngine,
      onRefreshStatus = onRefreshStatus,
      onShowMessage = onShowMessage,
      contentColor = MaterialTheme.colorScheme.onSurface,
      secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant,
      accentColor = MaterialTheme.colorScheme.primary,
      optionSurfaceColor = MaterialTheme.colorScheme.surfaceContainerLow,
      modifier = Modifier.padding(16.dp),
    )
  }
}

/**
 * Compact single-row 2-chip Hindi Voice Engine selector for the Reader "Aa" Appearance sheet,
 * keeping Theme Palette, Text Size, and Line Height easy to reach without long scrolling.
 */
@Composable
fun CompactHindiVoiceEngineRow(
  selectedEngine: HindiVoiceEngine,
  systemHindiStatus: SystemHindiVoiceStatus,
  onSelectEngine: (HindiVoiceEngine) -> Unit,
  onRefreshStatus: () -> Unit,
  onShowMessage: (String) -> Unit = {},
  secondaryColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
  accentColor: Color = MaterialTheme.colorScheme.primary,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current

  LifecycleResumeEffect(Unit) {
    onRefreshStatus()
    onPauseOrDispose {}
  }

  Column(
    modifier = modifier.fillMaxWidth().testTag("hindi_voice_compact_row"),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = stringResource(R.string.hindi_voice_engine_title),
        style = MaterialTheme.typography.labelMedium,
        color = secondaryColor,
      )
      if (
        systemHindiStatus.isChecked &&
          !systemHindiStatus.hasOfflineVoice &&
          selectedEngine == HindiVoiceEngine.SYSTEM_HI_IN
      ) {
        TextButton(
          onClick = {
            val launched = launchInstallHindiTtsData(context)
            if (!launched) {
              onShowMessage(context.getString(R.string.hindi_system_install_unavailable))
            }
          },
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
          modifier = Modifier.heightIn(min = 48.dp).testTag("install_hindi_tts_button"),
        ) {
          Text(
            text = stringResource(R.string.hindi_system_install_button),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = accentColor,
            maxLines = 1,
          )
        }
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      FilterChip(
        selected = selectedEngine == HindiVoiceEngine.SYSTEM_HI_IN,
        onClick = { onSelectEngine(HindiVoiceEngine.SYSTEM_HI_IN) },
        label = {
          Text(
            text = stringResource(R.string.hindi_engine_compact_system),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        },
        modifier =
          Modifier.weight(1f)
            .heightIn(min = 48.dp)
            .testTag("hindi_engine_option_system"),
      )
      FilterChip(
        selected = selectedEngine == HindiVoiceEngine.KOKORO_BETA,
        onClick = { onSelectEngine(HindiVoiceEngine.KOKORO_BETA) },
        label = {
          Text(
            text = stringResource(R.string.hindi_engine_compact_kokoro),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        },
        modifier =
          Modifier.weight(1f)
            .heightIn(min = 48.dp)
            .testTag("hindi_engine_option_kokoro"),
      )
    }

    Text(
      text = stringResource(R.string.hindi_voice_engine_subtitle),
      style = MaterialTheme.typography.bodySmall,
      color = secondaryColor,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

/**
 * Shared two-option Hindi TTS engine selector used in Voice Settings, Settings, and Reader "Aa" sheet.
 * Automatically re-checks installed offline `hi-IN` system voices whenever the screen resumes.
 */
@Composable
fun HindiVoiceEngineSelector(
  selectedEngine: HindiVoiceEngine,
  systemHindiStatus: SystemHindiVoiceStatus,
  onSelectEngine: (HindiVoiceEngine) -> Unit,
  onRefreshStatus: () -> Unit,
  onShowMessage: (String) -> Unit = {},
  contentColor: Color = MaterialTheme.colorScheme.onSurface,
  secondaryColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
  accentColor: Color = MaterialTheme.colorScheme.primary,
  optionSurfaceColor: Color = MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current

  // Re-check offline hi-IN voices when returning from Android's TTS data installer.
  LifecycleResumeEffect(Unit) {
    onRefreshStatus()
    onPauseOrDispose {}
  }

  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(
        imageVector = Icons.Rounded.Translate,
        contentDescription = null,
        tint = accentColor,
        modifier = Modifier.size(20.dp),
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = stringResource(R.string.hindi_voice_engine_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
          color = contentColor,
        )
        Text(
          text = stringResource(R.string.hindi_voice_engine_subtitle),
          style = MaterialTheme.typography.bodySmall,
          color = secondaryColor,
        )
      }
    }

    HindiEngineOptionRow(
      title = stringResource(R.string.hindi_engine_system_title),
      subtitle = stringResource(R.string.hindi_engine_system_subtitle),
      selected = selectedEngine == HindiVoiceEngine.SYSTEM_HI_IN,
      contentColor = contentColor,
      secondaryColor = secondaryColor,
      accentColor = accentColor,
      surfaceColor = optionSurfaceColor,
      testTag = "hindi_engine_option_system",
      onClick = { onSelectEngine(HindiVoiceEngine.SYSTEM_HI_IN) },
      statusContent = {
        if (systemHindiStatus.isChecked) {
          if (systemHindiStatus.hasOfflineVoice) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              modifier = Modifier.padding(top = 4.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(16.dp),
              )
              Text(
                text =
                  if (systemHindiStatus.hasMultipleVoices) {
                    stringResource(R.string.hindi_system_voices_cast_ready, systemHindiStatus.installedCount)
                  } else {
                    stringResource(R.string.hindi_system_voices_ready, systemHindiStatus.installedCount)
                  },
                style = MaterialTheme.typography.labelSmall,
                color = accentColor,
                fontWeight = FontWeight.Medium,
              )
            }
          } else {
            Column(
              verticalArrangement = Arrangement.spacedBy(6.dp),
              modifier = Modifier.padding(top = 4.dp),
            ) {
              Text(
                text = stringResource(R.string.hindi_system_voices_missing),
                style = MaterialTheme.typography.labelSmall,
                color = secondaryColor,
              )
              OutlinedButton(
                onClick = {
                  val launched = launchInstallHindiTtsData(context)
                  if (!launched) {
                    onShowMessage(context.getString(R.string.hindi_system_install_unavailable))
                  }
                },
                modifier =
                  Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("install_hindi_tts_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Download,
                  contentDescription = null,
                  tint = accentColor,
                  modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text = stringResource(R.string.hindi_system_install_button),
                  color = accentColor,
                )
              }
            }
          }
        }
      },
    )

    HindiEngineOptionRow(
      title = stringResource(R.string.hindi_engine_kokoro_title),
      subtitle = stringResource(R.string.hindi_engine_kokoro_subtitle),
      selected = selectedEngine == HindiVoiceEngine.KOKORO_BETA,
      contentColor = contentColor,
      secondaryColor = secondaryColor,
      accentColor = accentColor,
      surfaceColor = optionSurfaceColor,
      testTag = "hindi_engine_option_kokoro",
      onClick = { onSelectEngine(HindiVoiceEngine.KOKORO_BETA) },
    )

    Text(
      text = stringResource(R.string.hindi_mixed_hinglish_tip),
      style = MaterialTheme.typography.bodySmall,
      color = secondaryColor,
      modifier = Modifier.padding(horizontal = 4.dp),
    )
  }
}

/**
 * Reusable 3-choice card for selecting how mixed Hindi + English sentences are synthesized.
 */
@Composable
fun MixedVoiceModeCard(
  selectedMode: MixedVoiceMode,
  onSelectMode: (MixedVoiceMode) -> Unit,
  modifier: Modifier = Modifier,
) {
  val contentColor = MaterialTheme.colorScheme.onSurface
  val secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant
  val accentColor = MaterialTheme.colorScheme.primary
  val optionSurfaceColor = MaterialTheme.colorScheme.surfaceContainerLow

  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = modifier.fillMaxWidth().testTag("mixed_voice_mode_card"),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Translate,
          contentDescription = null,
          tint = accentColor,
          modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.mixed_voice_mode_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
          )
          Text(
            text = stringResource(R.string.mixed_voice_mode_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = secondaryColor,
          )
        }
      }

      HindiEngineOptionRow(
        title = stringResource(R.string.mixed_voice_separate_title),
        subtitle = stringResource(R.string.mixed_voice_separate_subtitle),
        selected = selectedMode == MixedVoiceMode.SEPARATE,
        contentColor = contentColor,
        secondaryColor = secondaryColor,
        accentColor = accentColor,
        surfaceColor = optionSurfaceColor,
        testTag = "mixed_voice_option_separate",
        onClick = { onSelectMode(MixedVoiceMode.SEPARATE) },
      )

      HindiEngineOptionRow(
        title = stringResource(R.string.mixed_voice_unified_title),
        subtitle = stringResource(R.string.mixed_voice_unified_subtitle),
        selected = selectedMode == MixedVoiceMode.UNIFIED_HINDI,
        contentColor = contentColor,
        secondaryColor = secondaryColor,
        accentColor = accentColor,
        surfaceColor = optionSurfaceColor,
        testTag = "mixed_voice_option_unified",
        onClick = { onSelectMode(MixedVoiceMode.UNIFIED_HINDI) },
      )

      HindiEngineOptionRow(
        title = stringResource(R.string.mixed_voice_blended_title),
        subtitle = stringResource(R.string.mixed_voice_blended_subtitle),
        selected = selectedMode == MixedVoiceMode.BLENDED,
        contentColor = contentColor,
        secondaryColor = secondaryColor,
        accentColor = accentColor,
        surfaceColor = optionSurfaceColor,
        testTag = "mixed_voice_option_blended",
        onClick = { onSelectMode(MixedVoiceMode.BLENDED) },
      )
    }
  }
}

@Composable
private fun HindiEngineOptionRow(
  title: String,
  subtitle: String,
  selected: Boolean,
  contentColor: Color,
  secondaryColor: Color,
  accentColor: Color,
  surfaceColor: Color,
  testTag: String,
  onClick: () -> Unit,
  statusContent: @Composable () -> Unit = {},
) {
  Surface(
    shape = RoundedCornerShape(14.dp),
    color = surfaceColor,
    border =
      BorderStroke(
        width = if (selected) 1.5.dp else 1.dp,
        color = if (selected) accentColor else contentColor.copy(alpha = 0.14f),
      ),
    modifier =
      Modifier.fillMaxWidth()
        .heightIn(min = 56.dp)
        .clip(RoundedCornerShape(14.dp))
        .clickable(role = Role.RadioButton, onClick = onClick)
        .testTag(testTag),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.Top,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      RadioButton(
        selected = selected,
        onClick = null,
        colors =
          RadioButtonDefaults.colors(
            selectedColor = accentColor,
            unselectedColor = secondaryColor,
          ),
      )
      Column(
        modifier = Modifier.weight(1f).padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          color = contentColor,
        )
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = secondaryColor,
        )
        statusContent()
      }
    }
  }
}

internal fun launchInstallHindiTtsData(context: Context): Boolean {
  val installLaunched =
    runCatching {
        context.startActivity(
          Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
      }
      .isSuccess
  if (installLaunched) return true

  return runCatching {
      context.startActivity(
        Intent("com.android.settings.TTS_SETTINGS")
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
      )
    }
    .isSuccess
}
