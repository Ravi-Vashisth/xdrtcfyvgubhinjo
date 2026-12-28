package com.example.ui.voices

import android.content.Intent
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.HindiVoiceEngine
import com.example.data.MixedVoiceMode
import com.example.data.ModelDownloadWorker
import com.example.data.VoicePackManager
import com.example.data.VoicePackState
import com.example.engine.audio.AudioSynthesisQueue
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.audio.SystemHindiVoiceStatus
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoicePackScreen(
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
  voicePackManager: VoicePackManager? = null,
  selectedSpeakerId: Int? = null,
  previewingSpeakerId: Int? = null,
  selectedBlendKey: String? = null,
  previewingBlendKey: String? = null,
  onSelectNarratorVoice: (Int) -> Unit = {},
  onPreviewVoice: (Int) -> Unit = {},
  onSelectBlend: ((com.example.engine.speech.contract.VoiceProfile) -> Unit)? = null,
  onPreviewBlend: ((com.example.engine.speech.contract.VoiceProfile) -> Unit)? = null,
  onStopPreview: () -> Unit = {},
  hindiVoiceEngine: HindiVoiceEngine = HindiVoiceEngine.SYSTEM_HI_IN,
  systemHindiVoiceStatus: SystemHindiVoiceStatus = SystemHindiVoiceStatus(),
  onSelectHindiVoiceEngine: (HindiVoiceEngine) -> Unit = {},
  onRefreshSystemHindiVoices: () -> Unit = {},
  mixedVoiceMode: MixedVoiceMode = MixedVoiceMode.SEPARATE,
  onSelectMixedVoiceMode: (MixedVoiceMode) -> Unit = {},
  activeCacheSessionId: Long? = null,
) {
  BackHandler(onBack = onNavigateBack)

  val context = LocalContext.current
  val coroutineScope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }
  val manager =
    remember(context, voicePackManager) { voicePackManager ?: VoicePackManager(context) }

  val studioVoiceState by manager.state.collectAsStateWithLifecycle()
  val detectedSpeakerCount by manager.detectedSpeakerCount.collectAsStateWithLifecycle()
  var diskRefreshTick by remember { mutableIntStateOf(0) }
  var showDeleteDialog by remember { mutableStateOf(false) }
  var showAllVoicesSheet by remember { mutableStateOf(false) }

  LaunchedEffect(studioVoiceState) {
    diskRefreshTick++
  }

  val installedKokoroBytes =
    remember(diskRefreshTick) { manager.installedSizeBytes() }
  val audioCacheBytes =
    remember(diskRefreshTick) {
      directorySizeBytes(File(context.cacheDir, AudioSynthesisQueue.CACHE_FOLDER_NAME))
    }
  val totalStorageBytes =
    remember(diskRefreshTick, installedKokoroBytes) {
      ModelDownloadWorker.totalVoicesSizeBytes(context) + installedKokoroBytes
    }
  val totalStorageText = Formatter.formatShortFileSize(context, totalStorageBytes)
  var isClearingCache by remember { mutableStateOf(false) }

  if (showDeleteDialog) {
    AlertDialog(
      onDismissRequest = { showDeleteDialog = false },
      title = { Text(text = stringResource(R.string.studio_pack_delete_dialog_title)) },
      text = { Text(text = stringResource(R.string.studio_pack_delete_dialog_body)) },
      confirmButton = {
        Button(
          onClick = {
            showDeleteDialog = false
            coroutineScope.launch {
              withContext(Dispatchers.IO) { manager.deletePack() }
              diskRefreshTick++
              snackbarHostState.showSnackbar(
                context.getString(R.string.studio_pack_deleted_msg),
              )
            }
          },
          colors =
            ButtonDefaults.buttonColors(
              containerColor = MaterialTheme.colorScheme.error,
              contentColor = MaterialTheme.colorScheme.onError,
            ),
          modifier = Modifier.heightIn(min = 48.dp).testTag("confirm_delete_studio_voice_button"),
        ) {
          Text(text = stringResource(R.string.studio_pack_delete_confirm))
        }
      },
      dismissButton = {
        TextButton(
          onClick = { showDeleteDialog = false },
          modifier = Modifier.heightIn(min = 48.dp).testTag("cancel_delete_studio_voice_button"),
        ) {
          Text(text = stringResource(R.string.voice_pack_cancel))
        }
      },
    )
  }

  if (showAllVoicesSheet) {
    val countForSheet = if (detectedSpeakerCount > 0) detectedSpeakerCount else KokoroVoiceCatalog.V1_VOICES.size
    AllStudioVoicesSheet(
      numSpeakers = countForSheet,
      selectedSpeakerId = selectedSpeakerId,
      previewingSpeakerId = previewingSpeakerId,
      targetLabel = stringResource(R.string.all_voices_target_narrator),
      onSelectVoice = { sid ->
        onSelectNarratorVoice(sid)
        val label = KokoroVoiceCatalog.displayLabelFor(sid, countForSheet)
        onStopPreview()
        showAllVoicesSheet = false
        coroutineScope.launch {
          snackbarHostState.showSnackbar(
            context.getString(R.string.voice_selected_feedback, label),
          )
        }
      },
      onPreviewVoice = onPreviewVoice,
      selectedBlendKey = selectedBlendKey,
      previewingBlendKey = previewingBlendKey,
      onSelectBlend =
        onSelectBlend?.let { callback ->
          { blend ->
            callback(blend)
            onStopPreview()
            showAllVoicesSheet = false
            coroutineScope.launch {
              snackbarHostState.showSnackbar(
                context.getString(R.string.voice_selected_feedback, blend.displayName),
              )
            }
          }
        },
      onPreviewBlend = onPreviewBlend,
      onStopPreview = onStopPreview,
      onDismiss = { showAllVoicesSheet = false },
    )
  }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = stringResource(R.string.voice_packs_title),
              style = MaterialTheme.typography.titleLarge,
            )
            Text(
              text = stringResource(R.string.voice_packs_storage_used, totalStorageText),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
        navigationIcon = {
          IconButton(
            onClick = onNavigateBack,
            modifier = Modifier.testTag("voices_back_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
              contentDescription = stringResource(R.string.cd_back_to_library),
            )
          }
        },
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
          ),
      )
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      LazyColumn(
        modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        item(key = "privacy_banner") {
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Row(
              modifier = Modifier.padding(14.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
              )
              Text(
                text = stringResource(R.string.voice_packs_privacy_note),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }

        item(key = "studio_ai_pack_card") {
          StudioAiVoicePackCard(
            state = studioVoiceState,
            speakerCount = detectedSpeakerCount,
            installedSizeLabel =
              if (installedKokoroBytes > 0L) {
                Formatter.formatShortFileSize(context, installedKokoroBytes)
              } else {
                null
              },
            onDownload = { manager.startDownload() },
            onCancel = { manager.cancelDownload() },
            onBrowseAllVoices = { showAllVoicesSheet = true },
            onRequestDelete = { showDeleteDialog = true },
          )
        }

        item(key = "audio_cache_card") {
          AudioCacheCard(
            sizeLabel = Formatter.formatShortFileSize(context, audioCacheBytes),
            hasCache = audioCacheBytes > 0L,
            isClearing = isClearingCache,
            onClearCache = {
              isClearingCache = true
              coroutineScope.launch {
                val (freedBytes, keptActiveSession) =
                  withContext(Dispatchers.IO) {
                    clearInactiveAudioCache(
                      cacheRoot = File(context.cacheDir, AudioSynthesisQueue.CACHE_FOLDER_NAME),
                      activeSessionId = activeCacheSessionId,
                    )
                  }
                isClearingCache = false
                diskRefreshTick++
                val freedLabel = Formatter.formatShortFileSize(context, freedBytes)
                val msg =
                  when {
                    freedBytes > 0L && keptActiveSession -> "Cleared $freedLabel (active audio kept)"
                    freedBytes > 0L -> "Cleared $freedLabel of audio cache"
                    keptActiveSession -> "Only active audio is cached"
                    else -> "Audio cache is already empty"
                  }
                snackbarHostState.showSnackbar(msg)
              }
            },
          )
        }

        item(key = "hindi_voice_engine_card") {
          HindiVoiceEngineCard(
            selectedEngine = hindiVoiceEngine,
            systemHindiStatus = systemHindiVoiceStatus,
            onSelectEngine = onSelectHindiVoiceEngine,
            onRefreshStatus = onRefreshSystemHindiVoices,
            onShowMessage = { msg ->
              coroutineScope.launch { snackbarHostState.showSnackbar(msg) }
            },
          )
        }

        item(key = "mixed_voice_mode_card") {
          MixedVoiceModeCard(
            selectedMode = mixedVoiceMode,
            onSelectMode = onSelectMixedVoiceMode,
          )
        }

        item(key = "system_voice_fallback_card") {
          SystemVoiceFallbackCard(
            onOpenTtsSettings = {
              val opened =
                runCatching {
                    context.startActivity(
                      Intent("com.android.settings.TTS_SETTINGS")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                  }
                  .isSuccess
              if (!opened) {
                coroutineScope.launch {
                  snackbarHostState.showSnackbar(
                    context.getString(R.string.system_voice_settings_unavailable),
                  )
                }
              }
            },
          )
        }

        item(key = "bottom_spacer") {
          Spacer(modifier = Modifier.height(16.dp))
        }
      }
    }
  }
}

