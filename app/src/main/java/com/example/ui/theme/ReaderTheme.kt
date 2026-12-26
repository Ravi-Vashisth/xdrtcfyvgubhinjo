package com.example.ui.theme

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.core.view.WindowCompat

enum class ReaderFontFamily(
  val storageKey: String,
  val label: String,
  val optionalFontResName: String? = null,
) {
  SANS("SANS", "Sans"),
  SERIF("SERIF", "Serif"),
  MONO("MONO", "Mono"),
  OPEN_DYSLEXIC("OPEN_DYSLEXIC", "OpenDyslexic", optionalFontResName = "open_dyslexic"),
  LEXEND("LEXEND", "Lexend", optionalFontResName = "lexend"),
  ATKINSON_HYPERLEGIBLE("ATKINSON_HYPERLEGIBLE", "Atkinson", optionalFontResName = "atkinson_hyperlegible"),
  ;

  @SuppressLint("DiscouragedApi")
  fun resolveOptionalResId(context: Context): Int {
    val resName = optionalFontResName ?: return 0
    return runCatching {
      context.resources.getIdentifier(resName, "font", context.packageName)
    }.getOrDefault(0)
  }

  fun isAvailable(context: Context): Boolean =
    optionalFontResName == null || resolveOptionalResId(context) != 0

  fun toComposeFontFamily(context: Context): FontFamily =
    when (this) {
      SANS -> FontFamily.SansSerif
      SERIF -> FontFamily.Serif
      MONO -> FontFamily.Monospace
      OPEN_DYSLEXIC,
      LEXEND,
      ATKINSON_HYPERLEGIBLE,
      -> {
        val resId = resolveOptionalResId(context)
        if (resId != 0) {
          runCatching { FontFamily(Font(resId)) }.getOrDefault(FontFamily.SansSerif)
        } else {
          FontFamily.SansSerif
        }
      }
    }

  companion object {
    fun fromStorageKey(raw: String?): ReaderFontFamily =
      entries.firstOrNull { it.storageKey.equals(raw, ignoreCase = true) } ?: SANS

    fun availableEntries(context: Context): List<ReaderFontFamily> =
      entries.filter { it.isAvailable(context) }
  }
}

enum class ReaderMargin(
  val storageKey: String,
  val label: String,
  val horizontalPaddingDp: Int,
  val maxWidthDp: Int,
) {
  NARROW("NARROW", "Narrow", horizontalPaddingDp = 10, maxWidthDp = 800),
  NORMAL("NORMAL", "Normal", horizontalPaddingDp = 20, maxWidthDp = 680),
  WIDE("WIDE", "Wide", horizontalPaddingDp = 36, maxWidthDp = 560),
  ;

  companion object {
    fun fromStorageKey(raw: String?): ReaderMargin =
      entries.firstOrNull { it.storageKey.equals(raw, ignoreCase = true) } ?: NORMAL
  }
}

enum class VoiceEqPreset(
  val storageKey: String,
  val label: String,
) {
  NATURAL("NATURAL", "Natural"),
  WARM("WARM", "Warm"),
  CLEAR_VOICE("CLEAR_VOICE", "Clear Voice"),
  ;

  /**
   * Computes a gentle target band level (in millibels) for an Android [android.media.audiofx.Equalizer]
   * center frequency in Hz, clamped cleanly to `[minMb, maxMb]`.
   */
  fun targetBandLevelMb(centerFreqHz: Int, minMb: Short, maxMb: Short): Short {
    // Max boost capped at +150 mB (+1.5 dB) to fit cleanly inside the -1.5 dBFS PCM headroom.
    val rawMb =
      when (this) {
        NATURAL -> 0
        WARM ->
          when {
            centerFreqHz <= 250 -> 120
            centerFreqHz <= 600 -> 60
            centerFreqHz <= 2_000 -> 0
            centerFreqHz <= 5_000 -> -140
            else -> -280
          }
        CLEAR_VOICE ->
          when {
            centerFreqHz <= 180 -> -260
            centerFreqHz <= 600 -> -100
            centerFreqHz <= 3_500 -> 150
            else -> 40
          }
      }
    return rawMb.coerceIn(minMb.toInt(), maxMb.toInt()).toShort()
  }

  companion object {
    fun fromStorageKey(raw: String?): VoiceEqPreset =
      entries.firstOrNull { it.storageKey.equals(raw, ignoreCase = true) } ?: NATURAL
  }
}

