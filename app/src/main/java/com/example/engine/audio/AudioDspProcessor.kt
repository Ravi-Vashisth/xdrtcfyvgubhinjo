package com.example.engine.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Allocation-efficient, in-place 16-bit PCM DSP utilities for seamless TTS chunk playback.
 */
object AudioDspProcessor {

  const val MAX_PEAK = 0.63f // -4.0 dBFS safe headroom ceiling for BT full-volume + EQ + ambience
  const val MAX_PEAK_SHORT = 20643 // (0.63f * 32767f).roundToInt()
  const val DEFAULT_TARGET_RMS_RATIO = 0.14f // -17 dBFS natural audiobook RMS
  const val DC_OFFSET_THRESHOLD = 0.005f

  private const val WAV_HEADER_BYTES = 44
  private const val CHANNELS_MONO: Short = 1
  private const val BITS_PER_SAMPLE: Short = 16
  private const val PCM_FORMAT_CODE: Short = 1
  internal const val MAX_UPWARD_GAIN = 4.0
  private const val FULL_SCALE_FLOAT = 32767.0

  fun applyBoundaryFade(
    pcmData: ShortArray,
    sampleRate: Int = 24000,
    fadeDurationMs: Int = 5,
  ): ShortArray {
    if (pcmData.size < 2 || sampleRate <= 0 || fadeDurationMs <= 0) return pcmData

    val requestedSamples = ((sampleRate.toLong() * fadeDurationMs) / 1000L).toInt()
    val fadeSamples = minOf(requestedSamples, pcmData.size / 2)
    if (fadeSamples <= 0) return pcmData

    val denom = fadeSamples.toDouble()
    val lastIndex = pcmData.size - 1

    for (i in 0 until fadeSamples) {
      val t = i.toDouble() / denom
      val gain = 0.5 * (1.0 - cos(PI * t))
      pcmData[i] = (pcmData[i] * gain).roundToInt().toShort()
      val tailIdx = lastIndex - i
      pcmData[tailIdx] = (pcmData[tailIdx] * gain).roundToInt().toShort()
    }
    return pcmData
  }

  private data class NormalizationParams(
    val gain: Double,
    val dcOffset: Double,
  )

  fun normalizeLoudness(
    pcmData: ShortArray,
    targetRmsRatio: Float = DEFAULT_TARGET_RMS_RATIO,
  ): ShortArray {
    if (pcmData.isEmpty() || targetRmsRatio <= 0f) return pcmData

    val params = computeNormalizationParams(pcmData, targetRmsRatio)
    val applyGain = abs(params.gain - 1.0) >= 0.02 || params.gain < 1.0
    val applyDc = params.dcOffset != 0.0

    for (i in pcmData.indices) {
      val centered = if (applyDc) pcmData[i] - params.dcOffset else pcmData[i].toDouble()
      val scaled = if (applyGain) centered * params.gain else centered
      pcmData[i] = scaled.roundToInt().coerceIn(-MAX_PEAK_SHORT, MAX_PEAK_SHORT).toShort()
    }
    return pcmData
  }

