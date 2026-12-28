package com.example.voicelab

import java.io.File
import java.util.Locale

interface BakeoffEngine : AutoCloseable {
  val id: String; val sampleRateHz: Int
  suspend fun load(dir: File): Result<String>
  suspend fun synthesize(text: String, voice: String, lang: String): BakeoffAudio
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
  val normalizedText: String,
  val error: String? = null,
) {
  fun toCsvRow(): String {
    val dropped = droppedTokens.joinToString("|").replace(',', ';')
    return String.format(
      Locale.ROOT,
      "%s,%s,%d,%s,%d,%d,%d,%.3f,%.4f,%d,%.4f,%.1f,\"%s\"",
      engine,
      voice,
      sentenceId,
      bucket,
      synthMs,
      ttfaMs,
      audioMs,
      rtf,
      peakBeforeDsp,
      clippedRaw,
      peakAfterDsp,
      rssMemMb,
      dropped,
    )
  }

  companion object {
    const val CSV_HEADER =
      "engine,voice,sentenceId,bucket,synthMs,ttfaMs,audioMs,rtf,peakBeforeDsp,clippedRaw,peakAfterDsp,rssMemMb,droppedTokens"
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
      id = "indic_tiny_hi",
      displayName = "Engine B: Indic Tiny TTS Hindi",
      licenseLabel = "CC-BY-4.0 acoustic + MIT Vocos (no Dakshina romanised/)",
      expectedFiles = listOf(
        "text_encoder.onnx",
        "flow_decoder.onnx",
        "vocoder.onnx",
        "onnx_manifest.json",
      ),
      isWired = false,
    ),
    VoiceLabEngineSpec(
      id = "mithi_edge",
      displayName = "Engine C: Oomni/mithi-v1-edge",
      licenseLabel = "Apache-2.0 • Pure-Kotlin G2P planned (zero eSpeak-NG)",
      expectedFiles = listOf(
        "bert.onnx.gz",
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
      isWired = false,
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
      isWired = false,
    ),
  )

  val BENCHMARK_SUITE: List<BakeoffSentence> = listOf(
    BakeoffSentence(
      id = 1,
      bucket = "US_EN",
      lang = "en-US",
      rawText = "Dr. R. K. Sharma joined the morning Zoom call and ordered 2 L of milk before reviewing the quarterly draft.",
    ),
    BakeoffSentence(
      id = 2,
      bucket = "US_EN",
      lang = "en-US",
      rawText = "When you read quietly at night, gentle pacing makes long technical chapters feel effortless to follow.",
    ),
    BakeoffSentence(
      id = 3,
      bucket = "UK_EN",
      lang = "en-GB",
      rawText = "Please check the revised schedule before Tuesday; the committee intends to organise the theatre programme calmly.",
    ),
    BakeoffSentence(
      id = 4,
      bucket = "UK_EN",
      lang = "en-GB",
      rawText = "Although the harbour mist deepened after dusk, the lighthouse beam kept a steady rhythm across the bay.",
    ),
    BakeoffSentence(
      id = 5,
      bucket = "PURE_HI",
      lang = "hi",
      rawText = "आज सुबह मौसम साफ था और बच्चे पार्क में खुशी से खेल रहे थे।",
    ),
    BakeoffSentence(
      id = 6,
      bucket = "PURE_HI",
      lang = "hi",
      rawText = "कृपया अपनी किताब का दूसरा अध्याय ध्यान से पढ़ें और मुख्य बिंदुओं को नोट करें।",
    ),
    BakeoffSentence(
      id = 7,
      bucket = "HINGLISH",
      lang = "hinglish",
      rawText = "FY 2025-26 में कंपनी का मुनाफ़ा ₹12.5 Cr रहा है और RBI ने नई GST गाइडलाइन जारी की पर रिपोर्ट अभी ड्राफ्ट है।",
    ),
    BakeoffSentence(
      id = 8,
      bucket = "HINGLISH",
      lang = "hinglish",
      rawText = "Dr. R. K. Sharma ने Zoom पर बताया कि 2 L of milk का खर्च छोटा है और टीम का फोकस क्वालिटी पर है।",
    ),
  )
}
