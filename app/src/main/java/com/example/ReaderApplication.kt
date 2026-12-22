package com.example

import android.app.Application
import android.util.Log
import com.example.data.AppDatabase
import com.example.data.ReaderPreferences
import com.example.data.VoicePackManager
import com.example.engine.audio.AudioSynthesisQueue
import com.example.security.IntegrityAndBillingManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application entry point engineered for crash-safe, non-blocking startup.
 * Room, WorkManager, VoicePackManager, and Billing/Integrity initialize lazily on first use with
 * zero heavy file I/O, network calls, or native model loading on the main thread.
 */
class ReaderApplication : Application() {

  val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
  val readerPreferences: ReaderPreferences by lazy { ReaderPreferences(this) }
  val billingManager: IntegrityAndBillingManager by lazy { IntegrityAndBillingManager(this) }
  val voicePackManager: VoicePackManager by lazy { VoicePackManager(this) }
  private val startupIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  override fun onCreate() {
    super.onCreate()
    LocalCrashLogger.install(this)
    startupIoScope.launch {
      runCatching { AudioSynthesisQueue.pruneTtsCacheLru(this@ReaderApplication) }
    }
    if (!IntegrityAndBillingManager.hasConfiguredApiKey()) {
      Log.i(TAG, "RevenueCat API key not configured; running in offline-first mode.")
    }
  }

  companion object {
    private const val TAG = "ReaderApplication"
  }
}