enum class AmbienceMode(
  val storageKey: String,
  val label: String,
) {
  OFF("OFF", "Off"),
  BROWN_NOISE("BROWN_NOISE", "Brown Noise"),
  LIGHT_RAIN("LIGHT_RAIN", "Light Rain"),
  ;

  companion object {
    fun fromStorageKey(raw: String?): AmbienceMode =
      entries.firstOrNull { it.storageKey.equals(raw, ignoreCase = true) } ?: OFF
  }
}

enum class AppThemeMode(
  val label: String,
  val isDark: Boolean,
  val backgroundColor: Color,
  val textColor: Color,
  val surfaceColor: Color,
  val surfaceVariantColor: Color,
  val accentColor: Color,
  val shelfWoodColor: Color,
  val shelfHighlightColor: Color,
) {
  OBSIDIAN(
    label = "Obsidian",
    isDark = true,
    backgroundColor = ObsidianBackground,
    textColor = ObsidianText,
    surfaceColor = ObsidianSurface,
    surfaceVariantColor = ObsidianSurfaceVariant,
    accentColor = ObsidianAccent,
    shelfWoodColor = ObsidianShelfWood,
    shelfHighlightColor = ObsidianShelfHighlight,
  ),
  WARM_PARCHMENT(
    label = "Parchment",
    isDark = false,
    backgroundColor = ParchmentBackground,
    textColor = ParchmentText,
    surfaceColor = ParchmentSurface,
    surfaceVariantColor = ParchmentSurfaceVariant,
    accentColor = ParchmentAccent,
    shelfWoodColor = ParchmentShelfWood,
    shelfHighlightColor = ParchmentShelfHighlight,
  ),
  NORDIC_SLATE(
    label = "Slate",
    isDark = true,
    backgroundColor = SlateBackground,
    textColor = SlateText,
    surfaceColor = SlateSurface,
    surfaceVariantColor = SlateSurfaceVariant,
    accentColor = SlateAccent,
    shelfWoodColor = SlateShelfWood,
    shelfHighlightColor = SlateShelfHighlight,
  ),
  PAPER_WHITE(
    label = "Paper White",
    isDark = false,
    backgroundColor = PaperWhiteBackground,
    textColor = PaperWhiteText,
    surfaceColor = PaperWhiteSurface,
    surfaceVariantColor = PaperWhiteSurfaceVariant,
    accentColor = PaperWhiteAccent,
    shelfWoodColor = PaperWhiteShelfWood,
    shelfHighlightColor = PaperWhiteShelfHighlight,
  ),
}

