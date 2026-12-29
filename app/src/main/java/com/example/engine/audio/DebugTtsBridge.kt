package com.example.engine.audio

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.example.BuildConfig
import java.io.File

enum class DebugSynthOutcome {
  NOT_HANDLED,
  SYNTHESIZED,
  INCOMPATIBLE_LANGUAGE,
  FAILED,
}

/**
 * Release-clean boundary allowing `src/main/` to invoke the debug-only 4-engine switcher and
 * experimental TTS engines strictly when `BuildConfig.DEBUG` is true, without importing or
 * bundling any experimental engine code in Release builds.
 */
interface DebugTtsDelegate {
  fun activeEngineId(): String
  fun activeVoiceId(): String
  fun kokoroVoiceOverrideKey(): String?
  fun selectionVersion(): Long
  fun isExperimentalEngineActive(): Boolean

  suspend fun synthesizeChunkToWav(
    rawText: String,
    preparedText: String,
    langHint: String,
    targetFile: File,
    tmpFile: File,
    prePauseMs: Long,
    postPauseMs: Long,
    onReleaseShippingKokoro: () -> Unit,
    onNotice: (String) -> Unit,
  ): DebugSynthOutcome

  fun releaseActiveExperimentalEngine()

  @Composable
  fun NarrationEngineSwitcherCard(
    modifier: Modifier,
    onSelectionChanged: () -> Unit,
  )
}

object DebugTtsBridge {
  private const val IMPL_CLASS = "com.example.voicelab.DebugVoiceLabBridge"

  @Volatile
  private var cachedDelegate: DebugTtsDelegate? = null

  @Volatile
  private var attemptedLoad: Boolean = false

  fun getOrNull(context: Context): DebugTtsDelegate? {
    if (!BuildConfig.DEBUG) return null
    cachedDelegate?.let { return it }
    if (attemptedLoad) return null
    synchronized(this) {
      cachedDelegate?.let { return it }
      if (attemptedLoad) return null
      attemptedLoad = true
      val loaded = runCatching {
        val clazz = Class.forName(IMPL_CLASS)
        val method = clazz.getMethod("getInstance", Context::class.java)
        method.invoke(null, context.applicationContext) as? DebugTtsDelegate
      }.getOrNull()
      cachedDelegate = loaded
      return loaded
    }
  }
}
