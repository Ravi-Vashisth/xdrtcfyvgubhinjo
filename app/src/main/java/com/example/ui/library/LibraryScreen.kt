package com.example.ui.library

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.DocumentFileType
import com.example.data.DocumentSummary
import com.example.engine.text.OcrPageExtractor
import com.example.ui.common.bouncyClickable
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.FolioVoiceTheme
import com.example.ui.theme.LocalAppTheme
import java.net.URI
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt

@Immutable
data class MiniPlayerState(
  val title: String,
  val currentSentenceText: String,
  val isPlaying: Boolean,
  val isBuffering: Boolean,
  val progressFraction: Float,
  val onPlayPause: () -> Unit,
  val onOpenReader: () -> Unit,
)

private enum class LibraryFilter(val labelRes: Int) {
  ALL(R.string.filter_all),
  PDFS(R.string.filter_pdfs),
  EPUBS(R.string.filter_epubs),
  WEB(R.string.filter_web),
  SCANS(R.string.filter_scans),
}

@Composable
fun LibraryScreen(
  viewModel: LibraryViewModel,
  onOpenDocument: (DocumentSummary) -> Unit,
  onCameraScanRequested: () -> Unit,
  modifier: Modifier = Modifier,
  miniPlayerState: MiniPlayerState? = null,
  dailyListeningSeconds: Int = 0,
  streakDays: Int = 0,
  onOpenStats: () -> Unit = {},
  onOpenVoicePacks: () -> Unit = {},
  onOpenSettings: () -> Unit = {},
  onImportImageUris: ((List<Uri>) -> Unit)? = null,
  onImportImagePages: ((List<PreOcrPageInput>, OcrPageExtractor.OcrScript, Boolean) -> Unit)? = null,
  externalPreOcrUris: List<Uri>? = null,
  onConsumeExternalPreOcrUris: () -> Unit = {},
  onDismissPreOcrDialog: () -> Unit = {},
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val currentThemeState = LocalAppTheme.current
  var pendingPreOcrUris by remember { mutableStateOf<List<Uri>?>(null) }

  LaunchedEffect(externalPreOcrUris) {
    if (!externalPreOcrUris.isNullOrEmpty()) {
      pendingPreOcrUris = externalPreOcrUris
      onConsumeExternalPreOcrUris()
    }
  }

  FolioVoiceTheme(
    dynamicColor = false,
    highContrast = currentThemeState.isSimpleMode,
    themeState = currentThemeState,
  ) {
    LibraryContent(
      uiState = uiState.copy(isSimpleMode = currentThemeState.isSimpleMode),
      miniPlayerState = miniPlayerState,
      dailyListeningSeconds = dailyListeningSeconds,
      streakDays = streakDays,
      onOpenStats = onOpenStats,
      onToggleSimpleMode = {
        currentThemeState.toggleSimpleMode()
        viewModel.setSimpleMode(currentThemeState.isSimpleMode)
      },
      onOpenDocument = { doc ->
        viewModel.onOpenDocument(doc.id)
        onOpenDocument(doc)
      },
      onDeleteDocument = viewModel::onDeleteDocument,
      onImportPdfUris = { uris -> viewModel.onImportDocumentUris(uris, DocumentFileType.PDF) },
      onImportEpubUris = { uris -> viewModel.onImportDocumentUris(uris, DocumentFileType.EPUB) },
      onImportImageUris = { uris ->
        if (uris.size >= 2) {
          pendingPreOcrUris = uris
        } else if (onImportImageUris != null) {
          onImportImageUris(uris)
        } else {
          viewModel.onImportImageUris(uris)
        }
      },
      onImportWebUrl = viewModel::onImportWebArticle,
      onCancelActiveImport = viewModel::onCancelActiveImport,
      onConfirmScannedPdfOcr = viewModel::onConfirmScannedPdfOcr,
      onCancelScannedPdfPrompt = viewModel::onCancelScannedPdfPrompt,
      onCameraScanRequested = onCameraScanRequested,
      onOpenVoicePacks = onOpenVoicePacks,
      onOpenSettings = onOpenSettings,
      onClearStatusMessage = viewModel::clearStatusMessage,
      modifier = modifier,
    )

    val preOcrUris = pendingPreOcrUris
    if (!preOcrUris.isNullOrEmpty()) {
      PreOcrPreviewDialog(
        initialUris = preOcrUris,
        onDismiss = {
          pendingPreOcrUris = null
          onDismissPreOcrDialog()
        },
        onConfirmImport = { pages, script, autoContrast ->
          pendingPreOcrUris = null
          if (onImportImagePages != null) {
            onImportImagePages(pages, script, autoContrast)
          } else {
            viewModel.onImportImagePages(
              pages = pages,
              script = script,
              autoContrast = autoContrast,
            )
          }
        },
      )
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryContent(
  uiState: LibraryUiState,
  miniPlayerState: MiniPlayerState?,
  dailyListeningSeconds: Int,
  streakDays: Int,
  onOpenStats: () -> Unit,
  onToggleSimpleMode: () -> Unit,
  onOpenDocument: (DocumentSummary) -> Unit,
  onDeleteDocument: (Long) -> Unit,
  onImportPdfUris: (List<Uri>) -> Unit,
  onImportEpubUris: (List<Uri>) -> Unit,
  onImportImageUris: (List<Uri>) -> Unit,
  onImportWebUrl: (String) -> Unit,
  onCancelActiveImport: () -> Unit,
  onConfirmScannedPdfOcr: (Boolean) -> Unit,
  onCancelScannedPdfPrompt: () -> Unit,
  onCameraScanRequested: () -> Unit,
  onOpenVoicePacks: () -> Unit,
  onOpenSettings: () -> Unit,
  onClearStatusMessage: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val snackbarHostState = remember { SnackbarHostState() }
  val haptic = LocalHapticFeedback.current
  val themeMode = LocalAppTheme.current.mode

  var isFabExpanded by remember { mutableStateOf(false) }
  var showWebUrlDialog by remember { mutableStateOf(false) }
  var webUrlInput by remember { mutableStateOf("") }
  var searchQuery by remember { mutableStateOf("") }
  var selectedFilter by remember { mutableStateOf(LibraryFilter.ALL) }
  var isShelfView by remember { mutableStateOf(false) }
  var pendingDeleteDoc by remember { mutableStateOf<DocumentSummary?>(null) }

  val pdfPickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
      if (uris.isNotEmpty()) onImportPdfUris(uris)
    }

  val epubPickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
      if (uris.isNotEmpty()) onImportEpubUris(uris)
    }

  val imagePickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(maxItems = 20)) { uris ->
      if (uris.isNotEmpty()) onImportImageUris(uris)
    }

  LaunchedEffect(uiState.statusMessage) {
    val msg = uiState.statusMessage ?: return@LaunchedEffect
    snackbarHostState.showSnackbar(msg)
    onClearStatusMessage()
  }

  val filteredDocuments =
    remember(uiState.documents, searchQuery, selectedFilter) {
      uiState.documents.filter { doc ->
        val matchesFilter =
          when (selectedFilter) {
            LibraryFilter.ALL -> true
            LibraryFilter.PDFS -> doc.fileType == DocumentFileType.PDF
            LibraryFilter.EPUBS -> doc.fileType == DocumentFileType.EPUB
            LibraryFilter.WEB -> doc.fileType == DocumentFileType.WEB
            LibraryFilter.SCANS -> doc.fileType == DocumentFileType.OCR
          }
        val matchesQuery =
          searchQuery.isBlank() || doc.title.contains(searchQuery.trim(), ignoreCase = true)
        matchesFilter && matchesQuery
      }
    }

  val heroDocument =
    remember(uiState.documents, searchQuery, selectedFilter) {
      if (searchQuery.isBlank() && selectedFilter == LibraryFilter.ALL) {
        uiState.documents.firstOrNull { it.lastReadIndex > 0 } ?: uiState.documents.firstOrNull()
      } else {
        null
      }
    }

  val listItems =
    remember(filteredDocuments, heroDocument) {
      if (heroDocument != null) {
        filteredDocuments.filterNot { it.id == heroDocument.id }
      } else {
        filteredDocuments
      }
    }

  val bottomContentPadding = if (miniPlayerState != null) 180.dp else 104.dp

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      TopAppBar(
        title = {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = stringResource(R.string.library_title),
              style =
                if (uiState.isSimpleMode) MaterialTheme.typography.headlineSmall
                else MaterialTheme.typography.titleLarge,
              fontWeight = FontWeight.Bold,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f, fill = false),
            )
            val streakLabel =
              when {
                dailyListeningSeconds >= 60 && streakDays > 1 ->
                  stringResource(R.string.listening_streak_with_days, dailyListeningSeconds / 60, streakDays)
                dailyListeningSeconds >= 60 ->
                  stringResource(R.string.listening_streak_badge, dailyListeningSeconds / 60)
                dailyListeningSeconds in 1..59 ->
                  stringResource(R.string.listening_streak_under_min)
                streakDays > 0 ->
                  stringResource(R.string.listening_streak_days_idle, streakDays)
                else ->
                  stringResource(R.string.listening_streak_badge, 0)
              }
            val openStatsDescription = stringResource(R.string.cd_open_reading_stats)
            Box(
              contentAlignment = Alignment.Center,
              modifier =
                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                  .clip(RoundedCornerShape(999.dp))
                  .clickable(
                    role = Role.Button,
                    onClickLabel = openStatsDescription,
                    onClick = {
                      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                      onOpenStats()
                    },
                  )
                  .semantics { contentDescription = openStatsDescription }
                  .testTag("listening_streak_pill"),
            ) {
              Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
              ) {
                Text(
                  text = streakLabel,
                  style = MaterialTheme.typography.labelSmall,
                  fontWeight = FontWeight.SemiBold,
                  color = MaterialTheme.colorScheme.onPrimaryContainer,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
              }
            }
          }
        },
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
          ),
        actions = {
          IconButton(
            onClick = {
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              isShelfView = !isShelfView
            },
            modifier = Modifier.testTag("library_view_toggle_button"),
          ) {
            Icon(
              imageVector =
                if (isShelfView) Icons.AutoMirrored.Rounded.ViewList
                else Icons.Outlined.GridView,
              contentDescription =
                stringResource(
                  if (isShelfView) R.string.cd_switch_to_list_view
                  else R.string.cd_switch_to_shelf_view,
                ),
            )
          }
          IconButton(
            onClick = onOpenVoicePacks,
            modifier = Modifier.testTag("open_voice_packs_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.GraphicEq,
              contentDescription = stringResource(R.string.cd_voice_packs),
            )
          }
          IconButton(
            onClick = onOpenSettings,
            modifier = Modifier.testTag("open_settings_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Settings,
              contentDescription = stringResource(R.string.cd_settings),
            )
          }
          IconButton(
            onClick = {
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              onToggleSimpleMode()
            },
            modifier = Modifier.testTag("simple_mode_toggle"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Contrast,
              contentDescription = stringResource(R.string.cd_simple_mode_toggle),
              tint =
                if (uiState.isSimpleMode) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
      )
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(modifier = Modifier.widthIn(max = 720.dp).fillMaxSize()) {
        SearchAndFilterSection(
          searchQuery = searchQuery,
          onSearchQueryChange = { searchQuery = it },
          selectedFilter = selectedFilter,
          onSelectFilter = { selectedFilter = it },
        )

        AnimatedVisibility(
          visible = uiState.isImporting || uiState.importProgressMessage != null,
          enter = fadeIn() + expandVertically(),
          exit = fadeOut() + shrinkVertically(),
        ) {
          ImportProgressBanner(
            message = uiState.importProgressMessage ?: stringResource(R.string.importing_document),
            onCancel = onCancelActiveImport,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
          )
        }

        if (uiState.documents.isEmpty() && !uiState.isLoading) {
          EmptyLibraryState(
            modifier = Modifier.fillMaxSize().padding(bottom = 80.dp),
          )
        } else if (filteredDocuments.isEmpty() && !uiState.isLoading) {
          NoMatchingBooksState(
            onClearFilters = {
              searchQuery = ""
              selectedFilter = LibraryFilter.ALL
            },
            modifier = Modifier.fillMaxSize().padding(bottom = 80.dp),
          )
        } else {
          AnimatedContent(
            targetState = isShelfView,
            transitionSpec = {
              fadeIn(animationSpec = tween(220)) togetherWith fadeOut(animationSpec = tween(180))
            },
            label = "library_view_mode",
            modifier = Modifier.weight(1f).fillMaxWidth(),
          ) { shelfMode ->
            if (shelfMode) {
              BookshelfGridView(
                heroDocument = heroDocument,
                documents = filteredDocuments,
                themeMode = themeMode,
                bottomPadding = bottomContentPadding,
                onOpenDocument = onOpenDocument,
                onRequestDelete = { pendingDeleteDoc = it },
              )
            } else {
              LibraryListView(
                heroDocument = heroDocument,
                documents = listItems,
                isSimpleMode = uiState.isSimpleMode,
                bottomPadding = bottomContentPadding,
                onOpenDocument = onOpenDocument,
                onRequestDelete = { pendingDeleteDoc = it },
              )
            }
          }
        }
      }

      Column(
        modifier =
          Modifier.align(Alignment.BottomCenter)
            .widthIn(max = 640.dp)
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        if (miniPlayerState != null) {
          FloatingMiniPlayer(state = miniPlayerState)
        }

        ImportExpandableFab(
          expanded = isFabExpanded,
          onToggle = { isFabExpanded = !isFabExpanded },
          onImportPdf = {
            isFabExpanded = false
            pdfPickerLauncher.launch(arrayOf("application/pdf", "text/plain"))
          },
          onImportEpub = {
            isFabExpanded = false
            epubPickerLauncher.launch(arrayOf("application/epub+zip", "application/octet-stream", "text/plain"))
          },
          onCameraScan = {
            isFabExpanded = false
            onCameraScanRequested()
          },
          onImportImages = {
            isFabExpanded = false
            imagePickerLauncher.launch(
              PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
          },
          onPasteWeb = {
            isFabExpanded = false
            showWebUrlDialog = true
          },
        )
      }
    }
  }

  if (showWebUrlDialog) {
    AlertDialog(
      onDismissRequest = { showWebUrlDialog = false },
      title = { Text(stringResource(R.string.paste_web_title)) },
      text = {
        OutlinedTextField(
          value = webUrlInput,
          onValueChange = { webUrlInput = it },
          singleLine = true,
          placeholder = { Text(stringResource(R.string.paste_web_hint)) },
          modifier = Modifier.fillMaxWidth().testTag("web_url_input"),
        )
      },
      confirmButton = {
        TextButton(
          onClick = {
            onImportWebUrl(webUrlInput)
            webUrlInput = ""
            showWebUrlDialog = false
          },
          modifier = Modifier.heightIn(min = 48.dp).testTag("confirm_web_import_button"),
        ) {
          Text(stringResource(R.string.import_action_confirm))
        }
      },
      dismissButton = {
        TextButton(
          onClick = { showWebUrlDialog = false },
          modifier = Modifier.heightIn(min = 48.dp),
        ) {
          Text(stringResource(android.R.string.cancel))
        }
      },
    )
  }

  uiState.pendingScannedPdfPrompt?.let { prompt ->
    AlertDialog(
      onDismissRequest = onCancelScannedPdfPrompt,
      title = { Text(stringResource(R.string.scanned_pdf_dialog_title)) },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text(
            text =
              stringResource(
                R.string.scanned_pdf_dialog_body,
                prompt.title,
                prompt.scannedPageCount,
                prompt.totalPageCount,
                formatOcrEstimate(prompt.scannedPageCount),
              ),
            style = MaterialTheme.typography.bodyMedium,
          )
          Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Button(
              onClick = { onConfirmScannedPdfOcr(false) },
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .testTag("scanned_pdf_scan_all_button"),
            ) {
              Text(stringResource(R.string.scanned_pdf_scan_all))
            }
            androidx.compose.material3.OutlinedButton(
              onClick = { onConfirmScannedPdfOcr(true) },
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .testTag("scanned_pdf_first_50_button"),
            ) {
              Text(stringResource(R.string.scanned_pdf_scan_first_50))
            }
            TextButton(
              onClick = onCancelScannedPdfPrompt,
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .testTag("scanned_pdf_cancel_button"),
            ) {
              Text(stringResource(android.R.string.cancel))
            }
          }
        }
      },
      confirmButton = {},
    )
  }

  pendingDeleteDoc?.let { docToDelete ->
    AlertDialog(
      onDismissRequest = { pendingDeleteDoc = null },
      title = { Text(stringResource(R.string.delete_book_dialog_title)) },
      text = {
        Text(
          text = stringResource(R.string.delete_book_dialog_body, docToDelete.title),
          style = MaterialTheme.typography.bodyMedium,
        )
      },
      confirmButton = {
        TextButton(
          onClick = {
            onDeleteDocument(docToDelete.id)
            pendingDeleteDoc = null
          },
          modifier = Modifier.heightIn(min = 48.dp).testTag("confirm_shelf_delete_button"),
        ) {
          Text(
            text = stringResource(R.string.delete_book_confirm),
            color = MaterialTheme.colorScheme.error,
          )
        }
      },
      dismissButton = {
        TextButton(
          onClick = { pendingDeleteDoc = null },
          modifier = Modifier.heightIn(min = 48.dp),
        ) {
          Text(stringResource(android.R.string.cancel))
        }
      },
    )
  }
}

