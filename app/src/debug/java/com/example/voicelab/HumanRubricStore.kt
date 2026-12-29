package com.example.voicelab

import android.content.Context
import org.json.JSONObject

data class RubricCriterion(
  val key: String,
  val label: String,
  val weightPercent: Int,
)

data class HumanRubricEntry(
  val engineId: String,
  val voiceId: String,
  val scores: Map<String, Int> = HumanRubricStore.defaultScores(),
  val needsNativeEar: Boolean = false,
  val notes: String = "",
  val hasUserRatings: Boolean = false,
) {
  fun weightedScore(): Float = HumanRubricStore.computeWeightedScore(scores)
}

data class CandidateStanding(
  val engineId: String,
  val voiceId: String,
  val objectiveScore: Float,
  val humanScore: Float,
  val humanRated: Boolean,
  val needsNativeEar: Boolean,
  val meanRtf: Float,
  val peakRssMb: Float,
  val usEnScore: Float?,
  val ukEnScore: Float?,
  val pureHiScore: Float?,
  val hinglishScore: Float?,
  val combinedScore: Float,
) {
  val label: String
    get() = if (voiceId.isBlank()) engineId else "$engineId ($voiceId)"
}

data class WinnerLeaderboard(
  val standings: List<CandidateStanding>,
  val bestUsEn: CandidateStanding?,
  val bestUkEn: CandidateStanding?,
  val bestPureHi: CandidateStanding?,
  val bestHinglish: CandidateStanding?,
  val fastestLightest: CandidateStanding?,
  val overallWinner: CandidateStanding?,
)

/**
 * 10-part weighted human rubric persisted per `(engineId, voiceId)` in debug `SharedPreferences`,
 * kept strictly separate from Objective Health Score (`/100`) while feeding a transparent
 * Winner Leaderboard across categories.
 */
object HumanRubricStore {
  const val PREFS_NAME = "voice_lab_rubric"

  val CRITERIA: List<RubricCriterion> = listOf(
    RubricCriterion("naturalness", "1. Naturalness & Prosody", 20),
    RubricCriterion("pronunciation", "2. Pronunciation & Stress", 15),
    RubricCriterion("accent", "3. Language / Accent Authenticity", 12),
    RubricCriterion("hinglish", "4. Mixed Hindi-English Smoothness", 10),
    RubricCriterion("numbers_abbrev", "5. Numbers, Currency & Abbreviations", 10),
    RubricCriterion("comfort", "6. Listening Comfort (30+ min)", 10),
    RubricCriterion("pacing", "7. Pacing, Pauses & Rhythm", 8),
    RubricCriterion("expressiveness", "8. Expressiveness & Emotion Fit", 5),
    RubricCriterion("cleanliness", "9. Cleanliness (Artifacts / Cuts)", 5),
    RubricCriterion("reliability", "10. Speed / Reliability / Memory", 5),
  )

  fun defaultScores(): Map<String, Int> = CRITERIA.associate { it.key to 3 }

  /** Computes exact `/100` score: weights sum to 100 (`20+15+12+10+10+10+8+5+5+5 = 100`). */
  fun computeWeightedScore(scores: Map<String, Int>): Float {
    var total = 0f
    for (criterion in CRITERIA) {
      val s = (scores[criterion.key] ?: 3).coerceIn(1, 5)
      total += (s.toFloat() / 5f) * criterion.weightPercent.toFloat()
    }
    return total.coerceIn(0f, 100f)
  }

  private fun storageKey(engineId: String, voiceId: String): String =
    "rubric_${engineId.trim()}::${voiceId.trim()}"

  fun load(context: Context, engineId: String, voiceId: String): HumanRubricEntry {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(storageKey(engineId, voiceId), null) ?: return HumanRubricEntry(
      engineId = engineId,
      voiceId = voiceId,
    )
    return runCatching {
      val obj = JSONObject(raw)
      val scoresObj = obj.optJSONObject("scores")
      val parsedScores = mutableMapOf<String, Int>()
      for (c in CRITERIA) {
        parsedScores[c.key] = (scoresObj?.optInt(c.key, 3) ?: 3).coerceIn(1, 5)
      }
      HumanRubricEntry(
        engineId = engineId,
        voiceId = voiceId,
        scores = parsedScores,
        needsNativeEar = obj.optBoolean("needsNativeEar", false),
        notes = obj.optString("notes", ""),
        hasUserRatings = obj.optBoolean("hasUserRatings", false),
      )
    }.getOrDefault(HumanRubricEntry(engineId = engineId, voiceId = voiceId))
  }