  private fun computeNormalizationParams(
    pcmData: ShortArray,
    targetRmsRatio: Float = DEFAULT_TARGET_RMS_RATIO,
    maxPeak: Float = MAX_PEAK,
  ): NormalizationParams {
    if (pcmData.isEmpty() || targetRmsRatio <= 0f) return NormalizationParams(1.0, 0.0)

    var sum = 0.0
    var hasNonZero = false
    for (sample in pcmData) {
      val sampleInt = sample.toInt()
      if (sampleInt != 0) hasNonZero = true
      sum += sampleInt.toDouble()
    }
    if (!hasNonZero) return NormalizationParams(1.0, 0.0)

    val mean = sum / pcmData.size
    val dcOffset = if (abs(mean) / 32768.0 >= DC_OFFSET_THRESHOLD) mean else 0.0

    var sumSquares = 0.0
    var peakAbs = 0.0
    for (sample in pcmData) {
      val centered = sample.toDouble() - dcOffset
      val normalized = centered / FULL_SCALE_FLOAT
      sumSquares += normalized * normalized
      val absNorm = abs(normalized)
      if (absNorm > peakAbs) peakAbs = absNorm
    }

    if (peakAbs <= 1e-6) return NormalizationParams(1.0, dcOffset)
    val rms = sqrt(sumSquares / pcmData.size)
    val maxHeadroomGain = maxPeak.toDouble() / peakAbs
    val desiredGain =
      if (rms >= 1e-4) minOf(targetRmsRatio.toDouble() / rms, MAX_UPWARD_GAIN) else 1.0
    // Pure linear peak-safe gain cap: never clip or waveshape loud peaks into distortion.
    val safeGain = minOf(desiredGain, maxHeadroomGain)
    val finalGain = if (abs(safeGain - 1.0) < 0.02 && peakAbs <= maxPeak.toDouble()) 1.0 else safeGain
    return NormalizationParams(gain = finalGain, dcOffset = dcOffset)
  }

  fun generateSilenceWav(
    durationMs: Long,
    sampleRate: Int = 24000,
  ): ByteArray {
    val safeRate = sampleRate.coerceAtLeast(8000)
    val safeDuration = durationMs.coerceAtLeast(0L)
    val bytesPerSample = BITS_PER_SAMPLE / 8
    val frameCount = (safeRate.toLong() * safeDuration) / 1000L
    val dataSize =
      (frameCount * CHANNELS_MONO * bytesPerSample)
        .coerceAtMost((Int.MAX_VALUE - WAV_HEADER_BYTES).toLong())
        .toInt()

    val wav = ByteArray(WAV_HEADER_BYTES + dataSize)

    // RIFF chunk descriptor
    wav[0] = 'R'.code.toByte()
    wav[1] = 'I'.code.toByte()
    wav[2] = 'F'.code.toByte()
    wav[3] = 'F'.code.toByte()
    writeIntLE(wav, 4, 36 + dataSize)
    wav[8] = 'W'.code.toByte()
    wav[9] = 'A'.code.toByte()
    wav[10] = 'V'.code.toByte()
    wav[11] = 'E'.code.toByte()

    // fmt sub-chunk
    wav[12] = 'f'.code.toByte()
    wav[13] = 'm'.code.toByte()
    wav[14] = 't'.code.toByte()
    wav[15] = ' '.code.toByte()
    writeIntLE(wav, 16, 16) // PCM sub-chunk size
    writeShortLE(wav, 20, PCM_FORMAT_CODE)
    writeShortLE(wav, 22, CHANNELS_MONO)
    writeIntLE(wav, 24, safeRate)
    writeIntLE(wav, 28, safeRate * CHANNELS_MONO * bytesPerSample)
    writeShortLE(wav, 32, (CHANNELS_MONO * bytesPerSample).toShort())
    writeShortLE(wav, 34, BITS_PER_SAMPLE)

    // data sub-chunk (trailing bytes already 0x00 for digital silence)
    wav[36] = 'd'.code.toByte()
    wav[37] = 'a'.code.toByte()
    wav[38] = 't'.code.toByte()
    wav[39] = 'a'.code.toByte()
    writeIntLE(wav, 40, dataSize)

    return wav
  }

  data class WavPcmData(
    val pcm: ShortArray,
    val sampleRate: Int,
    val numChannels: Int,
  )

