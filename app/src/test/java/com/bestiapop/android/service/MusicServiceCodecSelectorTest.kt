package com.bestiapop.android.service

import com.bestiapop.android.service.MusicService.Companion.audioCodecPriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicServiceCodecSelectorTest {
    @Test
    fun standardGoogleSoftwareDecoders_haveHighestPriority() {
        assertEquals(0, audioCodecPriority("c2.android.aac.decoder", isSoftwareOnly = true))
        assertEquals(0, audioCodecPriority("c2.android.mp3.decoder", isSoftwareOnly = false))
        assertEquals(0, audioCodecPriority("OMX.google.aac.decoder", isSoftwareOnly = true))
        assertEquals(0, audioCodecPriority("OMX.google.mp3.decoder", isSoftwareOnly = false))
        assertEquals(0, audioCodecPriority("custom.software.decoder", isSoftwareOnly = true))
    }

    @Test
    fun hardwareVendorDecoders_haveSecondaryPriority() {
        assertEquals(1, audioCodecPriority("c2.qti.aac.decoder", isSoftwareOnly = false))
        assertEquals(1, audioCodecPriority("OMX.qcom.audio.decoder.aac", isSoftwareOnly = false))
        assertEquals(1, audioCodecPriority("OMX.MTK.AUDIO.DECODER.MP3", isSoftwareOnly = false))
        assertEquals(1, audioCodecPriority("c2.exynos.aac.decoder", isSoftwareOnly = false))
    }

    @Test
    fun unisocDecoders_haveLowestPriorityRegardlessOfSoftwareFlag() {
        assertEquals(2, audioCodecPriority("c2.unisoc.aac.decoder", isSoftwareOnly = false))
        assertEquals(2, audioCodecPriority("OMX.unisoc.mp3.decoder", isSoftwareOnly = false))
        assertEquals(2, audioCodecPriority("c2.unisoc.sw.decoder", isSoftwareOnly = true))
        assertEquals(2, audioCodecPriority("OMX.unisoc.sw.decoder", isSoftwareOnly = true))
    }

    @Test
    fun decodersList_sortsWithGoogleSoftwareFirstThenVendorThenUnisoc() {
        data class MockDecoder(
            val name: String,
            val softwareOnly: Boolean,
        )

        val decoders =
            listOf(
                MockDecoder("c2.unisoc.aac.decoder", false),
                MockDecoder("c2.qti.aac.decoder", false),
                MockDecoder("c2.android.aac.decoder", true),
                MockDecoder("OMX.MTK.AUDIO.DECODER.MP3", false),
                MockDecoder("OMX.google.mp3.decoder", true),
            )

        val sorted =
            decoders.sortedWith(
                compareBy { audioCodecPriority(it.name, it.softwareOnly) },
            )

        val expectedNames =
            listOf(
                "c2.android.aac.decoder",
                "OMX.google.mp3.decoder",
                "c2.qti.aac.decoder",
                "OMX.MTK.AUDIO.DECODER.MP3",
                "c2.unisoc.aac.decoder",
            )

        assertEquals(expectedNames, sorted.map { it.name })
    }
}
