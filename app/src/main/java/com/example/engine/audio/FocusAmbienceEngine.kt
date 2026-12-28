package com.example.engine.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.example.data.ReaderPrefs
import com.example.ui.theme.AmbienceMode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Pure-Kotlin 0 KB ambient sound engine using a tiny hardware-looped static PCM AudioTrack
 * (~144 KB RAM for a 3-second 24000 Hz mono 16-bit seamless buffer, matching Kokoro natively).
 */
class FocusAmbienceEngine {

  private var audioTrack: AudioTrack? = null
  private var activeMode: AmbienceMode = AmbienceMode.OFF
  private var targetVolume: Float = ReaderPrefs.DEFAULT_AMBIENCE_VOLUME
  private var speechActive: Boolean = false
  private var fadeMultiplier: Float = 1.0f

  fun configure(mode: AmbienceMode, volume: Float) {
    val clampedVol = volume.coerceIn(0f, ReaderPrefs.MAX_AMBIENCE_VOLUME)
    val modeChanged = mode != activeMode
    activeMode = mode
    targetVolume = clampedVol

    if (mode == AmbienceMode.OFF || clampedVol <= 0.001f) {
      pauseAndClearIfOff(releaseTrack = mode == AmbienceMode.OFF)
      return
    }

    if (modeChanged || audioTrack == null) {
      rebuildTrack(mode)
    }
    applyVolumeAndPlaybackState()
  }

  fun setSpeechActive(isPlaying: Boolean) {
    if (speechActive == isPlaying) return
    speechActive = isPlaying
    if (!isPlaying) {
      fadeMultiplier = 1.0f
    }
    applyVolumeAndPlaybackState()
  }

  fun setFadeMultiplier(fraction: Float) {
    fadeMultiplier = fraction.coerceIn(0f, 1f)
    applyVolumeOnly()
  }

