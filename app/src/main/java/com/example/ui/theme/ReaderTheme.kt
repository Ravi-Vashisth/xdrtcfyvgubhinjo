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
    backgroundColor = Color(0xFF0E0E12),
    textColor = Color(0xFFE8E6DF),
    surfaceColor = Color(0xFF1B1B22),
    surfaceVariantColor = Color(0xFF272630),
    accentColor = Color(0xFFFFB74D),
    shelfWoodColor = Color(0xFF1E2028),
    shelfHighlightColor = Color(0xFF3A3F4F),
  ),
  WARM_PARCHMENT(
    label = "Parchment",
    isDark = false,
    backgroundColor = Color(0xFFF7F4EB),
    textColor = Color(0xFF26221D),
    surfaceColor = Color(0xFFF1EDE2),
    surfaceVariantColor = Color(0xFFE6E1D4),
    accentColor = Color(0xFFB45309),
    shelfWoodColor = Color(0xFF7C4D25),
    shelfHighlightColor = Color(0xFFA97546),
  ),
  NORDIC_SLATE(
    label = "Slate",
    isDark = true,
    backgroundColor = Color(0xFF1A2129),
    textColor = Color(0xFFE2E8F0),
    surfaceColor = Color(0xFF242E39),
    surfaceVariantColor = Color(0xFF334155),
    accentColor = Color(0xFF38BDF8),
    shelfWoodColor = Color(0xFF151C24),
    shelfHighlightColor = Color(0xFF314152),
  ),
  PAPER_WHITE(
    label = "Paper White",
    isDark = false,
    backgroundColor = Color(0xFFFFFFFF),
    textColor = Color(0xFF1E293B),
    surfaceColor = Color(0xFFF8FAFC),
    surfaceVariantColor = Color(0xFFF1F5F9),
    accentColor = Color(0xFFD97706),
    shelfWoodColor = Color(0xFFD6CEC4),
    shelfHighlightColor = Color(0xFFF3EFEA),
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
    primary = Color(0xFFFFB74D),
    onPrimary = Color(0xFF3A2300),
    primaryContainer = Color(0xFF5E3C04),
    onPrimaryContainer = Color(0xFFFFDEA8),
    secondary = Color(0xFFB4C9B8),
    onSecondary = Color(0xFF213126),
    background = Color(0xFF0E0E12),
    onBackground = Color(0xFFE8E6DF),
    surface = Color(0xFF1B1B22),
    onSurface = Color(0xFFE8E6DF),
    surfaceVariant = Color(0xFF272630),
    onSurfaceVariant = Color(0xFFAFAAA0),
    surfaceContainerLow = Color(0xFF141419),
    surfaceContainer = Color(0xFF1B1B22),
    surfaceContainerHigh = Color(0xFF272630),
    surfaceContainerHighest = Color(0xFF32313D),
    outline = Color(0xFF44423C),
    outlineVariant = Color(0xFF2B2A33),
  )

private val WarmParchmentColorScheme =
  lightColorScheme(
    primary = Color(0xFFB45309),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDEA8),
    onPrimaryContainer = Color(0xFF281800),
    secondary = Color(0xFF4E5E52),
    onSecondary = Color(0xFFFFFFFF),
    background = Color(0xFFF7F4EB),
    onBackground = Color(0xFF26221D),
    surface = Color(0xFFF1EDE2),
    onSurface = Color(0xFF26221D),
    surfaceVariant = Color(0xFFE6E1D4),
    onSurfaceVariant = Color(0xFF5A5248),
    surfaceContainerLow = Color(0xFFEFEBE0),
    surfaceContainer = Color(0xFFF1EDE2),
    surfaceContainerHigh = Color(0xFFE3DED2),
    surfaceContainerHighest = Color(0xFFD8D2C4),
    outline = Color(0xFF7E7568),
    outlineVariant = Color(0xFFD0C5B5),
  )

private val NordicSlateColorScheme =
  darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF00324F),
    primaryContainer = Color(0xFF004C73),
    onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = Color(0xFF94A3B8),
    onSecondary = Color(0xFF0F172A),
    background = Color(0xFF1A2129),
    onBackground = Color(0xFFE2E8F0),
    surface = Color(0xFF242E39),
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFF334155),
    onSurfaceVariant = Color(0xFF94A3B8),
    surfaceContainerLow = Color(0xFF1E2732),
    surfaceContainer = Color(0xFF242E39),
    surfaceContainerHigh = Color(0xFF334155),
    surfaceContainerHighest = Color(0xFF3E4E63),
    outline = Color(0xFF475569),
    outlineVariant = Color(0xFF1E293B),
  )

private val PaperWhiteColorScheme =
  lightColorScheme(
    primary = Color(0xFFD97706),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFEDD5),
    onPrimaryContainer = Color(0xFF431407),
    secondary = Color(0xFF64748B),
    onSecondary = Color(0xFFFFFFFF),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF1E293B),
    surface = Color(0xFFF8FAFC),
    onSurface = Color(0xFF1E293B),
    surfaceVariant = Color(0xFFF1F5F9),
    onSurfaceVariant = Color(0xFF64748B),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF8FAFC),
    surfaceContainerHigh = Color(0xFFF1F5F9),
    surfaceContainerHighest = Color(0xFFE2E8F0),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFE2E8F0),
  )

private val LightHighContrastColorScheme =
  lightColorScheme(
    primary = HighContrastLightPrimary,
    onPrimary = HighContrastDarkInk,
    primaryContainer = TerracottaContainer,
    onPrimaryContainer = HighContrastLightInk,
    secondary = HighContrastLightSecondary,
    onSecondary = HighContrastDarkInk,
    background = HighContrastLightBackground,
    onBackground = HighContrastLightInk,
    surface = HighContrastLightBackground,
    onSurface = HighContrastLightInk,
    surfaceVariant = PaperSurfaceVariant,
    onSurfaceVariant = HighContrastLightInk,
    surfaceContainerLow = HighContrastLightBackground,
    surfaceContainer = PaperSurfaceContainerLow,
    surfaceContainerHigh = PaperSurfaceContainerHigh,
    outline = HighContrastLightInk,
    outlineVariant = HighContrastLightInk,
  )

private val DarkHighContrastColorScheme =
  darkColorScheme(
    primary = HighContrastDarkPrimary,
    onPrimary = HighContrastLightInk,
    primaryContainer = SoftClayContainer,
    onPrimaryContainer = HighContrastDarkInk,
    secondary = HighContrastDarkSecondary,
    onSecondary = HighContrastLightInk,
    background = HighContrastDarkBackground,
    onBackground = HighContrastDarkInk,
    surface = HighContrastDarkBackground,
    onSurface = HighContrastDarkInk,
    surfaceVariant = DarkInkSurfaceVariant,
    onSurfaceVariant = HighContrastDarkInk,
    surfaceContainerLow = HighContrastDarkBackground,
    surfaceContainer = DarkInkSurfaceContainer,
    surfaceContainerHigh = DarkInkSurfaceContainerHigh,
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
