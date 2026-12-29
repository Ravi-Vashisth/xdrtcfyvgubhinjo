package com.example.voicelab

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.FolioVoiceTheme
import com.example.voicelab.engines.MesmTtsEngine
import com.example.voicelab.engines.MithiEdgeEngine
import com.example.voicelab.engines.PhononVoiceOption
import java.util.Locale
import kotlinx.coroutines.CancellationException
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
          VoiceLabScreen(
            harness = harness,
            onAcquireKeepScreenOn = { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) },
            onReleaseKeepScreenOn = { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) },
          )
        }
      }
    }
  }

  override fun onDestroy() {
    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    harness.close()
    super.onDestroy()
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceLabScreen(
  harness: VoiceLabHarness,
  onAcquireKeepScreenOn: () -> Unit = {},
  onReleaseKeepScreenOn: () -> Unit = {},
) {
  val context = LocalContext.current
  val haptic = LocalHapticFeedback.current
  val scope = rememberCoroutineScope()

  var statuses by remember { mutableStateOf(harness.scanEngineStatuses()) }
  var results by remember { mutableStateOf<List<BakeoffResult>>(emptyList()) }
  val suiteSummaries = remember { mutableStateMapOf<Pair<String, String>, SuiteObjectiveSummary>() }
  val rubrics = remember { mutableStateMapOf<Pair<String, String>, HumanRubricEntry>() }
  var selectedRubricCandidate by remember { mutableStateOf<Pair<String, String>?>(null) }

  var benchmarkMode by remember { mutableStateOf(BenchmarkMode.QUICK) }
  var determinismCheck by remember { mutableStateOf(false) }

  var inspectReport by remember { mutableStateOf<DeepInspectReport?>(null) }
  var statusMessage by remember { mutableStateOf("Ready — folder: ${harness.rootDir().name}/") }
  var isBusy by remember { mutableStateOf(false) }
  var blindMode by remember { mutableStateOf(false) }
  var revealBlind by remember { mutableStateOf(false) }
  var pendingImportEngineId by remember { mutableStateOf<String?>(null) }
  var downloadingEngineId by remember { mutableStateOf<String?>(null) }
  var downloadProgress by remember { mutableStateOf<DownloadProgress?>(null) }
  var activeDownloadJob by remember { mutableStateOf<Job?>(null) }

  var installedEngines by remember {
    mutableStateOf(AutoBakeoffRunner.detectInstalledEngines(context, harness))
  }
  var autoVoiceOptions by remember {
    mutableStateOf(AutoBakeoffRunner.defaultVoicePreset(context, harness))
  }
  var monitorAudio by remember { mutableStateOf(false) }
  var isAutoRunning by remember { mutableStateOf(false) }
  var autoLiveStatus by remember { mutableStateOf("") }
  var autoSummary by remember { mutableStateOf<AutoBakeoffSummary?>(null) }
  var autoBakeoffJob by remember { mutableStateOf<Job?>(null) }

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
  var selectedPhononVoice by remember { mutableStateOf(phononVoices.firstOrNull()?.fileName.orEmpty()) }
  var phononUseNoise by remember { mutableStateOf(true) }
  var phononDiag by remember { mutableStateOf(harness.dumpPhononTokenizerHeader()) }

  var indicVoices by remember { mutableStateOf(harness.listIndicVoices()) }
  var selectedIndicVoice by remember { mutableStateOf(indicVoices.firstOrNull().orEmpty().ifBlank { "hi_F" }) }
  var indicTemperature by remember { mutableStateOf(0.667f) }
  var indicDiag by remember { mutableStateOf(harness.dumpIndicConfigHeader()) }

  var mithiVoices by remember { mutableStateOf(harness.listMithiVoices()) }
  var selectedMithiVoice by remember { mutableStateOf(mithiVoices.firstOrNull().orEmpty().ifBlank { "charvi" }) }
  var mithiGreedy by remember { mutableStateOf(false) }
  var mithiDiag by remember { mutableStateOf(harness.lastMithiDiagnostics) }

  var mesmVoices by remember { mutableStateOf(harness.listMesmVoices()) }
  var selectedMesmVoice by remember { mutableStateOf(mesmVoices.firstOrNull().orEmpty().ifBlank { "wren" }) }
  var mesmSpeed by remember { mutableStateOf(MesmTtsEngine.DEFAULT_SPEED) }
  var mesmDiag by remember { mutableStateOf(harness.lastMesmDiagnostics) }

  var indicEnVoices by remember { mutableStateOf(harness.listIndicEnVoices()) }
  var selectedIndicEnVoice by remember { mutableStateOf(indicEnVoices.firstOrNull().orEmpty().ifBlank { "en_lim_F" }) }
  var indicEnTemperature by remember { mutableStateOf(0.667f) }
  var indicEnDiag by remember { mutableStateOf(harness.dumpIndicEnConfigHeader()) }

  fun syncRubricCandidates(newRows: List<BakeoffResult>) {
    val cands = newRows.filter { it.error == null }.map { it.engine to it.voice }.distinct()
    cands.forEach { key ->
      if (!rubrics.containsKey(key)) {
        rubrics[key] = HumanRubricStore.load(context, key.first, key.second)
      }
    }
    if (selectedRubricCandidate == null && cands.isNotEmpty()) {
      selectedRubricCandidate = cands.first()
    }
  }

  fun applySuiteOutput(engineId: String, out: SuiteRunOutput) {
    results = results.filterNot { it.engine == engineId } + out.results
    suiteSummaries[engineId to out.summary.voiceId] = out.summary
    syncRubricCandidates(out.results)
  }

  fun refreshFolders() {
    statuses = harness.scanEngineStatuses()
    val voices = harness.listPhononVoices()
    phononVoices = voices
    if (voices.none { it.fileName == selectedPhononVoice }) {
      selectedPhononVoice = voices.firstOrNull()?.fileName.orEmpty()
    }
    phononDiag = harness.lastPhononDiagnostics.ifBlank { harness.dumpPhononTokenizerHeader() }
    val iVoices = harness.listIndicVoices()
    indicVoices = iVoices
    if (selectedIndicVoice !in iVoices) {
      selectedIndicVoice = iVoices.firstOrNull().orEmpty().ifBlank { "hi_F" }
    }
    indicDiag = harness.lastIndicDiagnostics.ifBlank { harness.dumpIndicConfigHeader() }
    val mVoices = harness.listMithiVoices()
    mithiVoices = mVoices
    if (selectedMithiVoice !in mVoices) {
      selectedMithiVoice = mVoices.firstOrNull().orEmpty().ifBlank { "charvi" }
    }
    mithiDiag = harness.lastMithiDiagnostics
    val msVoices = harness.listMesmVoices()
    mesmVoices = msVoices
    if (selectedMesmVoice !in msVoices) {
      selectedMesmVoice = msVoices.firstOrNull().orEmpty().ifBlank { "wren" }
    }
    mesmDiag = harness.lastMesmDiagnostics
    val ieVoices = harness.listIndicEnVoices()
    indicEnVoices = ieVoices
    if (selectedIndicEnVoice !in ieVoices) {
      selectedIndicEnVoice = ieVoices.firstOrNull().orEmpty().ifBlank { "en_lim_F" }
    }
    indicEnDiag = harness.lastIndicEnDiagnostics.ifBlank { harness.dumpIndicEnConfigHeader() }
    installedEngines = AutoBakeoffRunner.detectInstalledEngines(context, harness)
    val prevSelected = autoVoiceOptions.associate { it.uniqueId to it.selected }
    autoVoiceOptions = AutoBakeoffRunner.defaultVoicePreset(context, harness).map { opt ->
      opt.copy(selected = prevSelected[opt.uniqueId] ?: opt.selected)
    }
  }

  DisposableEffect(Unit) {
    onDispose {
      activeDownloadJob?.cancel()
      autoBakeoffJob?.cancel()
      onReleaseKeepScreenOn()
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
  val rubricCandidates = remember(results) {
    results.filter { it.error == null }.map { it.engine to it.voice }.distinct()
  }
  val leaderboard = remember(results, rubrics.toMap()) {
    HumanRubricStore.computeLeaderboard(results, rubrics)
  }
  val anyWorkBusy = isBusy || isAutoRunning

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text("Voice Lab Benchmark (Debug)") },
        actions = {
          IconButton(
            onClick = {
              refreshFolders()
              statusMessage = "Rescanned engine folders."
            },
            enabled = !anyWorkBusy,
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
      modifier = Modifier.fillMaxSize().padding(innerPadding),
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

      item {
        Card(modifier = Modifier.fillMaxWidth()) {
          Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
              text = "Benchmark Suite & Telemetry Mode",
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              BenchmarkMode.entries.forEach { mode ->
                FilterChip(
                  selected = benchmarkMode == mode,
                  onClick = { benchmarkMode = mode },
                  enabled = !anyWorkBusy,
                  label = { Text(mode.label) },
                  modifier = Modifier.testTag("voicelab_mode_${mode.name.lowercase(Locale.ROOT)}"),
                )
              }
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = "Determinism Check (re-run S#1 twice)",
                style = MaterialTheme.typography.bodySmall,
              )
              Switch(
                checked = determinismCheck,
                onCheckedChange = { determinismCheck = it },
                enabled = !anyWorkBusy,
                modifier = Modifier.testTag("voicelab_determinism_switch"),
              )
            }
          }
        }
      }

      item {
        AutoBakeoffControlCard(
          mode = benchmarkMode,
          installedEngines = installedEngines,
          voiceOptions = autoVoiceOptions,
          monitorAudio = monitorAudio,
          isBusy = anyWorkBusy,
          isAutoRunning = isAutoRunning,
          liveStatus = autoLiveStatus,
          summary = autoSummary,
          onToggleVoice = { uid ->
            autoVoiceOptions = autoVoiceOptions.map { opt ->
              if (opt.uniqueId == uid) opt.copy(selected = !opt.selected) else opt
            }
          },
          onToggleMonitorAudio = { monitorAudio = it },
          onRunAutoBakeoff = {
            if (anyWorkBusy) return@AutoBakeoffControlCard
            isAutoRunning = true
            revealBlind = false
            autoSummary = null
            autoLiveStatus = "Preparing Auto Bake-Off (${benchmarkMode.label})…"
            statusMessage = "Auto Bake-Off running…"
            autoBakeoffJob = scope.launch {
              try {
                val summary = AutoBakeoffRunner.runFullAutoBakeoff(
                  context = context,
                  harness = harness,
                  mode = benchmarkMode,
                  voiceSelection = autoVoiceOptions,
                  monitorAudio = monitorAudio,
                  onAcquireKeepScreenOn = onAcquireKeepScreenOn,
                  onReleaseKeepScreenOn = onReleaseKeepScreenOn,
                  onProgress = { msg ->
                    autoLiveStatus = msg
                    statusMessage = msg
                  },
                )
                autoSummary = summary
                if (summary.results.isNotEmpty()) {
                  val keys = summary.results.map { it.engine to it.voice }.toSet()
                  results = results.filterNot { (it.engine to it.voice) in keys } + summary.results
                  summary.results.groupBy { it.engine to it.voice }.forEach { (k, rows) ->
                    val rec = summary.engineRecords.firstOrNull { it.engineId == k.first }
                    suiteSummaries[k] = VoiceMetricsAnalyzer.summarizeSuite(
                      engineId = k.first,
                      voiceId = k.second,
                      results = rows,
                      detDurationDiffMs = rec?.detDurationDiffMs,
                      detRmsDiffDb = rec?.detRmsDiffDb,
                    )
                  }
                  syncRubricCandidates(summary.results)
                }
                if (!summary.cancelled) {
                  runCatching { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
                  statusMessage = "Auto Bake-Off complete (${summary.clipCount} clips, ${summary.errorCount} errors) -> ${summary.zipFile?.name.orEmpty()}"
                } else {
                  statusMessage = "Auto Bake-Off cancelled; partial report saved -> ${summary.zipFile?.name.orEmpty()}"
                }
              } catch (ce: CancellationException) {
                statusMessage = "Auto Bake-Off cancelled."
                throw ce
              } catch (t: Throwable) {
                statusMessage = "Auto Bake-Off failed: ${t.message ?: t.javaClass.simpleName}"
              } finally {
                onReleaseKeepScreenOn()
                isAutoRunning = false
                autoBakeoffJob = null
              }
            }
          },
          onCancelAutoBakeoff = {
            autoLiveStatus = "Cancelling after current step & saving partial report…"
            autoBakeoffJob?.cancel()
          },
          onShareAutoZip = { summary ->
            val zip = summary.zipFile ?: return@AutoBakeoffControlCard
            val shareIntent = harness.buildShareBlindPackIntent(zip)
            runCatching {
              context.startActivity(Intent.createChooser(shareIntent, "Share Auto Bake-Off Report (.zip)"))
            }.onFailure { err ->
              statusMessage = "Share launch failed: ${err.message}"
            }
          },
        )
      }

      items(statuses, key = { it.spec.id }) { st ->
        val engineId = st.spec.id
        val supportsDownload = VoiceLabDownloader.defaultUrlFor(engineId) != null
        EngineStatusCard(
          status = st,
          mode = benchmarkMode,
          enabled = !anyWorkBusy,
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
              val out = harness.runPhononEnSuite(
                voiceFileName = selectedPhononVoice,
                useGaussianNoise = phononUseNoise,
                mode = benchmarkMode,
                determinismCheck = determinismCheck,
                onProgress = { msg -> statusMessage = msg },
              )
              applySuiteOutput("phonon_en", out)
              if (harness.lastPhononDiagnostics.isNotBlank()) {
                phononDiag = harness.lastPhononDiagnostics
              }
              isBusy = false
            }
          },
          indicVoices = if (engineId == "indic_tiny_hi") indicVoices else emptyList(),
          selectedIndicVoice = selectedIndicVoice,
          indicTemperature = indicTemperature,
          indicDiagnostics = if (engineId == "indic_tiny_hi") indicDiag else "",
          onSelectIndicVoice = { selectedIndicVoice = it },
          onSelectIndicTemperature = { indicTemperature = it },
          onRunIndic = {
            scope.launch {
              isBusy = true
              revealBlind = false
              val out = harness.runIndicTinySuite(
                voiceKey = selectedIndicVoice,
                temperature = indicTemperature,
                mode = benchmarkMode,
                determinismCheck = determinismCheck,
                onProgress = { msg -> statusMessage = msg },
              )
              applySuiteOutput("indic_tiny_hi", out)
              if (harness.lastIndicDiagnostics.isNotBlank()) {
                indicDiag = harness.lastIndicDiagnostics
              }
              isBusy = false
            }
          },
          mithiVoices = if (engineId == "mithi_edge") mithiVoices else emptyList(),
          selectedMithiVoice = selectedMithiVoice,
          mithiGreedy = mithiGreedy,
          mithiDiagnostics = if (engineId == "mithi_edge") mithiDiag else "",
          onSelectMithiVoice = { selectedMithiVoice = it },
          onToggleMithiGreedy = { mithiGreedy = it },
          onRunMithi = {
            scope.launch {
              isBusy = true
              revealBlind = false
              val out = harness.runMithiSuite(
                voiceKey = selectedMithiVoice,
                greedy = mithiGreedy,
                mode = benchmarkMode,
                determinismCheck = determinismCheck,
                onProgress = { msg -> statusMessage = msg },
              )
              applySuiteOutput("mithi_edge", out)
              if (harness.lastMithiDiagnostics.isNotBlank()) {
                mithiDiag = harness.lastMithiDiagnostics
              }
              isBusy = false
            }
          },
          mesmVoices = if (engineId == "mesm_tts") mesmVoices else emptyList(),
          selectedMesmVoice = selectedMesmVoice,
          mesmSpeed = mesmSpeed,
          mesmDiagnostics = if (engineId == "mesm_tts") mesmDiag else "",
          onSelectMesmVoice = { selectedMesmVoice = it },
          onSelectMesmSpeed = { mesmSpeed = it },
          onRunMesm = {
            scope.launch {
              isBusy = true
              revealBlind = false
              val out = harness.runMesmTtsSuite(
                voiceKey = selectedMesmVoice,
                speed = mesmSpeed,
                mode = benchmarkMode,
                determinismCheck = determinismCheck,
                onProgress = { msg -> statusMessage = msg },
              )
              applySuiteOutput("mesm_tts", out)
              if (harness.lastMesmDiagnostics.isNotBlank()) {
                mesmDiag = harness.lastMesmDiagnostics
              }
              isBusy = false
            }
          },
          indicEnVoices = if (engineId == "indic_tiny_en") indicEnVoices else emptyList(),
          selectedIndicEnVoice = selectedIndicEnVoice,
          indicEnTemperature = indicEnTemperature,
          indicEnDiagnostics = if (engineId == "indic_tiny_en") indicEnDiag else "",
          onSelectIndicEnVoice = { selectedIndicEnVoice = it },
          onSelectIndicEnTemperature = { indicEnTemperature = it },
          onRunIndicEn = {
            scope.launch {
              isBusy = true
              revealBlind = false
              val out = harness.runIndicTinyEnSuite(
                voiceKey = selectedIndicEnVoice,
                temperature = indicEnTemperature,
                mode = benchmarkMode,
                determinismCheck = determinismCheck,
                onProgress = { msg -> statusMessage = msg },
              )
              applySuiteOutput("indic_tiny_en", out)
              if (harness.lastIndicEnDiagnostics.isNotBlank()) {
                indicEnDiag = harness.lastIndicEnDiagnostics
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
              } catch (ce: CancellationException) {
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
                    "%s: extracted %d file(s) (%.1f MB) — Ready",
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
          onCancelDownload = { activeDownloadJob?.cancel() },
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
                val out = harness.runKokoroSuite(
                  mode = benchmarkMode,
                  determinismCheck = determinismCheck,
                ) { msg -> statusMessage = msg }
                applySuiteOutput("kokoro", out)
                isBusy = false
              }
            },
            enabled = !anyWorkBusy,
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 48.dp)
              .testTag("voicelab_run_kokoro_button"),
          ) {
            Text("Run ${benchmarkMode.targetCount}-Sentence Kokoro Baseline")
          }

          if (results.any { it.error == null }) {
            Button(
              onClick = {
                scope.launch {
                  isBusy = true
                  statusMessage = "Building loudness-matched Blind Test Pack (.zip)…"
                  harness.exportBlindTestPack(results, suiteSummaries, rubrics).fold(
                    onSuccess = { exported ->
                      statusMessage = "Exported ${exported.zipFile.name} (${exported.clipCount} clips, ${exported.mappings.size} blind voices)."
                      val shareIntent = harness.buildShareBlindPackIntent(exported.zipFile)
                      runCatching {
                        context.startActivity(Intent.createChooser(shareIntent, "Export Blind Test Pack (.zip)"))
                      }.onFailure { err ->
                        statusMessage = "Saved ${exported.zipFile.name}; share launch failed: ${err.message}"
                      }
                    },
                    onFailure = { err ->
                      statusMessage = "Blind pack export failed: ${err.message}"
                    },
                  )
                  isBusy = false
                }
              },
              enabled = !anyWorkBusy,
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("voicelab_export_blind_zip_button"),
            ) {
              Icon(Icons.Default.Share, contentDescription = null)
              Spacer(Modifier.width(8.dp))
              Text("Export Blind Test Pack (.zip)")
            }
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
            enabled = !anyWorkBusy,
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
              enabled = !anyWorkBusy && currentReport.file.isFile,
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
                modifier = Modifier.heightIn(min = 48.dp).testTag("voicelab_reveal_button"),
              ) {
                Text(if (revealBlind) "Hide" else "Reveal")
              }
            }
          }

          if (results.isNotEmpty()) {
            OutlinedButton(
              onClick = {
                val csv = BlindTestPackExporter.buildScorecardCsv(results, rubrics)
                copyText(context, "VoiceLab Scorecard CSV", csv)
                statusMessage = "Copied ${results.size} RFC-4180 CSV rows (18 metrics + Human score)."
              },
              modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_copy_csv_button"),
            ) {
              Icon(Icons.Default.ContentCopy, contentDescription = null)
              Spacer(Modifier.width(8.dp))
              Text("Copy Full CSV Scorecard")
            }
          }
        }
      }

      item {
        WinnerLeaderboardCard(
          leaderboard = leaderboard,
          suiteSummaries = suiteSummaries,
        )
      }

      if (rubricCandidates.isNotEmpty()) {
        item {
          val activeCand = selectedRubricCandidate?.takeIf { it in rubricCandidates }
            ?: rubricCandidates.first()
          val currentRubric = rubrics[activeCand]
            ?: HumanRubricStore.load(context, activeCand.first, activeCand.second)
          HumanRubricCard(
            candidates = rubricCandidates,
            selectedCandidate = activeCand,
            rubric = currentRubric,
            onSelectCandidate = { cand ->
              selectedRubricCandidate = cand
              rubrics[cand] = HumanRubricStore.load(context, cand.first, cand.second)
            },
            onUpdateRubric = { updated ->
              rubrics[activeCand] = updated
              HumanRubricStore.save(context, updated)
            },
          )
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
        val enduranceTag = if (BakeoffBenchmarkSuite.isEnduranceSentence(r.sentenceId)) " • ENDURANCE" else ""
        DetailedResultCard(
          label = if (showHidden) {
            "Candidate #$idxLabel • S${r.sentenceId} [${r.bucket}]$enduranceTag"
          } else {
            "${r.engine} (${r.voice}) • S${r.sentenceId} [${r.bucket}]$enduranceTag"
          },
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
  mode: BenchmarkMode,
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
  indicVoices: List<String>,
  selectedIndicVoice: String,
  indicTemperature: Float,
  indicDiagnostics: String,
  onSelectIndicVoice: (String) -> Unit,
  onSelectIndicTemperature: (Float) -> Unit,
  onRunIndic: () -> Unit,
  mithiVoices: List<String>,
  selectedMithiVoice: String,
  mithiGreedy: Boolean,
  mithiDiagnostics: String,
  onSelectMithiVoice: (String) -> Unit,
  onToggleMithiGreedy: (Boolean) -> Unit,
  onRunMithi: () -> Unit,
  mesmVoices: List<String>,
  selectedMesmVoice: String,
  mesmSpeed: Float,
  mesmDiagnostics: String,
  onSelectMesmVoice: (String) -> Unit,
  onSelectMesmSpeed: (Float) -> Unit,
  onRunMesm: () -> Unit,
  indicEnVoices: List<String>,
  selectedIndicEnVoice: String,
  indicEnTemperature: Float,
  indicEnDiagnostics: String,
  onSelectIndicEnVoice: (String) -> Unit,
  onSelectIndicEnTemperature: (Float) -> Unit,
  onRunIndicEn: () -> Unit,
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
    status.usingAppKokoroFallback -> "Ready (using app filesDir/kokoro/)"
    isInstalled -> "Ready (${status.foundFiles.size} files in voice_lab/${status.spec.id}/)"
    else -> "Not installed — download ZIP or import into voice_lab/${status.spec.id}/"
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
          label = { Text(if (downloadUrl.startsWith("hf://")) "HF Manifest (Direct Download)" else "ZIP URL (HTTPS)") },
          modifier = Modifier.fillMaxWidth().testTag("voicelab_url_${status.spec.id}"),
        )
      }

      if (isDownloadingThis && progress != null) {
        val frac = progress.fraction
        if (frac != null) {
          LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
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
              modifier = Modifier.heightIn(min = 48.dp).testTag("voicelab_cancel_${status.spec.id}"),
            ) {
              Text("Cancel")
            }
          } else {
            Button(
              onClick = onDownload,
              enabled = enabled,
              modifier = Modifier.heightIn(min = 48.dp).testTag("voicelab_download_${status.spec.id}"),
            ) {
              Text(if (isInstalled) "Re-download" else "Download")
            }
          }
        }
        OutlinedButton(
          onClick = onImport,
          enabled = enabled && !isDownloadingThis,
          modifier = Modifier.heightIn(min = 48.dp).testTag("voicelab_import_${status.spec.id}"),
        ) {
          Text("Import Files")
        }
        OutlinedButton(
          onClick = onInspect,
          enabled = enabled && !isDownloadingThis,
          modifier = Modifier.heightIn(min = 48.dp).testTag("voicelab_inspect_${status.spec.id}"),
        ) {
          Text("Inspect")
        }
      }

      if (status.spec.id == "phonon_en" && isInstalled && !isDownloadingThis) {
        val enCount = BakeoffBenchmarkSuite.sentencesForEngine(mode, "phonon_en").size
        if (phononVoices.isNotEmpty()) {
          Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            phononVoices.forEach { v ->
              FilterChip(
                selected = v.fileName == selectedPhononVoice,
                onClick = { onSelectPhononVoice(v.fileName) },
                enabled = enabled,
                label = { Text(v.displayName) },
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
            text = if (phononUseNoise) "Noise: √0.3 Gaussian (temp=0.3)" else "Noise: 0.0 (greedy)",
            style = MaterialTheme.typography.bodySmall,
          )
          Switch(
            checked = phononUseNoise,
            onCheckedChange = onTogglePhononNoise,
            enabled = enabled,
          )
        }
        Button(
          onClick = onRunPhonon,
          enabled = enabled && phononVoices.isNotEmpty(),
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_run_phonon_button"),
        ) {
          Text("Run $enCount EN Sentences (Phonon)")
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

      if (status.spec.id == "indic_tiny_hi" && isInstalled && !isDownloadingThis) {
        val hiCount = BakeoffBenchmarkSuite.sentencesForEngine(mode, "indic_tiny_hi").size
        if (indicVoices.isNotEmpty()) {
          Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            indicVoices.forEach { voiceKey ->
              val chipLabel = when (voiceKey) {
                "hi_F" -> "hi_F (Female)"
                "hi_M" -> "hi_M (Male)"
                else -> voiceKey
              }
              FilterChip(
                selected = voiceKey == selectedIndicVoice,
                onClick = { onSelectIndicVoice(voiceKey) },
                enabled = enabled,
                label = { Text(chipLabel) },
              )
            }
          }
        }
        Row(
          modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text("Temp:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          listOf(0.0f to "0.0", 0.35f to "0.35", 0.667f to "0.667").forEach { (tempVal, tempLabel) ->
            FilterChip(
              selected = kotlin.math.abs(indicTemperature - tempVal) < 0.01f,
              onClick = { onSelectIndicTemperature(tempVal) },
              enabled = enabled,
              label = { Text(tempLabel) },
            )
          }
        }
        Button(
          onClick = onRunIndic,
          enabled = enabled,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_run_indic_button"),
        ) {
          Text("Run $hiCount HI/Hinglish Sentences (Indic Tiny)")
        }
        if (indicDiagnostics.isNotBlank()) {
          SelectionContainer {
            Text(
              text = indicDiagnostics,
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      if (status.spec.id == "mithi_edge" && isInstalled && !isDownloadingThis) {
        val mithiCount = BakeoffBenchmarkSuite.sentencesForEngine(mode, "mithi_edge").size
        if (mithiVoices.isNotEmpty()) {
          Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            mithiVoices.forEach { voiceKey ->
              val isTopPick = voiceKey in MithiEdgeEngine.TOP_PICKS
              FilterChip(
                selected = voiceKey == selectedMithiVoice,
                onClick = { onSelectMithiVoice(voiceKey) },
                enabled = enabled,
                label = { Text(if (isTopPick) "★ $voiceKey" else voiceKey) },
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
            text = if (mithiGreedy) "Writer: Greedy (temp=0.0)" else "Writer: Default (temp=0.7) • Auto HI/EN",
            style = MaterialTheme.typography.bodySmall,
          )
          Switch(
            checked = mithiGreedy,
            onCheckedChange = onToggleMithiGreedy,
            enabled = enabled,
          )
        }
        Button(
          onClick = onRunMithi,
          enabled = enabled,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_run_mithi_button"),
        ) {
          Text("Run $mithiCount-Sentence Suite (Mithi)")
        }
        if (mithiDiagnostics.isNotBlank()) {
          SelectionContainer {
            Text(
              text = mithiDiagnostics,
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      if (status.spec.id == "mesm_tts" && isInstalled && !isDownloadingThis) {
        val enCount = BakeoffBenchmarkSuite.sentencesForEngine(mode, "mesm_tts").size
        if (mesmVoices.isNotEmpty()) {
          Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            mesmVoices.forEach { voiceKey ->
              val accent = if (voiceKey in MesmTtsEngine.UK_VOICES) "UK" else "US"
              FilterChip(
                selected = voiceKey == selectedMesmVoice,
                onClick = { onSelectMesmVoice(voiceKey) },
                enabled = enabled,
                label = { Text("$voiceKey ($accent)") },
              )
            }
          }
        }
        Row(
          modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text("Speed:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          listOf(0.9f to "0.9x", 1.0f to "1.0x", 1.1f to "1.1x").forEach { (spdVal, spdLabel) ->
            FilterChip(
              selected = kotlin.math.abs(mesmSpeed - spdVal) < 0.01f,
              onClick = { onSelectMesmSpeed(spdVal) },
              enabled = enabled,
              label = { Text(spdLabel) },
            )
          }
        }
        Button(
          onClick = onRunMesm,
          enabled = enabled && mesmVoices.isNotEmpty(),
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_run_mesm_button"),
        ) {
          Text("Run $enCount EN Sentences (Mesm-TTS)")
        }
        if (mesmDiagnostics.isNotBlank()) {
          SelectionContainer {
            Text(
              text = mesmDiagnostics,
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      if (status.spec.id == "indic_tiny_en" && isInstalled && !isDownloadingThis) {
        val enCount = BakeoffBenchmarkSuite.sentencesForEngine(mode, "indic_tiny_en").size
        if (indicEnVoices.isNotEmpty()) {
          Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            indicEnVoices.forEach { voiceKey ->
              FilterChip(
                selected = voiceKey == selectedIndicEnVoice,
                onClick = { onSelectIndicEnVoice(voiceKey) },
                enabled = enabled,
                label = { Text(voiceKey) },
              )
            }
          }
        }
        Row(
          modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text("Temp:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          listOf(0.0f to "0.0", 0.35f to "0.35", 0.667f to "0.667").forEach { (tempVal, tempLabel) ->
            FilterChip(
              selected = kotlin.math.abs(indicEnTemperature - tempVal) < 0.01f,
              onClick = { onSelectIndicEnTemperature(tempVal) },
              enabled = enabled,
              label = { Text(tempLabel) },
            )
          }
        }
        Button(
          onClick = onRunIndicEn,
          enabled = enabled,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_run_indic_en_button"),
        ) {
          Text("Run $enCount EN Sentences (Indic Tiny EN)")
        }
        if (indicEnDiagnostics.isNotBlank()) {
          SelectionContainer {
            Text(
              text = indicEnDiagnostics,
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
          modifier = Modifier.heightIn(min = 48.dp).testTag("voicelab_delete_${status.spec.id}"),
        ) {
          Text("Delete Pack")
        }
      }
    }
  }
}

private fun copyText(context: Context, label: String, text: String) {
  val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
  cm.setPrimaryClip(ClipData.newPlainText(label, text))
}
