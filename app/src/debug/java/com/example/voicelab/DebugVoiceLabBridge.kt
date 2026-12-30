package com.example.voicelab

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.example.data.ModelDownloadWorker
import com.example.engine.audio.AudioDspProcessor
import com.example.engine.audio.DebugSynthOutcome
import com.example.engine.audio.DebugTtsDelegate
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.text.HindiDevanagariG2p
import com.example.voicelab.engines.MesmTtsEngine
import com.example.voicelab.engines.MithiEdgeEngine
import com.example.voicelab.engines.NinadaEngine
import com.example.voicelab.engines.VachikSpandaEngine
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Debug-only implementation of [DebugTtsDelegate] invoked by `src/main/` via [DebugTtsBridge]
 * strictly when `BuildConfig.DEBUG` is true.
 *
 * Enforces the 1-engine-in-RAM rule across the temporary app default passthrough and Mithi Edge,
 * persists the active test engine & per-engine voice in `SharedPreferences("voice_lab_active")`,
 * and renders the unified Settings "Narration Engine (Test Switcher)" card.
 */
class DebugVoiceLabBridge private constructor(
  context: Context,
) : DebugTtsDelegate {

  private val appContext = context.applicationContext
  private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val selectionVer = AtomicLong(1L)
  private val engineMutex = Mutex()

  private var loadedEngine: BakeoffEngine? = null
  private var loadedEngineId: String? = null

  private fun voiceLabRoot(): File {
    val ext = appContext.getExternalFilesDir("voice_lab")
    val dir = ext ?: File(appContext.filesDir, "voice_lab")
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun engineDir(engineId: String): File =
    File(voiceLabRoot(), engineId).also { if (!it.exists()) it.mkdirs() }

  private fun tmpDir(): File =
    File(voiceLabRoot(), "_tmp").also { if (!it.exists()) it.mkdirs() }

  private fun unpackedDir(engineId: String): File =
    File(File(voiceLabRoot(), "_unpacked"), engineId).also { if (!it.exists()) it.mkdirs() }

  override fun activeEngineId(): String {
    val raw = prefs.getString(KEY_ACTIVE_ENGINE, "kokoro")?.trim().orEmpty()
    return if (raw in VALID_ENGINE_IDS) raw else "kokoro"
  }

  override fun activeVoiceId(): String {
    val engineId = activeEngineId()
    return prefs.getString("voice_$engineId", null)?.trim().orEmpty().ifBlank {
      defaultVoiceFor(engineId)
    }
  }

  override fun kokoroVoiceOverrideKey(): String? {
    if (activeEngineId() != "kokoro") return null
    return prefs.getString("voice_kokoro", null)?.trim()?.takeIf { it.isNotEmpty() }
  }

  override fun selectionVersion(): Long = selectionVer.get()

  override fun isExperimentalEngineActive(): Boolean = activeEngineId() != "kokoro"

  fun selectEngine(engineId: String) {
    val normalized = if (engineId in VALID_ENGINE_IDS) engineId else "kokoro"
    if (normalized == "kokoro" || loadedEngineId != normalized) {
      releaseActiveExperimentalEngine()
    }
    prefs.edit().putString(KEY_ACTIVE_ENGINE, normalized).apply()
    selectionVer.incrementAndGet()
  }

  fun selectVoice(engineId: String, voiceId: String) {
    prefs.edit().putString("voice_$engineId", voiceId.trim()).apply()
    selectionVer.incrementAndGet()
  }

  override fun releaseActiveExperimentalEngine() {
    val current = loadedEngine
    if (current != null) {
      runCatching { current.close() }
      loadedEngine = null
      loadedEngineId = null
    }
  }

  override suspend fun synthesizeChunkToWav(
    rawText: String,
    preparedText: String,
    langHint: String,
    targetFile: File,
    tmpFile: File,
    prePauseMs: Long,
    postPauseMs: Long,
    onReleaseShippingKokoro: () -> Unit,
    onNotice: (String) -> Unit,
  ): DebugSynthOutcome = withContext(Dispatchers.IO) {
    val engineId = activeEngineId()
    if (engineId == "kokoro") return@withContext DebugSynthOutcome.NOT_HANDLED

    val hasDevanagari = HindiDevanagariG2p.containsDevanagari(preparedText)
    val dir = engineDir(engineId)
    if (!isEnginePackReady(engineId, dir)) {
      onNotice("Active test engine ($engineId) pack is not downloaded yet — open Settings to download.")
      return@withContext DebugSynthOutcome.FAILED
    }

    engineMutex.withLock {
      // Strictly release shipping Kokoro + any other loaded experimental engine (1 engine in RAM).
      onReleaseShippingKokoro()
      if (loadedEngineId != engineId || loadedEngine == null) {
        releaseActiveExperimentalEngine()
        val nextEngine = createExperimentalEngine(engineId) ?: return@withLock DebugSynthOutcome.FAILED
        val loadRes = nextEngine.load(dir)
        if (loadRes.isFailure) {
          runCatching { nextEngine.close() }
          onNotice("Failed to load $engineId: ${loadRes.exceptionOrNull()?.message ?: "unknown error"}")
          return@withLock DebugSynthOutcome.FAILED
        }
        loadedEngine = nextEngine
        loadedEngineId = engineId
      }

      val engine = loadedEngine ?: return@withLock DebugSynthOutcome.FAILED
      val voiceId = activeVoiceId()
      val effectiveLang = when {
        hasDevanagari -> if (preparedText.any { it in 'a'..'z' || it in 'A'..'Z' }) "hinglish" else "hi"
        else -> langHint.ifBlank { "en-US" }
      }

      val synthRes = runCatching {
        val audio = engine.synthesize(
          text = preparedText,
          voice = voiceId,
          lang = effectiveLang,
        )
        val pcmResult = KokoroOrtEngine.convertFloatSamplesToPcmWithStats(
          floatSamples = audio.samples,
          maxPeak = AudioDspProcessor.MAX_PEAK,
        ) ?: error("Empty or non-finite audio")
        targetFile.parentFile?.mkdirs()
        tmpFile.parentFile?.mkdirs()
        AudioDspProcessor.writeNormalizedFadedWav(
          target = tmpFile,
          pcm = pcmResult.pcm,
          sampleRate = engine.sampleRateHz,
          prePauseMs = prePauseMs,
          postPauseMs = postPauseMs,
          targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO,
          fadeDurationMs = 5,
        )
        if (tmpFile.renameTo(targetFile) ||
          tmpFile.copyTo(targetFile, overwrite = true).also { tmpFile.delete() }.exists()
        ) {
          DebugSynthOutcome.SYNTHESIZED
        } else {
          DebugSynthOutcome.FAILED
        }
      }
      synthRes.getOrElse { err ->
        runCatching { tmpFile.delete() }
        onNotice("$engineId synthesis failed: ${err.message ?: err.javaClass.simpleName}")
        DebugSynthOutcome.FAILED
      }
    }
  }

  private fun createExperimentalEngine(engineId: String): BakeoffEngine? =
    when (engineId) {
      "mesm_tts" -> MesmTtsEngine(appContext)
      "ninada" -> NinadaEngine(appContext)
      "vachik_spanda_hi" -> VachikSpandaEngine(appContext, id = "vachik_spanda_hi", isEnglishModel = false)
      "vachik_spanda_en" -> VachikSpandaEngine(appContext, id = "vachik_spanda_en", isEnglishModel = true)
      "mithi_edge" -> MithiEdgeEngine(appContext, unpackedDir("mithi_edge"))
      else -> null
    }

  private fun defaultVoiceFor(engineId: String): String =
    when (engineId) {
      "mesm_tts" -> "wren"
      "ninada" -> "hi_female"
      "vachik_spanda_hi" -> "synth_hi_kk"
      "vachik_spanda_en" -> "synth_en_in"
      "mithi_edge" -> "charvi"
      else -> ""
    }

  private fun isEnginePackReady(engineId: String, dir: File): Boolean =
    when (engineId) {
      "kokoro" -> {
        val localReady = File(dir, "model.onnx").isFile &&
          File(dir, "tokens.txt").isFile &&
          File(dir, "voices.bin").isFile
        localReady || ModelDownloadWorker.isKokoroInstalled(appContext)
      }
      "mesm_tts" ->
        File(dir, "tokenizer.json").let { it.isFile && it.length() > 0L } &&
          dir.listFiles()?.any { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 0L } == true
      "ninada" -> NinadaEngine.isInstalled(dir)
      "vachik_spanda_hi" -> VachikSpandaEngine.isInstalled(dir)
      "vachik_spanda_en" -> VachikSpandaEngine.isInstalled(dir)
      "mithi_edge" ->
        File(dir, "config.json").isFile &&
          File(dir, "mithi.json").isFile &&
          File(dir, "voices.json").isFile &&
          File(dir, "decoder.onnx.gz").isFile
      else -> false
    }

  private fun listVoicesForEngine(engineId: String): List<Pair<String, String>> =
    when (engineId) {
      "kokoro" -> buildList {
        add("" to "Auto (Book Style)")
        val speakers = KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT
        KokoroVoiceCatalog.groupedVoices(speakers)
          .flatMap { it.second }
          .forEach { v ->
            add(v.key to v.shortLabel)
          }
        KokoroVoiceCatalog.availableSignatureBlends(speakers).forEach { b ->
          add(b.id to "Blend: ${b.displayName}")
        }
      }
      "mesm_tts" -> {
        val dir = engineDir("mesm_tts")
        val disk = if (dir.isDirectory) MesmTtsEngine.listVoices(dir) else emptyList()
        val ids = disk.ifEmpty { MesmTtsEngine.ALL_KNOWN_VOICES }
        ids.map { id ->
          val accent = if (id in MesmTtsEngine.UK_VOICES) "UK" else "US"
          id to "$id ($accent)"
        }
      }
      "ninada" -> {
        val dir = engineDir("ninada")
        val disk = if (dir.isDirectory) NinadaEngine.listVoices(dir) else emptyList()
        val ids = disk.ifEmpty { NinadaEngine.ALLOWED_VOICES }
        ids.map { id ->
          val lang = if (id.startsWith("en")) "EN" else "HI"
          id to "$id ($lang)"
        }
      }
      "vachik_spanda_hi" -> {
        val dir = engineDir("vachik_spanda_hi")
        val disk = if (dir.isDirectory) VachikSpandaEngine.listVoices(dir, isEnglishModel = false) else emptyList()
        val ids = disk.ifEmpty { VachikSpandaEngine.ALLOWED_VOICES_HI }
        ids.map { id -> id to "$id (HI)" }
      }
      "vachik_spanda_en" -> {
        val dir = engineDir("vachik_spanda_en")
        val disk = if (dir.isDirectory) VachikSpandaEngine.listVoices(dir, isEnglishModel = true) else emptyList()
        val ids = disk.ifEmpty { VachikSpandaEngine.ALLOWED_VOICES_EN }
        ids.map { id ->
          val accent = if (id == "synth_en_in") "IN-EN" else "EN"
          id to "$id ($accent)"
        }
      }
      "mithi_edge" -> {
        val dir = engineDir("mithi_edge")
        val disk = if (dir.isDirectory) MithiEdgeEngine.listVoices(dir) else emptyList()
        val ids = disk.ifEmpty { MithiEdgeEngine.ALLOWED_VOICES }
        ids.map { id ->
          id to if (id in MithiEdgeEngine.TOP_PICKS) "★ $id" else id
        }
      }
      else -> emptyList()
    }

  private data class SwitcherEngineRowState(
    val spec: VoiceLabEngineSpec,
    val fileCount: Int,
    val totalBytes: Long,
    val isReady: Boolean,
    val usingAppKokoroFallback: Boolean,
    val supportsDownload: Boolean,
  )

  private fun scanEngineRows(): List<SwitcherEngineRowState> {
    val kokoroDir = engineDir("kokoro")
    val kokoroFiles = kokoroDir.listFiles()?.filter { it.isFile }.orEmpty()
    val kokoroFallback =
      !(File(kokoroDir, "model.onnx").isFile && File(kokoroDir, "tokens.txt").isFile && File(kokoroDir, "voices.bin").isFile) &&
        ModelDownloadWorker.isKokoroInstalled(appContext)
    val defaultPassthroughRow = SwitcherEngineRowState(
      spec = VoiceLabEngineSpec(
        id = "kokoro",
        displayName = "App Default (Temporary)",
        licenseLabel = "Temporary passthrough until main-app migration",
        expectedFiles = listOf("model.onnx", "tokens.txt", "voices.bin"),
        isWired = true,
      ),
      fileCount = kokoroFiles.size,
      totalBytes = kokoroFiles.sumOf { it.length() },
      isReady = isEnginePackReady("kokoro", kokoroDir),
      usingAppKokoroFallback = kokoroFallback,
      supportsDownload = false,
    )
    val mithiRows = VoiceLabCatalog.ENGINE_SPECS
      .filter { it.id in VALID_ENGINE_IDS }
      .map { spec ->
        val dir = engineDir(spec.id)
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        SwitcherEngineRowState(
          spec = spec,
          fileCount = files.size,
          totalBytes = files.sumOf { it.length() },
          isReady = isEnginePackReady(spec.id, dir),
          usingAppKokoroFallback = false,
          supportsDownload = VoiceLabDownloader.defaultUrlFor(spec.id) != null,
        )
      }
    return listOf(defaultPassthroughRow) + mithiRows
  }

  @Composable
  override fun NarrationEngineSwitcherCard(
    modifier: Modifier,
    onSelectionChanged: () -> Unit,
  ) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var activeEngine by remember { mutableStateOf(activeEngineId()) }
    var activeVoice by remember { mutableStateOf(activeVoiceId()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var engineRows by remember { mutableStateOf<List<SwitcherEngineRowState>>(emptyList()) }
    var activeVoices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var downloadingId by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableStateOf<DownloadProgress?>(null) }
    var activeDownloadJob by remember { mutableStateOf<Job?>(null) }
    var actionStatus by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refreshTick, activeEngine) {
      val (rows, voices) = withContext(Dispatchers.IO) {
        scanEngineRows() to listVoicesForEngine(activeEngine)
      }
      engineRows = rows
      activeVoices = voices
      val storedVoice = prefs.getString("voice_$activeEngine", null)?.trim().orEmpty()
      activeVoice = if (storedVoice.isNotEmpty() || activeEngine == "kokoro") {
        storedVoice
      } else {
        defaultVoiceFor(activeEngine)
      }
    }

    DisposableEffect(Unit) {
      onDispose { activeDownloadJob?.cancel() }
    }

    Card(
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
      shape = RoundedCornerShape(16.dp),
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      modifier = modifier.testTag("settings_engine_switcher_card"),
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
            imageVector = Icons.Rounded.Science,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
          )
          Text(
            text = "Narration Engine (Test Switcher)",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
          )
        }

        Text(
          text = "Debug-only 1-engine-in-RAM switcher for Reader testing (Release builds stay 100% pure Kokoro).",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!actionStatus.isNullOrBlank()) {
          Text(
            text = actionStatus.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
          )
        }

        engineRows.forEach { row ->
          val engineId = row.spec.id
          val isSelected = activeEngine == engineId
          val isDownloadingThis = downloadingId == engineId
          val sizeMb = row.totalBytes / (1024f * 1024f)
          val statusLine = when {
            row.usingAppKokoroFallback -> "Installed in app filesDir/kokoro/"
            row.fileCount > 0 -> String.format(Locale.ROOT, "%d files • %.1f MB", row.fileCount, sizeMb)
            else -> "Not installed"
          }

          Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (isSelected) {
              MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
              MaterialTheme.colorScheme.surface
            },
            border = BorderStroke(
              1.dp,
              if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
            ),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Column(
              modifier = Modifier.fillMaxWidth().padding(10.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                RadioButton(
                  selected = isSelected,
                  onClick = {
                    selectEngine(engineId)
                    activeEngine = engineId
                    actionStatus = "Active engine: ${row.spec.displayName}"
                    onSelectionChanged()
                  },
                  modifier = Modifier.testTag("switcher_radio_$engineId"),
                )
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = row.spec.displayName,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                  )
                  Text(
                    text = statusLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }

              if (isDownloadingThis && downloadProgress != null) {
                val frac = downloadProgress?.fraction
                if (frac != null) {
                  LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                } else {
                  LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                  text = downloadProgress?.formatLabel().orEmpty(),
                  style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                if (row.supportsDownload) {
                  if (isDownloadingThis) {
                    OutlinedButton(
                      onClick = { activeDownloadJob?.cancel() },
                      modifier = Modifier.heightIn(min = 48.dp).testTag("switcher_cancel_$engineId"),
                    ) {
                      Text("Cancel")
                    }
                  } else {
                    OutlinedButton(
                      onClick = {
                        val url = VoiceLabDownloader.loadUrl(context, engineId)
                        downloadingId = engineId
                        downloadProgress = DownloadProgress(0L, -1L, "Connecting…")
                        activeDownloadJob = scope.launch {
                          val res = try {
                            VoiceLabDownloader.downloadAndExtract(
                              engineId = engineId,
                              urlString = url,
                              targetDir = engineDir(engineId),
                              tmpDir = tmpDir(),
                              unpackedDir = unpackedDir(engineId),
                              onProgress = { prog -> downloadProgress = prog },
                            )
                          } catch (ce: CancellationException) {
                            actionStatus = "Cancelled download for $engineId."
                            throw ce
                          } finally {
                            downloadingId = null
                            downloadProgress = null
                            activeDownloadJob = null
                          }
                          res.fold(
                            onSuccess = { count ->
                              actionStatus = "$engineId: installed $count file(s)."
                              refreshTick++
                            },
                            onFailure = { err ->
                              actionStatus = "$engineId download failed: ${err.message}"
                            },
                          )
                        }
                      },
                      enabled = downloadingId == null,
                      modifier = Modifier.heightIn(min = 48.dp).testTag("switcher_download_$engineId"),
                    ) {
                      Text(if (row.fileCount > 0) "Re-download" else "Download")
                    }
                  }
                }

                if (row.fileCount > 0 && !isDownloadingThis) {
                  TextButton(
                    onClick = {
                      scope.launch {
                        val deleted = withContext(Dispatchers.IO) {
                          if (loadedEngineId == engineId) releaseActiveExperimentalEngine()
                          var count = 0
                          engineDir(engineId).listFiles()?.forEach { if (it.deleteRecursively()) count++ }
                          unpackedDir(engineId).listFiles()?.forEach { it.deleteRecursively() }
                          count
                        }
                        actionStatus = "Deleted $deleted item(s) from $engineId/."
                        refreshTick++
                      }
                    },
                    enabled = downloadingId == null,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("switcher_delete_$engineId"),
                  ) {
                    Text("Delete Pack")
                  }
                }
              }
            }
          }
        }

        if (activeVoices.isNotEmpty()) {
          HorizontalDivider()
          Text(
            text = "Voices for $activeEngine",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
          )
          Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            activeVoices.forEach { (voiceKey, voiceLabel) ->
              FilterChip(
                selected = activeVoice == voiceKey,
                onClick = {
                  selectVoice(activeEngine, voiceKey)
                  activeVoice = voiceKey
                  actionStatus = "Selected voice: $voiceLabel"
                  onSelectionChanged()
                },
                label = { Text(voiceLabel) },
                modifier = Modifier.testTag("switcher_voice_${activeEngine}_${voiceKey.ifEmpty { "auto" }}"),
              )
            }
          }
        }

        Button(
          onClick = {
            runCatching {
              context.startActivity(Intent(context, VoiceLabActivity::class.java))
            }
          },
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("settings_open_voice_lab_button"),
        ) {
          Text("Open Benchmark, Scorecard & Blind Pack")
        }
      }
    }
  }

  companion object {
    const val PREFS_NAME = "voice_lab_active"
    private const val KEY_ACTIVE_ENGINE = "active_engine"
    private val VALID_ENGINE_IDS = setOf("kokoro", "mesm_tts", "ninada", "vachik_spanda_hi", "vachik_spanda_en", "mithi_edge")

    @Volatile
    private var instance: DebugVoiceLabBridge? = null

    @JvmStatic
    fun getInstance(context: Context): DebugVoiceLabBridge {
      instance?.let { return it }
      synchronized(this) {
        instance?.let { return it }
        return DebugVoiceLabBridge(context).also { instance = it }
      }
    }
  }
}
