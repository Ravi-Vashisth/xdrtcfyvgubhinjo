package com.example.voicelab

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.engine.audio.AudioDspProcessor
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BlindVoiceMapping(
  val opaqueLabel: String,
  val engineId: String,
  val voiceId: String,
)

data class BlindPackExportResult(
  val zipFile: File,
  val mappings: List<BlindVoiceMapping>,
  val clipCount: Int,
)

/**
 * Exports a self-contained, loudness-matched blind listening & ASR WER test pack ZIP into
 * `context.cacheDir/` and shares via existing [FileProvider] (`shared_cache`).
 */
object BlindTestPackExporter {

  /** Assigns shuffled opaque labels (`Voice_A`, `Voice_B`, `Voice_C`, ...) with zero identity leakage. */
  fun createOpaqueLabelMap(
    candidates: List<Pair<String, String>>,
    random: Random = Random.Default,
  ): List<BlindVoiceMapping> {
    val distinct = candidates.distinct().shuffled(random)
    return distinct.mapIndexed { idx, (engineId, voiceId) ->
      val letter = ('A'.code + idx).toChar()
      val suffix = if (idx < 26) letter.toString() else "V${idx + 1}"
      BlindVoiceMapping(
        opaqueLabel = "Voice_$suffix",
        engineId = engineId,
        voiceId = voiceId,
      )
    }
  }

