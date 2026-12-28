package com.example.security

import com.example.engine.text.ReadingStyle
import com.example.ui.theme.AppThemeMode
import com.revenuecat.purchases.PackageType
import com.revenuecat.purchases.ProductType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntitlementPolicyTest {

  @Test
  fun `dev safety unlocks Pro only in debug builds and strictly enforces in release`() {
    // Debug build unlocks even with valid key
    assertTrue(EntitlementPolicy.isDevPreviewUnlocked(isDebugBuild = true, hasConfiguredBillingKey = true))
    assertTrue(EntitlementPolicy.hasProAccess(isPro = false, isDebugBuild = true, hasConfiguredBillingKey = true))
    assertTrue(EntitlementPolicy.isDevPreviewUnlocked(isDebugBuild = true, hasConfiguredBillingKey = false))

    // Release build fails closed even when billing key is unconfigured
    assertFalse(EntitlementPolicy.isDevPreviewUnlocked(isDebugBuild = false, hasConfiguredBillingKey = false))
    assertFalse(EntitlementPolicy.hasProAccess(isPro = false, isDebugBuild = false, hasConfiguredBillingKey = false))

    // Release build with configured key strictly enforces isPro
    assertFalse(EntitlementPolicy.isDevPreviewUnlocked(isDebugBuild = false, hasConfiguredBillingKey = true))
    assertFalse(EntitlementPolicy.hasProAccess(isPro = false, isDebugBuild = false, hasConfiguredBillingKey = true))
    assertTrue(EntitlementPolicy.hasProAccess(isPro = true, isDebugBuild = false, hasConfiguredBillingKey = true))
  }

  @Test
  fun `reading styles themes and pronunciation rule limits match Free vs Pro split`() {
    // Reading styles: AUTO & NARRATOR free; rest Pro
    assertTrue(EntitlementPolicy.canUseReadingStyle(ReadingStyle.AUTO, hasPro = false))
    assertTrue(EntitlementPolicy.canUseReadingStyle(ReadingStyle.NARRATOR, hasPro = false))
    assertFalse(EntitlementPolicy.canUseReadingStyle(ReadingStyle.STORYTELLER, hasPro = false))
    assertFalse(EntitlementPolicy.canUseReadingStyle(ReadingStyle.REPORTER, hasPro = false))
    assertFalse(EntitlementPolicy.canUseReadingStyle(ReadingStyle.STUDY_TUTOR, hasPro = false))
    assertFalse(EntitlementPolicy.canUseReadingStyle(ReadingStyle.BEDTIME_CALM, hasPro = false))
    assertTrue(EntitlementPolicy.canUseReadingStyle(ReadingStyle.STORYTELLER, hasPro = true))

    // Themes: OBSIDIAN & PAPER_WHITE free; rest Pro
    assertTrue(EntitlementPolicy.canUseTheme(AppThemeMode.OBSIDIAN, hasPro = false))
    assertTrue(EntitlementPolicy.canUseTheme(AppThemeMode.PAPER_WHITE, hasPro = false))
    assertFalse(EntitlementPolicy.canUseTheme(AppThemeMode.WARM_PARCHMENT, hasPro = false))
    assertFalse(EntitlementPolicy.canUseTheme(AppThemeMode.NORDIC_SLATE, hasPro = false))
    assertTrue(EntitlementPolicy.canUseTheme(AppThemeMode.WARM_PARCHMENT, hasPro = true))

    // Pronunciation rules: up to 15 new rules free; editing existing always allowed even if lapsed > 15
    assertTrue(EntitlementPolicy.canAddPronunciationRule(existingRuleCount = 14, hasPro = false))
    assertFalse(EntitlementPolicy.canAddPronunciationRule(existingRuleCount = 15, hasPro = false))
    assertFalse(EntitlementPolicy.canAddPronunciationRule(existingRuleCount = 20, hasPro = false))
    assertTrue(
      EntitlementPolicy.canAddPronunciationRule(
        existingRuleCount = 20,
        hasPro = false,
        isUpdatingExisting = true,
      ),
    )
    assertTrue(EntitlementPolicy.canAddPronunciationRule(existingRuleCount = 50, hasPro = true))
  }

  @Test
  fun `lifetime product metadata validation rejects subscriptions and accepts non-consumable INAPP`() {
    assertFalse(
      IntegrityAndBillingManager.isValidLifetimeProductMetadata(
        packageType = PackageType.LIFETIME,
        productType = ProductType.SUBS,
        identifier = "pro_lifetime",
      ),
    )
    assertFalse(
      IntegrityAndBillingManager.isValidLifetimeProductMetadata(
        packageType = PackageType.ANNUAL,
        productType = ProductType.SUBS,
        identifier = "\$rc_annual",
      ),
    )
    assertFalse(
      IntegrityAndBillingManager.isValidLifetimeProductMetadata(
        packageType = PackageType.CUSTOM,
        productType = ProductType.INAPP,
        identifier = "tip_jar",
      ),
    )
    assertTrue(
      IntegrityAndBillingManager.isValidLifetimeProductMetadata(
        packageType = PackageType.LIFETIME,
        productType = ProductType.INAPP,
        identifier = "\$rc_lifetime",
      ),
    )
    assertTrue(
      IntegrityAndBillingManager.isValidLifetimeProductMetadata(
        packageType = PackageType.CUSTOM,
        productType = ProductType.INAPP,
        identifier = "folio_pro_lifetime",
      ),
    )
  }
}
