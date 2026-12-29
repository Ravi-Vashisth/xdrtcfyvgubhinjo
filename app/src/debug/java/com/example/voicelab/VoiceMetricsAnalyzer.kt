package com.example.voicelab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.example.engine.audio.AudioDspProcessor
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

enum class MetricHealth(val badge: String) {
  GREEN("OK"),
  AMBER("WARN"),
  RED("FAIL"),
}

data class ObjectiveSentenceMetrics(
  val coldLoadMs: Long = 0L,
  val synthMs: Long = 0L,
  val ttfaMs: Long = 0L,
  val audioMs: Long = 0L,
  val rtf: Float = 0f,
  val peakRssMb: Float = 0f,
  val deltaRssMb: Float = 0f,
  val thermalStatus: String = "UNKNOWN",
  val peakBeforeDsp: Float = 0f,
  val clippedRawCount: Int = 0,
  val peakAfterDsp: Float = 0f,
  val dcOffset: Float = 0f,
  val activeRmsDb: Float = -96f,
  val noiseFloorDb: Float = -96f,
  val snrEstimateDb: Float = 0f,
  val zcrBrightness: Float = 0f,
  val leadingSilenceMs: Long = 0L,
  val trailingSilenceMs: Long = 0L,
  val internalPauseCount: Int = 0,
  val longestInternalPauseMs: Long = 0L,
  val speechRatio: Float = 0f,
  val wordsPerMinute: Float = 0f,
  val energyDynamicRangeDb: Float = 0f,
  val pitchMedianHz: Float = 0f,
  val voicedFrameRatio: Float = 0f,
  val pitchStdevSemitones: Float = 0f,
  val droppedTokenCount: Int = 0,
  val durationOutlier: Boolean = false,
  val objectiveHealthScore: Float = 0f,
) {
  val rtfHealth: MetricHealth
    get() = when {
      rtf <= 0f -> MetricHealth.RED
      rtf <= 0.65f -> MetricHealth.GREEN
      rtf <= 1.0f -> MetricHealth.AMBER
      else -> MetricHealth.RED
    }

  val clippingHealth: MetricHealth
    get() = when {
      clippedRawCount == 0 && peakAfterDsp <= AudioDspProcessor.MAX_PEAK + 0.01f -> MetricHealth.GREEN
      clippedRawCount <= 5 && peakAfterDsp <= AudioDspProcessor.MAX_PEAK + 0.02f -> MetricHealth.AMBER
      else -> MetricHealth.RED
    }

  val snrHealth: MetricHealth
    get() = when {
      snrEstimateDb >= 24f -> MetricHealth.GREEN
      snrEstimateDb >= 14f -> MetricHealth.AMBER
      else -> MetricHealth.RED
    }

  val droppedHealth: MetricHealth
    get() = when {
      droppedTokenCount == 0 -> MetricHealth.GREEN
      droppedTokenCount <= 2 -> MetricHealth.AMBER
      else -> MetricHealth.RED
    }

  val pacingHealth: MetricHealth
    get() = when {
      !durationOutlier && wordsPerMinute in 105f..210f && leadingSilenceMs <= 500L && trailingSilenceMs <= 600L ->
        MetricHealth.GREEN
      !durationOutlier && wordsPerMinute in 80f..250f -> MetricHealth.AMBER
      else -> MetricHealth.RED
    }
}

data class SuiteObjectiveSummary(
  val engineId: String,
  val voiceId: String,
  val totalCount: Int,
  val okCount: Int,
  val coldLoadMs: Long,
  val meanRtf: Float,
  val peakRssMb: Float,
  val meanSnrDb: Float,
  val loudnessConsistencySdDb: Float,
  val meanObjectiveScore: Float,
  val totalDroppedTokens: Int,
  val outlierCount: Int,
  val detDurationDiffMs: Long? = null,
  val detRmsDiffDb: Float? = null,
)

/**
 * Pure-Kotlin 18-metric acoustic & runtime analyzer running off the main thread (`Dispatchers.Default`).
 * Computes autocorrelation F0 (70-400 Hz, 30ms frame / 10ms hop), silence framing, SNR, ZCR,
 * raw clipping/DC checks, and an explicit Objective Health Score (/100).
 *
 * NOTE: Automated acoustic hints only — not a substitute for human listening evaluation.
 */
