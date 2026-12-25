package com.example.security

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import com.revenuecat.purchases.CustomerInfo
import com.revenuecat.purchases.Package
import com.revenuecat.purchases.PackageType
import com.revenuecat.purchases.ProductType
import com.revenuecat.purchases.PurchaseParams
import com.revenuecat.purchases.Purchases
import com.revenuecat.purchases.PurchasesConfiguration
import com.revenuecat.purchases.getOfferingsWith
import com.revenuecat.purchases.interfaces.Callback
import com.revenuecat.purchases.purchaseWith
import com.revenuecat.purchases.restorePurchasesWith
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private val Context.entitlementPrefsDataStore: DataStore<Preferences> by
  preferencesDataStore(
    name = "folio_voice_entitlements",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
  )

@Immutable
data class EntitlementUiState(
  val isPro: Boolean = false,
  val isFromOfflineCache: Boolean = false,
  val activeProductId: String? = null,
  val lastVerifiedEpochMs: Long = 0L,
  val isBillingConfigured: Boolean = false,
  val isBusy: Boolean = false,
  val lifetimePackage: Package? = null,
  val annualPackage: Package? = null,
  val statusMessage: String? = null,
) {
  val lifetimePriceLabel: String
    get() =
      lifetimePackage?.product?.price?.formatted
        ?: IntegrityAndBillingManager.fallbackLifetimePriceLabel()

  val annualPriceLabel: String
    get() =
      annualPackage?.product?.price?.formatted
        ?: IntegrityAndBillingManager.fallbackAnnualPriceLabel()
}

/**
 * Manages RevenueCat Pro entitlements backed by Preferences DataStore for 100% offline
 * commutes/flights. Keeps all features unlocked during preview until billing activates at launch.
 */