  fun readPcmFromWav(wavFile: java.io.File): WavPcmData? {
    val fileLen = wavFile.length()
    if (!wavFile.isFile || fileLen < WAV_HEADER_BYTES) return null

    return try {
      java.io.BufferedInputStream(java.io.FileInputStream(wavFile), 8192).use { input ->
        val riffHeader = ByteArray(12)
        if (!readFully(input, riffHeader, 12)) return null
        if (riffHeader[0] != 'R'.code.toByte() || riffHeader[1] != 'I'.code.toByte() ||
          riffHeader[2] != 'F'.code.toByte() || riffHeader[3] != 'F'.code.toByte() ||
          riffHeader[8] != 'W'.code.toByte() || riffHeader[9] != 'A'.code.toByte() ||
          riffHeader[10] != 'V'.code.toByte() || riffHeader[11] != 'E'.code.toByte()
        ) {
          return null
        }

        val chunkHeader = ByteArray(8)
        var sampleRate = 24000
        var numChannels = 1
        var bitsPerSample = 16
        var dataSize = -1
        var bytesRead = 12L

        while (bytesRead + 8L <= fileLen && readFully(input, chunkHeader, 8)) {
          bytesRead += 8L
          val chunkId0 = chunkHeader[0].toInt().toChar()
          val chunkId1 = chunkHeader[1].toInt().toChar()
          val chunkId2 = chunkHeader[2].toInt().toChar()
          val chunkId3 = chunkHeader[3].toInt().toChar()
          val chunkSize = readIntLE(chunkHeader, 4).coerceAtLeast(0)

          if (chunkId0 == 'f' && chunkId1 == 'm' && chunkId2 == 't' && chunkId3 == ' ') {
            if (chunkSize >= 16) {
              val fmtBytes = ByteArray(chunkSize)
              if (!readFully(input, fmtBytes, chunkSize)) return null
              bytesRead += chunkSize.toLong()
              val formatCode = readShortLE(fmtBytes, 0)
              if (formatCode.toInt() != 1) return null
              numChannels = readShortLE(fmtBytes, 2).toInt().coerceAtLeast(1)
              sampleRate = readIntLE(fmtBytes, 4).coerceAtLeast(8000)
              bitsPerSample = readShortLE(fmtBytes, 14).toInt()
            } else {
              skipFully(input, chunkSize.toLong())
              bytesRead += chunkSize.toLong()
            }
          } else if (chunkId0 == 'd' && chunkId1 == 'a' && chunkId2 == 't' && chunkId3 == 'a') {
            dataSize = minOf(chunkSize.toLong(), (fileLen - bytesRead).coerceAtLeast(0L)).toInt()
            break
          } else {
            skipFully(input, chunkSize.toLong())
            bytesRead += chunkSize.toLong()
          }
        }

        if (dataSize <= 0 || bitsPerSample != 16) return null
        val bytesPerFrame = numChannels * 2
        val frameCount = dataSize / bytesPerFrame
        if (frameCount <= 0) return null

        val pcm = ShortArray(frameCount)
        val scratch = ByteArray(minOf(dataSize, 8192) / bytesPerFrame * bytesPerFrame)
        var outIdx = 0
        var remainingFrames = frameCount
        while (remainingFrames > 0) {
          val framesToRead = minOf(remainingFrames, scratch.size / bytesPerFrame)
          val bytesToRead = framesToRead * bytesPerFrame
          if (!readFully(input, scratch, bytesToRead)) break
          var offset = 0
          if (numChannels == 1) {
            repeat(framesToRead) {
              val lo = scratch[offset].toInt() and 0xFF
              val hi = scratch[offset + 1].toInt()
              pcm[outIdx++] = ((hi shl 8) or lo).toShort()
              offset += 2
            }
          } else {
            repeat(framesToRead) {
              var sum = 0
              repeat(numChannels) {
                val lo = scratch[offset].toInt() and 0xFF
                val hi = scratch[offset + 1].toInt()
                sum += ((hi shl 8) or lo).toShort().toInt()
                offset += 2
              }
              pcm[outIdx++] = (sum / numChannels).toShort()
            }
          }
          remainingFrames -= framesToRead
        }

        val finalPcm = if (outIdx == frameCount) pcm else pcm.copyOf(outIdx)
        if (finalPcm.isEmpty()) null else WavPcmData(pcm = finalPcm, sampleRate = sampleRate, numChannels = 1)
      }
    } catch (_: Throwable) {
      null
    }
  }