  fun release() {
    runCatching {
      audioTrack?.let { track ->
        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
          track.pause()
        }
        track.flush()
        track.release()
      }
    }
    audioTrack = null
    activeMode = AmbienceMode.OFF
    speechActive = false
    fadeMultiplier = 1.0f
  }

  private fun pauseAndClearIfOff(releaseTrack: Boolean) {
    if (releaseTrack) {
      val previousSpeech = speechActive
      release()
      speechActive = previousSpeech
    } else {
      runCatching {
        audioTrack?.let { track ->
          if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
            track.pause()
          }
        }
      }
    }
  }

  private fun rebuildTrack(mode: AmbienceMode) {
    val previousSpeech = speechActive
    val previousVol = targetVolume
    release()
    activeMode = mode
    targetVolume = previousVol
    speechActive = previousSpeech

    val pcm =
      when (mode) {
        AmbienceMode.BROWN_NOISE -> generateBrownNoisePcm()
        AmbienceMode.LIGHT_RAIN -> generateLightRainPcm()
        AmbienceMode.OFF -> return
      }

    try {
      val byteSize = pcm.size * 2
      val track =
        AudioTrack.Builder()
          .setAudioAttributes(
            AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_MEDIA)
              .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
              .build(),
          )
          .setAudioFormat(
            AudioFormat.Builder()
              .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
              .setSampleRate(SAMPLE_RATE_HZ)
              .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
              .build(),
          )
          .setTransferMode(AudioTrack.MODE_STATIC)
          .setBufferSizeInBytes(byteSize)
          .build()

      track.write(pcm, 0, pcm.size)
      track.setLoopPoints(0, pcm.size, -1)
      audioTrack = track
    } catch (_: Throwable) {
      // Gracefully no-op on emulators/Robolectric/OEM audio drivers that reject static tracks.
      audioTrack = null
    }
  }

  private fun applyVolumeOnly() {
    val track = audioTrack ?: return
    val gain = (targetVolume * fadeMultiplier).coerceIn(0f, ReaderPrefs.MAX_AMBIENCE_VOLUME)
    try {
      track.setVolume(gain)
    } catch (_: Throwable) {
      // Ignore safely
    }
  }

  private fun applyVolumeAndPlaybackState() {
    val track = audioTrack ?: return
    val gain = (targetVolume * fadeMultiplier).coerceIn(0f, ReaderPrefs.MAX_AMBIENCE_VOLUME)
    try {
      track.setVolume(gain)
      val shouldPlay = activeMode != AmbienceMode.OFF && speechActive && targetVolume > 0.001f
      if (shouldPlay && track.playState != AudioTrack.PLAYSTATE_PLAYING) {
        track.play()
      } else if (!shouldPlay && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
        track.pause()
      }
    } catch (_: Throwable) {
      // Ignore safely
    }
  }

  companion object {
    const val SAMPLE_RATE_HZ = 24_000
    const val LOOP_DURATION_SECONDS = 3
    const val LOOP_FRAME_COUNT = SAMPLE_RATE_HZ * LOOP_DURATION_SECONDS
    private const val CROSSFADE_SAMPLES = 2_400 // 100ms seamless boundary crossfade at 24 kHz

    /**
     * Generates a seamless looping soft brown-noise buffer (leaky-integrated white noise,
     * gently DC-centered, normalized, and equal-power crossfaded at the loop boundary).
     */
    fun generateBrownNoisePcm(
      frameCount: Int = LOOP_FRAME_COUNT,
      seed: Int = 1337,
    ): ShortArray {
      val safeCount = frameCount.coerceAtLeast(CROSSFADE_SAMPLES * 2)
      val rng = Random(seed)
      val floatBuf = FloatArray(safeCount + CROSSFADE_SAMPLES)
      var last = 0f
      var maxAbs = 0.0001f

      for (i in floatBuf.indices) {
        val white = rng.nextFloat() * 2f - 1f
        // Leaky integrator for warm brownian rolloff without drifting to rail.
        last = (last + 0.035f * white) / 1.035f
        floatBuf[i] = last
        val a = kotlin.math.abs(last)
        if (a > maxAbs) maxAbs = a
      }

      // Worst-case: 0.63 (-4 dBFS) * 1.1885 (+1.5 dB EQ) + (0.25 * 0.55 = 0.1375) = 0.886 (-1.05 dBFS).
      val norm = 0.55f / maxAbs
      val loop = FloatArray(safeCount)
      for (i in 0 until safeCount) {
        loop[i] = floatBuf[i] * norm
      }
      // Crossfade tail into head for click-free infinite loop.
      for (i in 0 until CROSSFADE_SAMPLES) {
        val t = i.toFloat() / CROSSFADE_SAMPLES.toFloat()
        val fadeIn = sin(t * PI * 0.5).toFloat()
        val fadeOut = cos(t * PI * 0.5).toFloat()
        val tailSample = floatBuf[safeCount + i] * norm
        loop[i] = loop[i] * fadeIn + tailSample * fadeOut
      }
      return floatsToPcm16(loop)
    }

    /**
     * Generates a seamless looping light rain texture: band-softened noise bed plus
     * sparse tiny high-softened droplet pings.
     */
    fun generateLightRainPcm(
      frameCount: Int = LOOP_FRAME_COUNT,
      seed: Int = 4242,
    ): ShortArray {
      val safeCount = frameCount.coerceAtLeast(CROSSFADE_SAMPLES * 2)
      val rng = Random(seed)
      val floatBuf = FloatArray(safeCount + CROSSFADE_SAMPLES)
      var lp1 = 0f
      var lp2 = 0f
      var hpPrev = 0f
      var hpOut = 0f
      var dropEnv = 0f
      var dropPhase = 0f
      var maxAbs = 0.0001f

      for (i in floatBuf.indices) {
        val white = rng.nextFloat() * 2f - 1f
        // Gentle low-pass bed (warm rain hiss without harsh sibilance)
        lp1 += 0.16f * (white - lp1)
        lp2 += 0.24f * (lp1 - lp2)
        // Mild high-pass removes sub-rumble so speech stays crystal clear
        hpOut = 0.94f * (hpOut + lp2 - hpPrev)
        hpPrev = lp2

        // Occasional very soft droplet tap
        if (dropEnv < 0.01f && rng.nextFloat() < 0.00085f) {
          dropEnv = 0.22f + rng.nextFloat() * 0.18f
          dropPhase = 0f
        }
        val drop =
          if (dropEnv > 0.005f) {
            dropPhase += 0.42f
            dropEnv *= 0.985f
            sin(dropPhase) * dropEnv
          } else {
            0f
          }

        val sample = hpOut * 0.85f + drop * 0.18f
        floatBuf[i] = sample
        val a = kotlin.math.abs(sample)
        if (a > maxAbs) maxAbs = a
      }

      val norm = 0.55f / maxAbs
      val loop = FloatArray(safeCount)
      for (i in 0 until safeCount) {
        loop[i] = floatBuf[i] * norm
      }
      for (i in 0 until CROSSFADE_SAMPLES) {
        val t = i.toFloat() / CROSSFADE_SAMPLES.toFloat()
        val fadeIn = sin(t * PI * 0.5).toFloat()
        val fadeOut = cos(t * PI * 0.5).toFloat()
        val tailSample = floatBuf[safeCount + i] * norm
        loop[i] = loop[i] * fadeIn + tailSample * fadeOut
      }
      return floatsToPcm16(loop)
    }

    private fun floatsToPcm16(samples: FloatArray): ShortArray {
      val out = ShortArray(samples.size)
      for (i in samples.indices) {
        val raw = samples[i]
        out[i] =
          if (!raw.isFinite()) {
            0
          } else {
            val clamped = raw.coerceIn(-1f, 1f)
            (clamped * 32_767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
          }
      }
      return out
    }
  }
}