@Composable
private fun SearchAndFilterSection(
  searchQuery: String,
  onSearchQueryChange: (String) -> Unit,
  selectedFilter: LibraryFilter,
  onSelectFilter: (LibraryFilter) -> Unit,
) {
  Column(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    OutlinedTextField(
      value = searchQuery,
      onValueChange = onSearchQueryChange,
      singleLine = true,
      placeholder = {
        Text(
          text = stringResource(R.string.search_library_placeholder),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      },
      leadingIcon = {
        Icon(
          imageVector = Icons.Rounded.Search,
          contentDescription = null,
        )
      },
      trailingIcon = {
        if (searchQuery.isNotEmpty()) {
          IconButton(onClick = { onSearchQueryChange("") }) {
            Icon(
              imageVector = Icons.Rounded.Clear,
              contentDescription = "Clear search",
            )
          }
        }
      },
      shape = RoundedCornerShape(16.dp),
      modifier = Modifier.fillMaxWidth().testTag("library_search_input"),
    )

    LazyRow(
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.fillMaxWidth(),
    ) {
      items(LibraryFilter.entries, key = { it.name }) { filter ->
        FilterChip(
          selected = selectedFilter == filter,
          onClick = { onSelectFilter(filter) },
          label = { Text(text = stringResource(filter.labelRes)) },
          modifier = Modifier.testTag("filter_chip_${filter.name.lowercase()}"),
        )
      }
    }
  }
}

@Composable
private fun LibraryListView(
  heroDocument: DocumentSummary?,
  documents: List<DocumentSummary>,
  isSimpleMode: Boolean,
  bottomPadding: androidx.compose.ui.unit.Dp,
  onOpenDocument: (DocumentSummary) -> Unit,
  onRequestDelete: (DocumentSummary) -> Unit,
) {
  LazyColumn(
    modifier = Modifier.fillMaxSize().testTag("library_list"),
    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (heroDocument != null) {
      item(key = "hero_${heroDocument.id}") {
        HeroContinueCard(
          document = heroDocument,
          onResume = { onOpenDocument(heroDocument) },
        )
      }
    }

    items(
      items = documents,
      key = { it.id },
      contentType = { it.fileType },
    ) { doc ->
      if (isSimpleMode) {
        SimpleDocumentCard(
          document = doc,
          onOpen = { onOpenDocument(doc) },
        )
      } else {
        LibraryDocumentCard(
          document = doc,
          onOpen = { onOpenDocument(doc) },
          onRequestDelete = { onRequestDelete(doc) },
        )
      }
    }
  }
}

@Composable
private fun BookshelfGridView(
  heroDocument: DocumentSummary?,
  documents: List<DocumentSummary>,
  themeMode: AppThemeMode,
  bottomPadding: androidx.compose.ui.unit.Dp,
  onOpenDocument: (DocumentSummary) -> Unit,
  onRequestDelete: (DocumentSummary) -> Unit,
) {
  LazyVerticalGrid(
    columns = GridCells.Adaptive(minSize = 140.dp),
    modifier = Modifier.fillMaxSize().testTag("library_bookshelf_grid"),
    contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 8.dp, bottom = bottomPadding),
    horizontalArrangement = Arrangement.spacedBy(0.dp),
    verticalArrangement = Arrangement.spacedBy(20.dp),
  ) {
    if (heroDocument != null) {
      item(
        key = "shelf_hero_${heroDocument.id}",
        span = { GridItemSpan(maxLineSpan) },
      ) {
        Box(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
          HeroContinueCard(
            document = heroDocument,
            onResume = { onOpenDocument(heroDocument) },
          )
        }
      }
    }

    items(
      items = documents,
      key = { "shelf_${it.id}" },
    ) { doc ->
      BookshelfBookCell(
        document = doc,
        themeMode = themeMode,
        onOpen = { onOpenDocument(doc) },
        onRequestDelete = { onRequestDelete(doc) },
      )
    }
  }
}

