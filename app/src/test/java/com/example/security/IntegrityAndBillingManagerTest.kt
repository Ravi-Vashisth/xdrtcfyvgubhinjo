package com.example.security

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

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
}
