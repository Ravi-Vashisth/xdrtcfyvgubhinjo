package com.example.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.HindiVoiceEngine
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.audio.SystemHindiVoiceStatus
import com.example.engine.text.CastRole
import com.example.engine.text.CastVoiceConfig
import com.example.engine.text.CharacterCastEngine
import com.example.engine.text.ReadingStyle
import com.example.engine.text.ReadingStyleEngine
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.ThemeState
import com.example.ui.voices.AllStudioVoicesSheet
import com.example.ui.voices.HindiVoiceEngineSelector
import kotlin.math.abs
import kotlin.math.roundToInt

private val SPEED_PRESETS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
private val SLEEP_TIMER_PRESETS_MIN = listOf(15, 30, 45)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppearanceBottomSheet(
  themeState: ThemeState,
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

        val effectiveSpeakerCount =
          availableSpeakersCount.takeIf { it > 0 } ?: KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT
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
                    onStopPreview = onStopVoicePreview,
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
                  text = stringResource(lh.labelRes),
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
    val effectiveSpeakerCount =
      availableSpeakersCount.takeIf { it > 0 } ?: KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT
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
internal fun CastRoleVoiceRow(
  role: CastRole,
  castConfig: CastVoiceConfig,
  manualNarratorSid: Int?,
  numSpeakers: Int,
  isPreviewing: Boolean,
  textColor: Color,
  accentColor: Color,
  onSelectSpeakerId: (Int?) -> Unit,
  onPreview: () -> Unit,
  onStopPreview: () -> Unit,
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
      onClick = if (isPreviewing) onStopPreview else onPreview,
      modifier = Modifier.testTag("cast_preview_${role.name.lowercase()}"),
    ) {
      Icon(
        imageVector = if (isPreviewing) Icons.Rounded.Stop else Icons.Rounded.VolumeUp,
        contentDescription =
          if (isPreviewing) stringResource(R.string.cd_stop_voice_preview)
          else stringResource(R.string.cd_preview_cast_voice, roleTitle),
        tint = accentColor,
        modifier = Modifier.size(20.dp),
      )
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SpeedPickerBottomSheet(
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
          text = formatPlaybackSpeed(currentSpeed),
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
                  text = formatPlaybackSpeed(preset),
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
internal fun SleepTimerBottomSheet(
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