  private fun readFully(input: java.io.InputStream, buf: ByteArray, length: Int): Boolean {
    var total = 0
    while (total < length) {
      val read = input.read(buf, total, length - total)
      if (read < 0) return false
      total += read
    }
    return true
  }

  private fun skipFully(input: java.io.InputStream, count: Long) {
    var remaining = count
    while (remaining > 0L) {
      val skipped = input.skip(remaining)
      if (skipped > 0L) {
        remaining -= skipped
      } else {
        if (input.read() < 0) break
        remaining -= 1L
      }
    }
  }

  /**
   * Single-buffered-pass WAV writer that applies peak-safety loudness normalization and 5ms
   * boundary fades inline while encoding 16-bit LE PCM, without mutating [pcm] or allocating
   * intermediate audio arrays.
   */
  fun writeNormalizedFadedWav(
    target: java.io.File,
    pcm: ShortArray,
    sampleRate: Int,
    prePauseMs: Long = 0L,
    postPauseMs: Long = 0L,
    targetRmsRatio: Float = DEFAULT_TARGET_RMS_RATIO,
    fadeDurationMs: Int = 5,
  ) {
    val safeRate = sampleRate.coerceAtLeast(8000)
    val preBytes = silenceByteCount(prePauseMs, safeRate)
    val postBytes = silenceByteCount(postPauseMs, safeRate)
    val totalDataBytes = preBytes + pcm.size * 2 + postBytes
    val header = buildWavHeader(safeRate, totalDataBytes)
    val params = computeNormalizationParams(pcm, targetRmsRatio)

    java.io.BufferedOutputStream(java.io.FileOutputStream(target), 8192).use { out ->
      out.write(header)
      writeZeroBytes(out, preBytes)
      writeEncodedPcm(
        out = out,
        pcm = pcm,
        buffer = ByteArray(minOf(maxOf(pcm.size * 2, 2), 8192)),
        sampleRate = safeRate,
        gain = params.gain,
        fadeDurationMs = fadeDurationMs,
        dcOffset = params.dcOffset,
        maxSampleBound = MAX_PEAK_SHORT,
      )
      writeZeroBytes(out, postBytes)
      out.flush()
    }
  }

  fun writeWavWithPauses(
    target: java.io.File,
    pcm: ShortArray,
    sampleRate: Int,
    prePauseMs: Long = 0L,
    postPauseMs: Long = 0L,
  ) {
    val safeRate = sampleRate.coerceAtLeast(8000)
    val preBytes = silenceByteCount(prePauseMs, safeRate)
    val postBytes = silenceByteCount(postPauseMs, safeRate)
    val totalDataBytes = preBytes + pcm.size * 2 + postBytes
    val header = buildWavHeader(safeRate, totalDataBytes)

    java.io.BufferedOutputStream(java.io.FileOutputStream(target), 8192).use { out ->
      out.write(header)
      writeZeroBytes(out, preBytes)
      writeEncodedPcm(
        out = out,
        pcm = pcm,
        buffer = ByteArray(minOf(maxOf(pcm.size * 2, 2), 8192)),
        sampleRate = safeRate,
        gain = 1.0,
        fadeDurationMs = 0,
      )
      writeZeroBytes(out, postBytes)
      out.flush()
    }
  }

  class PcmSegment(
    val pcm: ShortArray,
    val pauseBeforeMs: Long = 0L,
  )

