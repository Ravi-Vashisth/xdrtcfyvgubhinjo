package com.example.voicelab.engines

import com.example.voicelab.VoiceMetricsAnalyzer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Shared pure-Kotlin post-synthesis audio polish helpers for debug Voice Lab engines.
 * Strictly linear peak protection (no nonlinear tanh/clipping) plus DC removal,
 * leading/trailing silence trimming, and raised-cosine boundary fades.
 */
internal object DebugAudioPolish {
  const val DEFAULT_PEAK_CEILING = 0.88f
  const val DEFAULT_PEAK_TARGET = 0.85f
  const val DEFAULT_SILENCE_THRESHOLD = 0.003f

  data class LinearScaleResult(
    val samples: FloatArray,
    val rawPeak: Float,
    val appliedGain: Float,
  )

  fun removeDcOffset(samples: FloatArray): FloatArray =
    VoiceMetricsAnalyzer.removeExactClipMean(samples)

  fun scaleLinearIfHot(
    samples: FloatArray,
    ceiling: Float = DEFAULT_PEAK_CEILING,
    target: Float = DEFAULT_PEAK_TARGET,
  ): LinearScaleResult {
    var rawPeak = 0f
    for (s in samples) {
      if (s.isFinite()) {
        val a = abs(s)
        if (a > rawPeak) rawPeak = a
      }
    }
    if (rawPeak <= ceiling || rawPeak <= 0f) {
      return LinearScaleResult(samples, rawPeak, 1.0f)
    }
    val gain = target / rawPeak
    val out = FloatArray(samples.size) { i ->
      val s = samples[i]
      if (s.isFinite()) s * gain else 0f
    }
    return LinearScaleResult(out, rawPeak, gain)
  }

  /**
   * Trims excessive leading and/or trailing silence while keeping natural breath padding.
   * Pass a negative `maxLeadMs` or `maxTrailMs` to leave that edge untouched.
   */
  fun trimEdgeSilence(
    samples: FloatArray,
    sampleRateHz: Int,
    threshold: Float = DEFAULT_SILENCE_THRESHOLD,
    maxLeadMs: Int = -1,
    targetLeadMs: Int = 0,
    maxTrailMs: Int = -1,
    targetTrailMs: Int = 0,
  ): FloatArray {
    if (samples.isEmpty() || sampleRateHz <= 0) return samples
    val firstActive = samples.indexOfFirst { it.isFinite() && abs(it) >= threshold }
    val lastActive = samples.indexOfLast { it.isFinite() && abs(it) >= threshold }
    if (firstActive < 0 || lastActive < firstActive) return samples

    var startIdx = 0
    if (maxLeadMs >= 0) {
      val maxLeadSamples = (maxLeadMs * sampleRateHz / 1000.0).roundToInt().coerceAtLeast(0)
      val targetLeadSamples = (targetLeadMs * sampleRateHz / 1000.0).roundToInt().coerceIn(0, maxLeadSamples)
      if (firstActive > maxLeadSamples) {
        startIdx = firstActive - targetLeadSamples
      }
    }

    var endExclusive = samples.size
    if (maxTrailMs >= 0) {
      val maxTrailSamples = (maxTrailMs * sampleRateHz / 1000.0).roundToInt().coerceAtLeast(0)
      val targetTrailSamples = (targetTrailMs * sampleRateHz / 1000.0).roundToInt().coerceIn(0, maxTrailSamples)
      val trailLen = samples.size - 1 - lastActive
      if (trailLen > maxTrailSamples) {
        endExclusive = lastActive + 1 + targetTrailSamples
      }
    }

    if (startIdx == 0 && endExclusive == samples.size) return samples
    return samples.copyOfRange(startIdx, endExclusive)
  }

  /**
   * Applies a raised-cosine fade-in/fade-out in place so edge transitions start/end smoothly at zero.
   */
  fun applyRaisedCosineEdgeFadeInPlace(
    samples: FloatArray,
    sampleRateHz: Int,
    fadeMs: Int = 5,
  ): FloatArray {
    if (samples.isEmpty() || sampleRateHz <= 0 || fadeMs <= 0) return samples
    val fadeSamples = (fadeMs * sampleRateHz / 1000.0).roundToInt()
    val n = minOf(fadeSamples, samples.size / 2)
    if (n <= 0) return samples
    val denom = (n + 1).toDouble()
    for (i in 0 until n) {
      val w = (0.5 * (1.0 - cos(PI * (i + 1).toDouble() / denom))).toFloat()
      val head = samples[i]
      samples[i] = if (head.isFinite()) head * w else 0f
      val tailIdx = samples.lastIndex - i
      val tail = samples[tailIdx]
      samples[tailIdx] = if (tail.isFinite()) tail * w else 0f
    }
    return samples
  }
}
