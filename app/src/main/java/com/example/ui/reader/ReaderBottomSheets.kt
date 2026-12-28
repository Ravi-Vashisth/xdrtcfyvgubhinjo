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
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Share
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import androidx.compose.material.icons.rounded.History
import com.example.data.HindiVoiceEngine
import com.example.data.ListenLogEntry
import com.example.data.ReaderPrefs
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.audio.SystemHindiVoiceStatus
import com.example.engine.speech.contract.VoiceProfile
import com.example.engine.text.CastRole
import com.example.engine.text.CastVoiceConfig
import com.example.engine.text.CharacterCastEngine
import com.example.engine.text.LanguageAndProsodyRouter
import com.example.engine.text.ReadingStyle
import com.example.engine.text.ReadingStyleEngine
import com.example.engine.text.SpeechChunk
import com.example.engine.text.SpokenTextNormalizer
import com.example.engine.text.VoiceRole
import com.example.ui.theme.AmbienceMode
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.ReaderFontFamily
import com.example.ui.theme.ReaderMargin
import com.example.ui.theme.ThemeState
import com.example.ui.theme.VoiceEqPreset
import com.example.ui.voices.AllStudioVoicesSheet
import com.example.ui.voices.CompactHindiVoiceEngineRow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val SPEED_PRESETS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
private val SLEEP_TIMER_PRESETS_MIN = listOf(15, 30, 45)
private val markdownHeadingStripRegex = Regex("""^\s{0,3}#{1,6}\s+""")
private val firstMainChapterRegex =
  Regex(
    """^\s*(?:chapter\s*(?:1|one|i)\b|prologue\b|part\s*(?:1|one|i)\b|अध्याय\s*(?:1|१|एक)\b)""",
    RegexOption.IGNORE_CASE,
  )

data class ChapterIndexEntry(
  val chunkIndex: Int,
  val title: String,
  val percentThroughBook: Int,
  val isMajorChapter: Boolean,
)

internal fun buildChapterIndex(sentences: List<SpeechChunk>): List<ChapterIndexEntry> {
  if (sentences.isEmpty()) return emptyList()
  val total = sentences.size
  val entries = ArrayList<ChapterIndexEntry>()
  var lastNormalizedTitle: String? = null
  for ((index, chunk) in sentences.withIndex()) {
    val isCandidate =
      chunk.voiceRole == VoiceRole.HEADING || chunk.isSceneOrChapterBreak
    if (!isCandidate) continue
    val rawTitle = chunk.text.trim()
    if (rawTitle.isEmpty() || rawTitle == SpokenTextNormalizer.SCENE_BREAK_MARKER) continue
    val cleanTitle = markdownHeadingStripRegex.replace(rawTitle, "").trim()
    if (cleanTitle.isEmpty()) continue
    // Ignore ordinary narration sentences that carry isSceneOrChapterBreak only because a *** divider followed them.
    if (chunk.voiceRole != VoiceRole.HEADING && !chunk.isHeading && looksLikeBodySentence(cleanTitle)) {
      continue
    }
    val normalized = cleanTitle.lowercase(Locale.ROOT)
    if (normalized == lastNormalizedTitle) continue
    lastNormalizedTitle = normalized
    val percent = ((index * 100f) / total.coerceAtLeast(1)).roundToInt().coerceIn(0, 100)
    val isMajor = chunk.isSceneOrChapterBreak || LanguageAndProsodyRouter.isMajorChapterTitle(cleanTitle)
    entries.add(
      ChapterIndexEntry(
        chunkIndex = index,
        title = cleanTitle,
        percentThroughBook = percent,
        isMajorChapter = isMajor,
      ),
    )
  }
  return entries
}

private fun looksLikeBodySentence(text: String): Boolean {
  if (text.length > 72) return true
  val last = text.lastOrNull() ?: return true
  return last == '.' || last == '?' || last == '!' || last == '।' || last == '॥'
}