  fun writeMultiSegmentWav(
    target: java.io.File,
    segments: List<PcmSegment>,
    sampleRate: Int,
    prePauseMs: Long = 0L,
    postPauseMs: Long = 0L,
    applyInlineDsp: Boolean = false,
    targetRmsRatio: Float = DEFAULT_TARGET_RMS_RATIO,
    fadeDurationMs: Int = 5,
  ) {
    val safeRate = sampleRate.coerceAtLeast(8000)
    if (applyInlineDsp) {
      var combinedSamples = 0
      for (seg in segments) {
        combinedSamples += (silenceByteCount(seg.pauseBeforeMs, safeRate) / 2) + seg.pcm.size
      }
      val combined = ShortArray(combinedSamples)
      var cursor = 0
      for (seg in segments) {
        cursor += silenceByteCount(seg.pauseBeforeMs, safeRate) / 2
        seg.pcm.copyInto(combined, destinationOffset = cursor)
        cursor += seg.pcm.size
      }
      writeNormalizedFadedWav(
        target = target,
        pcm = combined,
        sampleRate = safeRate,
        prePauseMs = prePauseMs,
        postPauseMs = postPauseMs,
        targetRmsRatio = targetRmsRatio,
        fadeDurationMs = fadeDurationMs,
      )
      return
    }

    val preBytes = silenceByteCount(prePauseMs, safeRate)
    val postBytes = silenceByteCount(postPauseMs, safeRate)
    var totalDataBytes = preBytes + postBytes
    for (seg in segments) {
      totalDataBytes += silenceByteCount(seg.pauseBeforeMs, safeRate) + seg.pcm.size * 2
    }

    val header = buildWavHeader(safeRate, totalDataBytes)

    java.io.BufferedOutputStream(java.io.FileOutputStream(target), 8192).use { out ->
      out.write(header)
      writeZeroBytes(out, preBytes)

      val pcmBuffer = ByteArray(8192)
      for (seg in segments) {
        writeZeroBytes(out, silenceByteCount(seg.pauseBeforeMs, safeRate))
        writeEncodedPcm(
          out = out,
          pcm = seg.pcm,
          buffer = pcmBuffer,
          sampleRate = safeRate,
          gain = 1.0,
          fadeDurationMs = 0,
        )
      }

      writeZeroBytes(out, postBytes)
      out.flush()
    }
  }

  private fun buildWavHeader(sampleRate: Int, totalDataBytes: Int): ByteArray {
    val header = generateSilenceWav(0L, sampleRate)
    writeIntLE(header, 4, 36 + totalDataBytes)
    writeIntLE(header, 40, totalDataBytes)
    return header
  }

  private fun writeEncodedPcm(
    out: java.io.OutputStream,
    pcm: ShortArray,
    buffer: ByteArray,
    sampleRate: Int,
    gain: Double,
    fadeDurationMs: Int,
    dcOffset: Double = 0.0,
    maxSampleBound: Int = Short.MAX_VALUE.toInt(),
  ) {
    if (pcm.isEmpty()) return
    val size = pcm.size
    val fadeSamples =
      if (size >= 2 && sampleRate > 0 && fadeDurationMs > 0) {
        minOf(((sampleRate.toLong() * fadeDurationMs) / 1000L).toInt(), size / 2)
      } else {
        0
      }
    val fadeDenom = if (fadeSamples > 0) fadeSamples.toDouble() else 1.0
    val applyGain = abs(gain - 1.0) >= 0.02 || gain < 1.0
    val applyDc = dcOffset != 0.0
    val lastIdx = size - 1
    var bufPos = 0

    for (i in 0 until size) {
      val centered = if (applyDc) pcm[i] - dcOffset else pcm[i].toDouble()
      val scaled = if (applyGain) centered * gain else centered
      var sample = scaled.roundToInt().coerceIn(-maxSampleBound, maxSampleBound).toDouble()
      if (fadeSamples > 0) {
        val distFromEdge = minOf(i, lastIdx - i)
        if (distFromEdge < fadeSamples) {
          val t = distFromEdge.toDouble() / fadeDenom
          val fade = 0.5 * (1.0 - cos(PI * t))
          sample = (sample * fade).roundToInt().toDouble()
        }
      }
      val v = sample.roundToInt().coerceIn(-maxSampleBound, maxSampleBound)
      buffer[bufPos++] = (v and 0xFF).toByte()
      buffer[bufPos++] = ((v ushr 8) and 0xFF).toByte()
      if (bufPos >= buffer.size - 1) {
        out.write(buffer, 0, bufPos)
        bufPos = 0
      }
    }
    if (bufPos > 0) {
      out.write(buffer, 0, bufPos)
    }
  }