@Stable
class ThemeState(
  initialMode: AppThemeMode = AppThemeMode.OBSIDIAN,
  initialSimpleMode: Boolean = false,
  initialFontScale: Float = 1.0f,
  initialLineSpacing: String = "NORMAL",
  initialDefaultReadingStyle: String = "AUTO",
  initialFontFamily: ReaderFontFamily = ReaderFontFamily.SANS,
  initialKeepScreenOn: Boolean = false,
  initialReaderMargin: ReaderMargin = ReaderMargin.NORMAL,
  initialVoiceEqPreset: VoiceEqPreset = VoiceEqPreset.NATURAL,
  initialAmbienceMode: AmbienceMode = AmbienceMode.OFF,
  initialAmbienceVolume: Float = 0.10f,
  initialShakeToExtendSleep: Boolean = false,
  private val onPersistThemeMode: ((AppThemeMode) -> Unit)? = null,
  private val onPersistSimpleMode: ((Boolean) -> Unit)? = null,
  private val onPersistFontScale: ((Float) -> Unit)? = null,
  private val onPersistLineSpacing: ((String) -> Unit)? = null,
  private val onPersistDefaultReadingStyle: ((String) -> Unit)? = null,
  private val onPersistFontFamily: ((ReaderFontFamily) -> Unit)? = null,
  private val onPersistKeepScreenOn: ((Boolean) -> Unit)? = null,
  private val onPersistReaderMargin: ((ReaderMargin) -> Unit)? = null,
  private val onPersistVoiceEqPreset: ((VoiceEqPreset) -> Unit)? = null,
  private val onPersistAmbienceMode: ((AmbienceMode) -> Unit)? = null,
  private val onPersistAmbienceVolume: ((Float) -> Unit)? = null,
  private val onPersistShakeToExtendSleep: ((Boolean) -> Unit)? = null,
) {
  var mode by mutableStateOf(initialMode)
    private set

  var isSimpleMode by mutableStateOf(initialSimpleMode)
    private set

  var fontScale by mutableFloatStateOf(initialFontScale.coerceIn(0.85f, 1.35f))
    private set

  var lineSpacing by mutableStateOf(initialLineSpacing)
    private set

  var defaultReadingStyle by mutableStateOf(initialDefaultReadingStyle)
    private set

  var fontFamily by mutableStateOf(initialFontFamily)
    private set

  var keepScreenOn by mutableStateOf(initialKeepScreenOn)
    private set

  var readerMargin by mutableStateOf(initialReaderMargin)
    private set

  var voiceEqPreset by mutableStateOf(initialVoiceEqPreset)
    private set

  var ambienceMode by mutableStateOf(initialAmbienceMode)
    private set

  var ambienceVolume by mutableFloatStateOf(initialAmbienceVolume.coerceIn(0f, 0.25f))
    private set

  var shakeToExtendSleep by mutableStateOf(initialShakeToExtendSleep)
    private set

  fun applyPersisted(
    newMode: AppThemeMode,
    newSimpleMode: Boolean,
    newFontScale: Float,
    newLineSpacing: String,
    newDefaultReadingStyle: String,
    newFontFamily: ReaderFontFamily = ReaderFontFamily.SANS,
    newKeepScreenOn: Boolean = false,
    newReaderMargin: ReaderMargin = ReaderMargin.NORMAL,
    newVoiceEqPreset: VoiceEqPreset = VoiceEqPreset.NATURAL,
    newAmbienceMode: AmbienceMode = AmbienceMode.OFF,
    newAmbienceVolume: Float = 0.10f,
    newShakeToExtendSleep: Boolean = false,
  ) {
    mode = newMode
    isSimpleMode = newSimpleMode
    fontScale = newFontScale.coerceIn(0.85f, 1.35f)
    lineSpacing = newLineSpacing
    defaultReadingStyle = newDefaultReadingStyle
    fontFamily = newFontFamily
    keepScreenOn = newKeepScreenOn
    readerMargin = newReaderMargin
    voiceEqPreset = newVoiceEqPreset
    ambienceMode = newAmbienceMode
    ambienceVolume = newAmbienceVolume.coerceIn(0f, 0.25f)
    shakeToExtendSleep = newShakeToExtendSleep
  }

  fun setThemeMode(newMode: AppThemeMode) {
    mode = newMode
    onPersistThemeMode?.invoke(newMode)
  }

  fun toggleSimpleMode() {
    val next = !isSimpleMode
    isSimpleMode = next
    onPersistSimpleMode?.invoke(next)
  }

  @JvmName("updateSimpleMode")
  fun setSimpleMode(enabled: Boolean) {
    isSimpleMode = enabled
    onPersistSimpleMode?.invoke(enabled)
  }

  fun updateFontScale(scale: Float) {
    val clamped = scale.coerceIn(0.85f, 1.35f)
    fontScale = clamped
    onPersistFontScale?.invoke(clamped)
  }

  fun updateLineSpacing(spacing: String) {
    lineSpacing = spacing
    onPersistLineSpacing?.invoke(spacing)
  }

  fun updateDefaultReadingStyle(styleName: String) {
    defaultReadingStyle = styleName
    onPersistDefaultReadingStyle?.invoke(styleName)
  }

  fun updateFontFamily(newFamily: ReaderFontFamily) {
    fontFamily = newFamily
    onPersistFontFamily?.invoke(newFamily)
  }

  fun updateKeepScreenOn(enabled: Boolean) {
    keepScreenOn = enabled
    onPersistKeepScreenOn?.invoke(enabled)
  }

  fun updateReaderMargin(margin: ReaderMargin) {
    readerMargin = margin
    onPersistReaderMargin?.invoke(margin)
  }

  fun updateVoiceEqPreset(preset: VoiceEqPreset) {
    voiceEqPreset = preset
    onPersistVoiceEqPreset?.invoke(preset)
  }

  fun updateAmbienceMode(mode: AmbienceMode) {
    ambienceMode = mode
    onPersistAmbienceMode?.invoke(mode)
  }

  fun updateAmbienceVolume(volume: Float) {
    val clamped = volume.coerceIn(0f, 0.25f)
    ambienceVolume = clamped
    onPersistAmbienceVolume?.invoke(clamped)
  }

  fun updateShakeToExtendSleep(enabled: Boolean) {
    shakeToExtendSleep = enabled
    onPersistShakeToExtendSleep?.invoke(enabled)
  }
}

