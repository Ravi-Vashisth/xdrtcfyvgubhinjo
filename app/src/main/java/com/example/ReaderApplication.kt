package com.example

import android.app.Application
import android.util.Log
import com.example.data.AppDatabase
import com.example.security.IntegrityAndBillingManager

/**
 * Application entry point engineered for crash-safe, non-blocking startup.
 * Room, WorkManager, and Billing/Integrity initialize lazily on first use with
 * zero heavy file I/O, network calls, or native model loading on the main thread.
 */
class ReaderApplication : Application() {

  val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
  val billingManager: IntegrityAndBillingManager by lazy { IntegrityAndBillingManager(this) }

  override fun onCreate() {
    super.onCreate()
    if (!IntegrityAndBillingManager.hasConfiguredApiKey()) {
      Log.i(TAG, "RevenueCat API key not configured; running in offline-first mode.")
    }
  }

  companion object {
    private const val TAG = "ReaderApplication"
  }
}
