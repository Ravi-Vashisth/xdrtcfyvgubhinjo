package com.example.voicelab

import java.io.File
import java.util.Locale

interface BakeoffEngine : AutoCloseable {
  val id: String
  val sampleRateHz: Int
  suspend fun load(dir: File): Result<String>
  suspend fun synthesize(text: String, voice: String, lang: String): BakeoffAudio
  fun diagnosticsSummary(): String = ""
}

data class BakeoffAudio(
  val samples: FloatArray,
  val voice: String,
  val ttfaMs: Long,
  val droppedTokens: List<String> = emptyList(),
)

data class BakeoffSentence(
  val id: Int,
  val bucket: String,
  val lang: String,
  val rawText: String,
)

data class BakeoffResult(
  val engine: String,
  val sentenceId: Int,
  val bucket: String,
  val voice: String,
  val synthMs: Long,
  val ttfaMs: Long,
  val audioMs: Long,
  val rtf: Float,
  val peakBeforeDsp: Float,
  val clippedRaw: Int,
  val peakAfterDsp: Float,
  val rssMemMb: Float,
  val droppedTokens: List<String>,
  val wavPath: String,
  val rawText: String,
  val normalizedText: String,
  val metrics: ObjectiveSentenceMetrics = ObjectiveSentenceMetrics(),
  val error: String? = null,
) {
  fun toCsvRow(): String {
    val dropped = droppedTokens.joinToString("|")
    return listOf(
      escapeCsv(engine),
      escapeCsv(voice),
      sentenceId.toString(),
      escapeCsv(bucket),
      metrics.coldLoadMs.toString(),
      synthMs.toString(),
      ttfaMs.toString(),
      audioMs.toString(),
      String.format(Locale.ROOT, "%.3f", rtf),
      String.format(Locale.ROOT, "%.1f", rssMemMb),
      String.format(Locale.ROOT, "%.1f", metrics.deltaRssMb),
      escapeCsv(metrics.thermalStatus),
      String.format(Locale.ROOT, "%.4f", peakBeforeDsp),
      clippedRaw.toString(),
      String.format(Locale.ROOT, "%.4f", peakAfterDsp),
      String.format(Locale.ROOT, "%.5f", metrics.dcOffset),
      String.format(Locale.ROOT, "%.2f", metrics.activeRmsDb),
      String.format(Locale.ROOT, "%.2f", metrics.noiseFloorDb),
      String.format(Locale.ROOT, "%.2f", metrics.snrEstimateDb),
      String.format(Locale.ROOT, "%.4f", metrics.zcrBrightness),
      metrics.leadingSilenceMs.toString(),
      metrics.trailingSilenceMs.toString(),
      metrics.internalPauseCount.toString(),
      metrics.longestInternalPauseMs.toString(),
      String.format(Locale.ROOT, "%.3f", metrics.speechRatio),
      String.format(Locale.ROOT, "%.1f", metrics.wordsPerMinute),
      String.format(Locale.ROOT, "%.2f", metrics.energyDynamicRangeDb),
      String.format(Locale.ROOT, "%.1f", metrics.pitchMedianHz),
      String.format(Locale.ROOT, "%.3f", metrics.voicedFrameRatio),
      String.format(Locale.ROOT, "%.2f", metrics.pitchStdevSemitones),
      metrics.droppedTokenCount.toString(),
      metrics.durationOutlier.toString(),
      String.format(Locale.ROOT, "%.1f", metrics.objectiveHealthScore),
      escapeCsv(dropped),
      escapeCsv(rawText),
      escapeCsv(normalizedText),
      escapeCsv(error.orEmpty()),
    ).joinToString(",")
  }

  companion object {
    const val CSV_HEADER =
      "engine,voice,sentenceId,bucket,coldLoadMs,synthMs,ttfaMs,audioMs,rtf,peakRssMb,deltaRssMb," +
        "thermalStatus,peakBeforeDsp,clippedRaw,peakAfterDsp,dcOffset,activeRmsDb,noiseFloorDb," +
        "snrEstimateDb,zcrBrightness,leadingSilenceMs,trailingSilenceMs,internalPauseCount," +
        "longestInternalPauseMs,speechRatio,wordsPerMinute,energyDynamicRangeDb,pitchMedianHz," +
        "voicedFrameRatio,pitchStdevSemitones,droppedTokenCount,durationOutlier,objectiveHealthScore," +
        "droppedTokens,rawText,normalizedText,error"

    /** Strict RFC-4180 CSV field escaping. */
    fun escapeCsv(value: String): String {
      val needsQuoting = value.indexOfAny(charArrayOf(',', '"', '\n', '\r')) >= 0
      if (!needsQuoting) return value
      val escaped = value.replace("\"", "\"\"")
      return "\"$escaped\""
    }
  }
}

