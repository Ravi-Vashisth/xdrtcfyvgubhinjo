package com.example.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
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
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WorkspacePremium
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Share
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import com.example.BuildConfig
import com.example.R
import com.example.ReaderApplication
import com.example.SessionTraceLogger
import com.example.data.AppDatabase
import com.example.data.HindiVoiceEngine
import com.example.data.LibraryRepository
import com.example.data.PronunciationRuleEntity
import com.example.data.ReaderPreferences
import com.example.data.VoicePackManager
import com.example.data.VoicePackState
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.audio.SystemHindiVoiceStatus
import com.example.engine.speech.contract.VoiceProfile
import com.example.security.EntitlementUiState
import com.example.security.IntegrityAndBillingManager
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.Switch
import com.example.engine.text.ReadingStyle
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.LocalAppTheme
import com.example.ui.theme.ThemeState
import com.example.ui.voices.AllStudioVoicesSheet
import com.example.ui.voices.HindiVoiceEngineCard
import com.example.ui.voices.StudioVoiceDownloadBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPaywallScreen(
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
  billingManager: IntegrityAndBillingManager? = null,
  voicePackManager: VoicePackManager? = null,
  hindiVoiceEngine: HindiVoiceEngine = HindiVoiceEngine.SYSTEM_HI_IN,
  systemHindiVoiceStatus: SystemHindiVoiceStatus = SystemHindiVoiceStatus(),
  onSelectHindiVoiceEngine: (HindiVoiceEngine) -> Unit = {},
  onRefreshSystemHindiVoices: () -> Unit = {},
  selectedSpeakerId: Int? = null,
  previewingSpeakerId: Int? = null,
  activeBlendKey: String? = null,
  previewingBlendKey: String? = null,
  onSelectNarratorVoice: (Int?) -> Unit = {},
  onPreviewVoice: (Int) -> Unit = {},
  onSelectBlend: ((VoiceProfile) -> Unit)? = null,
  onPreviewBlend: ((VoiceProfile) -> Unit)? = null,
  onStopPreview: () -> Unit = {},
) {
  BackHandler(onBack = onNavigateBack)

  val context = LocalContext.current
  val themeState = LocalAppTheme.current
  val activity = remember(context) { context.findActivity() }
  val coroutineScope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }

  val manager = remember(context, billingManager) { billingManager ?: IntegrityAndBillingManager(context) }
  val voiceManager = remember(context, voicePackManager) { voicePackManager ?: VoicePackManager(context) }
  val repository =
    remember(context) {
      val db = AppDatabase.getInstance(context)
      LibraryRepository(
        documentDao = db.documentDao(),
        bookmarkDao = db.audioBookmarkDao(),
        pronunciationRuleDao = db.pronunciationRuleDao(),
        context = context.applicationContext,
      )
    }

  val entitlementState by manager.state.collectAsStateWithLifecycle()
  val isDevPreviewUnlocked = remember { com.example.security.EntitlementPolicy.isDevPreviewUnlocked() }
  val hasProAccess =
    remember(entitlementState.isPro, isDevPreviewUnlocked) {
      com.example.security.EntitlementPolicy.hasProAccess(entitlementState.isPro)
    }
  val studioVoiceState by voiceManager.state.collectAsStateWithLifecycle()
  val studioJustActivated by voiceManager.justActivated.collectAsStateWithLifecycle()
  val detectedSpeakers by voiceManager.detectedSpeakerCount.collectAsStateWithLifecycle()
  val rules by repository.allPronunciationRules.collectAsStateWithLifecycle(initialValue = emptyList())
  val readerPreferences =
    remember(context) {
      (context.applicationContext as? ReaderApplication)?.readerPreferences
        ?: ReaderPreferences(context.applicationContext)
    }
  val prefsOrNull by readerPreferences.prefsFlow.collectAsStateWithLifecycle(initialValue = null)
  var traceLogEnabled by remember { mutableStateOf(false) }
  var traceLogSizeBytes by remember { mutableStateOf(0L) }
  if (BuildConfig.DEBUG) {
    LaunchedEffect(prefsOrNull) {
      prefsOrNull?.let { loadedPrefs ->
        traceLogEnabled = loadedPrefs.sessionTraceEnabled
      }
    }
    LaunchedEffect(traceLogEnabled) {
      traceLogSizeBytes = withContext(Dispatchers.IO) { SessionTraceLogger.getLogSizeBytes(context) }
      while (traceLogEnabled) {
        delay(2_000L)
        traceLogSizeBytes = withContext(Dispatchers.IO) { SessionTraceLogger.getLogSizeBytes(context) }
      }
    }
  }

  var wordInput by remember { mutableStateOf("") }
  var soundInput by remember { mutableStateOf("") }
  var isRegexInput by remember { mutableStateOf(false) }
  var editingRule by remember { mutableStateOf<PronunciationRuleEntity?>(null) }
  var showLicensesDialog by remember { mutableStateOf(false) }
  var showAllVoicesSheet by remember { mutableStateOf(false) }
  var pendingProFeaturePrompt by remember { mutableStateOf<com.example.security.ProFeature?>(null) }
  val listState = androidx.compose.foundation.lazy.rememberLazyListState()

  if (showAllVoicesSheet) {
    val countForSheet = if (detectedSpeakers > 0) detectedSpeakers else KokoroVoiceCatalog.V1_VOICES.size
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
          snackbarHostState.showSnackbar(context.getString(R.string.voice_selected_feedback, label))
        }
      },
      onPreviewVoice = onPreviewVoice,
      selectedBlendKey = activeBlendKey,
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

  LaunchedEffect(manager) {
    manager.fetchOfferings()
  }

  LaunchedEffect(entitlementState.statusMessage) {
    val msg = entitlementState.statusMessage ?: return@LaunchedEffect
    snackbarHostState.showSnackbar(msg)
    manager.clearStatusMessage()
  }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      TopAppBar(
        title = {
          Text(
            text = stringResource(R.string.settings_title),
            style = MaterialTheme.typography.titleLarge,
          )
        },
        navigationIcon = {
          IconButton(
            onClick = onNavigateBack,
            modifier = Modifier.testTag("settings_back_button"),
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
        state = listState,
        modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        item(key = "studio_voice_banner") {
          StudioVoiceDownloadBanner(
            state = studioVoiceState,
            justActivated = studioJustActivated,
            onDownload = { voiceManager.startDownload() },
            onCancel = { voiceManager.cancelDownload() },
            onDismissActivated = { voiceManager.clearActivationNotice() },
          )
        }

        if (BuildConfig.DEBUG) {
          item(key = "diagnostics_log_card") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
              DiagnosticsLogCard(
                enabled = traceLogEnabled,
                logSizeBytes = traceLogSizeBytes,
                onToggle = { enable ->
                  traceLogEnabled = enable
                  SessionTraceLogger.setActiveVoicePackInfo(studioVoiceState, detectedSpeakers)
                  SessionTraceLogger.setEnabled(enable, context)
                  coroutineScope.launch {
                    readerPreferences.setSessionTraceEnabled(enable)
                    withContext(Dispatchers.IO) { SessionTraceLogger.flush() }
                    traceLogSizeBytes =
                      withContext(Dispatchers.IO) { SessionTraceLogger.getLogSizeBytes(context) }
                  }
                },
                onExport = {
                  coroutineScope.launch {
                    val ok = withContext(Dispatchers.IO) { SessionTraceLogger.shareLog(context) }
                    if (!ok) {
                      snackbarHostState.showSnackbar(
                        context.getString(R.string.diagnostics_log_export_failed),
                      )
                    }
                  }
                },
                onClear = {
                  coroutineScope.launch {
                    withContext(Dispatchers.IO) {
                      SessionTraceLogger.clear(context)
                      SessionTraceLogger.flush()
                    }
                    traceLogSizeBytes =
                      withContext(Dispatchers.IO) { SessionTraceLogger.getLogSizeBytes(context) }
                    snackbarHostState.showSnackbar(context.getString(R.string.diagnostics_log_cleared))
                  }
                },
              )
              OutlinedButton(
                onClick = {
                  runCatching {
                    context.startActivity(
                      Intent().setClassName(context, "com.example.voicelab.VoiceLabActivity"),
                    )
                  }
                },
                modifier = Modifier
                  .fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .testTag("settings_open_voice_lab_button"),
              ) {
                Text("Open Voice Lab (Debug)")
              }
            }
          }
        }

        item(key = "narration_voice_blends_card") {
          val speakerCountForUi =
            if (detectedSpeakers > 0) detectedSpeakers else KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT
          NarrationVoiceAndBlendsCard(
            studioReady = studioVoiceState is VoicePackState.Ready,
            numSpeakers = speakerCountForUi,
            selectedSpeakerId = selectedSpeakerId,
            activeBlendKey = activeBlendKey,
            hasBlendAction = onSelectBlend != null,
            onOpenVoicesSheet = { showAllVoicesSheet = true },
          )
        }

        item(key = "app_theme_card") {
          AppThemeSelectorCard(
            themeState = themeState,
            hasProAccess = hasProAccess,
            onRequestProFeature = { pendingProFeaturePrompt = it },
          )
        }

        item(key = "default_reading_style_card") {
          DefaultReadingStyleCard(
            themeState = themeState,
            hasProAccess = hasProAccess,
            onRequestProFeature = { pendingProFeaturePrompt = it },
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

        item(key = "simple_large_mode_card") {
          SimpleLargeModeCard(themeState = themeState)
        }

        item(key = "paywall_card") {
          PaywallCard(
            state = entitlementState,
            isDevPreviewUnlocked = isDevPreviewUnlocked,
            onBuyLifetime = { if (activity != null) manager.purchaseLifetime(activity) },
            onBuyAnnual = { if (activity != null) manager.purchaseAnnual(activity) },
            onRestore = { manager.restorePurchases() },
          )
        }

        item(key = "dictionary_editor") {
          PronunciationDictionaryEditor(
            word = wordInput,
            sound = soundInput,
            isRegex = isRegexInput,
            ruleCount = rules.size,
            hasProAccess = hasProAccess,
            onWordChange = { wordInput = it },
            onSoundChange = { soundInput = it },
            onToggleRegex = { isRegexInput = !isRegexInput },
            onAddRule = {
              val cleanWord = wordInput.trim()
              val cleanSound = soundInput.trim()
              if (cleanWord.isNotEmpty() && cleanSound.isNotEmpty()) {
                val isUpdating = rules.any { it.originalWord.equals(cleanWord, ignoreCase = true) }
                if (
                  com.example.security.EntitlementPolicy.canAddPronunciationRule(
                    existingRuleCount = rules.size,
                    hasPro = hasProAccess,
                    isUpdatingExisting = isUpdating,
                  )
                ) {
                  coroutineScope.launch {
                    repository.upsertPronunciationRule(
                      PronunciationRuleEntity(
                        originalWord = cleanWord,
                        replacementWord = cleanSound,
                        isRegex = isRegexInput,
                      ),
                    )
                    wordInput = ""
                    soundInput = ""
                    isRegexInput = false
                  }
                } else {
                  pendingProFeaturePrompt =
                    com.example.security.ProFeature.UNLIMITED_PRONUNCIATION_RULES
                }
              }
            },
          )
        }

        if (rules.isEmpty()) {
          item(key = "dictionary_empty") {
            Text(
              text = stringResource(R.string.dictionary_empty),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 4.dp),
            )
          }
        } else {
          items(rules, key = { it.id }) { rule ->
            PronunciationRuleRow(
              rule = rule,
              onEdit = { editingRule = rule },
              onDelete = {
                coroutineScope.launch { repository.deletePronunciationRule(rule.id) }
              },
            )
          }
        }

        item(key = "about_licenses") {
          HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
          if (isValidPrivacyPolicyUrl(PRIVACY_POLICY_URL)) {
            PrivacyPolicyButton(url = PRIVACY_POLICY_URL)
            Spacer(modifier = Modifier.height(10.dp))
          }
          OutlinedButton(
            onClick = { showLicensesDialog = true },
            modifier =
              Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("about_licenses_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Info,
              contentDescription = null,
              modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = stringResource(R.string.about_licenses_button))
          }
          Spacer(modifier = Modifier.height(20.dp))
        }
      }
    }
  }

  if (showLicensesDialog) {
    OpenSourceLicensesDialog(onDismiss = { showLicensesDialog = false })
  }

  val ruleToEdit = editingRule
  if (ruleToEdit != null) {
    var editWord by remember(ruleToEdit.id) { mutableStateOf(ruleToEdit.originalWord) }
    var editSound by remember(ruleToEdit.id) { mutableStateOf(ruleToEdit.replacementWord) }
    var editIsRegex by remember(ruleToEdit.id) { mutableStateOf(ruleToEdit.isRegex) }
    AlertDialog(
      onDismissRequest = { editingRule = null },
      title = { Text(text = "Edit pronunciation") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          OutlinedTextField(
            value = editWord,
            onValueChange = { editWord = it },
            singleLine = true,
            label = { Text(stringResource(R.string.dictionary_word_label)) },
            modifier = Modifier.fillMaxWidth().testTag("edit_rule_word_input"),
          )
          OutlinedTextField(
            value = editSound,
            onValueChange = { editSound = it },
            singleLine = true,
            label = { Text("Speak as") },
            modifier = Modifier.fillMaxWidth().testTag("edit_rule_sound_input"),
          )
          FilterChip(
            selected = editIsRegex,
            onClick = { editIsRegex = !editIsRegex },
            label = { Text(stringResource(R.string.dictionary_regex_label)) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("edit_rule_regex_chip"),
          )
        }
      },
      confirmButton = {
        Button(
          onClick = {
            val cleanWord = editWord.trim()
            val cleanSound = editSound.trim()
            if (cleanWord.isNotEmpty() && cleanSound.isNotEmpty()) {
              coroutineScope.launch {
                repository.upsertPronunciationRule(
                  ruleToEdit.copy(
                    originalWord = cleanWord,
                    replacementWord = cleanSound,
                    isRegex = editIsRegex,
                  ),
                )
              }
              editingRule = null
            }
          },
          enabled = editWord.isNotBlank() && editSound.isNotBlank(),
          modifier = Modifier.heightIn(min = 48.dp).testTag("edit_rule_save_button"),
        ) {
          Text(text = "Save")
        }
      },
      dismissButton = {
        TextButton(
          onClick = { editingRule = null },
          modifier = Modifier.heightIn(min = 48.dp).testTag("edit_rule_cancel_button"),
        ) {
          Text(text = "Cancel")
        }
      },
    )
  }

  val promptedFeature = pendingProFeaturePrompt
  if (promptedFeature != null) {
    com.example.ui.common.ProUpgradeDialog(
      feature = promptedFeature,
      onOpenPaywall = {
        coroutineScope.launch { listState.animateScrollToItem(if (BuildConfig.DEBUG) 6 else 5) }
      },
      onDismiss = { pendingProFeaturePrompt = null },
    )
  }
}

