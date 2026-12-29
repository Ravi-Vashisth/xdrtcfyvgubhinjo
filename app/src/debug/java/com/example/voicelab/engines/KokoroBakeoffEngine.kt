package com.example.voicelab.engines

import android.content.Context
import com.example.data.ModelDownloadWorker
import com.example.engine.audio.KokoroOrtEngine
import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.audio.KokoroVoiceGroup
import com.example.engine.audio.TtsEngineConfig
import com.example.engine.audio.TtsModelType
import com.example.engine.speech.FolioBooksLoader
import com.example.engine.text.HindiDevanagariG2p
import com.example.engine.text.KokoroTokenizer
import com.example.voicelab.BakeoffAudio
import com.example.voicelab.BakeoffEngine
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Engine A baseline wrapping our shipping [KokoroOrtEngine] directly with zero edits to src/main/.
 * Uses raw float output from [KokoroOrtEngine.synthesize] so VoiceLabHarness can measure exact
 * pre-DSP peak/clipping and run the identical [AudioDspProcessor] pipeline across all engines.
 */
class KokoroBakeoffEngine(
  private val context: Context,
) : BakeoffEngine {
  override val id: String = "kokoro"

  private var ortEngine: KokoroOrtEngine? = null

  override val sampleRateHz: Int
    get() = ortEngine?.sampleRateHz ?: KokoroOrtEngine.DEFAULT_SAMPLE_RATE

  override suspend fun load(dir: File): Result<String> = withContext(Dispatchers.IO) {
    close()
    val modelDir = resolveKokoroDir(dir)
      ?: return@withContext Result.failure(
        IllegalStateException("Kokoro model.onnx/tokens.txt/voices.bin not found in ${dir.name} or filesDir/kokoro/"),
      )

    val books = runCatching {
      FolioBooksLoader.getCachedSpeechBooks() ?: FolioBooksLoader.loadSpeechBooks(context.applicationContext)
    }.getOrNull()

    val engine = KokoroOrtEngine(context.applicationContext)
    engine.setSpeechBooks(books)
    val lexiconFile = listOf("lexicon-us-en.txt", "lexicon.txt")
      .map { File(modelDir, it) }
      .firstOrNull { it.isFile && it.length() > 0L }

    val threads = KokoroOrtEngine.recommendedThreadsForCores(Runtime.getRuntime().availableProcessors())
    val config = TtsEngineConfig(
      modelType = TtsModelType.KOKORO,
      modelPath = File(modelDir, "model.onnx").absolutePath,
      voicesPath = File(modelDir, "voices.bin").absolutePath,
      tokensPath = File(modelDir, "tokens.txt").absolutePath,
      lexiconPath = lexiconFile?.absolutePath.orEmpty(),
      numThreads = threads,
    )

    val ok = engine.initialize(config, allowedRootDir = modelDir)
    if (!ok) {
      val reason = engine.lastError?.message ?: "KokoroOrtEngine.initialize() returned false"
      engine.close()
      return@withContext Result.failure(IllegalStateException(reason))
    }

    ortEngine = engine
    Result.success(
      "Loaded Kokoro (${engine.numSpeakers} speakers, ${engine.activeNumThreads}t, ${engine.activeMemoryTier}) from ${modelDir.name}",
    )
  }

  override suspend fun synthesize(
    text: String,
    voice: String,
    lang: String,
  ): BakeoffAudio = withContext(Dispatchers.IO) {
    val engine = checkNotNull(ortEngine) { "KokoroBakeoffEngine not loaded" }
    val blendComponents = if (voice.isNotBlank()) {
      KokoroVoiceCatalog.resolveBlendComponents(voice, engine.numSpeakers)
    } else {
      null
    }
    if (blendComponents != null) {
      val blendProfile = KokoroVoiceCatalog.blendByKey(voice)
      val languageHint = if (blendProfile?.language?.startsWith("hi") == true || lang.startsWith("hi")) "hi" else "en"
      val dropped = probeDroppedTokens(engine, text, languageHint)
      val t0 = System.nanoTime()
      val samples = engine.synthesizeWithBlend(
        text = text,
        languageHint = languageHint,
        components = blendComponents,
      ) ?: throw IllegalStateException(engine.lastError?.message ?: "Kokoro blend returned null audio")
      val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
      return@withContext BakeoffAudio(
        samples = samples,
        voice = voice,
        ttfaMs = elapsedMs,
        droppedTokens = dropped,
      )
    }

    val (speakerId, resolvedVoice, languageHint) = resolveVoiceAndLang(engine.numSpeakers, voice, lang)
    val dropped = probeDroppedTokens(engine, text, languageHint)
    val t0 = System.nanoTime()
    val samples = engine.synthesize(
      text = text,
      speakerId = speakerId,
      languageHint = languageHint,
    ) ?: throw IllegalStateException(engine.lastError?.message ?: "Kokoro returned null audio")
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
    BakeoffAudio(
      samples = samples,
      voice = resolvedVoice,
      ttfaMs = elapsedMs,
      droppedTokens = dropped,
    )
  }

  override fun close() {
    ortEngine?.close()
    ortEngine = null
  }

  private fun resolveKokoroDir(overrideDir: File): File? {
    if (hasKokoroTriplet(overrideDir)) return overrideDir
    val appDir = ModelDownloadWorker.kokoroDir(context.applicationContext)
    if (hasKokoroTriplet(appDir)) return appDir
    return null
  }

  private fun hasKokoroTriplet(dir: File): Boolean =
    dir.isDirectory &&
      File(dir, "model.onnx").let { it.isFile && it.length() > 0L } &&
      File(dir, "tokens.txt").let { it.isFile && it.length() > 0L } &&
      File(dir, "voices.bin").let { it.isFile && it.length() > 0L }

  private fun resolveVoiceAndLang(
    numSpeakers: Int,
    requestedVoice: String,
    lang: String,
  ): Triple<Int, String, String> {
    if (requestedVoice.isNotBlank()) {
      val catalogMeta = KokoroVoiceCatalog.voiceByKey(requestedVoice, numSpeakers)
      if (catalogMeta != null) {
        val hint = if (catalogMeta.group == KokoroVoiceGroup.HINDI || lang.startsWith("hi")) "hi" else "en"
        return Triple(catalogMeta.speakerId, catalogMeta.key, hint)
      }
      return when (requestedVoice) {
        "af_heart" -> Triple(if (numSpeakers >= 28) 3 else 0, "af_heart", "en")
        "bf_emma" -> Triple(if (numSpeakers >= 28) 21 else 7.coerceAtMost(numSpeakers - 1), "bf_emma", "en")
        "hf_alpha" -> Triple(if (numSpeakers >= 35) 31 else 0, "hf_alpha", "hi")
        "hf_beta" -> Triple(if (numSpeakers >= 35) 32 else 0, "hf_beta", "hi")
        else -> Triple(0, requestedVoice, if (lang.startsWith("hi")) "hi" else "en")
      }
    }
    return when {
      lang == "hi" && numSpeakers >= 35 -> Triple(31, "hf_alpha", "hi")
      lang == "hinglish" && numSpeakers >= 35 -> Triple(32, "hf_beta", "hi")
      lang == "en-GB" -> Triple(if (numSpeakers >= 28) 21 else 7.coerceAtMost(numSpeakers - 1), "bf_emma", "en")
      else -> Triple(if (numSpeakers >= 28) 3 else 0, "af_heart", "en")
    }
  }

  private fun probeDroppedTokens(
    engine: KokoroOrtEngine,
    text: String,
    languageHint: String,
  ): List<String> {
    val supported = engine.supportedTokenCodepoints ?: return emptyList()
    val dropped = linkedSetOf<String>()
    if (languageHint == "hi" && HindiDevanagariG2p.containsDevanagari(text)) {
      val ipa = HindiDevanagariG2p.toIpa(
        text = text,
        supportedCodepoints = supported,
        englishLexicon = engine.englishLexicon,
      )
      for (cp in ipa.codePoints().toArray()) {
        if (!Character.isWhitespace(cp) && cp !in supported) {
          dropped += String(Character.toChars(cp))
        }
      }
      return dropped.toList()
    }
    // Lightweight token-table check for raw punctuation/symbols that KokoroTokenizer would drop.
    val normalized = KokoroTokenizer.normalizeForTokenization(text)
    for (cp in normalized.codePoints().toArray()) {
      if (!Character.isWhitespace(cp) && !Character.isLetterOrDigit(cp) && cp !in supported) {
        dropped += String(Character.toChars(cp))
      }
    }
    return dropped.toList()
  }
}