@Composable
private fun BookshelfBookCell(
  document: DocumentSummary,
  themeMode: AppThemeMode,
  onOpen: () -> Unit,
  onRequestDelete: () -> Unit,
) {
  val progressFraction = computeProgressFraction(document)
  val progressPercent = (progressFraction * 100).roundToInt().coerceIn(0, 100)
  val estMinutes = estimateTotalMinutes(document)
  val coverColor = remember(document.id, document.fileType) { bookCoverColor(document) }
  val sourceSubtitle = formatShelfAuthorOrSource(document)

  Column(
    modifier = Modifier.fillMaxWidth().testTag("shelf_book_card_${document.id}"),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Box(
      modifier =
        Modifier.fillMaxWidth()
          .padding(horizontal = 14.dp)
          .bouncyClickable(
            pressedScale = 0.94f,
            role = Role.Button,
            onClick = onOpen,
          ),
    ) {
      Surface(
        shape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 10.dp, bottomEnd = 10.dp),
        color = coverColor,
        shadowElevation = 8.dp,
        modifier =
          Modifier.fillMaxWidth()
            .aspectRatio(1f / 1.4f)
            .clip(
              RoundedCornerShape(
                topStart = 4.dp,
                bottomStart = 4.dp,
                topEnd = 10.dp,
                bottomEnd = 10.dp,
              ),
            ),
      ) {
        Box(
          modifier =
            Modifier.fillMaxSize().drawBehind {
              // Subtle cover sheen
              drawRect(
                brush =
                  Brush.verticalGradient(
                    colors =
                      listOf(
                        Color.White.copy(alpha = 0.10f),
                        Color.Transparent,
                        Color.Black.copy(alpha = 0.24f),
                      ),
                  ),
              )

              // Realistic spine crease effect across the left ~11% of the book
              val spineWidthPx = size.width * 0.11f
              drawRect(
                brush =
                  Brush.horizontalGradient(
                    colorStops =
                      arrayOf(
                        0.00f to Color.Black.copy(alpha = 0.44f),
                        0.45f to Color.Black.copy(alpha = 0.20f),
                        0.78f to Color.White.copy(alpha = 0.16f),
                        1.00f to Color.Transparent,
                      ),
                    startX = 0f,
                    endX = spineWidthPx,
                  ),
                topLeft = Offset.Zero,
                size = Size(spineWidthPx, size.height),
              )

              // Crisp stitched spine crease line
              val creaseX = size.width * 0.095f
              drawLine(
                color = Color.Black.copy(alpha = 0.35f),
                start = Offset(creaseX, 0f),
                end = Offset(creaseX, size.height),
                strokeWidth = 1.2.dp.toPx(),
              )

              // Subtle embossed inner frame border
              val marginPx = 10.dp.toPx()
              val leftFramePx = spineWidthPx + 4.dp.toPx()
              drawRect(
                color = Color(0xFFFFE6B8).copy(alpha = 0.22f),
                topLeft = Offset(leftFramePx, marginPx),
                size =
                  Size(
                    (size.width - leftFramePx - marginPx).coerceAtLeast(1f),
                    (size.height - marginPx * 2f).coerceAtLeast(1f),
                  ),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 0.8.dp.toPx()),
              )
            },
        ) {
          Column(
            modifier =
              Modifier.fillMaxSize()
                .padding(start = 24.dp, end = 4.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Surface(
                shape = RoundedCornerShape(6.dp),
                color = Color.Black.copy(alpha = 0.28f),
                border = BorderStroke(0.5.dp, Color(0xFFFFE6B8).copy(alpha = 0.32f)),
              ) {
                Text(
                  text = document.fileType.name,
                  style = MaterialTheme.typography.labelSmall,
                  fontWeight = FontWeight.Bold,
                  color = Color(0xFFFAF3E6),
                  modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
              }
              var shelfMenuExpanded by remember { mutableStateOf(false) }
              Box {
                IconButton(
                  onClick = { shelfMenuExpanded = true },
                  modifier = Modifier.testTag("shelf_menu_document_${document.id}"),
                ) {
                  Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.cd_document_options, document.title),
                    tint = Color(0xFFFAF3E6).copy(alpha = 0.85f),
                    modifier = Modifier.size(18.dp),
                  )
                }
                DropdownMenu(
                  expanded = shelfMenuExpanded,
                  onDismissRequest = { shelfMenuExpanded = false },
                ) {
                  DropdownMenuItem(
                    text = { Text(stringResource(R.string.document_menu_open)) },
                    onClick = {
                      shelfMenuExpanded = false
                      onOpen()
                    },
                  )
                  DropdownMenuItem(
                    text = {
                      Text(
                        text = stringResource(R.string.document_menu_delete),
                        color = MaterialTheme.colorScheme.error,
                      )
                    },
                    onClick = {
                      shelfMenuExpanded = false
                      onRequestDelete()
                    },
                    modifier = Modifier.testTag("shelf_delete_document_${document.id}"),
                  )
                }
              }
            }

            Text(
              text = document.title,
              fontFamily = FontFamily.Serif,
              fontWeight = FontWeight.Bold,
              fontSize = 15.sp,
              lineHeight = 20.sp,
              color = Color(0xFFFDF8EE),
              textAlign = TextAlign.Start,
              maxLines = 4,
              overflow = TextOverflow.Ellipsis,
              style =
                MaterialTheme.typography.titleMedium.copy(
                  shadow =
                    Shadow(
                      color = Color.Black.copy(alpha = 0.55f),
                      offset = Offset(0f, 2f),
                      blurRadius = 3f,
                    ),
                ),
            )

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
              Text(
                text = sourceSubtitle,
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFE7DEC9).copy(alpha = 0.84f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text = stringResource(R.string.est_duration, estMinutes),
                style =
                  MaterialTheme.typography.labelSmall.copy(
                    fontFeatureSettings = "tnum",
                  ),
                color = Color(0xFFFFD89B),
                maxLines = 1,
              )
            }
          }
        }
      }

      // Fabric-style ribbon bookmark hanging from the bottom edge showing % read
      ProgressBookmarkRibbon(
        percent = progressPercent,
        ribbonColor =
          if (progressPercent > 0) Color(0xFFA93226)
          else Color(0xFF5D6D7E),
        modifier =
          Modifier.align(Alignment.BottomEnd)
            .padding(end = 14.dp)
            .offset(y = 11.dp)
            .zIndex(2f),
      )
    }

    // Horizontal Shelf Ledge underneath each book cell so rows look like continuous shelves
    ShelfLedgeBar(
      themeMode = themeMode,
      modifier = Modifier.fillMaxWidth().zIndex(1f),
    )
  }
}