@Composable
private fun AppThemeSelectorCard(
  themeState: ThemeState,
  hasProAccess: Boolean,
  onRequestProFeature: (com.example.security.ProFeature) -> Unit,
) {
  val haptic = LocalHapticFeedback.current
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("settings_theme_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Palette,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(20.dp),
        )
        Text(
          text = stringResource(R.string.theme_palette_label),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                color =
                  if (isSelected) appTheme.accentColor
                  else appTheme.textColor.copy(alpha = 0.25f),
              ),
            modifier =
              Modifier.weight(1f)
                .heightIn(min = 52.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable {
                  haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                  if (isLocked) {
                    onRequestProFeature(com.example.security.ProFeature.EXTRA_THEMES)
                  } else {
                    themeState.setThemeMode(appTheme)
                  }
                }
                .testTag("settings_theme_swatch_${appTheme.name.lowercase()}"),
          ) {
            Box(
              contentAlignment = Alignment.Center,
              modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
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
  }
}

@Composable
private fun DefaultReadingStyleCard(
  themeState: ThemeState,
  hasProAccess: Boolean,
  onRequestProFeature: (com.example.security.ProFeature) -> Unit,
) {
  val selected = ReadingStyle.fromNameOrAuto(themeState.defaultReadingStyle)
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("settings_default_style_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        text = stringResource(R.string.default_reading_style_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = stringResource(R.string.default_reading_style_subtitle),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(ReadingStyle.entries, key = { it.name }) { style ->
          val isLocked =
            !com.example.security.EntitlementPolicy.canUseReadingStyle(style, hasProAccess)
          FilterChip(
            selected = selected == style,
            onClick = {
              if (isLocked) {
                onRequestProFeature(com.example.security.ProFeature.READING_STYLES)
              } else {
                themeState.updateDefaultReadingStyle(style.name)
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
                .testTag("settings_style_chip_${style.name.lowercase()}"),
          )
        }
      }
    }
  }
}

