package com.example.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IntegrityAndBillingManagerTest {

  @Test
  fun `fallback pricing returns INR tiers for India locale`() {
    val india = Locale.Builder().setLanguage("en").setRegion("IN").build()
    assertEquals("₹399 / yr", IntegrityAndBillingManager.fallbackAnnualPriceLabel(india))
    assertEquals("₹699 Lifetime", IntegrityAndBillingManager.fallbackLifetimePriceLabel(india))
  }

  @Test
  fun `fallback pricing returns USD tiers for global locales`() {
    val us = Locale.US
    val gb = Locale.UK
    assertEquals("$19.99 / yr", IntegrityAndBillingManager.fallbackAnnualPriceLabel(us))
    assertEquals("$29.99 Lifetime", IntegrityAndBillingManager.fallbackLifetimePriceLabel(us))
    assertEquals("$19.99 / yr", IntegrityAndBillingManager.fallbackAnnualPriceLabel(gb))
    assertEquals("$29.99 Lifetime", IntegrityAndBillingManager.fallbackLifetimePriceLabel(gb))
  }

  @Test
  fun `datastore entitlement cache defaults safely on empty prefs and persists pro status`() =
    runBlocking {
      val appContext = ApplicationProvider.getApplicationContext<Context>()
      val manager = IntegrityAndBillingManager(appContext, ioDispatcher = Dispatchers.Unconfined)

      // Fresh/empty prefs must never crash and must default to non-Pro.
      assertFalse(manager.state.value.isPro)
      assertFalse(manager.state.value.isFromOfflineCache)
      assertNull(manager.state.value.activeProductId)
      assertEquals(0L, manager.state.value.lastVerifiedEpochMs)

      // Persist Pro entitlement and verify a fresh manager instance restores it as offline cache.
      manager.persistEntitlementCache(
        isPro = true,
        productId = "pro_lifetime",
        verifiedAtMs = 1_700_000_000_000L,
      )

      val restoredManager =
        IntegrityAndBillingManager(appContext, ioDispatcher = Dispatchers.Unconfined)
      val loaded = withTimeout(3_000L) { restoredManager.state.first { it.isPro } }
      assertTrue(loaded.isPro)
      assertTrue(loaded.isFromOfflineCache)
      assertEquals("pro_lifetime", loaded.activeProductId)
      assertEquals(1_700_000_000_000L, loaded.lastVerifiedEpochMs)

      // Live update to non-Pro clears offline flag and activeProductId.
      restoredManager.applyEntitlementSnapshot(
        isPro = false,
        productId = null,
        verifiedAtMs = 1_700_000_000_500L,
        successMessage = "No active Pro purchases found",
      )
      assertFalse(restoredManager.state.value.isPro)
      assertFalse(restoredManager.state.value.isFromOfflineCache)
      assertNull(restoredManager.state.value.activeProductId)
    }
}