@Composable
private fun ProgressBookmarkRibbon(
  percent: Int,
  ribbonColor: Color,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier = modifier.widthIn(min = 34.dp).heightIn(min = 30.dp),
    contentAlignment = Alignment.TopCenter,
  ) {
    Canvas(modifier = Modifier.matchParentSize()) {
      val notchDepth = 7.dp.toPx()
      val path =
        Path().apply {
          moveTo(0f, 0f)
          lineTo(size.width, 0f)
          lineTo(size.width, size.height)
          lineTo(size.width / 2f, size.height - notchDepth)
          lineTo(0f, size.height)
          close()
        }
      drawPath(path = path, color = ribbonColor)

      // Subtle fabric fold / gold trim along top seam
      drawLine(
        color = Color.Black.copy(alpha = 0.25f),
        start = Offset(0f, 1.dp.toPx()),
        end = Offset(size.width, 1.dp.toPx()),
        strokeWidth = 1.5.dp.toPx(),
      )
    }
    Text(
      text = "$percent%",
      style =
        MaterialTheme.typography.labelSmall.copy(
          fontFeatureSettings = "tnum",
          fontWeight = FontWeight.Bold,
        ),
      fontSize = 10.sp,
      maxLines = 1,
      color = Color(0xFFFFF8EE),
      modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 9.dp),
    )
  }
}

