package com.example.ui.voices

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.audio.KokoroVoiceGroup
import com.example.engine.audio.KokoroVoiceMeta

import com.example.engine.speech.contract.VoiceProfile

/**
 * Shared browsable "All Studio Voices" modal sheet used from both [com.example.ui.voices.VoicePackScreen]
 * and the Reader's "Aa" / Voice sheet.
 *
 * Dynamically adapts to `numSpeakers` (53 for Kokoro v1.0, 11 for v0.19), hides low-grade/legacy
 * voices via [KokoroVoiceCatalog], displays curated subtitles (e.g. `"Bedtime / Soft Whisper"`),
 * labels Hindi voices "Beta quality", and optionally surfaces zero-disk-cost Signature Blends.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AllStudioVoicesSheet(
  numSpeakers: Int,
  selectedSpeakerId: Int?,
  previewingSpeakerId: Int?,
  targetLabel: String,
  onSelectVoice: (Int) -> Unit,
  onPreviewVoice: (Int) -> Unit,
  onStopPreview: () -> Unit,
  onDismiss: () -> Unit,
  selectedBlendKey: String? = null,
  previewingBlendKey: String? = null,
  onSelectBlend: ((VoiceProfile) -> Unit)? = null,
  onPreviewBlend: ((VoiceProfile) -> Unit)? = null,
  containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
  contentColor: Color = MaterialTheme.colorScheme.onSurface,
  accentColor: Color = MaterialTheme.colorScheme.primary,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  val grouped = remember(numSpeakers) { KokoroVoiceCatalog.groupedVoices(numSpeakers) }
  val blends =
    remember(numSpeakers, onSelectBlend) {
      if (onSelectBlend != null) KokoroVoiceCatalog.availableSignatureBlends(numSpeakers)
      else emptyList()
    }
  val totalVoices = remember(grouped, blends) { grouped.sumOf { it.second.size } + blends.size }
  val effectiveSelectedSpeakerId =
    remember(selectedSpeakerId, numSpeakers) {
      selectedSpeakerId?.let { KokoroVoiceCatalog.safeSelectableSpeakerId(it, numSpeakers) }
    }
  var selectedGroupFilter by remember(numSpeakers) { mutableStateOf<KokoroVoiceGroup?>(null) }

  val visibleGroups =
    remember(grouped, selectedGroupFilter) {
      val filter = selectedGroupFilter
      if (filter == null) grouped else grouped.filter { it.first == filter }
    }

  DisposableEffect(Unit) {
    onDispose { onStopPreview() }
  }

  ModalBottomSheet(
    onDismissRequest = {
      onStopPreview()
      onDismiss()
    },
    sheetState = sheetState,
    containerColor = containerColor,
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.all_voices_sheet_title, totalVoices),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = contentColor,
          )
          Text(
            text = stringResource(R.string.all_voices_sheet_subtitle, targetLabel),
            style = MaterialTheme.typography.bodySmall,
            color = contentColor.copy(alpha = 0.72f),
          )
        }
        IconButton(
          onClick = {
            onStopPreview()
            onDismiss()
          },
          modifier = Modifier.testTag("all_voices_close_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = stringResource(R.string.dialog_close),
            tint = contentColor,
          )
        }
      }

      Spacer(modifier = Modifier.height(10.dp))

      LazyRow(
        contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        item(key = "filter_all") {
          FilterChip(
            selected = selectedGroupFilter == null,
            onClick = { selectedGroupFilter = null },
            label = { Text(stringResource(R.string.filter_all), maxLines = 1) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("all_voices_filter_all"),
          )
        }
        items(grouped, key = { it.first.name }) { (group, voices) ->
          FilterChip(
            selected = selectedGroupFilter == group,
            onClick = { selectedGroupFilter = group },
            label = { Text("${group.label} (${voices.size})", maxLines = 1) },
            modifier =
              Modifier.heightIn(min = 48.dp)
                .testTag("all_voices_filter_${group.name.lowercase()}"),
          )
        }
      }

      Spacer(modifier = Modifier.height(6.dp))

      LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).testTag("all_voices_list"),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        if (selectedGroupFilter == null && blends.isNotEmpty() && onSelectBlend != null) {
          item(key = "header_blends") {
            Column(
              modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
              verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Text(
                  text = stringResource(R.string.all_voices_blends_header),
                  style = MaterialTheme.typography.labelLarge,
                  fontWeight = FontWeight.Bold,
                  color = accentColor,
                )
                Surface(
                  color = accentColor.copy(alpha = 0.14f),
                  shape = RoundedCornerShape(6.dp),
                ) {
                  Text(
                    text = stringResource(R.string.all_voices_blends_badge, blends.size),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = accentColor,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                  )
                }
              }
              Text(
                text = stringResource(R.string.all_voices_blends_caption),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.65f),
              )
            }
          }
          items(blends, key = { "blend_${it.id}" }) { blend ->
            BlendVoiceRow(
              blend = blend,
              isSelected = selectedBlendKey == blend.id,
              isPreviewing = previewingBlendKey == blend.id,
              contentColor = contentColor,
              accentColor = accentColor,
              onSelect = { onSelectBlend(blend) },
              onPreview = onPreviewBlend?.let { cb -> { cb(blend) } },
              onStopPreview = onStopPreview,
            )
          }
        }

        visibleGroups.forEach { (group, voices) ->
          item(key = "header_${group.name}") {
            Row(
              modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                text = group.label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = accentColor,
              )
              if (group.badge != null) {
                Surface(
                  color = MaterialTheme.colorScheme.tertiaryContainer,
                  shape = RoundedCornerShape(6.dp),
                ) {
                  Text(
                    text = group.badge,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                  )
                }
              }
            }
          }

          items(voices, key = { "voice_${it.speakerId}" }) { voice ->
            VoiceCatalogRow(
              voice = voice,
              isSelected = selectedBlendKey == null && effectiveSelectedSpeakerId == voice.speakerId,
              isPreviewing = previewingSpeakerId == voice.speakerId,
              contentColor = contentColor,
              accentColor = accentColor,
              onSelect = { onSelectVoice(voice.speakerId) },
              onPreview = { onPreviewVoice(voice.speakerId) },
              onStopPreview = onStopPreview,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun VoiceCatalogRow(
  voice: KokoroVoiceMeta,
  isSelected: Boolean,
  isPreviewing: Boolean,
  contentColor: Color,
  accentColor: Color,
  onSelect: () -> Unit,
  onPreview: () -> Unit,
  onStopPreview: () -> Unit,
) {
  Surface(
    shape = RoundedCornerShape(14.dp),
    color =
      if (isSelected) accentColor.copy(alpha = 0.14f)
      else contentColor.copy(alpha = 0.05f),
    border =
      BorderStroke(
        width = if (isSelected) 1.5.dp else 1.dp,
        color = if (isSelected) accentColor else contentColor.copy(alpha = 0.12f),
      ),
    modifier =
      Modifier.fillMaxWidth()
        .heightIn(min = 56.dp)
        .clip(RoundedCornerShape(14.dp))
        .clickable(onClick = onSelect)
        .testTag("voice_catalog_item_${voice.speakerId}"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Icon(
        imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RecordVoiceOver,
        contentDescription = null,
        tint = if (isSelected) accentColor else contentColor.copy(alpha = 0.55f),
        modifier = Modifier.size(22.dp),
      )

      Column(modifier = Modifier.weight(1f)) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text(
            text = voice.name,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (voice.isBeta) {
            Surface(
              color = MaterialTheme.colorScheme.tertiaryContainer,
              shape = RoundedCornerShape(4.dp),
            ) {
              Text(
                text = stringResource(R.string.voice_beta_badge),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
              )
            }
          }
        }
        val metaLine = "${voice.accent} • ${voice.gender} • #${voice.speakerId}"
        Text(
          text = if (voice.subtitle != null) "${voice.subtitle} • $metaLine" else metaLine,
          style = MaterialTheme.typography.labelSmall,
          color = contentColor.copy(alpha = 0.65f),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      IconButton(
        onClick = if (isPreviewing) onStopPreview else onPreview,
        modifier = Modifier.testTag("voice_catalog_preview_${voice.speakerId}"),
      ) {
        Icon(
          imageVector = if (isPreviewing) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.VolumeUp,
          contentDescription =
            if (isPreviewing) stringResource(R.string.cd_stop_voice_preview)
            else stringResource(R.string.cd_preview_cast_voice, voice.name),
          tint = accentColor,
          modifier = Modifier.size(20.dp),
        )
      }
      Spacer(modifier = Modifier.width(2.dp))
    }
  }
}

@Composable
private fun BlendVoiceRow(
  blend: VoiceProfile,
  isSelected: Boolean,
  isPreviewing: Boolean,
  contentColor: Color,
  accentColor: Color,
  onSelect: () -> Unit,
  onPreview: (() -> Unit)?,
  onStopPreview: () -> Unit,
) {
  val mixText =
    blend.components.joinToString(" + ") { comp ->
      val pct = (comp.weight * 100f).toInt()
      "$pct% ${comp.voiceKey.substringAfter('_')}"
    }
  val a11yLabel =
    buildString {
      append(blend.displayName)
      if (blend.subtitle != null) append(", ").append(blend.subtitle)
      append(", blend of ").append(mixText)
      if (blend.isBeta) append(", Beta")
      if (isSelected) append(", selected")
    }
  Surface(
    shape = RoundedCornerShape(14.dp),
    color =
      if (isSelected) accentColor.copy(alpha = 0.14f)
      else contentColor.copy(alpha = 0.05f),
    border =
      BorderStroke(
        width = if (isSelected) 1.5.dp else 1.dp,
        color = if (isSelected) accentColor else contentColor.copy(alpha = 0.12f),
      ),
    modifier =
      Modifier.fillMaxWidth()
        .heightIn(min = 56.dp)
        .clip(RoundedCornerShape(14.dp))
        .semantics(mergeDescendants = true) {
          selected = isSelected
          contentDescription = a11yLabel
        }
        .clickable(onClick = onSelect)
        .testTag("voice_blend_item_${blend.id}"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Icon(
        imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RecordVoiceOver,
        contentDescription = null,
        tint = if (isSelected) accentColor else contentColor.copy(alpha = 0.55f),
        modifier = Modifier.size(22.dp),
      )

      Column(modifier = Modifier.weight(1f)) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text(
            text = blend.displayName,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (blend.isBeta) {
            Surface(
              color = MaterialTheme.colorScheme.tertiaryContainer,
              shape = RoundedCornerShape(4.dp),
            ) {
              Text(
                text = stringResource(R.string.voice_beta_badge),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
              )
            }
          }
        }
        Text(
          text = if (blend.subtitle != null) "${blend.subtitle} • $mixText" else mixText,
          style = MaterialTheme.typography.labelSmall,
          color = contentColor.copy(alpha = 0.65f),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      if (onPreview != null) {
        IconButton(
          onClick = if (isPreviewing) onStopPreview else onPreview,
          modifier = Modifier.testTag("voice_blend_preview_${blend.id}"),
        ) {
          Icon(
            imageVector = if (isPreviewing) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.VolumeUp,
            contentDescription =
              if (isPreviewing) stringResource(R.string.cd_stop_voice_preview)
              else stringResource(R.string.cd_preview_cast_voice, blend.displayName),
            tint = accentColor,
            modifier = Modifier.size(20.dp),
          )
        }
      }
      Spacer(modifier = Modifier.width(2.dp))
    }
  }
}