val LocalAppTheme = compositionLocalOf { ThemeState() }

private val ObsidianColorScheme =
  darkColorScheme(
    primary = ObsidianAccent,
    onPrimary = ObsidianOnAccent,
    primaryContainer = ObsidianAccentContainer,
    onPrimaryContainer = ObsidianOnAccentContainer,
    secondary = ObsidianSecondary,
    onSecondary = ObsidianOnSecondary,
    background = ObsidianBackground,
    onBackground = ObsidianText,
    surface = ObsidianSurface,
    onSurface = ObsidianText,
    surfaceVariant = ObsidianSurfaceVariant,
    onSurfaceVariant = ObsidianMutedText,
    surfaceContainerLow = ObsidianSurfaceLow,
    surfaceContainer = ObsidianSurface,
    surfaceContainerHigh = ObsidianSurfaceVariant,
    surfaceContainerHighest = ObsidianSurfaceHighest,
    outline = ObsidianOutline,
    outlineVariant = ObsidianOutlineVariant,
  )

private val WarmParchmentColorScheme =
  lightColorScheme(
    primary = ParchmentAccent,
    onPrimary = ParchmentOnAccent,
    primaryContainer = ParchmentAccentContainer,
    onPrimaryContainer = ParchmentOnAccentContainer,
    secondary = ParchmentSecondary,
    onSecondary = ParchmentOnSecondary,
    background = ParchmentBackground,
    onBackground = ParchmentText,
    surface = ParchmentSurface,
    onSurface = ParchmentText,
    surfaceVariant = ParchmentSurfaceVariant,
    onSurfaceVariant = ParchmentMutedText,
    surfaceContainerLow = ParchmentSurfaceLow,
    surfaceContainer = ParchmentSurface,
    surfaceContainerHigh = ParchmentSurfaceHigh,
    surfaceContainerHighest = ParchmentSurfaceHighest,
    outline = ParchmentOutline,
    outlineVariant = ParchmentOutlineVariant,
  )

private val NordicSlateColorScheme =
  darkColorScheme(
    primary = SlateAccent,
    onPrimary = SlateOnAccent,
    primaryContainer = SlateAccentContainer,
    onPrimaryContainer = SlateOnAccentContainer,
    secondary = SlateMutedText,
    onSecondary = SlateOnSecondary,
    background = SlateBackground,
    onBackground = SlateText,
    surface = SlateSurface,
    onSurface = SlateText,
    surfaceVariant = SlateSurfaceVariant,
    onSurfaceVariant = SlateMutedText,
    surfaceContainerLow = SlateSurfaceLow,
    surfaceContainer = SlateSurface,
    surfaceContainerHigh = SlateSurfaceVariant,
    surfaceContainerHighest = SlateSurfaceHighest,
    outline = SlateOutline,
    outlineVariant = SlateOutlineVariant,
  )

private val PaperWhiteColorScheme =
  lightColorScheme(
    primary = PaperWhiteAccent,
    onPrimary = PaperWhiteOnAccent,
    primaryContainer = PaperWhiteAccentContainer,
    onPrimaryContainer = PaperWhiteOnAccentContainer,
    secondary = PaperWhiteMutedText,
    onSecondary = PaperWhiteOnAccent,
    background = PaperWhiteBackground,
    onBackground = PaperWhiteText,
    surface = PaperWhiteSurface,
    onSurface = PaperWhiteText,
    surfaceVariant = PaperWhiteSurfaceVariant,
    onSurfaceVariant = PaperWhiteMutedText,
    surfaceContainerLow = PaperWhiteBackground,
    surfaceContainer = PaperWhiteSurface,
    surfaceContainerHigh = PaperWhiteSurfaceVariant,
    surfaceContainerHighest = PaperWhiteSurfaceHighest,
    outline = PaperWhiteOutline,
    outlineVariant = PaperWhiteSurfaceHighest,
  )