@Composable
private fun ShelfLedgeBar(
  themeMode: AppThemeMode,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier =
      modifier.height(20.dp).drawBehind {
        val plankHeightPx = 12.dp.toPx()
        val bevelHeightPx = 3.dp.toPx()
        val shadowHeightPx = size.height - plankHeightPx

        // Top shelf lip / bevel where books rest
        drawRect(
          brush =
            Brush.verticalGradient(
              colors =
                listOf(
                  themeMode.shelfHighlightColor,
                  themeMode.shelfWoodColor,
                ),
              startY = 0f,
              endY = bevelHeightPx,
            ),
          topLeft = Offset.Zero,
          size = Size(size.width, bevelHeightPx),
        )

        // Front edge of shelf plank (walnut wood / brushed matte slate)
        drawRect(
          color = themeMode.shelfWoodColor,
          topLeft = Offset(0f, bevelHeightPx),
          size = Size(size.width, (plankHeightPx - bevelHeightPx).coerceAtLeast(1f)),
        )

        // Subtle grain / brushed metal texture lines
        drawLine(
          color = themeMode.shelfHighlightColor.copy(alpha = 0.45f),
          start = Offset(0f, bevelHeightPx + 3.dp.toPx()),
          end = Offset(size.width, bevelHeightPx + 3.dp.toPx()),
          strokeWidth = 0.8.dp.toPx(),
        )
        drawLine(
          color = Color.Black.copy(alpha = 0.25f),
          start = Offset(0f, plankHeightPx - 1.dp.toPx()),
          end = Offset(size.width, plankHeightPx - 1.dp.toPx()),
          strokeWidth = 1.dp.toPx(),
        )

        // Soft cast shadow underneath shelf plank
        drawRect(
          brush =
            Brush.verticalGradient(
              colors =
                listOf(
                  Color.Black.copy(alpha = if (themeMode.isDark) 0.45f else 0.22f),
                  Color.Transparent,
                ),
              startY = plankHeightPx,
              endY = plankHeightPx + shadowHeightPx,
            ),
          topLeft = Offset(0f, plankHeightPx),
          size = Size(size.width, shadowHeightPx.coerceAtLeast(1f)),
        )
      },
  )
}