@Composable
private fun SimpleLargeModeCard(themeState: ThemeState) {
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("settings_simple_mode_card"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
        Text(
          text = stringResource(R.string.simple_large_mode_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
        Text(
          text = stringResource(R.string.simple_large_mode_subtitle),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Switch(
        checked = themeState.isSimpleMode,
        onCheckedChange = { themeState.setSimpleMode(it) },
        modifier = Modifier.testTag("settings_simple_mode_switch"),
      )
    }
  }
}

@Composable
private fun PaywallCard(
  state: EntitlementUiState,
  isDevPreviewUnlocked: Boolean,
  onBuyLifetime: () -> Unit,
  onBuyAnnual: () -> Unit,
  onRestore: () -> Unit,
) {
  Card(
    colors =
      CardDefaults.cardColors(
        containerColor =
          if (state.isPro) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
          } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
          },
      ),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
    shape = RoundedCornerShape(20.dp),
    modifier = Modifier.fillMaxWidth().testTag("pro_paywall_card"),
  ) {
    Column(
      modifier = Modifier.padding(18.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.WorkspacePremium,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(28.dp),
        )
        Column {
          Text(
            text =
              stringResource(
                if (state.isPro) R.string.pro_status_active else R.string.pro_status_free_title,
              ),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
          )
          Text(
            text =
              stringResource(
                if (state.isPro) {
                  R.string.pro_status_active_subtitle
                } else {
                  R.string.pro_status_free_subtitle
                },
              ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      if (!state.isPro) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Button(
            onClick = onBuyLifetime,
            enabled = state.isBillingConfigured && !state.isBusy,
            shape = RoundedCornerShape(14.dp),
            modifier =
              Modifier.weight(1f).heightIn(min = 54.dp).testTag("buy_lifetime_button"),
          ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
              Text(
                text = stringResource(R.string.pro_buy_lifetime),
                style = MaterialTheme.typography.labelLarge,
              )
              Text(
                text = state.lifetimePriceLabel,
                style = MaterialTheme.typography.labelSmall,
              )
            }
          }

          OutlinedButton(
            onClick = onBuyAnnual,
            enabled = state.isBillingConfigured && !state.isBusy,
            shape = RoundedCornerShape(14.dp),
            modifier =
              Modifier.weight(1f).heightIn(min = 54.dp).testTag("buy_annual_button"),
          ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
              Text(
                text = stringResource(R.string.pro_buy_annual),
                style = MaterialTheme.typography.labelLarge,
              )
              Text(
                text = state.annualPriceLabel,
                style = MaterialTheme.typography.labelSmall,
              )
            }
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          modifier = Modifier.weight(1f).padding(end = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.VerifiedUser,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(16.dp),
          )
          Text(
            text =
              stringResource(
                if (isDevPreviewUnlocked && !state.isPro) {
                  R.string.pro_preview_unlocked_status
                } else {
                  R.string.pro_offline_verified
                },
              ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }

        if (state.isBillingConfigured || state.isPro) {
          TextButton(
            onClick = onRestore,
            enabled = !state.isBusy,
            modifier = Modifier.heightIn(min = 48.dp).testTag("restore_purchases_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Restore,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(text = stringResource(R.string.pro_restore_purchases))
          }
        }
      }
    }
  }
}

@Composable
private fun PronunciationDictionaryEditor(
  word: String,
  sound: String,
  isRegex: Boolean,
  ruleCount: Int,
  hasProAccess: Boolean,
  onWordChange: (String) -> Unit,
  onSoundChange: (String) -> Unit,
  onToggleRegex: () -> Unit,
  onAddRule: () -> Unit,
) {
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.RecordVoiceOver,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(20.dp),
        )
        Text(
          text = stringResource(R.string.dictionary_section_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
      }

      Text(
        text = stringResource(R.string.dictionary_section_subtitle),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      if (!hasProAccess) {
        Text(
          text =
            stringResource(
              R.string.dictionary_free_limit_label,
              ruleCount,
              com.example.security.EntitlementPolicy.FREE_PRONUNCIATION_RULE_LIMIT,
            ),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.primary,
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OutlinedTextField(
          value = word,
          onValueChange = onWordChange,
          singleLine = true,
          label = { Text(stringResource(R.string.dictionary_word_label)) },
          modifier = Modifier.weight(1f).testTag("dictionary_word_input"),
        )
        OutlinedTextField(
          value = sound,
          onValueChange = onSoundChange,
          singleLine = true,
          label = { Text(stringResource(R.string.dictionary_sound_label)) },
          modifier = Modifier.weight(1f).testTag("dictionary_sound_input"),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        FilterChip(
          selected = isRegex,
          onClick = onToggleRegex,
          label = { Text(stringResource(R.string.dictionary_regex_label)) },
          modifier = Modifier.testTag("dictionary_regex_chip"),
        )

        Button(
          onClick = onAddRule,
          enabled = word.isNotBlank() && sound.isNotBlank(),
          modifier = Modifier.heightIn(min = 48.dp).testTag("add_pronunciation_rule_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Add,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.dictionary_add_rule))
        }
      }
    }
  }
}

@Composable
private fun PronunciationRuleRow(
  rule: PronunciationRuleEntity,
  onEdit: () -> Unit,
  onDelete: () -> Unit,
) {
  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(14.dp),
    modifier = Modifier.fillMaxWidth().testTag("pronunciation_rule_${rule.id}"),
  ) {
    Row(
      modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "${rule.originalWord} → ${rule.replacementWord}",
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.Medium,
        )
        if (rule.isRegex) {
          Text(
            text = stringResource(R.string.dictionary_regex_label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
        }
      }

      IconButton(
        onClick = onEdit,
        modifier = Modifier.testTag("edit_rule_${rule.id}"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Edit,
          contentDescription = "Edit pronunciation rule for ${rule.originalWord}",
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      IconButton(
        onClick = onDelete,
        modifier = Modifier.testTag("delete_rule_${rule.id}"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Delete,
          contentDescription = stringResource(R.string.cd_delete_rule, rule.originalWord),
          tint = MaterialTheme.colorScheme.error,
        )
      }
    }
  }
}

@Composable
internal fun DiagnosticsLogCard(
  enabled: Boolean,
  logSizeBytes: Long,
  onToggle: (Boolean) -> Unit,
  onExport: () -> Unit,
  onClear: () -> Unit,
) {
  val sizeText = SessionTraceLogger.formatSize(logSizeBytes)
  val statusText =
    when {
      enabled -> stringResource(R.string.diagnostics_log_status_recording, sizeText)
      logSizeBytes > 0L -> stringResource(R.string.diagnostics_log_status_saved, sizeText)
      else -> stringResource(R.string.diagnostics_log_status_off)
    }

  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("settings_diagnostics_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.BugReport,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(20.dp),
        )
        Text(
          text = stringResource(R.string.diagnostics_log_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
      }

      Text(
        text = stringResource(R.string.diagnostics_log_subtitle),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
          Text(
            text = stringResource(R.string.diagnostics_log_switch_label),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
          )
          Text(
            text = statusText,
            style = MaterialTheme.typography.labelMedium,
            color =
              if (enabled) MaterialTheme.colorScheme.primary
              else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("settings_trace_log_size"),
          )
        }
        Switch(
          checked = enabled,
          onCheckedChange = onToggle,
          modifier = Modifier.testTag("settings_trace_log_switch"),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        OutlinedButton(
          onClick = onExport,
          enabled = logSizeBytes > 0L,
          modifier =
            Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_export_log_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Share,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.diagnostics_log_export), maxLines = 1)
        }
        TextButton(
          onClick = onClear,
          enabled = enabled || logSizeBytes > 0L,
          modifier = Modifier.heightIn(min = 48.dp).testTag("settings_clear_log_button"),
        ) {
          Text(text = stringResource(R.string.diagnostics_log_clear))
        }
      }
    }
  }
}

@Composable
private fun NarrationVoiceAndBlendsCard(
  studioReady: Boolean,
  numSpeakers: Int,
  selectedSpeakerId: Int?,
  activeBlendKey: String?,
  hasBlendAction: Boolean,
  onOpenVoicesSheet: () -> Unit,
) {
  val activeBlend = remember(activeBlendKey) { KokoroVoiceCatalog.blendByKey(activeBlendKey) }
  val activeVoiceLabel =
    remember(activeBlend, selectedSpeakerId, numSpeakers) {
      when {
        activeBlend != null -> activeBlend.displayName
        selectedSpeakerId != null -> KokoroVoiceCatalog.displayLabelFor(selectedSpeakerId, numSpeakers)
        else -> KokoroVoiceCatalog.displayLabelFor(KokoroVoiceCatalog.DEFAULT_ENGLISH_SPEAKER_ID, numSpeakers)
      }
    }
  val curatedCount =
    remember(numSpeakers, hasBlendAction) {
      KokoroVoiceCatalog.curatedTotalCount(numSpeakers, includeBlends = hasBlendAction)
    }

  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    shape = RoundedCornerShape(16.dp),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier.fillMaxWidth().testTag("settings_narration_voice_blends_card"),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.RecordVoiceOver,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.settings_voice_blends_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text =
              if (studioReady) {
                stringResource(R.string.settings_voice_blends_subtitle)
              } else {
                stringResource(R.string.settings_voice_blends_not_installed)
              },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      if (studioReady) {
        Surface(
          color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
          shape = RoundedCornerShape(10.dp),
        ) {
          Text(
            text = stringResource(R.string.settings_voice_blends_current, activeVoiceLabel),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
          )
        }
        Button(
          onClick = onOpenVoicesSheet,
          modifier =
            Modifier.fillMaxWidth()
              .heightIn(min = 48.dp)
              .testTag("settings_open_voices_blends_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.RecordVoiceOver,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(text = stringResource(R.string.settings_voice_blends_open_button, curatedCount))
        }
      }
    }
  }
}

internal const val PRIVACY_POLICY_URL = ""

internal fun isValidPrivacyPolicyUrl(url: String): Boolean {
  val trimmed = url.trim()
  if (!trimmed.startsWith("https://")) return false
  if (trimmed.any { it.isWhitespace() }) return false
  val hostAndPath = trimmed.removePrefix("https://")
  val host = hostAndPath.substringBefore('/').substringBefore('?').substringBefore('#')
  return host.isNotEmpty() && '.' in host && !host.startsWith('.') && !host.endsWith('.')
}

@Composable
internal fun PrivacyPolicyButton(url: String, modifier: Modifier = Modifier) {
  val context = LocalContext.current
  val trimmed = url.trim()
  if (!isValidPrivacyPolicyUrl(trimmed)) return
  OutlinedButton(
    onClick = {
      runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
          if (context.findActivity() == null) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
        }
        context.startActivity(intent)
      }
    },
    modifier = modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("privacy_policy_button"),
  ) {
    Icon(
      imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
      contentDescription = null,
      modifier = Modifier.size(20.dp),
    )
    Spacer(modifier = Modifier.width(8.dp))
    Text(text = stringResource(R.string.about_privacy_policy_button))
  }
}

private tailrec fun Context.findActivity(): Activity? =
  when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
  }
