package com.example.voicelab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun WinnerLeaderboardCard(
  leaderboard: WinnerLeaderboard,
  suiteSummaries: Map<Pair<String, String>, SuiteObjectiveSummary>,
) {
  Card(
    modifier = Modifier.fillMaxWidth().testTag("voicelab_leaderboard_card"),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(
        text = "Winner Leaderboard",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = VoiceMetricsAnalyzer.ACOUSTIC_HINTS_DISCLAIMER,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      if (leaderboard.standings.isEmpty()) {
        Text(
          text = "Run at least one engine suite to populate Objective & Human standings.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text("Overall: ${leaderboard.overallWinner?.label ?: "-"}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
          Text("Best US EN: ${leaderboard.bestUsEn?.label ?: "-"}", style = MaterialTheme.typography.bodySmall)
          Text("Best UK EN: ${leaderboard.bestUkEn?.label ?: "-"}", style = MaterialTheme.typography.bodySmall)
          Text("Best Pure HI: ${leaderboard.bestPureHi?.label ?: "-"}", style = MaterialTheme.typography.bodySmall)
          Text("Best Hinglish: ${leaderboard.bestHinglish?.label ?: "-"}", style = MaterialTheme.typography.bodySmall)
          Text("Fastest / Lightest: ${leaderboard.fastestLightest?.label ?: "-"}", style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()

        leaderboard.standings.forEach { st ->
          val sum = suiteSummaries[st.engineId to st.voiceId]
          val humanText = if (st.humanRated) String.format(Locale.ROOT, "%.1f/100", st.humanScore) else "Unrated"
          val detText = if (sum?.detDurationDiffMs != null && sum.detRmsDiffDb != null) {
            String.format(Locale.ROOT, " • Det Δ: %dms / %.2fdB", sum.detDurationDiffMs, sum.detRmsDiffDb)
          } else {
            ""
          }
          Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
              Text(
                text = st.label + if (st.needsNativeEar) "  [Needs Native Ear]" else "",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
              )
              Text(
                text = String.format(
                  Locale.ROOT,
                  "Objective Health: %.1f/100  |  Weighted Human: %s",
                  st.objectiveScore,
                  humanText,
                ),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              )
              Text(
                text = String.format(
                  Locale.ROOT,
                  "Load=%dms RTF=%.2f PeakRSS=%.0fMB SNR=%.1fdB LoudSD=%.2fdB Drop=%d Out=%d%s",
                  sum?.coldLoadMs ?: 0L,
                  st.meanRtf,
                  st.peakRssMb,
                  sum?.meanSnrDb ?: 0f,
                  sum?.loudnessConsistencySdDb ?: 0f,
                  sum?.totalDroppedTokens ?: 0,
                  sum?.outlierCount ?: 0,
                  detText,
                ),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }
    }
  }
}

@Composable
internal fun HumanRubricCard(
  candidates: List<Pair<String, String>>,
  selectedCandidate: Pair<String, String>?,
  rubric: HumanRubricEntry?,
  onSelectCandidate: (Pair<String, String>) -> Unit,
  onUpdateRubric: (HumanRubricEntry) -> Unit,
) {
  if (candidates.isEmpty()) return

  Card(
    modifier = Modifier.fillMaxWidth().testTag("voicelab_human_rubric_card"),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(
        text = "10-Part Weighted Human Rubric",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
      )
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        candidates.forEach { cand ->
          val label = if (cand.second.isBlank()) cand.first else "${cand.first} (${cand.second})"
          FilterChip(
            selected = cand == selectedCandidate,
            onClick = { onSelectCandidate(cand) },
            label = { Text(label) },
          )
        }
      }

      if (rubric != null) {
        Text(
          text = String.format(
            Locale.ROOT,
            "Weighted Human Score: %.1f / 100 %s",
            rubric.weightedScore(),
            if (rubric.hasUserRatings) "(saved)" else "(defaults — adjust sliders to score)",
          ),
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.primary,
          fontWeight = FontWeight.SemiBold,
        )

        HumanRubricStore.CRITERIA.forEach { criterion ->
          val currentVal = (rubric.scores[criterion.key] ?: 3).coerceIn(1, 5)
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = "${criterion.label} (${criterion.weightPercent}%)",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
              )
              Text(
                text = "$currentVal / 5",
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
              )
            }
            Slider(
              value = currentVal.toFloat(),
              onValueChange = { raw ->
                val stepped = raw.roundToInt().coerceIn(1, 5)
                if (stepped != currentVal || !rubric.hasUserRatings) {
                  val nextScores = rubric.scores.toMutableMap().apply { put(criterion.key, stepped) }
                  onUpdateRubric(rubric.copy(scores = nextScores, hasUserRatings = true))
                }
              },
              valueRange = 1f..5f,
              steps = 3,
              modifier = Modifier.fillMaxWidth().testTag("rubric_slider_${criterion.key}"),
            )
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Checkbox(
            checked = rubric.needsNativeEar,
            onCheckedChange = { checked ->
              onUpdateRubric(rubric.copy(needsNativeEar = checked, hasUserRatings = true))
            },
            modifier = Modifier.testTag("rubric_needs_native_ear_checkbox"),
          )
          Spacer(Modifier.width(4.dp))
          Text(
            text = "Needs Native Ear verification",
            style = MaterialTheme.typography.bodyMedium,
          )
        }

        OutlinedTextField(
          value = rubric.notes,
          onValueChange = { next ->
            onUpdateRubric(rubric.copy(notes = next, hasUserRatings = true))
          },
          label = { Text("Listener Notes") },
          maxLines = 3,
          modifier = Modifier.fillMaxWidth().testTag("rubric_notes_field"),
        )
      }
    }
  }
}