@Composable
private fun StudioAiVoicePackCard(
  state: VoicePackState,
  speakerCount: Int,
  installedSizeLabel: String?,
  onDownload: () -> Unit,
  onCancel: () -> Unit,
  onBrowseAllVoices: () -> Unit,
  onRequestDelete: () -> Unit,
) {
  val isInstalled = state is VoicePackState.Ready

  Card(
    colors =
      CardDefaults.cardColors(
        containerColor =
          if (isInstalled) {
            MaterialTheme.colorScheme.surfaceContainerHigh
          } else {
            MaterialTheme.colorScheme.surfaceContainer
          },
      ),
    shape = RoundedCornerShape(18.dp),
    border =
      if (isInstalled) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
      } else {
        null
      },
    modifier = Modifier.fillMaxWidth().testTag("studio_ai_voice_pack_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Surface(
          color =
            if (isInstalled) {
              MaterialTheme.colorScheme.primaryContainer
            } else {
              MaterialTheme.colorScheme.surfaceContainerHighest
            },
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier.size(44.dp),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector =
                if (isInstalled) Icons.Rounded.CheckCircle else Icons.Rounded.GraphicEq,
              contentDescription = null,
              tint =
                if (isInstalled) {
                  MaterialTheme.colorScheme.primary
                } else {
                  MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
          }
        }

        Column(
          modifier = Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = stringResource(R.string.studio_pack_card_title),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.weight(1f, fill = false),
            )
            if (isInstalled) {
              Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(8.dp),
              ) {
                Text(
                  text = stringResource(R.string.studio_pack_active_badge),
                  style = MaterialTheme.typography.labelSmall,
                  fontWeight = FontWeight.SemiBold,
                  color = MaterialTheme.colorScheme.onPrimaryContainer,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
              }
            }
          }

          Text(
            text = stringResource(R.string.studio_pack_card_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )

          if (isInstalled && speakerCount > 0) {
            Surface(
              color = MaterialTheme.colorScheme.secondaryContainer,
              shape = RoundedCornerShape(8.dp),
              modifier = Modifier.padding(top = 4.dp).testTag("speaker_count_badge"),
            ) {
              Text(
                text =
                  if (speakerCount >= 35) {
                    stringResource(R.string.voice_pack_speakers_en_hi, speakerCount)
                  } else {
                    stringResource(R.string.voice_pack_speakers_en_only, speakerCount)
                  },
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
              )
            }
          }
        }
      }

      when (state) {
        VoicePackState.NotInstalled -> {
          Button(
            onClick = onDownload,
            modifier =
              Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("download_studio_voice_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Download,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = stringResource(R.string.studio_voice_download_activate))
          }
        }

        is VoicePackState.Downloading -> {
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LinearProgressIndicator(
              progress = { state.progress.coerceIn(0f, 1f) },
              modifier = Modifier.fillMaxWidth(),
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = stringResource(R.string.voice_pack_downloading, state.percent),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              TextButton(
                onClick = onCancel,
                modifier = Modifier.heightIn(min = 48.dp).testTag("cancel_studio_voice_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Close,
                  contentDescription = null,
                  modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(text = stringResource(R.string.voice_pack_cancel))
              }
            }
          }
        }

        VoicePackState.Extracting -> {
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = stringResource(R.string.studio_voice_extracting),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
              )
              TextButton(
                onClick = onCancel,
                modifier = Modifier.heightIn(min = 48.dp).testTag("cancel_studio_voice_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Close,
                  contentDescription = null,
                  modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(text = stringResource(R.string.voice_pack_cancel))
              }
            }
          }
        }

        is VoicePackState.Error -> {
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
              text = state.message,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
            )
            Button(
              onClick = onDownload,
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .testTag("retry_studio_voice_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(text = stringResource(R.string.studio_voice_retry))
            }
          }
        }

        VoicePackState.Ready -> {
          Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val rawCount = if (speakerCount > 0) speakerCount else KokoroVoiceCatalog.V1_VOICES.size
            val browseCount = KokoroVoiceCatalog.curatedTotalCount(rawCount, includeBlends = true)
            Button(
              onClick = onBrowseAllVoices,
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .testTag("view_all_voices_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.RecordVoiceOver,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(text = stringResource(R.string.view_all_voices_button, browseCount))
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text =
                  if (installedSizeLabel != null) {
                    stringResource(R.string.voice_packs_storage_used, installedSizeLabel)
                  } else {
                    stringResource(R.string.studio_voice_active)
                  },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
              )
              Spacer(modifier = Modifier.width(8.dp))
              OutlinedButton(
                onClick = onRequestDelete,
                modifier = Modifier.heightIn(min = 48.dp).testTag("delete_studio_voice_button"),
              ) {
                Icon(
                  imageVector = Icons.Outlined.Delete,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.error,
                  modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text = stringResource(R.string.voice_pack_delete),
                  color = MaterialTheme.colorScheme.error,
                )
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SystemVoiceFallbackCard(
  onOpenTtsSettings: () -> Unit,
) {
  Card(
    colors =
      CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
      ),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("system_voice_fallback_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Surface(
          color = MaterialTheme.colorScheme.surfaceContainerHighest,
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier.size(44.dp),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector = Icons.Rounded.RecordVoiceOver,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }

        Column(
          modifier = Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Text(
            text = stringResource(R.string.system_voice_card_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = stringResource(R.string.system_voice_card_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      OutlinedButton(
        onClick = onOpenTtsSettings,
        modifier =
          Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("system_voice_settings_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Settings,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = stringResource(R.string.system_voice_settings_button))
      }
    }
  }
}

@Composable
private fun AudioCacheCard(
  sizeLabel: String,
  hasCache: Boolean,
  isClearing: Boolean,
  onClearCache: () -> Unit,
) {
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("audio_cache_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = "Audio Cache",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
          text = sizeLabel,
          style = MaterialTheme.typography.labelLarge,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.testTag("audio_cache_size_label"),
        )
      }
      Text(
        text = "Frees space. Books, highlights & progress are never deleted.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      OutlinedButton(
        onClick = onClearCache,
        enabled = hasCache && !isClearing,
        modifier =
          Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("clear_audio_cache_button"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Delete,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = if (isClearing) "Clearing…" else "Clear Audio Cache")
      }
    }
  }
}

private fun directorySizeBytes(root: File): Long {
  if (!root.exists()) return 0L
  if (root.isFile) return root.length()
  return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

private fun clearInactiveAudioCache(
  cacheRoot: File,
  activeSessionId: Long?,
): Pair<Long, Boolean> {
  if (!cacheRoot.exists()) return 0L to false
  val keepDirName =
    activeSessionId?.takeIf { it > 0L }?.let { "${AudioSynthesisQueue.SESSION_DIR_PREFIX}$it" }
  var freed = 0L
  var keptActive = false
  val children = cacheRoot.listFiles().orEmpty()
  for (child in children) {
    if (keepDirName != null && child.name == keepDirName) {
      keptActive = true
      continue
    }
    freed += directorySizeBytes(child)
    runCatching { child.deleteRecursively() }
  }
  return freed to keptActive
}