  suspend fun exportZip(
    context: Context,
    results: List<BakeoffResult>,
    suiteSummaries: Map<Pair<String, String>, SuiteObjectiveSummary>,
    rubrics: Map<Pair<String, String>, HumanRubricEntry>,
    random: Random = Random.Default,
  ): Result<BlindPackExportResult> = withContext(Dispatchers.IO) {
    runCatching {
      val validResults = results.filter {
        it.error == null && it.wavPath.isNotBlank() && File(it.wavPath).isFile
      }
      require(validResults.isNotEmpty()) {
        "Run at least one engine suite before exporting a Blind Test Pack."
      }

      val candidates = validResults.map { it.engine to it.voice }.distinct()
      val mappings = createOpaqueLabelMap(candidates, random)
      val labelByCandidate = mappings.associate { (it.engineId to it.voiceId) to it.opaqueLabel }
      val leaderboard = HumanRubricStore.computeLeaderboard(results, rubrics)

      val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
      val zipFile = File(context.cacheDir, "blind_test_pack_$ts.zip")
      val tmpWav = File(context.cacheDir, "blind_norm_tmp_$ts.wav")
      val groundTruthArr = JSONArray()
      var clipCount = 0

      try {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile), 32 * 1024)).use { zos ->
          // 1. Opaque loudness-matched WAV clips (`clips/Voice_A_us_en_1.wav`)
          val sortedResults = validResults.sortedWith(
            compareBy<BakeoffResult>({ labelByCandidate[it.engine to it.voice].orEmpty() }, { it.sentenceId }),
          )
          for (r in sortedResults) {
            val opaque = labelByCandidate[r.engine to r.voice] ?: continue
            val srcWav = File(r.wavPath)
            val pcmData = AudioDspProcessor.readPcmFromWav(srcWav) ?: continue
            AudioDspProcessor.writeNormalizedFadedWav(
              target = tmpWav,
              pcm = pcmData.pcm,
              sampleRate = pcmData.sampleRate,
              prePauseMs = 0L,
              postPauseMs = 0L,
              targetRmsRatio = AudioDspProcessor.DEFAULT_TARGET_RMS_RATIO,
              fadeDurationMs = 5,
            )
            val catSlug = r.bucket.lowercase(Locale.ROOT)
            val isEndurance = BakeoffBenchmarkSuite.isEnduranceSentence(r.sentenceId)
            val endSuffix = if (isEndurance) "_endurance" else ""
            val clipRelPath = "clips/${opaque}_${catSlug}_${r.sentenceId}$endSuffix.wav"
            zos.putNextEntry(ZipEntry(clipRelPath))
            tmpWav.inputStream().use { input -> input.copyTo(zos) }
            zos.closeEntry()
            clipCount++

            groundTruthArr.put(
              JSONObject().apply {
                put("clip", clipRelPath)
                put("voiceLabel", opaque)
                put("sentenceId", r.sentenceId)
                put("category", r.bucket)
                put("endurance", isEndurance)
                put("rawText", r.rawText)
                put("normalizedText", r.normalizedText)
              },
            )
          }

          // 2. native_rater_sheet.txt (blind, zero model names)
          writeTextEntry(
            zos = zos,
            name = "native_rater_sheet.txt",
            content = buildNativeRaterSheet(mappings, sortedResults, labelByCandidate),
          )

          // 3. ground_truth.json
          val gtRoot = JSONObject().apply {
            put("generatedAt", ts)
            put("clips", groundTruthArr)
          }
          writeTextEntry(zos, "ground_truth.json", gtRoot.toString(2))

          // 4. scorecard_full.csv (strict RFC-4180 escaped)
          writeTextEntry(
            zos = zos,
            name = "scorecard_full.csv",
            content = buildScorecardCsv(results, rubrics),
          )

          // 5. summary_leaderboard.md
          writeTextEntry(
            zos = zos,
            name = "summary_leaderboard.md",
            content = buildLeaderboardMarkdown(leaderboard, suiteSummaries),
          )

          // 6. whisper_eval.py (~40-line offline WER/CER helper)
          writeTextEntry(zos, "whisper_eval.py", WHISPER_EVAL_SCRIPT)

          // 7. ANSWER_KEY_DO_NOT_SHARE.txt
          writeTextEntry(
            zos = zos,
            name = "ANSWER_KEY_DO_NOT_SHARE.txt",
            content = buildAnswerKey(mappings, ts),
          )
        }
      } finally {
        runCatching { if (tmpWav.exists()) tmpWav.delete() }
      }

      BlindPackExportResult(
        zipFile = zipFile,
        mappings = mappings,
        clipCount = clipCount,
      )
    }
  }

  fun buildShareZipIntent(context: Context, zipFile: File): Intent {
    val authority = "${context.packageName}.fileprovider"
    val uri = FileProvider.getUriForFile(context, authority, zipFile)
    return Intent(Intent.ACTION_SEND).apply {
      type = "application/zip"
      putExtra(Intent.EXTRA_STREAM, uri)
      putExtra(Intent.EXTRA_SUBJECT, "Voice Lab Blind Test Pack (${zipFile.name})")
      clipData = ClipData.newRawUri(zipFile.name, uri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  }

  private fun writeTextEntry(zos: ZipOutputStream, name: String, content: String) {
    zos.putNextEntry(ZipEntry(name))
    zos.write(content.toByteArray(Charsets.UTF_8))
    zos.closeEntry()
  }

  internal fun buildNativeRaterSheet(
    mappings: List<BlindVoiceMapping>,
    sortedResults: List<BakeoffResult>,
    labelByCandidate: Map<Pair<String, String>, String>,
  ): String = buildString {
    appendLine("======================================================================")
    appendLine("FOLIO VOICE — BLIND NATIVE LISTENER RATING SHEET")
    appendLine("======================================================================")
    appendLine("Instructions:")
    appendLine("1. Listen to clips in clips/<Voice_X>_<category>_<id>.wav using headphones.")
    appendLine("2. Rate each blind Voice (1 = Poor, 3 = Acceptable, 5 = Studio Broadcast).")
    appendLine("3. Mark Needs Native Ear [X] if pronunciation/accent needs review.")
    appendLine("4. Engine and voice names are intentionally omitted for blind scoring.")
    appendLine()
    appendLine("PER-VOICE 10-PART RUBRIC:")
    mappings.forEach { m ->
      appendLine("----------------------------------------------------------------------")
      appendLine("CANDIDATE: ${m.opaqueLabel}")
      HumanRubricStore.CRITERIA.forEach { c ->
        appendLine("  [ /5] ${c.label} (${c.weightPercent}%)")
      }
      appendLine("  Needs Native Ear: [ ] Yes   [ ] No")
      appendLine("  Notes: ______________________________________________________________")
    }
    appendLine()
    appendLine("SENTENCE REFERENCE LIST:")
    val uniqueSentences = sortedResults.distinctBy { it.sentenceId }.sortedBy { it.sentenceId }
    uniqueSentences.forEach { s ->
      val voicesPresent = sortedResults
        .filter { it.sentenceId == s.sentenceId }
        .mapNotNull { labelByCandidate[it.engine to it.voice] }
        .distinct()
        .sorted()
        .joinToString(", ")
      val enduranceTag = if (BakeoffBenchmarkSuite.isEnduranceSentence(s.sentenceId)) {
        " [ENDURANCE PARAGRAPH - Listen First]"
      } else {
        ""
      }
      appendLine("S${s.sentenceId} [${s.bucket}]$enduranceTag (Clips: $voicesPresent)")
      appendLine("  Prompt: ${s.rawText}")
    }
  }

  fun buildScorecardCsv(
    results: List<BakeoffResult>,
    rubrics: Map<Pair<String, String>, HumanRubricEntry>,
  ): String = buildString {
    appendLine("${BakeoffResult.CSV_HEADER},humanWeightedScore,needsNativeEar,humanNotes")
    results.forEach { r ->
      val rubric = rubrics[r.engine to r.voice]
      val humanScore = if (rubric?.hasUserRatings == true) {
        String.format(Locale.ROOT, "%.1f", rubric.weightedScore())
      } else {
        ""
      }
      val needsEar = rubric?.needsNativeEar?.toString() ?: ""
      val notes = BakeoffResult.escapeCsv(rubric?.notes.orEmpty())
      appendLine("${r.toCsvRow()},$humanScore,$needsEar,$notes")
    }
  }

  private fun buildLeaderboardMarkdown(
    leaderboard: WinnerLeaderboard,
    suiteSummaries: Map<Pair<String, String>, SuiteObjectiveSummary>,
  ): String = buildString {
    appendLine("# Voice Lab Summary Leaderboard")
    appendLine()
    appendLine("> Note: Objective Health Score (/100) reflects automated acoustic & runtime telemetry only — not a substitute for human ears.")
    appendLine()
    appendLine("## Category Winners")
    appendLine("- **Overall**: ${leaderboard.overallWinner?.label ?: "N/A"}")
    appendLine("- **Best US EN**: ${leaderboard.bestUsEn?.label ?: "N/A"}")
    appendLine("- **Best UK EN**: ${leaderboard.bestUkEn?.label ?: "N/A"}")
    appendLine("- **Best Pure HI**: ${leaderboard.bestPureHi?.label ?: "N/A"}")
    appendLine("- **Best Hinglish**: ${leaderboard.bestHinglish?.label ?: "N/A"}")
    appendLine("- **Fastest / Lightest**: ${leaderboard.fastestLightest?.label ?: "N/A"}")
    appendLine()
    appendLine("## Candidate Scorecard")
    appendLine("| Candidate | Obj /100 | Human /100 | Mean RTF | Peak RSS MB | SNR dB | Loudness SD dB | Dropped | Outliers | Det Diff (ms / dB) |")
    appendLine("|---|---:|---:|---:|---:|---:|---:|---:|---:|---|")
    leaderboard.standings.forEach { st ->
      val sum = suiteSummaries[st.engineId to st.voiceId]
      val humanCol = if (st.humanRated) String.format(Locale.ROOT, "%.1f", st.humanScore) else "Unrated"
      val detCol = if (sum?.detDurationDiffMs != null && sum.detRmsDiffDb != null) {
        String.format(Locale.ROOT, "%d ms / %.2f dB", sum.detDurationDiffMs, sum.detRmsDiffDb)
      } else {
        "-"
      }
      appendLine(
        String.format(
          Locale.ROOT,
          "| %s | %.1f | %s | %.2f | %.1f | %.1f | %.2f | %d | %d | %s |",
          st.label,
          st.objectiveScore,
          humanCol,
          st.meanRtf,
          st.peakRssMb,
          sum?.meanSnrDb ?: 0f,
          sum?.loudnessConsistencySdDb ?: 0f,
          sum?.totalDroppedTokens ?: 0,
          sum?.outlierCount ?: 0,
          detCol,
        ),
      )
    }
  }

  private fun buildAnswerKey(mappings: List<BlindVoiceMapping>, ts: String): String = buildString {
    appendLine("ANSWER_KEY_DO_NOT_SHARE — Blind Test Pack ($ts)")
    appendLine("App: ${BuildConfig.APPLICATION_ID} (${BuildConfig.VERSION_NAME})")
    appendLine("WARNING: Keep this file out of blind rater folders.")
    appendLine()
    mappings.forEach { m ->
      val voiceDisplay = m.voiceId.ifBlank { "default" }
      appendLine("${m.opaqueLabel} => engine=${m.engineId}  voice=$voiceDisplay")
    }
  }

  internal val WHISPER_EVAL_SCRIPT = """
#!/usr/bin/env python3
import json, pathlib, re
from collections import defaultdict

def norm(s): return re.sub(r"[^\w\s]", "", s.lower()).split()
def edit(a, b):
    dp = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        prev, dp[0] = dp[0], i
        for j, y in enumerate(b, 1):
            prev, dp[j] = dp[j], prev if x == y else 1 + min(dp[j], dp[j - 1], prev)
    return dp[-1]

def transcribe(path):
    try:
        from faster_whisper import WhisperModel
        global _fw; _fw = globals().get("_fw") or WhisperModel("small", compute_type="int8")
        return " ".join(seg.text for seg in _fw.transcribe(str(path))[0]).strip()
    except ImportError:
        import whisper
        global _ow; _ow = globals().get("_ow") or whisper.load_model("small")
        return _ow.transcribe(str(path))["text"].strip()

gt = json.loads(pathlib.Path("ground_truth.json").read_text(encoding="utf-8"))
stats = defaultdict(lambda: [0, 0, 0, 0])
for row in gt["clips"]:
    hyp = transcribe(row["clip"])
    ref_w, hyp_w = norm(row["normalizedText"]), norm(hyp)
    we, ce = edit(ref_w, hyp_w), edit(list(" ".join(ref_w)), list(" ".join(hyp_w)))
    k = (row["voiceLabel"], row["category"])
    stats[k][0] += we; stats[k][1] += len(ref_w); stats[k][2] += ce; stats[k][3] += len(" ".join(ref_w))

print(f"{'Voice':<10} {'Category':<10} {'WER%':>7} {'CER%':>7}")
for (v, c), (we, wc, ce, cc) in sorted(stats.items()):
    print(f"{v:<10} {c:<10} {100*we/max(1,wc):>7.2f} {100*ce/max(1,cc):>7.2f}")
""".trimStart()
}