private val LightHighContrastColorScheme =
  lightColorScheme(
    primary = HighContrastLightPrimary,
    onPrimary = HighContrastDarkInk,
    primaryContainer = HighContrastLightPrimaryContainer,
    onPrimaryContainer = HighContrastLightInk,
    secondary = HighContrastLightSecondary,
    onSecondary = HighContrastDarkInk,
    background = HighContrastLightBackground,
    onBackground = HighContrastLightInk,
    surface = HighContrastLightBackground,
    onSurface = HighContrastLightInk,
    surfaceVariant = ParchmentSurfaceVariant,
    onSurfaceVariant = HighContrastLightInk,
    surfaceContainerLow = HighContrastLightBackground,
    surfaceContainer = ParchmentSurfaceLow,
    surfaceContainerHigh = ParchmentSurfaceHigh,
    outline = HighContrastLightInk,
    outlineVariant = HighContrastLightInk,
  )

private val DarkHighContrastColorScheme =
  darkColorScheme(
    primary = HighContrastDarkPrimary,
    onPrimary = HighContrastLightInk,
    primaryContainer = HighContrastDarkPrimaryContainer,
    onPrimaryContainer = HighContrastDarkInk,
    secondary = HighContrastDarkSecondary,
    onSecondary = HighContrastLightInk,
    background = HighContrastDarkBackground,
    onBackground = HighContrastDarkInk,
    surface = HighContrastDarkBackground,
    onSurface = HighContrastDarkInk,
    surfaceVariant = HighContrastDarkSurfaceVariant,
    onSurfaceVariant = HighContrastDarkInk,
    surfaceContainerLow = HighContrastDarkBackground,
    surfaceContainer = HighContrastDarkSurfaceContainer,
    surfaceContainerHigh = ObsidianSurfaceVariant,
    outline = HighContrastDarkInk,
    outlineVariant = HighContrastDarkInk,
  )

@Composable
fun FolioVoiceTheme(
  @Suppress("UNUSED_PARAMETER") darkTheme: Boolean = isSystemInDarkTheme(),
  @Suppress("UNUSED_PARAMETER") dynamicColor: Boolean = false,
  highContrast: Boolean = false,
  themeState: ThemeState = remember { ThemeState() },
  content: @Composable () -> Unit,
) {
  val effectiveHighContrast = highContrast || themeState.isSimpleMode
  val colorScheme =
    when {
      effectiveHighContrast && themeState.mode.isDark -> DarkHighContrastColorScheme
      effectiveHighContrast -> LightHighContrastColorScheme
      themeState.mode == AppThemeMode.OBSIDIAN -> ObsidianColorScheme
      themeState.mode == AppThemeMode.WARM_PARCHMENT -> WarmParchmentColorScheme
      themeState.mode == AppThemeMode.NORDIC_SLATE -> NordicSlateColorScheme
      else -> PaperWhiteColorScheme
    }

  val view = LocalView.current
  val isLightTheme = !themeState.mode.isDark
  if (!view.isInEditMode) {
    SideEffect {
      val window = (view.context as? Activity)?.window ?: return@SideEffect
      val controller = WindowCompat.getInsetsController(window, view)
      controller.isAppearanceLightStatusBars = isLightTheme
      controller.isAppearanceLightNavigationBars = isLightTheme
    }
  }

  CompositionLocalProvider(LocalAppTheme provides themeState) {
    MaterialTheme(colorScheme = colorScheme, typography = Typography, content = content)
  }
}

@Composable
fun ReaderTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  dynamicColor: Boolean = false,
  highContrast: Boolean = false,
  themeState: ThemeState = remember { ThemeState() },
  content: @Composable () -> Unit,
) {
  FolioVoiceTheme(
    darkTheme = darkTheme,
    dynamicColor = dynamicColor,
    highContrast = highContrast,
    themeState = themeState,
    content = content,
  )
}
