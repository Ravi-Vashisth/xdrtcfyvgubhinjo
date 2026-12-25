package com.example.security

import com.example.BuildConfig
import com.example.engine.text.ReadingStyle
import com.example.ui.theme.AppThemeMode

/**
 * Pro-only capabilities. Core offline reading/listening stays Free Forever.
 */
enum class ProFeature(val label: String, val benefitSummary: String) {
  FULL_CAST(
    label = "Full Cast Multi-Voice",
    benefitSummary = "Assign distinct offline voices to narrators and named characters.",
  ),
  READING_STYLES(
    label = "Extra Reading Styles",
    benefitSummary = "Unlock Storyteller, Reporter, Study Tutor, and Bedtime Calm pacing presets.",
  ),
  UNLIMITED_PRONUNCIATION_RULES(
    label = "Unlimited Pronunciation Rules",
    benefitSummary = "Save more than 15 custom pronunciation rules. Free users keep up to 15 rules.",
  ),
  EXTRA_THEMES(
    label = "Extra Reading Themes",
    benefitSummary = "Unlock Warm Parchment and Nordic Slate reading palettes.",
  ),
  QUOTE_CARD_EXPORT(
    label = "Styled PNG Quote Cards",
    benefitSummary = "Export themed PNG quote cards. Plain-text quote sharing stays free forever.",
  ),
}

/**
 * Single source of truth for Free vs Pro feature gating.
 *
 * Dev safety: Debug builds or builds without a valid RevenueCat `goog_...` key keep Pro checks
 * unlocked for testing (surfaced via [isDevPreviewUnlocked] banner). Release builds with a valid
 * `goog_...` key strictly enforce [isPro].
 */
object EntitlementPolicy {

  const val FREE_PRONUNCIATION_RULE_LIMIT = 15

  val FREE_READING_STYLES: Set<ReadingStyle> =
    setOf(ReadingStyle.AUTO, ReadingStyle.NARRATOR)

  val FREE_THEMES: Set<AppThemeMode> =
    setOf(AppThemeMode.OBSIDIAN, AppThemeMode.PAPER_WHITE)

  fun isDevPreviewUnlocked(
    isDebugBuild: Boolean = BuildConfig.DEBUG,
    hasConfiguredBillingKey: Boolean = IntegrityAndBillingManager.hasConfiguredApiKey(),
  ): Boolean = isDebugBuild || !hasConfiguredBillingKey

  fun hasProAccess(
    isPro: Boolean,
    isDebugBuild: Boolean = BuildConfig.DEBUG,
    hasConfiguredBillingKey: Boolean = IntegrityAndBillingManager.hasConfiguredApiKey(),
  ): Boolean = isPro || isDevPreviewUnlocked(isDebugBuild, hasConfiguredBillingKey)

  fun canUseFeature(feature: ProFeature, hasPro: Boolean): Boolean = hasPro

  fun canUseReadingStyle(style: ReadingStyle, hasPro: Boolean): Boolean =
    hasPro || style in FREE_READING_STYLES

  fun canUseTheme(theme: AppThemeMode, hasPro: Boolean): Boolean =
    hasPro || theme in FREE_THEMES

  /**
   * Editing existing rules is always allowed even if a lapsed user holds > 15 saved rules.
   * Only creating a brand-new rule beyond [FREE_PRONUNCIATION_RULE_LIMIT] requires Pro.
   */
  fun canAddPronunciationRule(
    existingRuleCount: Int,
    hasPro: Boolean,
    isUpdatingExisting: Boolean = false,
  ): Boolean = hasPro || isUpdatingExisting || existingRuleCount < FREE_PRONUNCIATION_RULE_LIMIT
}