  fun save(context: Context, entry: HumanRubricEntry) {
    val obj = JSONObject().apply {
      put("needsNativeEar", entry.needsNativeEar)
      put("notes", entry.notes)
      put("hasUserRatings", entry.hasUserRatings)
      val scoresObj = JSONObject()
      for (c in CRITERIA) {
        scoresObj.put(c.key, (entry.scores[c.key] ?: 3).coerceIn(1, 5))
      }
      put("scores", scoresObj)
    }
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().putString(storageKey(entry.engineId, entry.voiceId), obj.toString()).apply()
  }

  fun loadAllForCandidates(
    context: Context,
    candidates: Collection<Pair<String, String>>,
  ): Map<Pair<String, String>, HumanRubricEntry> =
    candidates.distinct().associateWith { (e, v) -> load(context, e, v) }

  fun computeLeaderboard(
    results: List<BakeoffResult>,
    rubrics: Map<Pair<String, String>, HumanRubricEntry>,
  ): WinnerLeaderboard {
    val validByCandidate = results
      .filter { it.error == null && it.metrics.audioMs > 0L }
      .groupBy { it.engine to it.voice }

    val standings = validByCandidate.map { (key, rows) ->
      val (engineId, voiceId) = key
      val objScore = rows.map { it.metrics.objectiveHealthScore }.average().toFloat()
      val rubric = rubrics[key]
      val humanScore = rubric?.weightedScore() ?: 0f
      val humanRated = rubric?.hasUserRatings == true
      val meanRtf = rows.map { it.rtf }.average().toFloat()
      val peakRss = rows.maxOf { it.rssMemMb }

      fun bucketAvg(bucket: String): Float? {
        val sub = rows.filter { it.bucket == bucket }
        if (sub.isEmpty()) return null
        val objBucket = sub.map { it.metrics.objectiveHealthScore }.average().toFloat()
        return if (humanRated) 0.55f * humanScore + 0.45f * objBucket else objBucket
      }

      val combined = if (humanRated) {
        0.65f * humanScore + 0.35f * objScore
      } else {
        objScore
      }

      CandidateStanding(
        engineId = engineId,
        voiceId = voiceId,
        objectiveScore = objScore,
        humanScore = humanScore,
        humanRated = humanRated,
        needsNativeEar = rubric?.needsNativeEar == true,
        meanRtf = meanRtf,
        peakRssMb = peakRss,
        usEnScore = bucketAvg(BakeoffBenchmarkSuite.BUCKET_US_EN),
        ukEnScore = bucketAvg(BakeoffBenchmarkSuite.BUCKET_UK_EN),
        pureHiScore = bucketAvg(BakeoffBenchmarkSuite.BUCKET_PURE_HI),
        hinglishScore = bucketAvg(BakeoffBenchmarkSuite.BUCKET_HINGLISH),
        combinedScore = combined,
      )
    }.sortedByDescending { it.combinedScore }

    return WinnerLeaderboard(
      standings = standings,
      bestUsEn = standings.filter { it.usEnScore != null }.maxByOrNull { it.usEnScore!! },
      bestUkEn = standings.filter { it.ukEnScore != null }.maxByOrNull { it.ukEnScore!! },
      bestPureHi = standings.filter { it.pureHiScore != null }.maxByOrNull { it.pureHiScore!! },
      bestHinglish = standings.filter { it.hinglishScore != null }.maxByOrNull { it.hinglishScore!! },
      fastestLightest = standings
        .filter { it.meanRtf > 0f }
        .minByOrNull { it.meanRtf + (it.peakRssMb / 2000f) },
      overallWinner = standings.firstOrNull(),
    )
  }
}