  fun applyBoundaryFadeToWavFile(
    wavFile: java.io.File,
    fadeDurationMs: Int = 5,
  ): Boolean {
    val wavData = readPcmFromWav(wavFile) ?: return false
    applyBoundaryFade(wavData.pcm, wavData.sampleRate, fadeDurationMs)
    writeWavWithPauses(
      target = wavFile,
      pcm = wavData.pcm,
      sampleRate = wavData.sampleRate,
      prePauseMs = 0L,
      postPauseMs = 0L,
    )
    return true
  }

  /**
   * Lightweight linear PCM resampler used when stitching Android System `hi-IN` TTS audio
   * with Kokoro English PCM segments that run at a different native sample rate.
   */
  fun resamplePcm(
    pcmData: ShortArray,
    sourceSampleRate: Int,
    targetSampleRate: Int,
  ): ShortArray {
    if (pcmData.isEmpty() || sourceSampleRate <= 0 || targetSampleRate <= 0 || sourceSampleRate == targetSampleRate) {
      return pcmData
    }
    val ratio = sourceSampleRate.toDouble() / targetSampleRate.toDouble()
    val outputLength = ((pcmData.size.toDouble() * targetSampleRate) / sourceSampleRate).roundToInt().coerceAtLeast(1)
    val output = ShortArray(outputLength)
    val maxIndex = pcmData.size - 1
    for (i in 0 until outputLength) {
      val srcPos = i * ratio
      val idx0 = srcPos.toInt().coerceIn(0, maxIndex)
      val idx1 = (idx0 + 1).coerceAtMost(maxIndex)
      val frac = srcPos - idx0
      val sample = pcmData[idx0] * (1.0 - frac) + pcmData[idx1] * frac
      output[i] = sample.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
    return output
  }

  private fun silenceByteCount(durationMs: Long, sampleRate: Int): Int {
    if (durationMs <= 0L) return 0
    val samples = (sampleRate.toLong() * durationMs) / 1000L
    return (samples * 2L).coerceAtMost(24000L * 5L * 2L).toInt()
  }

  private fun writeZeroBytes(out: java.io.OutputStream, byteCount: Int) {
    if (byteCount <= 0) return
    val zeros = ByteArray(minOf(byteCount, 8192))
    var remaining = byteCount
    while (remaining > 0) {
      val chunk = minOf(remaining, zeros.size)
      out.write(zeros, 0, chunk)
      remaining -= chunk
    }
  }

  private fun readIntLE(src: ByteArray, offset: Int): Int =
    (src[offset].toInt() and 0xFF) or
      ((src[offset + 1].toInt() and 0xFF) shl 8) or
      ((src[offset + 2].toInt() and 0xFF) shl 16) or
      ((src[offset + 3].toInt() and 0xFF) shl 24)

  private fun readShortLE(src: ByteArray, offset: Int): Short =
    ((src[offset].toInt() and 0xFF) or
      ((src[offset + 1].toInt() and 0xFF) shl 8)).toShort()

  private fun writeIntLE(dst: ByteArray, offset: Int, value: Int) {
    dst[offset] = (value and 0xFF).toByte()
    dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
  }

  private fun writeShortLE(dst: ByteArray, offset: Int, value: Short) {
    val v = value.toInt()
    dst[offset] = (v and 0xFF).toByte()
    dst[offset + 1] = ((v ushr 8) and 0xFF).toByte()
  }
}