@Composable
internal fun DetailedResultCard(
  label: String,
  result: BakeoffResult,
  hideIdentity: Boolean,
  onPlay: () -> Unit,
) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
        if (result.error != null) {
          Text(
            text = "ERROR: ${result.error}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
          )
        } else {
          val m = result.metrics
          if (!hideIdentity) {
            Text(
              text = String.format(
                Locale.ROOT,
                "Obj=%.0f/100 • RTF=%.2f (%s) • Clip=%d (%s) • SNR=%.1fdB (%s) • WPM=%.0f • F0=%.0fHz (±%.1fst)",
                m.objectiveHealthScore,
                m.rtf,
                m.rtfHealth.badge,
                m.clippedRawCount,
                m.clippingHealth.badge,
                m.snrEstimateDb,
                m.snrHealth.badge,
                m.wordsPerMinute,
                m.pitchMedianHz,
                m.pitchStdevSemitones,
              ),
              style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            )
            Text(
              text = String.format(
                Locale.ROOT,
                "load=%dms synth=%dms ttfa=%dms audio=%dms • peak=%.3f→%.3f dc=%.4f zcr=%.3f • sil=%d/%dms pauses=%d • rss=%.0fMB (+%.1f) %s",
                m.coldLoadMs,
                result.synthMs,
                result.ttfaMs,
                result.audioMs,
                result.peakBeforeDsp,
                result.peakAfterDsp,
                m.dcOffset,
                m.zcrBrightness,
                m.leadingSilenceMs,
                m.trailingSilenceMs,
                m.internalPauseCount,
                result.rssMemMb,
                m.deltaRssMb,
                m.thermalStatus,
              ),
              style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (result.droppedTokens.isNotEmpty()) {
              Text(
                text = "dropped(${result.droppedTokens.size}): ${result.droppedTokens.joinToString(" ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
              )
            }
          }
          if (result.rawText.isNotBlank()) {
            Text(
              text = result.rawText,
              style = MaterialTheme.typography.bodySmall,
              maxLines = 2,
            )
          }
        }
      }
      if (result.wavPath.isNotEmpty()) {
        IconButton(
          onClick = onPlay,
          modifier = Modifier.testTag("voicelab_play_${result.engine}_${result.sentenceId}"),
        ) {
          Icon(Icons.Default.PlayArrow, contentDescription = "Play audio for $label")
        }
      }
    }
  }
}

