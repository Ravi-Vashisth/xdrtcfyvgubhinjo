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
import com.example.voicelab.engines.NinadaEngine
import com.example.voicelab.engines.VachikSpandaEngine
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

  var mithiVoices by remember { mutableStateOf(harness.listMithiVoices()) }
  var selectedMithiVoice by remember { mutableStateOf(mithiVoices.firstOrNull().orEmpty().ifBlank { "charvi" }) }
  var mithiGreedy by remember { mutableStateOf(false) }
  var mithiDiag by remember { mutableStateOf(harness.lastMithiDiagnostics) }

  var mesmVoices by remember { mutableStateOf(harness.listMesmVoices()) }
  var selectedMesmVoice by remember { mutableStateOf(mesmVoices.firstOrNull().orEmpty().ifBlank { "wren" }) }
  var mesmSpeed by remember { mutableStateOf(MesmTtsEngine.DEFAULT_SPEED) }
  var mesmDiag by remember { mutableStateOf(harness.lastMesmDiagnostics) }

  var ninadaVoices by remember { mutableStateOf(harness.listNinadaVoices()) }
  var selectedNinadaVoice by remember { mutableStateOf(ninadaVoices.firstOrNull().orEmpty().ifBlank { "hi_female" }) }
  var ninadaSpeed by remember { mutableStateOf(NinadaEngine.DEFAULT_SPEED) }
  var ninadaDiag by remember { mutableStateOf(harness.lastNinadaDiagnostics) }

  var vachikHiVoices by remember { mutableStateOf(harness.listVachikHiVoices()) }
  var selectedVachikHiVoice by remember { mutableStateOf(vachikHiVoices.firstOrNull().orEmpty().ifBlank { "synth_hi_kk" }) }
  var vachikHiSpeed by remember { mutableStateOf(VachikSpandaEngine.DEFAULT_SPEED) }
  var vachikHiDiag by remember { mutableStateOf(harness.lastVachikHiDiagnostics) }

  var vachikEnVoices by remember { mutableStateOf(harness.listVachikEnVoices()) }
  var selectedVachikEnVoice by remember { mutableStateOf(vachikEnVoices.firstOrNull().orEmpty().ifBlank { "synth_en_in" }) }
  var vachikEnSpeed by remember { mutableStateOf(VachikSpandaEngine.DEFAULT_SPEED) }
  var vachikEnDiag by remember { mutableStateOf(harness.lastVachikEnDiagnostics) }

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
    val nVoices = harness.listNinadaVoices()
    ninadaVoices = nVoices
    if (selectedNinadaVoice !in nVoices) {
      selectedNinadaVoice = nVoices.firstOrNull().orEmpty().ifBlank { "hi_female" }
    }
    ninadaDiag = harness.lastNinadaDiagnostics
    val vhVoices = harness.listVachikHiVoices()
    vachikHiVoices = vhVoices
    if (selectedVachikHiVoice !in vhVoices) {
      selectedVachikHiVoice = vhVoices.firstOrNull().orEmpty().ifBlank { "synth_hi_kk" }
    }
    vachikHiDiag = harness.lastVachikHiDiagnostics
    val veVoices = harness.listVachikEnVoices()
    vachikEnVoices = veVoices
    if (selectedVachikEnVoice !in veVoices) {
      selectedVachikEnVoice = veVoices.firstOrNull().orEmpty().ifBlank { "synth_en_in" }
    }
    vachikEnDiag = harness.lastVachikEnDiagnostics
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
          extraVoices = when (engineId) {
            "ninada" -> ninadaVoices
            "vachik_spanda_hi" -> vachikHiVoices
            "vachik_spanda_en" -> vachikEnVoices
            else -> emptyList()
          },
          selectedExtraVoice = when (engineId) {
            "ninada" -> selectedNinadaVoice
            "vachik_spanda_hi" -> selectedVachikHiVoice
            "vachik_spanda_en" -> selectedVachikEnVoice
            else -> ""
          },
          extraSpeed = when (engineId) {
            "ninada" -> ninadaSpeed
            "vachik_spanda_hi" -> vachikHiSpeed
            "vachik_spanda_en" -> vachikEnSpeed
            else -> 1.0f
          },
          extraDiagnostics = when (engineId) {
            "ninada" -> ninadaDiag
            "vachik_spanda_hi" -> vachikHiDiag
            "vachik_spanda_en" -> vachikEnDiag
            else -> ""
          },
          onSelectExtraVoice = { vk ->
            when (engineId) {
              "ninada" -> selectedNinadaVoice = vk
              "vachik_spanda_hi" -> selectedVachikHiVoice = vk
              "vachik_spanda_en" -> selectedVachikEnVoice = vk
            }
          },
          onSelectExtraSpeed = { spd ->
            when (engineId) {
              "ninada" -> ninadaSpeed = spd
              "vachik_spanda_hi" -> vachikHiSpeed = spd
              "vachik_spanda_en" -> vachikEnSpeed = spd
            }
          },
          onRunExtra = {
            scope.launch {
              isBusy = true
              revealBlind = false
              when (engineId) {
                "ninada" -> {
                  val out = harness.runNinadaSuite(
                    voiceKey = selectedNinadaVoice,
                    speed = ninadaSpeed,
                    mode = benchmarkMode,
                    determinismCheck = determinismCheck,
                    onProgress = { msg -> statusMessage = msg },
                  )
                  applySuiteOutput("ninada", out)
                  if (harness.lastNinadaDiagnostics.isNotBlank()) ninadaDiag = harness.lastNinadaDiagnostics
                }
                "vachik_spanda_hi" -> {
                  val out = harness.runVachikHiSuite(
                    voiceKey = selectedVachikHiVoice,
                    speed = vachikHiSpeed,
                    mode = benchmarkMode,
                    determinismCheck = determinismCheck,
                    onProgress = { msg -> statusMessage = msg },
                  )
                  applySuiteOutput("vachik_spanda_hi", out)
                  if (harness.lastVachikHiDiagnostics.isNotBlank()) vachikHiDiag = harness.lastVachikHiDiagnostics
                }
                "vachik_spanda_en" -> {
                  val out = harness.runVachikEnSuite(
                    voiceKey = selectedVachikEnVoice,
                    speed = vachikEnSpeed,
                    mode = benchmarkMode,
                    determinismCheck = determinismCheck,
                    onProgress = { msg -> statusMessage = msg },
                  )
                  applySuiteOutput("vachik_spanda_en", out)
                  if (harness.lastVachikEnDiagnostics.isNotBlank()) vachikEnDiag = harness.lastVachikEnDiagnostics
                }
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
  extraVoices: List<String>,
  selectedExtraVoice: String,
  extraSpeed: Float,
  extraDiagnostics: String,
  onSelectExtraVoice: (String) -> Unit,
  onSelectExtraSpeed: (Float) -> Unit,
  onRunExtra: () -> Unit,
  onUrlChange: (String) -> Unit,
  onDownload: () -> Unit,
  onCancelDownload: () -> Unit,
  onDeletePack: () -> Unit,
  onImport: () -> Unit,
  onInspect: () -> Unit,
) {
  val sizeMb = status.totalBytes / (1024f * 1024f)
  val isInstalled = status.foundFiles.isNotEmpty()
  val summary = if (isInstalled) {
    "Ready (${status.foundFiles.size} files in voice_lab/${status.spec.id}/)"
  } else {
    "Not installed — download ZIP or import into voice_lab/${status.spec.id}/"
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

      if (status.spec.id in setOf("ninada", "vachik_spanda_hi", "vachik_spanda_en") && isInstalled && !isDownloadingThis) {
        val suiteCount = when (status.spec.id) {
          "ninada" -> {
            val all = BakeoffBenchmarkSuite.sentencesForEngine(mode, "ninada")
            if (selectedExtraVoice.startsWith("en")) {
              all.count { it.lang.startsWith("en") }
            } else {
              all.count { it.lang == "hi" || it.lang == "hinglish" }
            }
          }
          else -> BakeoffBenchmarkSuite.sentencesForEngine(mode, status.spec.id).size
        }
        val shortLabel = when (status.spec.id) {
          "ninada" -> "Ninada"
          "vachik_spanda_hi" -> "Vachik HI"
          else -> "Vachik EN"
        }
        if (extraVoices.isNotEmpty()) {
          Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            extraVoices.forEach { voiceKey ->
              val tag = when {
                status.spec.id == "ninada" && voiceKey.startsWith("en") -> " (EN)"
                status.spec.id == "ninada" -> " (HI)"
                voiceKey == "synth_en_in" -> " (IN-EN)"
                else -> ""
              }
              FilterChip(
                selected = voiceKey == selectedExtraVoice,
                onClick = { onSelectExtraVoice(voiceKey) },
                enabled = enabled,
                label = { Text("$voiceKey$tag") },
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
              selected = kotlin.math.abs(extraSpeed - spdVal) < 0.01f,
              onClick = { onSelectExtraSpeed(spdVal) },
              enabled = enabled,
              label = { Text(spdLabel) },
            )
          }
        }
        Button(
          onClick = onRunExtra,
          enabled = enabled && extraVoices.isNotEmpty(),
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voicelab_run_${status.spec.id}_button"),
        ) {
          Text("Run $suiteCount Sentences ($shortLabel)")
        }
        if (extraDiagnostics.isNotBlank()) {
          SelectionContainer {
            Text(
              text = extraDiagnostics,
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