@Composable
private fun HeroContinueCard(
  document: DocumentSummary,
  onResume: () -> Unit,
) {
  val progressFraction = computeProgressFraction(document)
  val remainingMin = estimateRemainingMinutes(document)
  val totalMin = estimateTotalMinutes(document)

  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
    shape = RoundedCornerShape(22.dp),
    modifier = Modifier.fillMaxWidth().testTag("hero_continue_card"),
  ) {
    Column(
      modifier = Modifier.padding(18.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(
          shape = RoundedCornerShape(999.dp),
          color = MaterialTheme.colorScheme.primaryContainer,
        ) {
          Text(
            text = stringResource(R.string.continue_listening_badge),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
          )
        }
        Text(
          text = stringResource(R.string.min_left, remainingMin),
          style = MaterialTheme.typography.labelMedium,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.primary,
        )
      }

      Text(
        text = document.title,
        style = MaterialTheme.typography.titleLarge,
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Bold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )

      LinearProgressIndicator(
        progress = { progressFraction },
        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp)),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text =
            "${document.fileType.name} • ${stringResource(R.string.est_duration, totalMin)}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
          onClick = onResume,
          shape = RoundedCornerShape(14.dp),
          modifier =
            Modifier.heightIn(min = 48.dp)
              .testTag("hero_resume_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.PlayArrow,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.resume_listening_button))
        }
      }
    }
  }
}