data class VoiceLabEngineSpec(
  val id: String,
  val displayName: String,
  val licenseLabel: String,
  val expectedFiles: List<String>,
  val isWired: Boolean,
)

object VoiceLabCatalog {
  val ENGINE_SPECS: List<VoiceLabEngineSpec> = listOf(
    VoiceLabEngineSpec(
      id = "kokoro",
      displayName = "Engine A: Kokoro-82M (Baseline)",
      licenseLabel = "Apache-2.0 • Uses app filesDir/kokoro/ automatically",
      expectedFiles = listOf("model.onnx", "tokens.txt", "voices.bin"),
      isWired = true,
    ),
    VoiceLabEngineSpec(
      id = "mesm_tts",
      displayName = "Engine E: Mesm-TTS (9 Voices, US/UK)",
      licenseLabel = "Apache-2.0 • Per-voice ONNX (zero eSpeak-NG)",
      expectedFiles = listOf("tokenizer.json", "wren.onnx"),
      isWired = true,
    ),
    VoiceLabEngineSpec(
      id = "indic_tiny_en",
      displayName = "Engine F: Indic Tiny TTS English",
      licenseLabel = "CC-BY-4.0 acoustic + MIT Vocos (Indian English)",
      expectedFiles = listOf(
        "text_encoder.onnx",
        "flow_decoder.onnx",
        "vocoder.onnx",
        "config.json",
        "onnx_manifest.json",
      ),
      isWired = true,
    ),
    VoiceLabEngineSpec(
      id = "indic_tiny_hi",
      displayName = "Engine B: Indic Tiny TTS Hindi",
      licenseLabel = "CC-BY-4.0 acoustic + MIT Vocos (no Dakshina romanised/)",
      expectedFiles = listOf(
        "text_encoder.onnx",
        "flow_decoder.onnx",
        "vocoder.onnx",
        "config.json",
        "onnx_manifest.json",
      ),
      isWired = true,
    ),
    VoiceLabEngineSpec(
      id = "mithi_edge",
      displayName = "Engine C: Oomni/mithi-v1-edge",
      licenseLabel = "Apache-2.0 • Pure-Kotlin G2P (zero eSpeak-NG)",
      expectedFiles = listOf(
        "bert.onnx.gz",
        "config.json",
        "decoder.onnx.gz",
        "depth.bin.gz",
        "depth.json",
        "mithi.json",
        "old2new.npy.gz",
        "reader.onnx.gz",
        "spiece.model.gz",
        "voices.json",
        "writer_kv.onnx.gz",
        "writer_mem.onnx.gz",
        "writer_step.onnx.gz",
      ),
      isWired = true,
    ),
    VoiceLabEngineSpec(
      id = "phonon_en",
      displayName = "Engine D: Phonon-31M-EN",
      licenseLabel = "Apache-2.0 • Streaming flow_lm + mimi_decoder",
      expectedFiles = listOf(
        "model_int8.onnx",
        "model_int8.onnx_data",
        "mimi_decoder_int8.onnx",
        "mimi_decoder_int8.onnx_data",
        "config.json",
        "tokenizer.json",
        "tokenizer_config.json",
        "voices.jsonl",
        "default.bin",
      ),
      isWired = true,
    ),
  )

  val BENCHMARK_SUITE: List<BakeoffSentence> =
    BakeoffBenchmarkSuite.sentencesFor(BenchmarkMode.QUICK).map {
      BakeoffSentence(id = it.id, bucket = it.bucket, lang = it.lang, rawText = it.rawText)
    }
}
