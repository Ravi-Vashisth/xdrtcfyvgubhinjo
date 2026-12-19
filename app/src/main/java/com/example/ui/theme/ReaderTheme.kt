package com.example.ui.theme

import android.app.Activity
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
import androidx.core.view.WindowCompat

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
  private val onPersistThemeMode: ((AppThemeMode) -> Unit)? = null,
  private val onPersistSimpleMode: ((Boolean) -> Unit)? = null,
  private val onPersistFontScale: ((Float) -> Unit)? = null,
  private val onPersistLineSpacing: ((String) -> Unit)? = null,
  private val onPersistDefaultReadingStyle: ((String) -> Unit)? = null,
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

  fun applyPersisted(
    newMode: AppThemeMode,
    newSimpleMode: Boolean,
    newFontScale: Float,
    newLineSpacing: String,
    newDefaultReadingStyle: String,
  ) {
    mode = newMode
    isSimpleMode = newSimpleMode
    fontScale = newFontScale.coerceIn(0.85f, 1.35f)
    lineSpacing = newLineSpacing
    defaultReadingStyle = newDefaultReadingStyle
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