object VoiceMetricsAnalyzer {

  const val ACOUSTIC_HINTS_DISCLAIMER =
    "Automated acoustic hints — not a substitute for human ears!"

  private const val MIN_DB = -96f
  private const val ACTIVE_FRAME_THRESHOLD = 0.0056234f // -45 dBFS
  private const val F0_MIN_HZ = 70.0
  private const val F0_MAX_HZ = 400.0
  private const val F0_VOICED_THRESHOLD = 0.55f
  private const val INTERNAL_PAUSE_MIN_MS = 120L

  fun readThermalStatus(context: Context?): String {
    if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "UNKNOWN"
    return runCatching {
      val pm = context.getSystemService(PowerManager::class.java) ?: return@runCatching "UNKNOWN"
      when (pm.currentThermalStatus) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN"
      }
    }.getOrDefault("UNKNOWN")
  }

  /**
   * Subtracts exact float mean across finite samples before DSP normalization to eliminate DC bias.
   */
  fun removeExactClipMean(samples: FloatArray): FloatArray {
    if (samples.isEmpty()) return samples
    var sum = 0.0
    var count = 0
    for (s in samples) {
      if (s.isFinite()) {
        sum += s.toDouble()
        count++
      }
    }
    if (count == 0) return samples
    val mean = (sum / count).toFloat()
    if (abs(mean) <= 1e-6f) return samples
    return FloatArray(samples.size) { i ->
      val s = samples[i]
      if (s.isFinite()) s - mean else s
    }
  }

  /**
   * Analyzes raw float waveform (pre-DSP) + final 16-bit PCM (post-DSP) and timing/memory telemetry.
   */
  fun analyze(
    rawFloatSamples: FloatArray,
    finalPcm: ShortArray,
    sampleRateHz: Int,
    wordCount: Int,
    droppedTokens: List<String> = emptyList(),
    coldLoadMs: Long = 0L,
    synthMs: Long = 0L,
    ttfaMs: Long = synthMs,
    peakRssMb: Float = 0f,
    deltaRssMb: Float = 0f,
    thermalStatus: String = "UNKNOWN",
  ): ObjectiveSentenceMetrics {
    val safeRate = sampleRateHz.coerceAtLeast(8000)

    // 1. Raw pre-DSP float diagnostics (DC offset, raw peak, clipped samples > 1.0)
    var rawSum = 0.0
    var rawFinite = 0
    for (s in rawFloatSamples) {
      if (s.isFinite()) {
        rawSum += s.toDouble()
        rawFinite++
      }
    }
    val rawMean = if (rawFinite > 0) (rawSum / rawFinite).toFloat() else 0f
    val dcOffset = abs(rawMean)
    val removeDc = dcOffset >= AudioDspProcessor.DC_OFFSET_THRESHOLD
    var peakBefore = 0f
    var clippedRaw = 0
    for (s in rawFloatSamples) {
      if (!s.isFinite()) continue
      val centered = if (removeDc) s - rawMean else s
      val a = abs(centered)
      if (a > peakBefore) peakBefore = a
      if (a > 1.0f) clippedRaw++
    }

    // 2. Final post-DSP normalized float conversion (-1..1)
    val n = finalPcm.size
    if (n == 0) {
      return ObjectiveSentenceMetrics(
        coldLoadMs = coldLoadMs,
        synthMs = synthMs,
        ttfaMs = ttfaMs,
        peakRssMb = peakRssMb,
        deltaRssMb = deltaRssMb,
        thermalStatus = thermalStatus,
        peakBeforeDsp = peakBefore,
        clippedRawCount = clippedRaw,
        dcOffset = dcOffset,
        droppedTokenCount = droppedTokens.size,
        durationOutlier = wordCount >= 3,
        objectiveHealthScore = 0f,
      )
    }

    val audioMs = (n.toLong() * 1000L) / safeRate.toLong()
    val rtf = if (audioMs > 0L) synthMs.toFloat() / audioMs.toFloat() else 0f

    val norm = FloatArray(n)
    var pcmSum = 0.0
    var maxAbsPcm = 0f
    for (i in 0 until n) {
      val v = finalPcm[i] / 32767f
      norm[i] = v
      pcmSum += v.toDouble()
      val av = abs(v)
      if (av > maxAbsPcm) maxAbsPcm = av
    }
    val pcmMean = (pcmSum / n).toFloat()
    if (abs(pcmMean) > 1e-6f) {
      for (i in 0 until n) {
        norm[i] -= pcmMean
      }
    }

    // 3. 10ms silence/activity segmentation + 20ms frame RMS percentiles + ZCR brightness
    val step10ms = (safeRate / 100).coerceAtLeast(1)
    val frame10Count = max(1, (n + step10ms - 1) / step10ms)
    val frameIsActive = BooleanArray(frame10Count)
    var activeSampleSumSq = 0.0
    var activeSampleCount = 0
    var zeroCrossings = 0

    for (f in 0 until frame10Count) {
      val start = f * step10ms
      val end = minOf(n, start + step10ms)
      var sq = 0.0
      for (i in start until end) {
        val v = norm[i].toDouble()
        sq += v * v
      }
      val rms = sqrt(sq / max(1, end - start)).toFloat()
      val active = rms >= ACTIVE_FRAME_THRESHOLD
      frameIsActive[f] = active
      if (active) {
        activeSampleSumSq += sq
        activeSampleCount += (end - start)
        for (i in (start + 1) until end) {
          val prev = norm[i - 1]
          val cur = norm[i]
          if ((prev >= 0f && cur < 0f) || (prev < 0f && cur >= 0f)) {
            zeroCrossings++
          }
        }
      }
    }

    val activeRms = if (activeSampleCount > 0) {
      sqrt(activeSampleSumSq / activeSampleCount).toFloat()
    } else {
      0f
    }
    val activeRmsDb = toDbfs(activeRms)
    val zcrBrightness = if (activeSampleCount > 1) {
      zeroCrossings.toFloat() / activeSampleCount.toFloat()
    } else {
      0f
    }

    // Leading / trailing silence & internal pauses >= 120ms
    val firstActiveFrame = frameIsActive.indexOfFirst { it }
    val lastActiveFrame = frameIsActive.indexOfLast { it }
    val leadingSilenceMs: Long
    val trailingSilenceMs: Long
    var internalPauseCount = 0
    var longestPauseMs = 0L

    if (firstActiveFrame < 0) {
      leadingSilenceMs = audioMs
      trailingSilenceMs = 0L
    } else {
      leadingSilenceMs = firstActiveFrame * 10L
      trailingSilenceMs = (frame10Count - 1 - lastActiveFrame).coerceAtLeast(0) * 10L
      var silentRunFrames = 0
      for (f in (firstActiveFrame + 1) until lastActiveFrame) {
        if (!frameIsActive[f]) {
          silentRunFrames++
        } else {
          if (silentRunFrames > 0) {
            val pauseMs = silentRunFrames * 10L
            if (pauseMs >= INTERNAL_PAUSE_MIN_MS) {
              internalPauseCount++
              if (pauseMs > longestPauseMs) longestPauseMs = pauseMs
            }
            silentRunFrames = 0
          }
        }
      }
      if (silentRunFrames > 0) {
        val pauseMs = silentRunFrames * 10L
        if (pauseMs >= INTERNAL_PAUSE_MIN_MS) {
          internalPauseCount++
          if (pauseMs > longestPauseMs) longestPauseMs = pauseMs
        }
      }
    }

    val activeFrameCount = frameIsActive.count { it }
    val speechRatio = (activeFrameCount.toFloat() / frame10Count.toFloat()).coerceIn(0f, 1f)
    val wordsPerMinute = if (audioMs > 0L && wordCount > 0) {
      wordCount.toFloat() / (audioMs.toFloat() / 60_000f)
    } else {
      0f
    }

    // 4. 20ms frame RMS dBFS for Noise Floor (P10) and Energy Dynamic Range (P90 - P20 active)
    val frame20Len = (safeRate / 50).coerceAtLeast(1)
    val allFrame20Db = ArrayList<Float>(max(1, n / frame20Len))
    val activeFrame20Db = ArrayList<Float>(max(1, n / frame20Len))
    var pos = 0
    while (pos + frame20Len <= n) {
      var sq = 0.0
      for (i in pos until (pos + frame20Len)) {
        val v = norm[i].toDouble()
        sq += v * v
      }
      val rms = sqrt(sq / frame20Len).toFloat()
      val db = toDbfs(rms)
      allFrame20Db += db
      if (rms >= ACTIVE_FRAME_THRESHOLD) {
        activeFrame20Db += db
      }
      pos += frame20Len
    }
    if (allFrame20Db.isEmpty()) {
      allFrame20Db += activeRmsDb
    }
    allFrame20Db.sort()
    val noiseFloorDb = percentileSorted(allFrame20Db, 0.10f)
    val snrEstimateDb = (activeRmsDb - noiseFloorDb).coerceAtLeast(0f)

    val dynamicRangeDb = if (activeFrame20Db.size >= 2) {
      activeFrame20Db.sort()
      (percentileSorted(activeFrame20Db, 0.90f) - percentileSorted(activeFrame20Db, 0.20f))
        .coerceAtLeast(0f)
    } else {
      0f
    }

    // 5. Autocorrelation F0 (70–400 Hz, 30ms frame / 10ms hop)
    val f0Stats = estimateF0Stats(norm, safeRate)

    // 6. Duration outlier check (<0.4x or >2.5x expected reading speed)
    val durationOutlier = if (wordCount >= 3) {
      val expectedMs = 300f + wordCount * 414f
      audioMs < (expectedMs * 0.4f) || audioMs > (expectedMs * 2.5f)
    } else {
      audioMs <= 100L
    }

    val tempMetrics = ObjectiveSentenceMetrics(
      coldLoadMs = coldLoadMs,
      synthMs = synthMs,
      ttfaMs = ttfaMs,
      audioMs = audioMs,
      rtf = rtf,
      peakRssMb = peakRssMb,
      deltaRssMb = deltaRssMb,
      thermalStatus = thermalStatus,
      peakBeforeDsp = peakBefore,
      clippedRawCount = clippedRaw,
      peakAfterDsp = maxAbsPcm,
      dcOffset = dcOffset,
      activeRmsDb = activeRmsDb,
      noiseFloorDb = noiseFloorDb,
      snrEstimateDb = snrEstimateDb,
      zcrBrightness = zcrBrightness,
      leadingSilenceMs = leadingSilenceMs,
      trailingSilenceMs = trailingSilenceMs,
      internalPauseCount = internalPauseCount,
      longestInternalPauseMs = longestPauseMs,
      speechRatio = speechRatio,
      wordsPerMinute = wordsPerMinute,
      energyDynamicRangeDb = dynamicRangeDb,
      pitchMedianHz = f0Stats.medianHz,
      voicedFrameRatio = f0Stats.voicedRatio,
      pitchStdevSemitones = f0Stats.stdevSemitones,
      droppedTokenCount = droppedTokens.size,
      durationOutlier = durationOutlier,
      objectiveHealthScore = 0f,
    )

    return tempMetrics.copy(objectiveHealthScore = computeObjectiveHealthScore(tempMetrics))
  }

  fun computeObjectiveHealthScore(m: ObjectiveSentenceMetrics): Float {
    if (m.audioMs <= 0L) return 0f
    var score = 0f
    // Speed (15 pts): RTF <= 0.5 -> 15, <= 1.0 -> 10, <= 1.5 -> 5
    score += when {
      m.rtf in 0.001f..0.50f -> 15f
      m.rtf <= 0.85f -> 12f
      m.rtf <= 1.15f -> 8f
      m.rtf <= 1.6f -> 4f
      else -> 0f
    }
    // Signal integrity & headroom (20 pts)
    score += if (m.clippedRawCount == 0) 10f else if (m.clippedRawCount <= 5) 5f else 0f
    score += if (m.peakAfterDsp in 0.08f..(AudioDspProcessor.MAX_PEAK + 0.01f)) 5f else 1f
    score += if (m.dcOffset < AudioDspProcessor.DC_OFFSET_THRESHOLD) 5f else 1f
    // SNR & clarity (15 pts)
    score += when {
      m.snrEstimateDb >= 25f -> 15f
      m.snrEstimateDb >= 16f -> 10f
      m.snrEstimateDb >= 8f -> 5f
      else -> 0f
    }
    // Token fidelity & stability (20 pts)
    score += when {
      m.droppedTokenCount == 0 -> 12f
      m.droppedTokenCount <= 2 -> 6f
      else -> 0f
    }
    score += if (!m.durationOutlier) 8f else 0f
    // Pacing & silence hygiene (15 pts)
    score += if (m.leadingSilenceMs <= 400L && m.trailingSilenceMs <= 600L) 7f else 3f
    score += when {
      m.speechRatio in 0.50f..0.94f -> 8f
      m.speechRatio in 0.35f..0.98f -> 4f
      else -> 1f
    }
    // Pitch & prosodic vitality (15 pts)
    score += if (m.voicedFrameRatio >= 0.35f && m.pitchMedianHz in 75f..360f) 8f else 3f
    score += if (m.pitchStdevSemitones >= 0.5f || m.energyDynamicRangeDb >= 4.0f) 7f else 3f
    return score.coerceIn(0f, 100f)
  }

  fun summarizeSuite(
    engineId: String,
    voiceId: String,
    results: List<BakeoffResult>,
    detDurationDiffMs: Long? = null,
    detRmsDiffDb: Float? = null,
  ): SuiteObjectiveSummary {
    val valid = results.filter { it.error == null && it.metrics.audioMs > 0L }
    if (valid.isEmpty()) {
      return SuiteObjectiveSummary(
        engineId = engineId,
        voiceId = voiceId,
        totalCount = results.size,
        okCount = 0,
        coldLoadMs = results.maxOfOrNull { it.metrics.coldLoadMs } ?: 0L,
        meanRtf = 0f,
        peakRssMb = results.maxOfOrNull { it.rssMemMb } ?: 0f,
        meanSnrDb = 0f,
        loudnessConsistencySdDb = 0f,
        meanObjectiveScore = 0f,
        totalDroppedTokens = results.sumOf { it.droppedTokens.size },
        outlierCount = results.count { it.metrics.durationOutlier },
        detDurationDiffMs = detDurationDiffMs,
        detRmsDiffDb = detRmsDiffDb,
      )
    }

    val rmsList = valid.map { it.metrics.activeRmsDb }
    val meanRms = rmsList.average()
    val rmsVar = rmsList.sumOf { (it - meanRms) * (it - meanRms) } / rmsList.size
    val rmsSd = sqrt(rmsVar).toFloat()

    return SuiteObjectiveSummary(
      engineId = engineId,
      voiceId = voiceId,
      totalCount = results.size,
      okCount = valid.size,
      coldLoadMs = valid.maxOf { it.metrics.coldLoadMs },
      meanRtf = valid.map { it.rtf }.average().toFloat(),
      peakRssMb = valid.maxOf { it.rssMemMb },
      meanSnrDb = valid.map { it.metrics.snrEstimateDb }.average().toFloat(),
      loudnessConsistencySdDb = rmsSd,
      meanObjectiveScore = valid.map { it.metrics.objectiveHealthScore }.average().toFloat(),
      totalDroppedTokens = valid.sumOf { it.droppedTokens.size },
      outlierCount = valid.count { it.metrics.durationOutlier },
      detDurationDiffMs = detDurationDiffMs,
      detRmsDiffDb = detRmsDiffDb,
    )
  }

  internal data class F0Stats(
    val medianHz: Float,
    val voicedRatio: Float,
    val stdevSemitones: Float,
  )

  internal fun estimateF0Stats(samples: FloatArray, sampleRateHz: Int): F0Stats {
    val frameLen = (sampleRateHz * 30) / 1000
    val hopLen = (sampleRateHz * 10) / 1000
    if (samples.size < frameLen || frameLen < 32 || hopLen < 1) {
      return F0Stats(0f, 0f, 0f)
    }

    val minLag = floor(sampleRateHz.toDouble() / F0_MAX_HZ).toInt().coerceAtLeast(2)
    val maxLag = minOf(ceil(sampleRateHz.toDouble() / F0_MIN_HZ).toInt(), frameLen - 16)
    if (maxLag <= minLag + 2) return F0Stats(0f, 0f, 0f)

    val corr = FloatArray(maxLag + 1)
    val f0Values = ArrayList<Float>()
    var activeFrames = 0
    var pos = 0

    while (pos + frameLen <= samples.size) {
      var sq = 0.0
      for (i in pos until (pos + frameLen)) {
        val v = samples[i].toDouble()
        sq += v * v
      }
      val rms = sqrt(sq / frameLen).toFloat()
      if (rms >= ACTIVE_FRAME_THRESHOLD) {
        activeFrames++
        var maxCorr = -1f
        for (lag in minLag..maxLag) {
          val overlap = frameLen - lag
          var num = 0.0
          var e0 = 0.0
          var e1 = 0.0
          for (i in 0 until overlap) {
            val a = samples[pos + i].toDouble()
            val b = samples[pos + i + lag].toDouble()
            num += a * b
            e0 += a * a
            e1 += b * b
          }
          val denom = sqrt(e0 * e1)
          val r = if (denom > 1e-12) (num / denom).toFloat() else 0f
          corr[lag] = r
          if (r > maxCorr) maxCorr = r
        }

        if (maxCorr >= F0_VOICED_THRESHOLD) {
          val peakGate = maxOf(F0_VOICED_THRESHOLD, maxCorr * 0.90f)
          var chosenLag = -1
          for (lag in (minLag + 1) until maxLag) {
            val r = corr[lag]
            if (r >= peakGate && r >= corr[lag - 1] && r >= corr[lag + 1]) {
              chosenLag = lag
              break
            }
          }
          if (chosenLag < 0) {
            // Boundary fallback to argmax
            chosenLag = (minLag..maxLag).maxByOrNull { corr[it] } ?: -1
          }
          if (chosenLag in minLag..maxLag) {
            val refinedLag = if (chosenLag in (minLag + 1) until maxLag) {
              val prev = corr[chosenLag - 1].toDouble()
              val mid = corr[chosenLag].toDouble()
              val next = corr[chosenLag + 1].toDouble()
              val denom = 2.0 * (prev - 2.0 * mid + next)
              val delta = if (abs(denom) > 1e-9) ((prev - next) / denom).coerceIn(-0.5, 0.5) else 0.0
              chosenLag.toDouble() + delta
            } else {
              chosenLag.toDouble()
            }
            val f0 = (sampleRateHz.toDouble() / refinedLag).toFloat()
            if (f0 in F0_MIN_HZ.toFloat()..F0_MAX_HZ.toFloat()) {
              f0Values += f0
            }
          }
        }
      }
      pos += hopLen
    }

    if (activeFrames == 0 || f0Values.isEmpty()) {
      return F0Stats(0f, 0f, 0f)
    }

    f0Values.sort()
    val medianHz = percentileSorted(f0Values, 0.50f)
    val voicedRatio = (f0Values.size.toFloat() / activeFrames.toFloat()).coerceIn(0f, 1f)

    val stdevSemitones = if (f0Values.size >= 2 && medianHz > 0f) {
      val ln2 = ln(2.0)
      val semis = f0Values.map { f0 -> (12.0 * ln(f0.toDouble() / medianHz.toDouble()) / ln2) }
      val meanSemi = semis.average()
      val varSemi = semis.sumOf { (it - meanSemi) * (it - meanSemi) } / semis.size
      sqrt(varSemi).toFloat()
    } else {
      0f
    }

    return F0Stats(medianHz, voicedRatio, stdevSemitones)
  }

  private fun toDbfs(linear: Float): Float =
    if (linear <= 1e-5f) MIN_DB else (20f * log10(linear)).coerceIn(MIN_DB, 0f)

  private fun percentileSorted(sorted: List<Float>, fraction: Float): Float {
    if (sorted.isEmpty()) return 0f
    if (sorted.size == 1) return sorted[0]
    val idx = (fraction.coerceIn(0f, 1f) * (sorted.size - 1)).toInt()
    return sorted[idx]
  }
}
