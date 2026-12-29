package com.example.voicelab

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.FolioVoiceTheme
import com.example.voicelab.engines.PhononVoiceOption
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class VoiceLabActivity : ComponentActivity() {
  private lateinit var harness: VoiceLabHarness

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    harness = VoiceLabHarness(applicationContext)
    setContent {
      FolioVoiceTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
          VoiceLabScreen(harness = harness)
        }
      }
    }
  }

  override fun onDestroy() {
    harness.close()
    super.onDestroy()
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceLabScreen(harness: VoiceLabHarness) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  var statuses by remember { mutableStateOf(harness.scanEngineStatuses()) }
  var results by remember { mutableStateOf<List<BakeoffResult>>(emptyList()) }
  var inspectReport by remember { mutableStateOf<DeepInspectReport?>(null) }
  var statusMessage by remember { mutableStateOf("Ready — folder: ${harness.rootDir().name}/") }
  var isBusy by remember { mutableStateOf(false) }
  var blindMode by remember { mutableStateOf(false) }
  var revealBlind by remember { mutableStateOf(false) }
  var pendingImportEngineId by remember { mutableStateOf<String?>(null) }
  var downloadingEngineId by remember { mutableStateOf<String?>(null) }
  var downloadProgress by remember { mutableStateOf<DownloadProgress?>(null) }
  var activeDownloadJob by remember { mutableStateOf<Job?>(null) }
  val engineUrls = remember {
    mutableStateMapOf<String, String>().apply {
      for (spec in VoiceLabCatalog.ENGINE_SPECS) {
        if (VoiceLabDownloader.defaultUrlFor(spec.id) != null) {
          put(spec.id, VoiceLabDownloader.loadUrl(context, spec.id))
        }
      }
    }
  }
  var phononVoices by remember { mutableStateOf(harness.listPhononVoices()) }
  var selectedPhononVoice by remember {
    mutableStateOf(phononVoices.firstOrNull()?.fileName.orEmpty())
  }
  var phononUseNoise by remember { mutableStateOf(false) }
  var phononDiag by remember { mutableStateOf(harness.dumpPhononTokenizerHeader()) }

  fun refreshFolders() {
    statuses = harness.scanEngineStatuses()
    val voices = harness.listPhononVoices()
    phononVoices = voices
    if (voices.none { it.fileName == selectedPhononVoice }) {
      selectedPhononVoice = voices.firstOrNull()?.fileName.orEmpty()
    }
    phononDiag = if (harness.lastPhononDiagnostics.isNotBlank()) {
      harness.lastPhononDiagnostics
    } else {
      harness.dumpPhononTokenizerHeader()
    }
  }

  DisposableEffect(Unit) {
    onDispose {
      activeDownloadJob?.cancel()
      harness.stopPlayback()
    }
  }

  val filePicker = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.OpenMultipleDocuments(),
  ) { uris ->
    val targetId = pendingImportEngineId
    pendingImportEngineId = null
    if (targetId == null || uris.isEmpty()) return@rememberLauncherForActivityResult
    scope.launch {
      isBusy = true
      val res = harness.importFiles(targetId, uris)
      statusMessage = res.fold(
        onSuccess = { copied -> "Imported ${copied.size} file(s) into $targetId/" },
        onFailure = { err -> "Import error: ${err.message}" },
      )
      statuses = harness.scanEngineStatuses()
      isBusy = false
    }
  }

  val displayedResults = remember(results, blindMode) {
    if (blindMode) results.shuffled() else results
  }

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text("Voice Lab (Debug)") },
        actions = {
          IconButton(
            onClick = {
              refreshFolders()
              statusMessage = "Rescanned engine folders."
            },
            modifier = Modifier.testTag("voicelab_rescan_button"),
          ) {
            Icon(Icons.Default.Refresh, contentDescription = "Rescan folders")
          }
          IconButton(
            onClick = { harness.stopPlayback() },
            modifier = Modifier.testTag("voicelab_stop_audio_button"),
          ) {
            Icon(Icons.Default.Stop, contentDescription = "Stop playback")
          }
        },
      )
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item {
        Text(
          text = statusMessage,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.testTag("voicelab_status_text"),
        )
      }

      items(statuses, key = { it.spec.id }) { st ->
        val engineId = st.spec.id
        val supportsDownload = VoiceLabDownloader.defaultUrlFor(engineId) != null
        EngineStatusCard(
          status = st,
          enabled = !isBusy,
          downloadUrl = if (supportsDownload) engineUrls[engineId].orEmpty() else null,
          isDownloadingThis = downloadingEngineId == engineId,
          progress = if (downloadingEngineId == engineId) downloadProgress else null,
          phononVoices = if (engineId == "phonon_en") phononVoices else emptyList(),
          selectedPhononVoice = selectedPhononVoice,
          phononUseNoise = phononUseNoise,
          phononDiagnostics = if (engineId == "phonon_en") phononDiag else "",
          onSelectPhononVoice = { selectedPhononVoice = it },
          onTogglePhononNoise = { phononUseNoise = it },
          onRunPhonon = {
            scope.launch {
              isBusy = true
              revealBlind = false
              val newRows = harness.runPhononEnSuite(
                voiceFileName = selectedPhononVoice,
                useGaussianNoise = phononUseNoise,
                onProgress = { msg -> statusMessage = msg },
              )
              results = results.filterNot { it.engine == "phonon_en" } + newRows
              if (harness.lastPhononDiagnostics.isNotBlank()) {
                phononDiag = harness.lastPhononDiagnostics
              }
              isBusy = false
            }
          },
          onUrlChange = { updated ->
            engineUrls[engineId] = updated
            VoiceLabDownloader.saveUrl(context, engineId, updated)
          },
          onDownload = {
            val url = engineUrls[engineId].orEmpty().trim()
            VoiceLabDownloader.saveUrl(context, engineId, url)
            isBusy = true
            downloadingEngineId = engineId
            downloadProgress = DownloadProgress(0L, -1L, "Connecting…")
            activeDownloadJob = scope.launch {
              val res = try {
                VoiceLabDownloader.downloadAndExtract(
                  engineId = engineId,
                  urlString = url,
                  targetDir = harness.engineDir(engineId),
                  tmpDir = harness.tmpDir(),
                  unpackedDir = harness.unpackedDir(engineId),
                  onProgress = { prog -> downloadProgress = prog },
                )
              } catch (ce: kotlinx.coroutines.CancellationException) {
                statusMessage = "Cancelled download for $engineId."
                throw ce
              } finally {
                downloadingEngineId = null
                downloadProgress = null
                activeDownloadJob = null
                isBusy = false
              }
              res.fold(
                onSuccess = { count ->
                  refreshFolders()
                  val updated = statuses.firstOrNull { it.spec.id == engineId }
                  val mb = (updated?.totalBytes ?: 0L) / (1024f * 1024f)
                  statusMessage = String.format(
                    Locale.ROOT,
                    "%s: extracted %d file(s) (%.1f MB) — Ready to inspect / wire",
                    engineId,
                    count,
                    mb,
                  )
                },
                onFailure = { err ->
                  statusMessage = "Download failed ($engineId): ${err.message}"
                },
              )
            }
          },
          onCancelDownload = {
            activeDownloadJob?.cancel()
          },
          onDeletePack = {
            val removed = harness.deleteEnginePack(engineId)
            refreshFolders()
            statusMessage = "Deleted $removed item(s) from $engineId/."
          },
          onImport = {
            pendingImportEngineId = engineId
            filePicker.launch(arrayOf("*/*"))
          },
          onInspect = {
            scope.launch {
              isBusy = true
              val report = harness.inspectEngineDeep(engineId) { msg -> statusMessage = msg }
              inspectReport = report
              statusMessage = "Saved ${report.file.name} (${report.bytes} B, ${report.lines} lines)."
              isBusy = false
            }
          },
        )
      }

      item {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Button(
            onClick = {
              scope.launch {
                isBusy = true
                revealBlind = false
                val newRows = harness.runKokoroSuite { msg -> statusMessage = msg }
                results = results.filterNot { it.engine == "kokoro" } + newRows
                isBusy = false
              }
            },
            enabled = !isBusy,
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 48.dp)
              .testTag("voicelab_run_kokoro_button"),
          ) {
            Text("Run 8-Sentence Kokoro Suite")
          }

          OutlinedButton(
            onClick = {
              scope.launch {
                isBusy = true
                val report = harness.inspectAllDeep { msg -> statusMessage = msg }
                inspectReport = report
                statusMessage = "Saved ${report.file.name} (${report.bytes} B, ${report.lines} lines)."
                isBusy = false
              }
            },
            enabled = !isBusy,
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 48.dp)
              .testTag("voicelab_inspect_graphs_button"),
          ) {
            Icon(Icons.Default.Refresh, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Inspect All Models (Save .txt)")
          }

          val currentReport = inspectReport
          if (currentReport != null) {
            Button(
              onClick = {
                scope.launch {
                  harness.buildShareReportIntent(currentReport.file).fold(
                    onSuccess = { shareIntent ->
                      runCatching {
                        context.startActivity(Intent.createChooser(shareIntent, "Share Deep Report (.txt)"))
                      }.onFailure { err ->
                        statusMessage = "Share launch failed: ${err.message}"
                      }
                    },
                    onFailure = { err ->
                      statusMessage = "Share failed: ${err.message}"
                    },
                  )
                }
              },
              enabled = !isBusy && currentReport.file.isFile,
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("voicelab_share_report_button"),
            ) {
              Icon(Icons.Default.Share, contentDescription = null)
              Spacer(Modifier.width(8.dp))
              Text("Share Deep Report (.txt)")
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Switch(
                checked = blindMode,
                onCheckedChange = {
                  blindMode = it
                  if (!it) revealBlind = false
                },
                modifier = Modifier.testTag("voicelab_blind_switch"),
              )
              Spacer(Modifier.width(8.dp))
              Text("Blind A/B Shuffle", style = MaterialTheme.typography.bodyMedium)
            }
            if (blindMode && results.isNotEmpty()) {
              OutlinedButton(
                onClick = { revealBlind = !revealBlind },
                modifier = Modifier
                  .heightIn(min = 48.dp)
                  .testTag("voicelab_reveal_button"),
              ) {
                Text(if (revealBlind) "Hide" else "Reveal")
              }
            }
          }

          if (results.isNotEmpty()) {
            OutlinedButton(
              onClick = {
                val csv = buildString {
                  appendLine(BakeoffResult.CSV_HEADER)
                  results.forEach { appendLine(it.toCsvRow()) }
                }
                copyText(context, "VoiceLab CSV Metrics", csv)
                statusMessage = "Copied ${results.size} CSV rows."
              },
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("voicelab_copy_csv_button"),
            ) {
              Icon(Icons.Default.ContentCopy, contentDescription = null)
              Spacer(Modifier.width(8.dp))
              Text("Copy CSV Metrics")
            }
          }
        }
      }

      val activeReport = inspectReport
      if (activeReport != null) {
        item {
          Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Text(
                text = "Deep Inspect Report — ${activeReport.label}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
              )
              SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                  Text(
                    text = "Saved: ${activeReport.file.absolutePath}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                  )
                  Text(
                    text = "Size: ${activeReport.bytes} bytes • Lines: ${activeReport.lines}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                  if (activeReport.perEngineFiles.size > 1) {
                    Text(
                      text = "Per-engine files: ${activeReport.perEngineFiles.values.joinToString(", ") { it.name }}",
                      style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                }
              }
              Spacer(Modifier.height(4.dp))
              SelectionContainer {
                Text(
                  text = activeReport.preview,
                  style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
              }
            }
          }
        }
      }

      items(displayedResults, key = { "${it.engine}_${it.sentenceId}_${if (blindMode) it.wavPath.hashCode() else 0}" }) { r ->
        val showHidden = blindMode && !revealBlind
        val idxLabel = displayedResults.indexOf(r) + 1
        ResultCard(
          label = if (showHidden) "Candidate #$idxLabel • Sentence ${r.sentenceId}" else "${r.engine} (${r.voice}) • S${r.sentenceId} ${r.bucket}",
          result = r,
          hideIdentity = showHidden,
          onPlay = {
            harness.playWav(r.wavPath) { err -> statusMessage = "Playback error: $err" }
          },
        )
      }
    }
  }
}

