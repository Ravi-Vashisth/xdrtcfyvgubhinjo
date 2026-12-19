package com.example.ui.voices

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.R
import com.example.data.ModelDownloadWorker
import com.example.data.VoicePackManager
import kotlinx.coroutines.launch

@Immutable
data class VoicePackSpec(
  val id: String,
  val languageName: String,
  val engineLabel: String,
  val estimatedSizeMb: Int,
  val archiveType: String,
  val downloadUrl: String,
  val sha256: String,
)

private val BUILT_IN_VOICE_PACKS =
  listOf(
    VoicePackSpec(
      id = ModelDownloadWorker.KOKORO_PACK_ID,
      languageName = "English (Studio AI)",
      engineLabel = "Kokoro-82M int8",
      estimatedSizeMb = 85,
      archiveType = ModelDownloadWorker.ARCHIVE_ZIP,
      downloadUrl = ModelDownloadWorker.KOKORO_PACK_URL,
      sha256 = "",
    ),
    VoicePackSpec(
      id = "kitten-en-nano",
      languageName = "English (Fast Compact)",
      engineLabel = "KittenTTS Nano",
      estimatedSizeMb = 24,
      archiveType = ModelDownloadWorker.ARCHIVE_TAR_BZ2,
      downloadUrl = "https://voices.foliovoice.app/kitten-en-nano.tar.bz2",
      sha256 = "0".repeat(64),
    ),
    VoicePackSpec(
      id = "kokoro-hi-v1",
      languageName = "Hindi (हिन्दी)",
      engineLabel = "Kokoro-82M int8",
      estimatedSizeMb = 88,
      archiveType = ModelDownloadWorker.ARCHIVE_TAR_BZ2,
      downloadUrl = "https://voices.foliovoice.app/kokoro-hi-v1.tar.bz2",
      sha256 = "0".repeat(64),
    ),
    VoicePackSpec(
      id = "kokoro-es-v1",
      languageName = "Spanish (Español)",
      engineLabel = "Kokoro-82M int8",
      estimatedSizeMb = 88,
      archiveType = ModelDownloadWorker.ARCHIVE_TAR_BZ2,
      downloadUrl = "https://voices.foliovoice.app/kokoro-es-v1.tar.bz2",
      sha256 = "0".repeat(64),
    ),
    VoicePackSpec(
      id = "kokoro-fr-v1",
      languageName = "French (Français)",
      engineLabel = "Kokoro-82M int8",
      estimatedSizeMb = 88,
      archiveType = ModelDownloadWorker.ARCHIVE_TAR_BZ2,
      downloadUrl = "https://voices.foliovoice.app/kokoro-fr-v1.tar.bz2",
      sha256 = "0".repeat(64),
    ),
    VoicePackSpec(
      id = "kokoro-ja-v1",
      languageName = "Japanese (日本語)",
      engineLabel = "Kokoro-82M int8",
      estimatedSizeMb = 88,
      archiveType = ModelDownloadWorker.ARCHIVE_TAR_BZ2,
      downloadUrl = "https://voices.foliovoice.app/kokoro-ja-v1.tar.bz2",
      sha256 = "0".repeat(64),
    ),
  )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoicePackScreen(
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
  voicePackManager: VoicePackManager? = null,
  packs: List<VoicePackSpec> = BUILT_IN_VOICE_PACKS,
) {
  BackHandler(onBack = onNavigateBack)

  val context = LocalContext.current
  val coroutineScope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }
  val workManager = remember(context) { WorkManager.getInstance(context) }
  val manager = remember(context, voicePackManager) { voicePackManager ?: VoicePackManager(context) }

  val studioVoiceState by manager.state.collectAsStateWithLifecycle()
  val studioJustActivated by manager.justActivated.collectAsStateWithLifecycle()

  val workInfos by
    remember(workManager) {
        workManager.getWorkInfosByTagFlow(ModelDownloadWorker.TAG_VOICE_DOWNLOAD)
      }
      .collectAsStateWithLifecycle(initialValue = emptyList())

  var diskRefreshTick by remember { mutableIntStateOf(0) }
  val finishedCount = workInfos.count { it.state.isFinished }
  LaunchedEffect(finishedCount, studioVoiceState) {
    diskRefreshTick++
  }

  val workByPackId =
    remember(workInfos) {
      buildMap {
        for (info in workInfos) {
          val packTag =
            info.tags.firstOrNull { it.startsWith("voice_download_") }?.removePrefix("voice_download_")
              ?: info.progress.getString(ModelDownloadWorker.KEY_PACK_ID)
              ?: info.outputData.getString(ModelDownloadWorker.KEY_PACK_ID)
          if (packTag != null) {
            put(packTag, info)
          }
        }
      }
    }

  val totalStorageBytes =
    remember(diskRefreshTick) {
      ModelDownloadWorker.totalVoicesSizeBytes(context) + manager.installedSizeBytes()
    }
  val totalStorageText = Formatter.formatShortFileSize(context, totalStorageBytes)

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
        item(key = "studio_voice_banner") {
          StudioVoiceDownloadBanner(
            state = studioVoiceState,
            justActivated = studioJustActivated,
            onDownload = { manager.startDownload() },
            onCancel = { manager.cancelDownload() },
            onDismissActivated = { manager.clearActivationNotice() },
          )
        }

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

        items(packs, key = { it.id }) { pack ->
          val isKokoroPrimary = pack.id == ModelDownloadWorker.KOKORO_PACK_ID
          val workInfo = workByPackId[pack.id]
          val isInstalled =
            remember(pack.id, diskRefreshTick, studioVoiceState) {
              if (isKokoroPrimary) {
                manager.isKokoroInstalled()
              } else {
                ModelDownloadWorker.isPackInstalled(context, pack.id)
              }
            }
          val installedBytes =
            remember(pack.id, diskRefreshTick, studioVoiceState) {
              if (isKokoroPrimary) {
                manager.installedSizeBytes()
              } else {
                ModelDownloadWorker.packSizeBytes(context, pack.id)
              }
            }

          VoicePackCard(
            pack = pack,
            workInfo = workInfo,
            isInstalled = isInstalled,
            installedSizeLabel =
              if (installedBytes > 0L) Formatter.formatShortFileSize(context, installedBytes) else null,
            onDownload = {
              if (isKokoroPrimary) {
                manager.startDownload()
              } else {
                ModelDownloadWorker.enqueueDownload(
                  context = context,
                  packId = pack.id,
                  downloadUrl = pack.downloadUrl,
                  expectedSha256 = pack.sha256,
                  archiveType = pack.archiveType,
                )
              }
            },
            onCancel = {
              if (isKokoroPrimary) manager.cancelDownload()
              else ModelDownloadWorker.cancelDownload(context, pack.id)
            },
            onDelete = {
              if (isKokoroPrimary) manager.deletePack()
              else ModelDownloadWorker.deletePack(context, pack.id)
              diskRefreshTick++
              val deletedText = context.getString(R.string.voice_pack_deleted_msg, pack.languageName)
              coroutineScope.launch { snackbarHostState.showSnackbar(deletedText) }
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
private fun VoicePackCard(
  pack: VoicePackSpec,
  workInfo: WorkInfo?,
  isInstalled: Boolean,
  installedSizeLabel: String?,
  onDownload: () -> Unit,
  onCancel: () -> Unit,
  onDelete: () -> Unit,
) {
  val workState = workInfo?.state
  val isActive = workState == WorkInfo.State.ENQUEUED || workState == WorkInfo.State.RUNNING
  val isFailed = workState == WorkInfo.State.FAILED && !isInstalled
  val progressPercent = workInfo?.progress?.getInt(ModelDownloadWorker.KEY_PROGRESS, 0) ?: 0
  val stage = workInfo?.progress?.getString(ModelDownloadWorker.KEY_STAGE)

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
    modifier = Modifier.fillMaxWidth().testTag("voice_pack_card_${pack.id}"),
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
        Row(
          modifier = Modifier.weight(1f),
          verticalAlignment = Alignment.CenterVertically,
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

          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
              text = pack.languageName,
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text =
                if (isInstalled && installedSizeLabel != null) {
                  "${pack.engineLabel} · ${stringResource(R.string.voice_pack_installed, installedSizeLabel)}"
                } else {
                  "${pack.engineLabel} · ${stringResource(R.string.voice_pack_size_est, pack.estimatedSizeMb)}"
                },
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }

        Spacer(modifier = Modifier.width(8.dp))

        when {
          isActive -> {
            TextButton(
              onClick = onCancel,
              modifier = Modifier.heightIn(min = 48.dp).testTag("cancel_pack_${pack.id}"),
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

          isInstalled -> {
            OutlinedButton(
              onClick = onDelete,
              modifier = Modifier.heightIn(min = 48.dp).testTag("delete_pack_${pack.id}"),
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

          else -> {
            FilledTonalButton(
              onClick = onDownload,
              modifier = Modifier.heightIn(min = 48.dp).testTag("download_pack_${pack.id}"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Download,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(text = stringResource(R.string.voice_pack_download))
            }
          }
        }
      }

      if (isActive) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          if (stage == ModelDownloadWorker.STAGE_VERIFYING || stage == ModelDownloadWorker.STAGE_EXTRACTING) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
              text =
                stringResource(
                  if (stage == ModelDownloadWorker.STAGE_EXTRACTING) {
                    R.string.studio_voice_extracting
                  } else {
                    R.string.voice_pack_verifying
                  },
                ),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.primary,
            )
          } else {
            LinearProgressIndicator(
              progress = { (progressPercent / 100f).coerceIn(0f, 1f) },
              modifier = Modifier.fillMaxWidth(),
            )
            Text(
              text = stringResource(R.string.voice_pack_downloading, progressPercent),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      } else if (isFailed) {
        Text(
          text =
            workInfo.outputData.getString(ModelDownloadWorker.KEY_ERROR)
              ?: stringResource(R.string.voice_pack_failed),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.error,
        )
      }
    }
  }
}
