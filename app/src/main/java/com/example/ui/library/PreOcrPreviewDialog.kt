package com.example.ui.library

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.engine.text.OcrPageExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class PreOcrPageInput(
  val uri: Uri,
  val rotationDegrees: Int = 0,
)

private data class PreOcrPageItem(
  val id: Long,
  val uri: Uri,
  val rotationDegrees: Int = 0,
)

@Composable
internal fun PreOcrPreviewDialog(
  initialUris: List<Uri>,
  onDismiss: () -> Unit,
  onConfirmImport: (
    pages: List<PreOcrPageInput>,
    script: OcrPageExtractor.OcrScript,
    autoContrast: Boolean,
  ) -> Unit,
) {
  val pages = remember(initialUris) {
    mutableStateListOf<PreOcrPageItem>().apply {
      initialUris.forEachIndexed { idx, uri ->
        add(PreOcrPageItem(id = idx.toLong() + 1L, uri = uri, rotationDegrees = 0))
      }
    }
  }
  var autoContrast by remember { mutableStateOf(false) }
  var selectedScript by remember { mutableStateOf(OcrPageExtractor.OcrScript.AUTO_HINDI_EN) }

  val previewContrastFilter =
    remember(autoContrast) {
      if (autoContrast) {
        val androidMatrix = OcrPageExtractor.buildAutoContrastColorMatrix()
        ColorFilter.colorMatrix(ColorMatrix(androidMatrix.array))
      } else {
        null
      }
    }

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Surface(
      shape = RoundedCornerShape(24.dp),
      color = MaterialTheme.colorScheme.surface,
      tonalElevation = 6.dp,
      modifier =
        Modifier.fillMaxWidth(0.94f)
          .widthIn(max = 640.dp)
          .heightIn(max = 720.dp)
          .testTag("pre_ocr_preview_dialog"),
    ) {
      Column(modifier = Modifier.fillMaxWidth()) {
        // Header
        Row(
          modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = stringResource(R.string.pre_ocr_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
          )
          IconButton(
            onClick = onDismiss,
            modifier = Modifier.testTag("pre_ocr_close_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Close,
              contentDescription = stringResource(android.R.string.cancel),
            )
          }
        }

        // Script + Auto Contrast controls
        Column(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            FilterChip(
              selected = selectedScript == OcrPageExtractor.OcrScript.AUTO_HINDI_EN,
              onClick = { selectedScript = OcrPageExtractor.OcrScript.AUTO_HINDI_EN },
              label = { Text(stringResource(R.string.ocr_script_auto_hindi_en), maxLines = 1) },
              modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pre_ocr_script_hindi_en"),
            )
            FilterChip(
              selected = selectedScript == OcrPageExtractor.OcrScript.ENGLISH_ONLY,
              onClick = { selectedScript = OcrPageExtractor.OcrScript.ENGLISH_ONLY },
              label = { Text(stringResource(R.string.ocr_script_english_only), maxLines = 1) },
              modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pre_ocr_script_en"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = stringResource(R.string.pre_ocr_auto_contrast),
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.Medium,
              modifier = Modifier.weight(1f).padding(end = 12.dp),
            )
            Switch(
              checked = autoContrast,
              onCheckedChange = { autoContrast = it },
              modifier = Modifier.testTag("pre_ocr_auto_contrast_switch"),
            )
          }
        }

        HorizontalDivider(modifier = Modifier.padding(top = 6.dp))

        // Page list
        LazyColumn(
          modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
          contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          itemsIndexed(
            items = pages,
            key = { _, item -> item.id },
          ) { idx, item ->
            PreOcrPageRow(
              pageNumber = idx + 1,
              item = item,
              canMoveUp = idx > 0,
              canMoveDown = idx < pages.lastIndex,
              colorFilter = previewContrastFilter,
              onRotate = {
                pages[idx] = item.copy(rotationDegrees = (item.rotationDegrees + 90) % 360)
              },
              onMoveUp = {
                if (idx > 0) {
                  val removed = pages.removeAt(idx)
                  pages.add(idx - 1, removed)
                }
              },
              onMoveDown = {
                if (idx < pages.lastIndex) {
                  val removed = pages.removeAt(idx)
                  pages.add(idx + 1, removed)
                }
              },
              onRemove = {
                pages.removeAt(idx)
                if (pages.isEmpty()) {
                  onDismiss()
                }
              },
            )
          }
        }

        HorizontalDivider()

        // Footer actions
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
          horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          TextButton(
            onClick = onDismiss,
            modifier = Modifier.heightIn(min = 48.dp).testTag("pre_ocr_cancel_button"),
          ) {
            Text(stringResource(android.R.string.cancel))
          }
          val pageCount = pages.size
          Button(
            enabled = pageCount > 0,
            onClick = {
              onConfirmImport(
                pages.map { PreOcrPageInput(uri = it.uri, rotationDegrees = it.rotationDegrees) },
                selectedScript,
                autoContrast,
              )
            },
            modifier = Modifier.heightIn(min = 48.dp).testTag("pre_ocr_import_button"),
          ) {
            Text(
              text =
                if (pageCount == 1) stringResource(R.string.pre_ocr_import_single_page)
                else stringResource(R.string.pre_ocr_import_pages, pageCount),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun PreOcrPageRow(
  pageNumber: Int,
  item: PreOcrPageItem,
  canMoveUp: Boolean,
  canMoveDown: Boolean,
  colorFilter: ColorFilter?,
  onRotate: () -> Unit,
  onMoveUp: () -> Unit,
  onMoveDown: () -> Unit,
  onRemove: () -> Unit,
) {
  val context = LocalContext.current
  var thumbnail by remember(item.uri) { mutableStateOf<Bitmap?>(null) }
  var loadFailed by remember(item.uri) { mutableStateOf(false) }

  LaunchedEffect(item.uri) {
    loadFailed = false
    val decoded =
      withContext(Dispatchers.IO) {
        runCatching {
          OcrPageExtractor.decodeDownscaledOrientedBitmap(
            context = context,
            uri = item.uri,
            maxDimPx = PREVIEW_THUMB_MAX_DIM_PX,
          )
        }.getOrNull()
      }
    if (decoded == null) {
      loadFailed = true
    } else {
      thumbnail = decoded
    }
  }

  DisposableEffect(item.uri) {
    onDispose {
      thumbnail?.takeIf { !it.isRecycled }?.recycle()
      thumbnail = null
    }
  }

  Surface(
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    modifier = Modifier.fillMaxWidth().testTag("pre_ocr_page_row_$pageNumber"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Box(
        contentAlignment = Alignment.Center,
        modifier =
          Modifier.size(width = 68.dp, height = 88.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
      ) {
        val bmp = thumbnail
        when {
          bmp != null && !bmp.isRecycled -> {
            Image(
              bitmap = bmp.asImageBitmap(),
              contentDescription = stringResource(R.string.pre_ocr_title) + " #$pageNumber",
              contentScale = ContentScale.Crop,
              colorFilter = colorFilter,
              modifier =
                Modifier.fillMaxSize()
                  .graphicsLayer { rotationZ = item.rotationDegrees.toFloat() },
            )
          }
          loadFailed -> {
            Text(
              text = "#$pageNumber",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          else -> {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
          }
        }
      }

      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
          text = "Page $pageNumber" + if (item.rotationDegrees != 0) " • ${item.rotationDegrees}°" else "",
          style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
          fontWeight = FontWeight.SemiBold,
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(2.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          IconButton(
            onClick = onRotate,
            modifier = Modifier.testTag("pre_ocr_rotate_$pageNumber"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.RotateRight,
              contentDescription = stringResource(R.string.pre_ocr_rotate),
            )
          }
          IconButton(
            onClick = onMoveUp,
            enabled = canMoveUp,
            modifier = Modifier.testTag("pre_ocr_move_up_$pageNumber"),
          ) {
            Icon(
              imageVector = Icons.Rounded.ArrowUpward,
              contentDescription = stringResource(R.string.pre_ocr_move_up),
            )
          }
          IconButton(
            onClick = onMoveDown,
            enabled = canMoveDown,
            modifier = Modifier.testTag("pre_ocr_move_down_$pageNumber"),
          ) {
            Icon(
              imageVector = Icons.Rounded.ArrowDownward,
              contentDescription = stringResource(R.string.pre_ocr_move_down),
            )
          }
          Spacer(modifier = Modifier.weight(1f))
          IconButton(
            onClick = onRemove,
            modifier = Modifier.testTag("pre_ocr_remove_$pageNumber"),
          ) {
            Icon(
              imageVector = Icons.Rounded.DeleteOutline,
              contentDescription = stringResource(R.string.pre_ocr_remove),
              tint = MaterialTheme.colorScheme.error,
            )
          }
        }
      }
    }
  }
}

private const val PREVIEW_THUMB_MAX_DIM_PX = 420