@Composable
private fun EngineStatusCard(
  status: EngineFolderStatus,
  enabled: Boolean,
  downloadUrl: String?,
  isDownloadingThis: Boolean,
  progress: DownloadProgress?,
  phononVoices: List<PhononVoiceOption>,
  selectedPhononVoice: String,
  phononUseNoise: Boolean,
  phononDiagnostics: String,
  onSelectPhononVoice: (String) -> Unit,
  onTogglePhononNoise: (Boolean) -> Unit,
  onRunPhonon: () -> Unit,
  onUrlChange: (String) -> Unit,
  onDownload: () -> Unit,
  onCancelDownload: () -> Unit,
  onDeletePack: () -> Unit,
  onImport: () -> Unit,
  onInspect: () -> Unit,
) {
  val sizeMb = status.totalBytes / (1024f * 1024f)
  val isInstalled = status.foundFiles.isNotEmpty()
  val summary = when {
    status.spec.isWired && status.usingAppKokoroFallback ->
      "Ready (using app filesDir/kokoro/)"
    status.spec.isWired && isInstalled ->
      "Ready (${status.foundFiles.size} files in voice_lab/${status.spec.id}/)"
    status.spec.isWired ->
      "Files found: 0 — download or install ${status.spec.id}"
    isInstalled ->
      "Files found: ${status.foundFiles.size} — Ready to inspect / wire"
    else ->
      "Files found: 0 — download ZIP or import into voice_lab/${status.spec.id}/"
  }

  Card(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(status.spec.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
      Text(status.spec.licenseLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      Text(
        text = if (status.totalBytes > 0L) "$summary (${String.format(Locale.ROOT, "%.1f", sizeMb)} MB)" else summary,
        style = MaterialTheme.typography.bodySmall,
      )

      if (downloadUrl != null) {
        OutlinedTextField(
          value = downloadUrl,
          onValueChange = onUrlChange,
          enabled = enabled && !isDownloadingThis,
          singleLine = true,
          label = { Text("ZIP URL (HTTPS)") },
          modifier = Modifier
            .fillMaxWidth()
            .testTag("voicelab_url_${status.spec.id}"),
        )
      }

      if (isDownloadingThis && progress != null) {
        val frac = progress.fraction
        if (frac != null) {
          LinearProgressIndicator(
            progress = { frac },
            modifier = Modifier.fillMaxWidth(),
          )
        } else {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
          text = progress.formatLabel(),
          style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (downloadUrl != null) {
          if (isDownloadingThis) {
            OutlinedButton(
              onClick = onCancelDownload,
              modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("voicelab_cancel_${status.spec.id}"),
            ) {
              Text("Cancel")
            }
          } else {
            Button(
              onClick = onDownload,
              enabled = enabled,
              modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("voicelab_download_${status.spec.id}"),
            ) {
              Text(if (isInstalled) "Re-download" else "Download")
            }
          }
        }
        OutlinedButton(
          onClick = onImport,
          enabled = enabled && !isDownloadingThis,
          modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag("voicelab_import_${status.spec.id}"),
        ) {
          Text("Import Files")
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        OutlinedButton(
          onClick = onInspect,
          enabled = enabled && !isDownloadingThis,
          modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag("voicelab_inspect_${status.spec.id}"),
        ) {
          Text("Inspect (.txt)")
        }
      }

      if (status.spec.id == "phonon_en" && isInstalled && !isDownloadingThis) {
        if (phononVoices.isNotEmpty()) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            phononVoices.forEach { v ->
              FilterChip(
                selected = v.fileName == selectedPhononVoice,
                onClick = { onSelectPhononVoice(v.fileName) },
                enabled = enabled,
                label = { Text(v.displayName) },
                modifier = Modifier.testTag("voicelab_phonon_voice_${v.displayName.lowercase(Locale.ROOT)}"),
              )
            }
          }
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = if (phononUseNoise) "Noise: √0.3 Gaussian" else "Noise: 0.0 (deterministic)",
            style = MaterialTheme.typography.bodySmall,
          )
          Switch(
            checked = phononUseNoise,
            onCheckedChange = onTogglePhononNoise,
            enabled = enabled,
            modifier = Modifier.testTag("voicelab_phonon_noise_switch"),
          )
        }
        Button(
          onClick = onRunPhonon,
          enabled = enabled && phononVoices.isNotEmpty(),
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("voicelab_run_phonon_button"),
        ) {
          Text("Run 4 EN Sentences (Phonon)")
        }
        if (phononDiagnostics.isNotBlank()) {
          SelectionContainer {
            Text(
              text = phononDiagnostics,
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      if (downloadUrl != null && isInstalled && !isDownloadingThis) {
        OutlinedButton(
          onClick = onDeletePack,
          enabled = enabled,
          modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag("voicelab_delete_${status.spec.id}"),
        ) {
          Text("Delete Pack")
        }
      }
    }
  }
}

@Composable
private fun ResultCard(
  label: String,
  result: BakeoffResult,
  hideIdentity: Boolean,
  onPlay: () -> Unit,
) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
        if (result.error != null) {
          Text(
            text = "ERROR: ${result.error}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
          )
        } else {
          if (!hideIdentity) {
            Text(
              text = String.format(
                Locale.ROOT,
                "synth=%dms ttfa=%dms audio=%dms rtf=%.2f • peak=%.3f→%.3f clip=%d • rss=%.0fMB",
                result.synthMs,
                result.ttfaMs,
                result.audioMs,
                result.rtf,
                result.peakBeforeDsp,
                result.peakAfterDsp,
                result.clippedRaw,
                result.rssMemMb,
              ),
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
            if (result.droppedTokens.isNotEmpty()) {
              Text(
                text = "dropped: ${result.droppedTokens.joinToString(" ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
              )
            }
          }
          if (result.normalizedText.isNotBlank()) {
            Text(
              text = result.normalizedText,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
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

private fun copyText(context: Context, label: String, text: String) {
  val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
  cm.setPrimaryClip(ClipData.newPlainText(label, text))
}