@Composable
private fun LibraryDocumentCard(
  document: DocumentSummary,
  onOpen: () -> Unit,
  onRequestDelete: () -> Unit,
) {
  val progressFraction = computeProgressFraction(document)
  val progressPercent = (progressFraction * 100).roundToInt()
  val estMinutes = estimateTotalMinutes(document)
  var menuExpanded by remember { mutableStateOf(false) }

  Card(
    onClick = onOpen,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("document_card_${document.id}"),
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
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.size(40.dp),
          ) {
            Box(contentAlignment = Alignment.Center) {
              Icon(
                imageVector = fileTypeIcon(document.fileType),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(22.dp),
              )
            }
          }

          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = document.title,
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              text =
                "${document.fileType.name} • ${stringResource(R.string.est_duration, estMinutes)} • ${stringResource(R.string.last_opened_label, formatDate(document.lastReadTimestamp))}",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }

        Box {
          IconButton(
            onClick = { menuExpanded = true },
            modifier = Modifier.testTag("document_menu_${document.id}"),
          ) {
            Icon(
              imageVector = Icons.Rounded.MoreVert,
              contentDescription = stringResource(R.string.cd_document_options, document.title),
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
          ) {
            DropdownMenuItem(
              text = { Text(stringResource(R.string.document_menu_open)) },
              onClick = {
                menuExpanded = false
                onOpen()
              },
              modifier = Modifier.testTag("document_menu_open_${document.id}"),
            )
            DropdownMenuItem(
              text = {
                Text(
                  text = stringResource(R.string.document_menu_delete),
                  color = MaterialTheme.colorScheme.error,
                )
              },
              onClick = {
                menuExpanded = false
                onRequestDelete()
              },
              modifier = Modifier.testTag("delete_document_${document.id}"),
            )
          }
        }
      }

      LinearProgressIndicator(
        progress = { progressFraction },
        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(999.dp)),
      )

      Text(
        text = stringResource(R.string.progress_percent_label, progressPercent),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
      )
    }
  }
}

@Composable
private fun SimpleDocumentCard(
  document: DocumentSummary,
  onOpen: () -> Unit,
) {
  val estMinutes = estimateTotalMinutes(document)
  Card(
    onClick = onOpen,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    border = BorderStroke(2.dp, MaterialTheme.colorScheme.outline),
    shape = RoundedCornerShape(18.dp),
    modifier =
      Modifier.fillMaxWidth()
        .defaultMinSize(minHeight = 92.dp)
        .testTag("simple_document_card_${document.id}"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Icon(
        imageVector = Icons.Rounded.PlayArrow,
        contentDescription = stringResource(R.string.cd_play_document, document.title),
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(38.dp),
      )

      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = document.title,
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = "${document.fileType.name} • ${stringResource(R.string.est_duration, estMinutes)}",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun FloatingMiniPlayer(state: MiniPlayerState) {
  Surface(
    onClick = state.onOpenReader,
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
    tonalElevation = 6.dp,
    shadowElevation = 6.dp,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
    modifier = Modifier.fillMaxWidth().testTag("mini_player_surface"),
  ) {
    Column {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.now_playing_badge),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = state.title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (state.currentSentenceText.isNotBlank()) {
            Text(
              text = state.currentSentenceText,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }

        IconButton(
          onClick = state.onPlayPause,
          modifier = Modifier.testTag("mini_play_pause_button"),
        ) {
          if (state.isBuffering) {
            CircularProgressIndicator(
              strokeWidth = 2.dp,
              modifier = Modifier.size(22.dp),
            )
          } else {
            Icon(
              imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
              contentDescription =
                stringResource(if (state.isPlaying) R.string.cd_pause else R.string.cd_play),
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(28.dp),
            )
          }
        }
      }

      LinearProgressIndicator(
        progress = { state.progressFraction.coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth().height(3.dp),
      )
    }
  }
}

@Composable
private fun ImportExpandableFab(
  expanded: Boolean,
  onToggle: () -> Unit,
  onImportPdf: () -> Unit,
  onImportEpub: () -> Unit,
  onCameraScan: () -> Unit,
  onImportImages: () -> Unit,
  onPasteWeb: () -> Unit,
) {
  Column(
    horizontalAlignment = Alignment.End,
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    AnimatedVisibility(
      visible = expanded,
      enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
      exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom),
    ) {
      Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        FabMenuItem(
          label = stringResource(R.string.import_pdf),
          icon = Icons.Rounded.PictureAsPdf,
          tag = "import_pdf_action",
          onClick = onImportPdf,
        )
        FabMenuItem(
          label = stringResource(R.string.import_epub),
          icon = Icons.AutoMirrored.Rounded.MenuBook,
          tag = "import_epub_action",
          onClick = onImportEpub,
        )
        FabMenuItem(
          label = stringResource(R.string.camera_scan),
          icon = Icons.Rounded.CameraAlt,
          tag = "camera_scan_action",
          onClick = onCameraScan,
        )
        FabMenuItem(
          label = stringResource(R.string.import_images),
          icon = Icons.Rounded.PhotoLibrary,
          tag = "import_images_action",
          onClick = onImportImages,
        )
        FabMenuItem(
          label = stringResource(R.string.paste_web_article),
          icon = Icons.Rounded.Language,
          tag = "paste_web_action",
          onClick = onPasteWeb,
        )
      }
    }

    FloatingActionButton(
      onClick = onToggle,
      modifier = Modifier.testTag("library_import_fab"),
    ) {
      Icon(
        imageVector = if (expanded) Icons.Rounded.Close else Icons.Rounded.Add,
        contentDescription =
          stringResource(
            if (expanded) R.string.cd_close_import_menu else R.string.cd_import_menu,
          ),
      )
    }
  }
}

@Composable
private fun FabMenuItem(
  label: String,
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  tag: String,
  onClick: () -> Unit,
) {
  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Surface(
      shape = RoundedCornerShape(10.dp),
      color = MaterialTheme.colorScheme.surfaceContainerHigh,
      tonalElevation = 2.dp,
      modifier = Modifier.shadow(2.dp, RoundedCornerShape(10.dp)),
    ) {
      Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
      )
    }

    SmallFloatingActionButton(
      onClick = onClick,
      modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).testTag(tag),
    ) {
      Icon(imageVector = icon, contentDescription = label)
    }
  }
}

