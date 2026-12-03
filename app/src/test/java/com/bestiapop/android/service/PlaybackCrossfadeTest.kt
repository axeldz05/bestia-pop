package com.bestiapop.android.service

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackCrossfadeTest {
    @Test
    fun calculateCrossfadeVolume_fadesInAtStart() {
        val duration = 100_000L
        val fadeSeconds = 3 // 3000ms

        assertEquals(0f, calculateCrossfadeVolume(0L, duration, fadeSeconds), 0.001f)
        assertEquals(0.5f, calculateCrossfadeVolume(1500L, duration, fadeSeconds), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(3000L, duration, fadeSeconds), 0.001f)
    }

    @Test
    fun calculateCrossfadeVolume_fullVolumeInMiddle() {
        val duration = 100_000L
        val fadeSeconds = 3

        assertEquals(1f, calculateCrossfadeVolume(3001L, duration, fadeSeconds), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(50_000L, duration, fadeSeconds), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(97_000L, duration, fadeSeconds), 0.001f)
    }

    @Test
    fun calculateCrossfadeVolume_fadesOutAtEnd() {
        val duration = 100_000L
        val fadeSeconds = 3 // 3000ms, fade-out starts at 97_000L

        assertEquals(0.5f, calculateCrossfadeVolume(98_500L, duration, fadeSeconds), 0.001f)
        assertEquals(0f, calculateCrossfadeVolume(100_000L, duration, fadeSeconds), 0.001f)
    }

    @Test
    fun calculateCrossfadeVolume_clampsFadeForShortTracks() {
        val duration = 6000L
        val fadeSeconds = 5 // requested 5000ms, capped at duration / 3 = 2000ms

        assertEquals(0f, calculateCrossfadeVolume(0L, duration, fadeSeconds), 0.001f)
        assertEquals(0.5f, calculateCrossfadeVolume(1000L, duration, fadeSeconds), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(2000L, duration, fadeSeconds), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(3000L, duration, fadeSeconds), 0.001f)
        assertEquals(0.5f, calculateCrossfadeVolume(5000L, duration, fadeSeconds), 0.001f)
        assertEquals(0f, calculateCrossfadeVolume(6000L, duration, fadeSeconds), 0.001f)
    }

    @Test
    fun calculateCrossfadeVolume_handlesInvalidOrUnknownDuration() {
        // Unknown or resolving duration: fade-in proceeds smoothly over fadeMs (3s = 3000ms)
        assertEquals(0f, calculateCrossfadeVolume(0L, 0L, 3), 0.001f)
        assertEquals(0.5f, calculateCrossfadeVolume(1500L, -1L, 3), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(3000L, -1L, 3), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(5000L, -1L, 3), 0.001f)
        // Negative position returns 1f
        assertEquals(1f, calculateCrossfadeVolume(-10L, 100_000L, 3), 0.001f)
    }

    @Test
    fun shouldUpdateCrossfadeVolume_snapsBoundaryValuesForLongCrossfades() {
        org.junit.Assert.assertTrue(shouldUpdateCrossfadeVolume(0.996f, 1f))
        org.junit.Assert.assertTrue(shouldUpdateCrossfadeVolume(0.004f, 0f))
        org.junit.Assert.assertFalse(shouldUpdateCrossfadeVolume(1f, 1f))
        org.junit.Assert.assertFalse(shouldUpdateCrossfadeVolume(0f, 0f))
        org.junit.Assert.assertFalse(shouldUpdateCrossfadeVolume(0.502f, 0.5f))
        org.junit.Assert.assertTrue(shouldUpdateCrossfadeVolume(0.51f, 0.5f))
    }

    @Test
    fun calculateCrossfadeVolume_bypassesCrossfadeForVeryShortTracks() {
        val shortDuration = 1200L
        assertEquals(1f, calculateCrossfadeVolume(0L, shortDuration, 3), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(600L, shortDuration, 3), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(1199L, shortDuration, 3), 0.001f)
    }

    @Test
    fun calculateCrossfadeVolume_whenApplyFadeInFalse_startsAtFullVolumeAndFadesOut() {
        val duration = 100_000L
        val fadeSeconds = 3

        assertEquals(1f, calculateCrossfadeVolume(0L, duration, fadeSeconds, applyFadeIn = false), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(1_500L, duration, fadeSeconds, applyFadeIn = false), 0.001f)
        assertEquals(1f, calculateCrossfadeVolume(0L, -1L, fadeSeconds, applyFadeIn = false), 0.001f)
        assertEquals(0.5f, calculateCrossfadeVolume(98_500L, duration, fadeSeconds, applyFadeIn = false), 0.001f)
        assertEquals(0f, calculateCrossfadeVolume(100_000L, duration, fadeSeconds, applyFadeIn = false), 0.001f)
    }
}
