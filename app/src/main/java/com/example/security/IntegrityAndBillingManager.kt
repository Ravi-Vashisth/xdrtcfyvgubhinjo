package com.example.security

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.BuildConfig
import com.revenuecat.purchases.CustomerInfo
import com.revenuecat.purchases.Package
import com.revenuecat.purchases.PackageType
import com.revenuecat.purchases.PurchaseParams
import com.revenuecat.purchases.Purchases
import com.revenuecat.purchases.PurchasesConfiguration
import com.revenuecat.purchases.getOfferingsWith
import com.revenuecat.purchases.interfaces.Callback
import com.revenuecat.purchases.purchaseWith
import com.revenuecat.purchases.restorePurchasesWith
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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
 * Manages RevenueCat Pro entitlements backed by EncryptedSharedPreferences for 100% offline
 * commutes/flights. Keeps all features unlocked during preview until billing activates at launch.
 */
class IntegrityAndBillingManager(context: Context) {

  private val appContext = context.applicationContext
  private val encryptedPrefs: SharedPreferences = createEncryptedPrefs(appContext)

  private val _state = MutableStateFlow(loadCachedState())
  val state: StateFlow<EntitlementUiState> = _state.asStateFlow()

  init {
    configureBillingIfReady()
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
        // Offline or network transient error: keep cached EncryptedSharedPreferences entitlement intact.
      },
      onSuccess = { offerings ->
        val packages = offerings.current?.availablePackages.orEmpty()
        val lifetime =
          packages.firstOrNull { it.packageType == PackageType.LIFETIME }
            ?: packages.firstOrNull { it.identifier.contains("lifetime", ignoreCase = true) }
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

  private fun applyCustomerInfo(customerInfo: CustomerInfo, successMessage: String) {
    val entitlement = customerInfo.entitlements[PRO_ENTITLEMENT_ID]
    val isPro = entitlement?.isActive == true
    val productId = entitlement?.productIdentifier
    val nowMs = System.currentTimeMillis()

    encryptedPrefs
      .edit()
      .putBoolean(KEY_IS_PRO, isPro)
      .putString(KEY_ACTIVE_PRODUCT_ID, productId)
      .putLong(KEY_LAST_VERIFIED_MS, nowMs)
      .apply()

    _state.update {
      it.copy(
        isPro = isPro,
        isFromOfflineCache = false,
        activeProductId = productId,
        lastVerifiedEpochMs = nowMs,
        isBusy = false,
        statusMessage = successMessage,
      )
    }
  }

  private fun loadCachedState(): EntitlementUiState {
    val cachedPro = encryptedPrefs.getBoolean(KEY_IS_PRO, false)
    val productId = encryptedPrefs.getString(KEY_ACTIVE_PRODUCT_ID, null)
    val verifiedAt = encryptedPrefs.getLong(KEY_LAST_VERIFIED_MS, 0L)
    return EntitlementUiState(
      isPro = cachedPro,
      isFromOfflineCache = cachedPro,
      activeProductId = productId,
      lastVerifiedEpochMs = verifiedAt,
    )
  }

  private fun createEncryptedPrefs(context: Context): SharedPreferences {
    return try {
      buildEncryptedPrefs(context)
    } catch (_: Throwable) {
      context.deleteSharedPreferences(PREFS_FILE_NAME)
      runCatching { buildEncryptedPrefs(context) }
        .getOrElse { context.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE) }
    }
  }

  private fun buildEncryptedPrefs(context: Context): SharedPreferences {
    val masterKey =
      MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    return EncryptedSharedPreferences.create(
      context,
      PREFS_FILE_NAME,
      masterKey,
      EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
      EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
  }

  companion object {
    const val PRO_ENTITLEMENT_ID = "pro"
    private const val TAG = "IntegrityBilling"
    private const val PREFS_FILE_NAME = "folio_voice_entitlements"
    private const val KEY_IS_PRO = "is_pro"
    private const val KEY_ACTIVE_PRODUCT_ID = "active_product_id"
    private const val KEY_LAST_VERIFIED_MS = "last_verified_ms"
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

    internal fun hasPlayStoreBillingService(context: Context): Boolean =
      runCatching {
          val intent = Intent(PLAY_BILLING_ACTION).setPackage(PLAY_STORE_PACKAGE)
          context.packageManager.resolveService(intent, 0) != null
        }
        .getOrDefault(false)
  }
}