internal fun findActiveChapterIndex(
  entries: List<ChapterIndexEntry>,
  currentSentenceIndex: Int,
): Int {
  var activeIdx = -1
  for ((i, entry) in entries.withIndex()) {
    if (entry.chunkIndex <= currentSentenceIndex) {
      activeIdx = i
    } else {
      break
    }
  }
  return activeIdx
}

internal fun findFirstMainChapterTarget(
  entries: List<ChapterIndexEntry>,
  minChunkIndex: Int = 8,
): ChapterIndexEntry? {
  val candidates = entries.filter { it.chunkIndex >= minChunkIndex }
  if (candidates.isEmpty()) return null
  return candidates.firstOrNull { firstMainChapterRegex.containsMatchIn(it.title) }
    ?: candidates.firstOrNull { it.isMajorChapter }
}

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
  hasProAccess: Boolean = true,
  onRequestProFeature: (com.example.security.ProFeature) -> Unit = {},
  activeBlendKey: String? = null,
  previewingBlendKey: String? = null,
  onBlendSelected: ((VoiceProfile) -> Unit)? = null,
  onPreviewBlend: ((VoiceProfile) -> Unit)? = null,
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
            val isLocked =
              !com.example.security.EntitlementPolicy.canUseReadingStyle(style, hasProAccess)
            FilterChip(
              selected = selected,
              onClick = {
                if (isLocked) {
                  onRequestProFeature(com.example.security.ProFeature.READING_STYLES)
                } else {
                  onReadingStyleSelected(style)
                }
              },
              label = {
                Text(
                  text = if (isLocked) "${style.label} • Pro" else style.label,
                  maxLines = 1,
                )
              },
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
            val curatedCount =
              KokoroVoiceCatalog.curatedTotalCount(
                numSpeakers = effectiveSpeakerCount,
                includeBlends = onBlendSelected != null,
              )
            Text(
              text = stringResource(R.string.view_all_voices_button, curatedCount),
              style = MaterialTheme.typography.labelMedium,
              fontWeight = FontWeight.SemiBold,
              color = themeState.mode.accentColor,
            )
          }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          item(key = "voice_auto") {
            FilterChip(
              selected = activeBlendKey == null && manualSpeakerId == null,
              onClick = { onSpeakerOverrideSelected(null) },
              label = { Text(stringResource(R.string.voice_override_auto), maxLines = 1) },
              modifier = Modifier.heightIn(min = 48.dp).testTag("voice_chip_auto"),
            )
          }
          items(ReadingStyleEngine.VOICE_OPTIONS, key = { it.key }) { option ->
            val targetId = option.speakerIdFor(effectiveSpeakerCount)
            val selected = activeBlendKey == null && manualSpeakerId == targetId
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
                onCheckedChange = { wantEnabled ->
                  if (wantEnabled && !hasProAccess) {
                    onRequestProFeature(com.example.security.ProFeature.FULL_CAST)
                  } else {
                    onToggleFullCast(wantEnabled)
                  }
                },
                modifier = Modifier.testTag("full_cast_switch"),
              )
            }

            Row(
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .clip(RoundedCornerShape(10.dp))
                  .clickable {
                    if (!hasProAccess) {
                      onRequestProFeature(com.example.security.ProFeature.FULL_CAST)
                    } else {
                      isCastExpanded = !isCastExpanded
                    }
                  }
                  .padding(horizontal = 4.dp)
                  .testTag("customize_cast_toggle"),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text =
                  if (hasProAccess) stringResource(R.string.customize_cast_title)
                  else "${stringResource(R.string.customize_cast_title)} • Pro",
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

            AnimatedVisibility(visible = isCastExpanded && hasProAccess) {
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

        CompactHindiVoiceEngineRow(
          selectedEngine = hindiVoiceEngine,
          systemHindiStatus = systemHindiVoiceStatus,
          onSelectEngine = onHindiVoiceEngineSelected,
          onRefreshStatus = onRefreshSystemHindiVoices,
          onShowMessage = onShowMessage,
          secondaryColor = themeState.mode.textColor.copy(alpha = 0.7f),
          accentColor = themeState.mode.accentColor,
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
            val isLocked =
              !com.example.security.EntitlementPolicy.canUseTheme(appTheme, hasProAccess)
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
                  .clickable {
                    if (isLocked) {
                      onRequestProFeature(com.example.security.ProFeature.EXTRA_THEMES)
                    } else {
                      themeState.setThemeMode(appTheme)
                    }
                  }
                  .testTag("theme_swatch_${appTheme.name.lowercase()}"),
            ) {
              Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
              ) {
                Text(
                  text = if (isLocked) "${appTheme.label} ★" else appTheme.label,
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

      // 4. Font Family Selector (Built-in + optional bundled SIL OFL fonts if present in res/font/)
      val sheetContext = LocalContext.current
      val availableFonts = remember(sheetContext) { ReaderFontFamily.availableEntries(sheetContext) }
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = stringResource(R.string.font_family_label),
          style = MaterialTheme.typography.labelMedium,
          color = themeState.mode.textColor.copy(alpha = 0.7f),
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          items(availableFonts, key = { it.name }) { family ->
            val selected = themeState.fontFamily == family
            FilterChip(
              selected = selected,
              onClick = { themeState.updateFontFamily(family) },
              label = {
                Text(
                  text = family.label,
                  maxLines = 1,
                  fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
              },
              modifier = Modifier.heightIn(min = 48.dp).testTag("font_family_${family.name.lowercase()}"),
            )
          }
        }
      }

      // 5. Horizontal Margin / Reading Width
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = stringResource(R.string.reading_width_label),
          style = MaterialTheme.typography.labelMedium,
          color = themeState.mode.textColor.copy(alpha = 0.7f),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          ReaderMargin.entries.forEach { margin ->
            val selected = themeState.readerMargin == margin
            FilterChip(
              selected = selected,
              onClick = { themeState.updateReaderMargin(margin) },
              label = {
                Text(
                  text = margin.label,
                  maxLines = 1,
                  style = MaterialTheme.typography.labelMedium,
                  fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
              },
              modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("reader_margin_${margin.name.lowercase()}"),
            )
          }
        }
      }

      // 6. Keep Screen On Toggle
      Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
          Text(
            text = stringResource(R.string.keep_screen_on_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = themeState.mode.textColor,
          )
          Text(
            text = stringResource(R.string.keep_screen_on_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = themeState.mode.textColor.copy(alpha = 0.68f),
          )
        }
        Switch(
          checked = themeState.keepScreenOn,
          onCheckedChange = { themeState.updateKeepScreenOn(it) },
          modifier = Modifier.testTag("keep_screen_on_switch"),
        )
      }

      HorizontalDivider(color = themeState.mode.textColor.copy(alpha = 0.12f))

      // 7. Gentle Voice EQ Preset (Android SDK Equalizer — 0 KB)
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = stringResource(R.string.voice_eq_label),
          style = MaterialTheme.typography.labelMedium,
          color = themeState.mode.textColor.copy(alpha = 0.7f),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          VoiceEqPreset.entries.forEach { preset ->
            val selected = themeState.voiceEqPreset == preset
            FilterChip(
              selected = selected,
              onClick = { themeState.updateVoiceEqPreset(preset) },
              label = {
                Text(
                  text = preset.label,
                  maxLines = 1,
                  style = MaterialTheme.typography.labelMedium,
                  fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
              },
              modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("voice_eq_${preset.name.lowercase()}"),
            )
          }
        }
      }

      // 8. Optional Soft Focus Ambience (0 KB synthesized loop)
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = stringResource(R.string.ambience_label),
          style = MaterialTheme.typography.labelMedium,
          color = themeState.mode.textColor.copy(alpha = 0.7f),
        )
        Text(
          text = stringResource(R.string.ambience_subtitle),
          style = MaterialTheme.typography.bodySmall,
          color = themeState.mode.textColor.copy(alpha = 0.62f),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          AmbienceMode.entries.forEach { mode ->
            val selected = themeState.ambienceMode == mode
            FilterChip(
              selected = selected,
              onClick = { themeState.updateAmbienceMode(mode) },
              label = {
                Text(
                  text = mode.label,
                  maxLines = 1,
                  style = MaterialTheme.typography.labelMedium,
                  fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
              },
              modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("ambience_${mode.name.lowercase()}"),
            )
          }
        }
        AnimatedVisibility(visible = themeState.ambienceMode != AmbienceMode.OFF) {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = stringResource(R.string.ambience_volume_label),
                style = MaterialTheme.typography.labelSmall,
                color = themeState.mode.textColor.copy(alpha = 0.7f),
              )
              Text(
                text = "${(themeState.ambienceVolume * 100f).roundToInt()}%",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = themeState.mode.accentColor,
              )
            }
            Slider(
              value = themeState.ambienceVolume.coerceIn(0f, ReaderPrefs.MAX_AMBIENCE_VOLUME),
              onValueChange = { themeState.updateAmbienceVolume(it) },
              valueRange = 0f..ReaderPrefs.MAX_AMBIENCE_VOLUME,
              modifier = Modifier.fillMaxWidth().testTag("ambience_volume_slider"),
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
      selectedBlendKey = if (!isCastTarget) activeBlendKey else null,
      previewingBlendKey = if (!isCastTarget) previewingBlendKey else null,
      onSelectBlend =
        if (!isCastTarget && onBlendSelected != null) {
          { blend ->
            onBlendSelected(blend)
            onStopVoicePreview()
            showAllVoicesForRole = null
          }
        } else {
          null
        },
      onPreviewBlend = if (!isCastTarget) onPreviewBlend else null,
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
            val curatedCastCount =
              KokoroVoiceCatalog.curatedTotalCount(numSpeakers = numSpeakers, includeBlends = false)
            Text(
              text = stringResource(R.string.view_all_voices_button, curatedCastCount),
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

      val minSpeed = ReaderPlayerViewModel.MIN_PLAYBACK_SPEED
      val maxSpeed = ReaderPlayerViewModel.MAX_PLAYBACK_SPEED
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        IconButton(
          onClick = {
            val stepped = ((currentSpeed - 0.05f) * 20f).roundToInt() / 20f
            onSpeedChange(stepped.coerceIn(minSpeed, maxSpeed))
          },
          modifier = Modifier.testTag("speed_step_decrease"),
        ) {
          Text(
            text = "−",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
          )
        }
        Slider(
          value = currentSpeed.coerceIn(minSpeed, maxSpeed),
          onValueChange = { raw ->
            val snapped = (raw * 20f).roundToInt() / 20f
            onSpeedChange(snapped.coerceIn(minSpeed, maxSpeed))
          },
          valueRange = minSpeed..maxSpeed,
          steps = 30,
          modifier = Modifier.weight(1f).testTag("speed_slider"),
        )
        IconButton(
          onClick = {
            val stepped = ((currentSpeed + 0.05f) * 20f).roundToInt() / 20f
            onSpeedChange(stepped.coerceIn(minSpeed, maxSpeed))
          },
          modifier = Modifier.testTag("speed_step_increase"),
        ) {
          Text(
            text = "+",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
          )
        }
      }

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
  shakeToExtendEnabled: Boolean = false,
  onToggleShakeToExtend: (Boolean) -> Unit = {},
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

      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

      Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
          Text(
            text = stringResource(R.string.shake_to_extend_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
          )
          Text(
            text = stringResource(R.string.shake_to_extend_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Switch(
          checked = shakeToExtendEnabled,
          onCheckedChange = onToggleShakeToExtend,
          modifier = Modifier.testTag("shake_to_extend_switch"),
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChaptersIndexSheet(
  chapters: List<ChapterIndexEntry>,
  currentSentenceIndex: Int,
  surfaceColor: Color,
  textColor: Color,
  accentColor: Color,
  onAccentColor: Color,
  onSelectChapter: (Int) -> Unit,
  onDismiss: () -> Unit,
) {
  val activeChapterPos = remember(chapters, currentSentenceIndex) {
    findActiveChapterIndex(chapters, currentSentenceIndex)
  }
  val listState = rememberLazyListState()

  LaunchedEffect(activeChapterPos, chapters.size) {
    if (activeChapterPos >= 0 && activeChapterPos in chapters.indices) {
      listState.scrollToItem(index = activeChapterPos, scrollOffset = -80)
    }
  }

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = surfaceColor,
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .heightIn(max = 520.dp)
          .padding(horizontal = 20.dp)
          .testTag("chapters_index_sheet"),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(R.string.chapters_index_title),
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold,
          color = textColor,
        )
        if (chapters.isNotEmpty()) {
          Text(
            text = pluralStringResource(R.plurals.chapters_index_count, chapters.size, chapters.size),
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = textColor.copy(alpha = 0.65f),
          )
        }
      }

      if (chapters.isEmpty()) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp, horizontal = 16.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.FormatListBulleted,
            contentDescription = null,
            tint = textColor.copy(alpha = 0.45f),
            modifier = Modifier.size(36.dp),
          )
          Text(
            text = stringResource(R.string.chapters_index_empty_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = textColor,
            textAlign = TextAlign.Center,
          )
          Text(
            text = stringResource(R.string.chapters_index_empty_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = textColor.copy(alpha = 0.65f),
            textAlign = TextAlign.Center,
          )
        }
      } else {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
          contentPadding = PaddingValues(bottom = 24.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          itemsIndexed(
            items = chapters,
            key = { _, entry -> entry.chunkIndex },
          ) { idx, entry ->
            val isCurrent = idx == activeChapterPos
            Surface(
              shape = RoundedCornerShape(12.dp),
              color = if (isCurrent) accentColor.copy(alpha = 0.14f) else Color.Transparent,
              border = if (isCurrent) BorderStroke(1.dp, accentColor.copy(alpha = 0.35f)) else null,
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 52.dp)
                  .clip(RoundedCornerShape(12.dp))
                  .clickable { onSelectChapter(entry.chunkIndex) }
                  .testTag("chapter_index_item_$idx"),
            ) {
              Row(
                modifier =
                  Modifier.fillMaxWidth()
                    .padding(
                      start = if (entry.isMajorChapter) 12.dp else 24.dp,
                      end = 12.dp,
                      top = 10.dp,
                      bottom = 10.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                if (isCurrent) {
                  Box(
                    modifier =
                      Modifier.size(width = 3.dp, height = 22.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(accentColor),
                  )
                }
                Column(
                  modifier = Modifier.weight(1f),
                  verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                  Text(
                    text = entry.title,
                    style =
                      if (entry.isMajorChapter) MaterialTheme.typography.bodyLarge
                      else MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isCurrent || entry.isMajorChapter) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isCurrent) textColor else textColor.copy(alpha = 0.88f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                  )
                  if (isCurrent) {
                    Surface(
                      shape = RoundedCornerShape(999.dp),
                      color = accentColor,
                    ) {
                      Text(
                        text = stringResource(R.string.chapters_index_current),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = onAccentColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                      )
                    }
                  }
                }
                Text(
                  text = "${entry.percentThroughBook}%",
                  style =
                    MaterialTheme.typography.labelMedium.copy(
                      fontFeatureSettings = "tnum",
                      fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                    ),
                  color = if (isCurrent) accentColor else textColor.copy(alpha = 0.58f),
                )
              }
            }
          }
        }
      }
    }
  }
}