@Composable
private fun ImportProgressBanner(
  message: String,
  onCancel: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(14.dp),
    color = MaterialTheme.colorScheme.secondaryContainer,
    modifier = modifier.fillMaxWidth().testTag("import_progress_banner"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      CircularProgressIndicator(
        strokeWidth = 2.dp,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.size(18.dp),
      )
      Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      TextButton(
        onClick = onCancel,
        modifier = Modifier.heightIn(min = 48.dp).testTag("cancel_import_button"),
      ) {
        Text(text = stringResource(R.string.cancel_import_button))
      }
    }
  }
}

@Composable
private fun NoMatchingBooksState(
  onClearFilters: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier.padding(horizontal = 32.dp).testTag("no_matching_books_state"),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    Icon(
      imageVector = Icons.Rounded.Search,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.size(48.dp),
    )
    Spacer(modifier = Modifier.height(12.dp))
    Text(
      text = stringResource(R.string.no_matching_books_title),
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.SemiBold,
      textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.height(6.dp))
    Text(
      text = stringResource(R.string.no_matching_books_subtitle),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.height(14.dp))
    TextButton(
      onClick = onClearFilters,
      modifier = Modifier.heightIn(min = 48.dp).testTag("clear_library_filters_button"),
    ) {
      Text(text = stringResource(R.string.clear_filters_button))
    }
  }
}

@Composable
private fun EmptyLibraryState(modifier: Modifier = Modifier) {
  Column(
    modifier = modifier.padding(horizontal = 32.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    Icon(
      imageVector = Icons.Rounded.AutoStories,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.primary,
      modifier = Modifier.size(56.dp),
    )
    Spacer(modifier = Modifier.height(14.dp))
    Text(
      text = stringResource(R.string.library_empty_title),
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.SemiBold,
      textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.height(6.dp))
    Text(
      text = stringResource(R.string.library_empty_subtitle),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
  }
}

private fun fileTypeIcon(type: DocumentFileType) =
  when (type) {
    DocumentFileType.PDF -> Icons.Rounded.PictureAsPdf
    DocumentFileType.EPUB -> Icons.AutoMirrored.Rounded.MenuBook
    DocumentFileType.WEB -> Icons.Rounded.Language
    DocumentFileType.OCR -> Icons.Rounded.CameraAlt
    DocumentFileType.NOTE -> Icons.Rounded.AutoStories
  }

private fun computeProgressFraction(doc: DocumentSummary): Float =
  if (doc.totalSentences > 0) {
    (doc.lastReadIndex.toFloat() / doc.totalSentences.toFloat()).coerceIn(0f, 1f)
  } else {
    0f
  }

private fun estimateTotalMinutes(doc: DocumentSummary): Int =
  com.example.ui.stats.ReadingStatsCalculator.estimateTotalMinutes(doc)

private fun estimateRemainingMinutes(doc: DocumentSummary): Int =
  com.example.ui.stats.ReadingStatsCalculator.estimateRemainingMinutes(doc)

private fun formatOcrEstimate(scannedPages: Int): String =
  if (scannedPages < 60) {
    "${scannedPages} sec"
  } else {
    val mins = (scannedPages / 60f).roundToInt().coerceAtLeast(1)
    "$mins min"
  }

@Composable
private fun formatShelfAuthorOrSource(doc: DocumentSummary): String {
  if (doc.fileType == DocumentFileType.NOTE) return stringResource(R.string.shelf_source_note)
  if (doc.fileType == DocumentFileType.OCR) return stringResource(R.string.shelf_source_scanned)
  if (doc.fileType == DocumentFileType.WEB) {
    val host =
      remember(doc.sourceUri) {
        runCatching {
          URI(doc.sourceUri).host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
        }.getOrNull()
      }
    return host ?: stringResource(R.string.shelf_source_web)
  }
  return remember(doc.lastReadTimestamp) { formatDate(doc.lastReadTimestamp) }
}

private fun bookCoverColor(doc: DocumentSummary): Color {
  val clothPalette =
    listOf(
      Color(0xFF4B2828), // Burgundy cloth
      Color(0xFF213C38), // Forest bottle green
      Color(0xFF24344D), // Midnight navy linen
      Color(0xFF5A3D28), // Saddle leather
      Color(0xFF3E2D47), // Deep plum cloth
      Color(0xFF2B434B), // Petrol slate
    )
  val seed = ((doc.id.toInt() * 31) + doc.fileType.ordinal).let { if (it < 0) -it else it }
  return clothPalette[seed % clothPalette.size]
}

private fun formatDate(timestamp: Long): String =
  DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(timestamp))