@Composable
internal fun AutoBakeoffControlCard(
  mode: BenchmarkMode,
  installedEngines: Map<String, Boolean>,
  voiceOptions: List<AutoVoiceOption>,
  monitorAudio: Boolean,
  isBusy: Boolean,
  isAutoRunning: Boolean,
  liveStatus: String,
  summary: AutoBakeoffSummary?,
  onToggleVoice: (String) -> Unit,
  onToggleMonitorAudio: (Boolean) -> Unit,
  onRunAutoBakeoff: () -> Unit,
  onCancelAutoBakeoff: () -> Unit,
  onShareAutoZip: (AutoBakeoffSummary) -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth().testTag("voicelab_auto_bakeoff_card"),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
  ) {
    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(
        text = "Full Auto Bake-Off (Manual Zero-Touch)",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = "Runs installed engines 1-at-a-time (${mode.label}), warm-up + determinism check + GC/thermal cooldown, then builds auto_bakeoff_report_<ts>.zip.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = "Monitor Audio (play clips during run)",
          style = MaterialTheme.typography.bodySmall,
          modifier = Modifier.weight(1f),
        )
        Switch(
          checked = monitorAudio,
          onCheckedChange = onToggleMonitorAudio,
          enabled = !isBusy,
          modifier = Modifier.testTag("voicelab_auto_monitor_switch"),
        )
      }

      HorizontalDivider()

      Text(
        text = "Bake-Off Voice Subset (editable before start):",
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Medium,
      )

      AutoBakeoffRunner.ENGINE_ORDER.forEach { engineId ->
        val isInstalled = installedEngines[engineId] == true
        val engineVoices = voiceOptions.filter { it.engineId == engineId }
        val statusTag = if (isInstalled) "Installed" else "Not installed (will skip)"
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = "$engineId • $statusTag",
            style = MaterialTheme.typography.labelMedium,
            color = if (isInstalled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
          )
          engineVoices.forEach { opt ->
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(enabled = !isBusy) { onToggleVoice(opt.uniqueId) },
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Checkbox(
                checked = opt.selected,
                onCheckedChange = if (!isBusy) {
                  { onToggleVoice(opt.uniqueId) }
                } else {
                  null
                },
                enabled = !isBusy,
                modifier = Modifier.testTag("auto_voice_cb_${opt.engineId}_${opt.voiceKey}"),
              )
              Text(
                text = opt.label,
                style = MaterialTheme.typography.bodySmall,
                color = if (isInstalled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }

      if (isAutoRunning) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(
          text = liveStatus,
          style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.testTag("voicelab_auto_status_text"),
        )
        OutlinedButton(
          onClick = onCancelAutoBakeoff,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_cancel_auto_bakeoff_button"),
        ) {
          Text("Cancel Auto Bake-Off")
        }
      } else {
        val anySelectedInstalled = voiceOptions.any {
          it.selected && installedEngines[it.engineId] == true
        }
        Button(
          onClick = onRunAutoBakeoff,
          enabled = !isBusy && anySelectedInstalled,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_run_auto_bakeoff_button"),
        ) {
          Text("Run Full Auto Bake-Off")
        }
      }

      if (summary != null) {
        HorizontalDivider()
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          modifier = Modifier.fillMaxWidth().testTag("voicelab_auto_summary_card"),
        ) {
          Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val enginesRun = summary.engineRecords.count { it.okCount > 0 || it.status == "COMPLETED" || it.status == "CANCELLED_PARTIAL" }
            Text(
              text = if (summary.cancelled) "Auto Bake-Off Cancelled (Partial Report Saved)" else "Auto Bake-Off Finished",
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              color = if (summary.cancelled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
            )
            Text(
              text = String.format(
                Locale.ROOT,
                "Total time: %s • Engines run: %d/%d • Clips saved: %d • Errors: %d",
                AutoBakeoffRunner.formatMmSs(summary.totalElapsedMs),
                enginesRun,
                summary.engineRecords.size,
                summary.clipCount,
                summary.errorCount,
              ),
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
            val topStandings = summary.results
              .filter { it.error == null && it.metrics.audioMs > 0L }
              .groupBy { it.engine to it.voice }
              .mapValues { (_, rows) -> rows.map { it.metrics.objectiveHealthScore }.average().toFloat() }
              .entries
              .sortedByDescending { it.value }
              .take(4)
            if (topStandings.isNotEmpty()) {
              Text(
                text = "Top Objective Scores: " + topStandings.joinToString(" • ") { (k, v) ->
                  "${k.first}(${k.second.removeSuffix(".bin")}): ${String.format(Locale.ROOT, "%.1f", v)}"
                },
                style = MaterialTheme.typography.labelSmall,
              )
            }
            if (summary.zipFile != null && summary.zipFile.isFile) {
              Button(
                onClick = { onShareAutoZip(summary) },
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_share_auto_zip_button"),
              ) {
                Icon(Icons.Default.Share, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Share Final Report (.zip)")
              }
            }
          }
        }
      }
    }
  }
}
