package com.example.engine.speech.kokoro

import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-allocation-churn weighted style vector blender for Kokoro-82M `voices.bin`
 * embeddings.
 *
 * Safety invariants:
 * - Requires non-empty components with identical vector lengths.
 * - Normalizes non-negative finite weights to sum to `1.0f`.
 * - Rejects any `NaN`/`Infinity` input, intermediate sum, norm, or scale.
 * - Matches the blended L2 norm to the weighted average of source L2 norms so volume and
 *   vocal character remain stable across blends.
 */
object VoiceStyleBlender {

  private const val MIN_NORM_EPS = 1e-6

  /**
   * Convenience helper for 2-voice blending (e.g. Hindi + English bilingual blend).
   */
  fun blendTwo(
    first: FloatArray,
    second: FloatArray,
    firstWeight: Float,
    secondWeight: Float,
  ): FloatArray? =
    blend(
      listOf(
        first to firstWeight,
        second to secondWeight,
      ),
    )

  /**
   * Computes a norm-matched weighted blend of 1+ style vectors.
   * Returns `null` if any vector is empty, lengths mismatch, weights are invalid, or any value
   * is non-finite (`NaN`/`Infinity`).
   */
  fun blend(components: List<Pair<FloatArray, Float>>): FloatArray? {
    if (components.isEmpty()) return null
    val dim = components[0].first.size
    if (dim <= 0) return null

    var weightSum = 0.0
    for ((vec, w) in components) {
      if (vec.size != dim) return null
      if (!w.isFinite() || w < 0f) return null
      weightSum += w.toDouble()
    }
    if (!weightSum.isFinite() || weightSum <= MIN_NORM_EPS) return null

    val normWeights = DoubleArray(components.size) { components[it].second.toDouble() / weightSum }
    val sourceNormSq = DoubleArray(components.size)
    val blended = FloatArray(dim)
    var blendSq = 0.0

    for (i in 0 until dim) {
      var acc = 0.0
      for (c in components.indices) {
        val v = components[c].first[i]
        if (!v.isFinite()) return null
        val vd = v.toDouble()
        acc += normWeights[c] * vd
        sourceNormSq[c] += vd * vd
      }
      if (!acc.isFinite()) return null
      val bf = acc.toFloat()
      if (!bf.isFinite()) return null
      blended[i] = bf
      blendSq += acc * acc
    }

    val blendNorm = sqrt(blendSq)
    if (!blendNorm.isFinite() || blendNorm < MIN_NORM_EPS) return null

    var targetNorm = 0.0
    for (c in components.indices) {
      val cNorm = sqrt(sourceNormSq[c])
      if (!cNorm.isFinite()) return null
      targetNorm += normWeights[c] * cNorm
    }
    if (!targetNorm.isFinite() || targetNorm < MIN_NORM_EPS) return null

    val scale = targetNorm / blendNorm
    if (!scale.isFinite()) return null

    for (i in 0 until dim) {
      val out = (blended[i].toDouble() * scale).toFloat()
      if (!out.isFinite()) return null
      blended[i] = out
    }
    return blended
  }

  /**
   * Blends [components], falling back cleanly to a defensive copy of [primaryFallback] if any
   * vector is missing, mismatched, or contains `NaN`/`Infinity`.
   */
  fun blendOrFallback(
    components: List<Pair<FloatArray?, Float>>,
    primaryFallback: FloatArray?,
  ): FloatArray? {
    val resolved = ArrayList<Pair<FloatArray, Float>>(components.size)
    var missingAny = false
    for ((vec, weight) in components) {
      if (vec == null) {
        missingAny = true
        break
      }
      resolved.add(vec to weight)
    }
    if (!missingAny) {
      val blended = blend(resolved)
      if (blended != null) return blended
    }
    if (primaryFallback == null || primaryFallback.isEmpty()) return null
    for (v in primaryFallback) {
      if (!v.isFinite()) return null
    }
    return primaryFallback.copyOf()
  }
}
