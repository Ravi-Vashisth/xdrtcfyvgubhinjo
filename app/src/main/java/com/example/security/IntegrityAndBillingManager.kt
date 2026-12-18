package com.example.security

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.BuildConfig
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.IntegrityTokenRequest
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
import java.security.SecureRandom
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine

enum class IntegrityStatus {
  UNKNOWN,
  VERIFIED,
  OFFLINE_GRACE,
  UNVERIFIED_GRACE,
}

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
  val integrityStatus: IntegrityStatus = IntegrityStatus.UNKNOWN,
  val statusMessage: String? = null,
) {
  val lifetimePriceLabel: String
    get() = lifetimePackage?.product?.price?.formatted ?: "$29.99"

  val annualPriceLabel: String
    get() = annualPackage?.product?.price?.formatted ?: "$14.99 / yr"
}

/**
 * Manages RevenueCat Pro entitlements backed by EncryptedSharedPreferences for 100% offline
 * commutes/flights, plus graceful Play Integrity verification that never blocks basic reading.
 */
class IntegrityAndBillingManager(context: Context) {

  private val appContext = context.applicationContext
  private val encryptedPrefs: SharedPreferences = createEncryptedPrefs(appContext)
  private val integrityManager by lazy { IntegrityManagerFactory.create(appContext) }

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
              "Billing key not configured yet. Add REVENUECAT_ANDROID_API_KEY in AI Studio Secrets."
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
              "Billing key not configured yet. Add REVENUECAT_ANDROID_API_KEY in AI Studio Secrets."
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
          statusMessage = "Offline cache active. Reconnect with Play Store to restore receipts.",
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

  /**
   * Requests a Play Integrity attestation token with strict offline-safe fallback:
   * basic local reading is NEVER blocked when offline or when Play Services are unavailable.
   */
  suspend fun verifyIntegrityGracefully(): IntegrityStatus {
    val nonce = generateNonce()
    return suspendCancellableCoroutine { continuation ->
      val request = IntegrityTokenRequest.builder().setNonce(nonce).build()
      integrityManager
        .requestIntegrityToken(request)
        .addOnSuccessListener { response ->
          val status =
            if (response.token().isNotBlank()) {
              IntegrityStatus.VERIFIED
            } else {
              IntegrityStatus.UNVERIFIED_GRACE
            }
          _state.update { it.copy(integrityStatus = status) }
          if (continuation.isActive) continuation.resume(status)
        }
        .addOnFailureListener { exception ->
          val status =
            if (exception is IntegrityServiceException) {
              IntegrityStatus.OFFLINE_GRACE
            } else {
              IntegrityStatus.UNVERIFIED_GRACE
            }
          _state.update { it.copy(integrityStatus = status) }
          if (continuation.isActive) continuation.resume(status)
        }
    }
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

  private fun generateNonce(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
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

    fun hasConfiguredApiKey(): Boolean =
      isValidRevenueCatGoogleKey(BuildConfig.REVENUECAT_ANDROID_API_KEY.trim())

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