class IntegrityAndBillingManager(
  context: Context,
  ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

  private val appContext = context.applicationContext
  private val dataStore = appContext.entitlementPrefsDataStore
  private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
  private val hasLiveVerification = AtomicBoolean(false)

  private val _state = MutableStateFlow(EntitlementUiState())
  val state: StateFlow<EntitlementUiState> = _state.asStateFlow()

  init {
    loadCachedStateAsync()
    configureBillingIfReady()
  }

  private fun loadCachedStateAsync() {
    scope.launch {
      val prefs =
        runCatching {
            dataStore.data
              .catch { error ->
                if (error is IOException) {
                  emit(emptyPreferences())
                } else {
                  throw error
                }
              }
              .firstOrNull()
          }
          .getOrNull() ?: return@launch

      if (hasLiveVerification.get()) return@launch

      val cachedPro = prefs[KEY_IS_PRO] ?: false
      val productId = prefs[KEY_ACTIVE_PRODUCT_ID]
      val verifiedAt = (prefs[KEY_LAST_VERIFIED_MS] ?: 0L).coerceAtLeast(0L)

      _state.update { current ->
        if (hasLiveVerification.get()) {
          current
        } else {
          current.copy(
            isPro = cachedPro,
            isFromOfflineCache = cachedPro,
            activeProductId = productId,
            lastVerifiedEpochMs = verifiedAt,
          )
        }
      }
    }
  }

  fun configureBillingIfReady() {
    val apiKey = BuildConfig.REVENUECAT_ANDROID_API_KEY.trim()
    if (!isValidRevenueCatGoogleKey(apiKey)) {
      _state.update { it.copy(isBillingConfigured = false) }
      return
    }

    if (Purchases.isConfigured) {
      _state.update { it.copy(isBillingConfigured = true) }
      fetchOfferings()
      return
    }

    if (!hasPlayStoreBillingService(appContext)) {
      Log.i(TAG, "Play Billing service unavailable on this device; staying in offline mode.")
      _state.update { it.copy(isBillingConfigured = false) }
      return
    }

    runCatching {
        Purchases.canMakePayments(
          appContext,
          emptyList(),
          Callback { canMakePayments ->
            if (!canMakePayments) {
              Log.i(TAG, "Google Play Billing unavailable for payments; offline cache active.")
              _state.update { it.copy(isBillingConfigured = false) }
              return@Callback
            }
            val configured =
              runCatching {
                  if (!Purchases.isConfigured) {
                    Purchases.configure(
                      PurchasesConfiguration.Builder(appContext, apiKey).build(),
                    )
                  }
                  true
                }
                .getOrElse { false }

            _state.update { it.copy(isBillingConfigured = configured) }
            if (configured) {
              fetchOfferings()
            }
          },
        )
      }
      .onFailure {
        _state.update { it.copy(isBillingConfigured = false) }
      }
  }

  fun fetchOfferings() {
    if (!Purchases.isConfigured) return
    Purchases.sharedInstance.getOfferingsWith(
      onError = {
        // Offline or network transient error: keep cached DataStore entitlement intact.
      },
      onSuccess = { offerings ->
        val packages = offerings.current?.availablePackages.orEmpty()
        val lifetime =
          packages.firstOrNull { isValidLifetimePackage(it) && it.packageType == PackageType.LIFETIME }
            ?: packages.firstOrNull { isValidLifetimePackage(it) }
        val annual =
          packages.firstOrNull { it.packageType == PackageType.ANNUAL }
            ?: packages.firstOrNull { it.identifier.contains("annual", ignoreCase = true) }

        _state.update {
          it.copy(
            lifetimePackage = lifetime,
            annualPackage = annual,
            isBillingConfigured = true,
          )
        }
      },
    )
  }

  fun purchaseLifetime(activity: Activity) {
    val pkg = _state.value.lifetimePackage
    if (pkg == null) {
      _state.update {
        it.copy(
          statusMessage =
            if (it.isBillingConfigured) {
              "Store pricing unavailable offline. Reconnect briefly to complete purchase."
            } else {
              PREVIEW_BILLING_MESSAGE
            },
        )
      }
      return
    }
    if (!isValidLifetimePackage(pkg)) {
      Log.w(TAG, "Refusing lifetime purchase for non-INAPP/non-lifetime package: ${pkg.identifier}")
      _state.update {
        it.copy(statusMessage = "Lifetime plan is temporarily unavailable. Please try again later.")
      }
      return
    }
    purchasePackage(activity, pkg)
  }

  fun purchaseAnnual(activity: Activity) {
    val pkg = _state.value.annualPackage
    if (pkg == null) {
      _state.update {
        it.copy(
          statusMessage =
            if (it.isBillingConfigured) {
              "Store pricing unavailable offline. Reconnect briefly to complete purchase."
            } else {
              PREVIEW_BILLING_MESSAGE
            },
        )
      }
      return
    }
    purchasePackage(activity, pkg)
  }

  private fun purchasePackage(activity: Activity, packageToBuy: Package) {
    if (!Purchases.isConfigured) return
    _state.update { it.copy(isBusy = true, statusMessage = null) }

    val params = PurchaseParams.Builder(activity, packageToBuy).build()
    Purchases.sharedInstance.purchaseWith(
      purchaseParams = params,
      onError = { error, userCancelled ->
        _state.update {
          it.copy(
            isBusy = false,
            statusMessage = if (userCancelled) null else error.message,
          )
        }
      },
      onSuccess = { _, customerInfo ->
        applyCustomerInfo(customerInfo, successMessage = "Pro unlocked and cached offline")
      },
    )
  }

  fun restorePurchases() {
    if (!Purchases.isConfigured) {
      _state.update {
        it.copy(
          statusMessage =
            if (it.isBillingConfigured) {
              "Offline cache active. Reconnect with Play Store to restore receipts."
            } else {
              PREVIEW_BILLING_MESSAGE
            },
        )
      }
      return
    }
    _state.update { it.copy(isBusy = true, statusMessage = null) }
    Purchases.sharedInstance.restorePurchasesWith(
      onError = { error ->
        _state.update {
          it.copy(
            isBusy = false,
            statusMessage = error.message,
          )
        }
      },
      onSuccess = { customerInfo ->
        val active = customerInfo.entitlements[PRO_ENTITLEMENT_ID]?.isActive == true
        applyCustomerInfo(
          customerInfo,
          successMessage = if (active) "Pro entitlement restored" else "No active Pro purchases found",
        )
      },
    )
  }

  fun clearStatusMessage() {
    _state.update { it.copy(statusMessage = null) }
  }

  internal fun applyCustomerInfo(customerInfo: CustomerInfo, successMessage: String) {
    val entitlement = customerInfo.entitlements[PRO_ENTITLEMENT_ID]
    val isPro = entitlement?.isActive == true
    val productId = entitlement?.productIdentifier
    val nowMs = System.currentTimeMillis()
    applyEntitlementSnapshot(
      isPro = isPro,
      productId = productId,
      verifiedAtMs = nowMs,
      successMessage = successMessage,
    )
  }

  internal fun applyEntitlementSnapshot(
    isPro: Boolean,
    productId: String?,
    verifiedAtMs: Long,
    successMessage: String?,
  ) {
    hasLiveVerification.set(true)

    _state.update {
      it.copy(
        isPro = isPro,
        isFromOfflineCache = false,
        activeProductId = productId,
        lastVerifiedEpochMs = verifiedAtMs,
        isBusy = false,
        statusMessage = successMessage,
      )
    }

    scope.launch {
      persistEntitlementCache(
        isPro = isPro,
        productId = productId,
        verifiedAtMs = verifiedAtMs,
      )
    }
  }

  internal suspend fun persistEntitlementCache(
    isPro: Boolean,
    productId: String?,
    verifiedAtMs: Long,
  ) {
    runCatching {
        dataStore.edit { prefs ->
          prefs[KEY_IS_PRO] = isPro
          if (productId != null) {
            prefs[KEY_ACTIVE_PRODUCT_ID] = productId
          } else {
            prefs.remove(KEY_ACTIVE_PRODUCT_ID)
          }
          prefs[KEY_LAST_VERIFIED_MS] = verifiedAtMs
        }
      }
      .onFailure { error ->
        Log.w(TAG, "Failed to persist entitlement cache to DataStore", error)
      }
  }

  companion object {
    const val PRO_ENTITLEMENT_ID = "pro"
    private const val TAG = "IntegrityBilling"
    private val KEY_IS_PRO = booleanPreferencesKey("is_pro")
    private val KEY_ACTIVE_PRODUCT_ID = stringPreferencesKey("active_product_id")
    private val KEY_LAST_VERIFIED_MS = longPreferencesKey("last_verified_ms")
    private const val PLAY_STORE_PACKAGE = "com.android.vending"
    private const val PLAY_BILLING_ACTION = "com.android.vending.billing.InAppBillingService.BIND"
    private const val PREVIEW_BILLING_MESSAGE =
      "Pro features unlocked during preview • Billing activates at launch"

    fun hasConfiguredApiKey(): Boolean =
      isValidRevenueCatGoogleKey(BuildConfig.REVENUECAT_ANDROID_API_KEY.trim())

    fun fallbackLifetimePriceLabel(locale: Locale = Locale.getDefault()): String =
      if (locale.country.equals("IN", ignoreCase = true)) "₹699 Lifetime" else "$29.99 Lifetime"

    fun fallbackAnnualPriceLabel(locale: Locale = Locale.getDefault()): String =
      if (locale.country.equals("IN", ignoreCase = true)) "₹399 / yr" else "$19.99 / yr"

    internal fun isValidRevenueCatGoogleKey(apiKey: String): Boolean =
      apiKey.startsWith("goog_") && apiKey.length >= 16

    /**
     * Google Play Console requirement: Lifetime Pro MUST be configured as a one-time
     * **non-consumable** in-app product (`ProductType.INAPP`), never a subscription or consumable,
     * so RevenueCat acknowledges it permanently and `restorePurchases()` restores it across devices.
     */
    internal fun isValidLifetimePackage(pkg: Package): Boolean =
      isValidLifetimeProductMetadata(
        packageType = pkg.packageType,
        productType = pkg.product.type,
        identifier = pkg.identifier,
      )

    internal fun isValidLifetimeProductMetadata(
      packageType: PackageType,
      productType: ProductType,
      identifier: String,
    ): Boolean {
      if (productType == ProductType.SUBS) return false
      return packageType == PackageType.LIFETIME ||
        (productType == ProductType.INAPP && identifier.contains("lifetime", ignoreCase = true))
    }

    internal fun hasPlayStoreBillingService(context: Context): Boolean =
      runCatching {
          val intent = Intent(PLAY_BILLING_ACTION).setPackage(PLAY_STORE_PACKAGE)
          context.packageManager.resolveService(intent, 0) != null
        }
        .getOrDefault(false)
  }
}