data class BookmarkListEntry(
  val sentenceIndex: Int,
  val quoteText: String,
  val chapterTitle: String?,
)

internal fun formatBookmarksForExport(
  bookTitle: String,
  entries: List<BookmarkListEntry>,
): String {
  val safeTitle = bookTitle.trim().ifEmpty { "Folio Voice" }
  return buildString {
    append("# ").append(safeTitle).append(" — Bookmarks\n\n")
    for (entry in entries) {
      val header =
        if (!entry.chapterTitle.isNullOrBlank()) {
          "- **${entry.chapterTitle}** (Sentence #${entry.sentenceIndex + 1})"
        } else {
          "- **Sentence #${entry.sentenceIndex + 1}**"
        }
      append(header).append('\n')
      append("  > ").append(entry.quoteText.trim()).append("\n\n")
    }
  }.trimEnd()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BookmarksBottomSheet(
  bookTitle: String,
  bookmarks: List<BookmarkListEntry>,
  listenLog: List<ListenLogEntry> = emptyList(),
  surfaceColor: Color,
  textColor: Color,
  accentColor: Color,
  onSelectBookmark: (Int) -> Unit,
  onRemoveBookmark: (Int) -> Unit,
  onSelectLogEntry: (Int) -> Unit = onSelectBookmark,
  onClearListenLog: () -> Unit = {},
  onShareQuote: (String) -> Unit = {},
  onDismiss: () -> Unit,
) {
  val context = LocalContext.current
  var selectedTab by remember { mutableStateOf(0) } // 0 = Bookmarks, 1 = Listen Log
  val timeFormatter = remember { SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()) }

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = surfaceColor,
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .heightIn(max = 520.dp)
          .padding(horizontal = 20.dp)
          .testTag("bookmarks_sheet"),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text =
            if (selectedTab == 0) {
              if (bookmarks.isEmpty()) stringResource(R.string.bookmarks_tab_label)
              else "${stringResource(R.string.bookmarks_tab_label)} (${bookmarks.size})"
            } else {
              if (listenLog.isEmpty()) stringResource(R.string.listen_log_tab_label)
              else "${stringResource(R.string.listen_log_tab_label)} (${listenLog.size})"
            },
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold,
          color = textColor,
          modifier = Modifier.weight(1f),
        )
        if (selectedTab == 0) {
          TextButton(
            enabled = bookmarks.isNotEmpty(),
            onClick = {
              val formatted = formatBookmarksForExport(bookTitle, bookmarks)
              val sendIntent =
                Intent(Intent.ACTION_SEND).apply {
                  type = "text/plain"
                  putExtra(Intent.EXTRA_SUBJECT, "$bookTitle — Bookmarks")
                  putExtra(Intent.EXTRA_TEXT, formatted)
                }
              runCatching {
                context.startActivity(Intent.createChooser(sendIntent, "Export bookmarks"))
              }
            },
            modifier = Modifier.heightIn(min = 48.dp).testTag("export_bookmarks_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Share,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.size(6.dp))
            Text(text = "Export / Share")
          }
        } else {
          TextButton(
            enabled = listenLog.isNotEmpty(),
            onClick = onClearListenLog,
            modifier = Modifier.heightIn(min = 48.dp).testTag("clear_listen_log_button"),
          ) {
            Text(text = stringResource(R.string.listen_log_clear))
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        FilterChip(
          selected = selectedTab == 0,
          onClick = { selectedTab = 0 },
          label = { Text(stringResource(R.string.bookmarks_tab_label), maxLines = 1) },
          modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tab_bookmarks"),
        )
        FilterChip(
          selected = selectedTab == 1,
          onClick = { selectedTab = 1 },
          label = { Text(stringResource(R.string.listen_log_tab_label), maxLines = 1) },
          modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tab_listen_log"),
        )
      }

      if (selectedTab == 0) {
        if (bookmarks.isEmpty()) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp, horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Rounded.Bookmark,
              contentDescription = null,
              tint = textColor.copy(alpha = 0.45f),
              modifier = Modifier.size(36.dp),
            )
            Text(
              text = "No bookmarks yet",
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              color = textColor,
              textAlign = TextAlign.Center,
            )
            Text(
              text = "Tap the bookmark icon while reading or listening to save quotes.",
              style = MaterialTheme.typography.bodySmall,
              color = textColor.copy(alpha = 0.65f),
              textAlign = TextAlign.Center,
            )
          }
        } else {
          LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            items(
              items = bookmarks,
              key = { it.sentenceIndex },
            ) { entry ->
              Surface(
                shape = RoundedCornerShape(12.dp),
                color = textColor.copy(alpha = 0.05f),
                border = BorderStroke(1.dp, textColor.copy(alpha = 0.1f)),
                modifier =
                  Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onSelectBookmark(entry.sentenceIndex) }
                    .testTag("bookmark_item_${entry.sentenceIndex}"),
              ) {
                Row(
                  modifier =
                    Modifier.fillMaxWidth()
                      .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                  ) {
                    val metaLabel =
                      if (!entry.chapterTitle.isNullOrBlank()) {
                        "${entry.chapterTitle} • #${entry.sentenceIndex + 1}"
                      } else {
                        "Sentence #${entry.sentenceIndex + 1}"
                      }
                    Text(
                      text = metaLabel,
                      style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                      fontWeight = FontWeight.SemiBold,
                      color = accentColor,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                      text = entry.quoteText,
                      style = MaterialTheme.typography.bodyMedium,
                      color = textColor.copy(alpha = 0.9f),
                      maxLines = 2,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                  IconButton(
                    onClick = { onShareQuote(entry.quoteText) },
                    modifier = Modifier.testTag("share_bookmark_quote_${entry.sentenceIndex}"),
                  ) {
                    Icon(
                      imageVector = Icons.Rounded.Share,
                      contentDescription = stringResource(R.string.cd_share_quote),
                      tint = accentColor,
                      modifier = Modifier.size(18.dp),
                    )
                  }
                  IconButton(
                    onClick = { onRemoveBookmark(entry.sentenceIndex) },
                    modifier = Modifier.testTag("remove_bookmark_${entry.sentenceIndex}"),
                  ) {
                    Icon(
                      imageVector = Icons.Outlined.Delete,
                      contentDescription = "Remove bookmark",
                      tint = textColor.copy(alpha = 0.65f),
                      modifier = Modifier.size(18.dp),
                    )
                  }
                }
              }
            }
          }
        }
      } else {
        if (listenLog.isEmpty()) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp, horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Rounded.History,
              contentDescription = null,
              tint = textColor.copy(alpha = 0.45f),
              modifier = Modifier.size(36.dp),
            )
            Text(
              text = stringResource(R.string.listen_log_empty_title),
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              color = textColor,
              textAlign = TextAlign.Center,
            )
            Text(
              text = stringResource(R.string.listen_log_empty_subtitle),
              style = MaterialTheme.typography.bodySmall,
              color = textColor.copy(alpha = 0.65f),
              textAlign = TextAlign.Center,
            )
          }
        } else {
          LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            itemsIndexed(
              items = listenLog,
              key = { idx, e -> "${e.timestampMs}_${e.sentenceIndex}_${e.reason}_$idx" },
            ) { idx, entry ->
              val reasonText =
                stringResource(
                  when (entry.reason.uppercase(Locale.ROOT)) {
                    "SLEEP" -> R.string.listen_log_reason_sleep
                    "PAUSE" -> R.string.listen_log_reason_pause
                    else -> R.string.listen_log_reason_play
                  },
                )
              val formattedTime =
                remember(entry.timestampMs) {
                  timeFormatter.format(Date(entry.timestampMs))
                }
              Surface(
                shape = RoundedCornerShape(12.dp),
                color = textColor.copy(alpha = 0.05f),
                border = BorderStroke(1.dp, textColor.copy(alpha = 0.1f)),
                modifier =
                  Modifier.fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onSelectLogEntry(entry.sentenceIndex) }
                    .testTag("listen_log_item_$idx"),
              ) {
                Column(
                  modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                  verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                  Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Text(
                      text = "$reasonText • #${entry.sentenceIndex + 1}",
                      style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                      fontWeight = FontWeight.SemiBold,
                      color = accentColor,
                      maxLines = 1,
                    )
                    Text(
                      text = formattedTime,
                      style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                      color = textColor.copy(alpha = 0.6f),
                      maxLines = 1,
                    )
                  }
                  if (entry.snippet.isNotBlank()) {
                    Text(
                      text = entry.snippet,
                      style = MaterialTheme.typography.bodySmall,
                      color = textColor.copy(alpha = 0.88f),
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}
