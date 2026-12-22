package com.example.engine.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SherpaTtsWrapperTest {

  @Test
  fun `stitchPhonemeAudioChunks inserts 25ms silence gap and 5ms linear boundary fades`() {
    val sampleRate = 24000
    val part1 = FloatArray(1000) { 0.8f }
    val part2 = FloatArray(1000) { 0.8f }

    val stitched = SherpaTtsWrapper.stitchPhonemeAudioChunks(listOf(part1, part2), sampleRate)
    assertNotNull(stitched)
    val merged = stitched!!

    // 25 ms @ 24000 Hz = 600 zero samples between chunks -> total 1000 + 600 + 1000 = 2600
    val expectedGap = 600
    assertEquals(2600, merged.size)

    // 5 ms fade = 120 samples: outer and inner chunk edges ramp to 0.0f
    assertEquals(0f, merged[0], 1e-5f)
    assertEquals(0f, merged[999], 1e-5f)
    assertEquals(0f, merged[1000 + expectedGap], 1e-5f)
    assertEquals(0f, merged[2599], 1e-5f)

    // Interior stays near full 0.8f
    assertEquals(0.8f, merged[500], 1e-5f)
    assertEquals(0.8f, merged[1000 + expectedGap + 500], 1e-5f)

    // Entire 25ms gap is silent
    for (i in 1000 until 1000 + expectedGap) {
      assertTrue("Expected zero gap sample at $i, got ${merged[i]}", merged[i] == 0f)
    }
  }
}
