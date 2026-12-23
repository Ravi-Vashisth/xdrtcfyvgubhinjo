package com.example.engine.audio

import java.io.Closeable

enum class TtsModelType {
  KOKORO,
  KITTEN,
  PIPER_VITS,
}

data class TtsEngineConfig(
  val modelType: TtsModelType,
  val modelPath: String,
  val tokensPath: String,
  val voicesPath: String = "",
  val lexiconPath: String = "",
  val dataDir: String = "",
  val lang: String = "",
  val numThreads: Int = 3,
  val expectedModelSha256: String = "",
)

/**
 * Structured error states returned by offline TTS backends so callers surface clean fallback
 * behavior without crashing on corrupt downloads, OOM, or OEM native loader failures.
 */
sealed class TtsEngineError(val message: String) {
  class MissingFile(path: String) : TtsEngineError("Required model file is missing or empty: $path")
  class UnsafePath(path: String) : TtsEngineError("Model path outside app-internal storage rejected: $path")
  class IntegrityMismatch(path: String) : TtsEngineError("SHA-256 verification failed for: $path")
  class EmptyTokensTable : TtsEngineError("Parsed tokens.txt table is empty")
  class InvalidVoicesTable(reason: String) : TtsEngineError("Invalid voices.bin layout: $reason")
  class NativeLoadFailed(cause: String) : TtsEngineError("ONNX Runtime native library failed to load: $cause")
  class SessionInitFailed(cause: String) : TtsEngineError("ONNX session initialization failed: $cause")
  class OutOfMemory(cause: String) : TtsEngineError("Insufficient memory to initialize ONNX session: $cause")
  class SynthesisFailed(cause: String) : TtsEngineError("Speech synthesis failed: $cause")
}

/**
 * Minimal engine seam so future V1.1 offline models (Paradee-8M, Indic Tiny, Mithi) plug in
 * cleanly without touching `ReaderPlayerViewModel` or Media3 playback.
 */
interface TtsBackend : Closeable {
  val sampleRateHz: Int

  fun synthesize(
    text: String,
    speakerId: Int,
    languageHint: String = "",
  ): FloatArray?
}
