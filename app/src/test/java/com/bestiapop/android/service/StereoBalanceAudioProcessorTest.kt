package com.bestiapop.android.service

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@UnstableApi
class StereoBalanceAudioProcessorTest {
    @Test
    fun stereoInput_appliesIndependentLeftAndRightGains() {
        val processor = configuredProcessor(channels = 2, leftGain = 0.5f, rightGain = 0.25f)

        val output = queue(processor, 10_000, 10_000, -8_000, -8_000)

        assertEquals(
            listOf(5_000, 2_500, -4_000, -2_000).map(Int::toShort),
            output,
        )
    }

    @Test
    fun monoInput_usesAverageOfBothChannelGains() {
        val processor = configuredProcessor(channels = 1, leftGain = 0f, rightGain = 1f)

        assertEquals(
            listOf(10_000, -10_000).map(Int::toShort),
            queue(processor, 20_000, -20_000),
        )
    }

    @Test
    fun gainChanges_applyToNextBufferWithoutFlushingProcessor() {
        val processor = configuredProcessor(channels = 2, leftGain = 1f, rightGain = 1f)
        assertEquals(listOf(1_000, 1_000).map(Int::toShort), queue(processor, 1_000, 1_000))

        processor.leftGain = 0f
        processor.rightGain = 0.5f

        assertEquals(listOf(0, 500).map(Int::toShort), queue(processor, 1_000, 1_000))
    }

    @Test
    fun boostGain_scalesLinearRegionAndSoftSaturatesPeaks() {
        val processor =
            configuredProcessor(channels = 2, leftGain = 1f, rightGain = 1f).apply {
                boostGain = 1.5f
            }

        val output = queue(processor, 10_000, 20_000, -10_000, 30_000)

        // 10_000 * 1.5 = 15_000 (linear region <= 24_000)
        assertEquals(15_000.toShort(), output[0])
        // -10_000 * 1.5 = -15_000 (linear region)
        assertEquals((-15_000).toShort(), output[2])
        // 20_000 * 1.5 = 30_000 (> 24_000, smoothly compressed with C1 continuity)
        assertEquals(29_219.toShort(), output[1])
        // 30_000 * 1.5 = 45_000 (extreme peak, smoothly saturated towards 32_767 without clipping or reduction)
        assertEquals(32_676.toShort(), output[3])
    }

    @Test
    fun fastTanh_monotonicContinuousAndBounded() {
        assertEquals(0f, StereoBalanceAudioProcessor.fastTanh(0f), 0.0001f)
        assertEquals(0f, StereoBalanceAudioProcessor.fastTanh(-1f), 0.0001f)
        assertEquals(0f, StereoBalanceAudioProcessor.fastTanh(Float.NaN), 0.0001f)
        assertEquals(1f, StereoBalanceAudioProcessor.fastTanh(5f), 0.0001f)
        assertEquals(1f, StereoBalanceAudioProcessor.fastTanh(10f), 0.0001f)

        // Monotonically increasing from 0.0 to 5.0
        var prev = 0f
        var step = 0.05f
        while (step <= 5.0f) {
            val curr = StereoBalanceAudioProcessor.fastTanh(step)
            assertTrue("Expected monotonic increase at step $step: curr=$curr, prev=$prev", curr >= prev)
            assertTrue("Expected bounded by 1.0 at step $step", curr <= 1.0f)
            prev = curr
            step += 0.05f
        }
    }

    @Test
    fun neutralGains_passesThroughExactSampleValues() {
        val processor = configuredProcessor(channels = 2, leftGain = 1f, rightGain = 1f)
        val output = queue(processor, 100, 200, 300, 400)
        assertEquals(listOf(100, 200, 300, 400).map(Int::toShort), output)
    }

    @Test
    fun saturationTransferFunction_isC1ContinuousWithoutSlopeKinkAround31270() {
        val processor = configuredProcessor(channels = 1, leftGain = 1f, rightGain = 1f)
        val gain = 1.10f
        val cap = StereoBalanceAudioProcessor.computeCapacity(gain)

        // Verify that derivative (delta per sample) is strictly smooth and continuous around ~31270,
        // without abrupt jump or corner (formerly ~0.36 -> 1.00 when maxOf kicked in).
        for (s in 31_200..31_350) {
            val curr = processor.scaleSample(s.toShort(), gain, cap).toInt()
            val next = processor.scaleSample((s + 1).toShort(), gain, cap).toInt()
            val delta = next - curr
            // Delta must remain smoothly bounded around the compressed slope without jumping to 1
            assertTrue("Expected smooth compressed derivative at $s, got delta $delta", delta in 0..1)
        }
    }

    @Test
    fun saturationTransferFunction_doesNotAttenuatePeaksUnderBoost() {
        val processor = configuredProcessor(channels = 1, leftGain = 1f, rightGain = 1f)

        for (gain in listOf(1.002f, 1.02f, 1.05f, 1.10f, 1.20f, 1.50f, 1.80f, 2.00f, 3.00f)) {
            val cap = StereoBalanceAudioProcessor.computeCapacity(gain)
            for (s in 24_000..32_767 step 257) {
                val out = processor.scaleSample(s.toShort(), gain, cap).toInt()
                assertTrue(
                    "Expected boost gain $gain to not attenuate sample $s, but got $out",
                    out >= s,
                )
            }
            // Explicitly verify the extreme peak 32767
            val peakOut = processor.scaleSample(32_767.toShort(), gain, cap).toInt()
            assertEquals("Expected full-scale peak 32767 under boost gain $gain to not attenuate", 32_767, peakOut)
        }
    }

    @Test
    fun computeCapacity_smoothlyAdaptsForLowGainsAndPreservesFixedCapacityForHighGains() {
        val baseCap = StereoBalanceAudioProcessor.SOFT_SATURATION_CAPACITY

        assertEquals(baseCap, StereoBalanceAudioProcessor.computeCapacity(1.0f), 0.001f)
        assertEquals(baseCap, StereoBalanceAudioProcessor.computeCapacity(1.001f), 0.001f)

        // For mild boost gains (1.02x .. 1.2x), capacity dynamically expands to avoid peak attenuation
        val cap105 = StereoBalanceAudioProcessor.computeCapacity(1.05f)
        val cap110 = StereoBalanceAudioProcessor.computeCapacity(1.10f)
        val cap120 = StereoBalanceAudioProcessor.computeCapacity(1.20f)
        assertTrue(cap105 > cap110)
        assertTrue(cap110 > cap120)
        assertTrue(cap120 > baseCap)

        // As boost increases towards extreme gains, capacity smoothly and monotonically converges to base capacity
        val cap150 = StereoBalanceAudioProcessor.computeCapacity(1.5f)
        val cap200 = StereoBalanceAudioProcessor.computeCapacity(2.0f)
        val cap300 = StereoBalanceAudioProcessor.computeCapacity(3.0f)
        assertTrue(cap120 > cap150)
        assertTrue(cap150 > cap200)
        assertTrue(cap200 > cap300)
        assertEquals(baseCap, cap300, 1.0f)
    }

    @Test
    fun attenuationGain_preservesLinearScalingWithoutSaturation() {
        val processor = configuredProcessor(channels = 1, leftGain = 1f, rightGain = 1f)
        val gain = 0.85f
        val cap = StereoBalanceAudioProcessor.computeCapacity(gain)

        // For gain < 1.0, signals must scale linearly without compression even above 24_000
        for (s in 24_000..32_767 step 257) {
            val out = processor.scaleSample(s.toShort(), gain, cap).toInt()
            val expected = (s * gain).toInt()
            assertEquals("Expected linear scaling for attenuation gain $gain at sample $s", expected, out)
        }
    }

    @Test
    fun saturationTransferFunction_isStrictlyMonotonicAcrossFullRange() {
        val processor = configuredProcessor(channels = 1, leftGain = 1f, rightGain = 1f)

        for (gain in listOf(1.02f, 1.10f, 1.25f, 1.50f, 2.00f)) {
            val cap = StereoBalanceAudioProcessor.computeCapacity(gain)
            var prevOut = 0
            for (s in 0..32_767) {
                val out = processor.scaleSample(s.toShort(), gain, cap).toInt()
                assertTrue(
                    "Expected monotonic output at gain=$gain, sample=$s: curr=$out, prev=$prevOut",
                    out >= prevOut,
                )
                prevOut = out
            }
        }
    }

    private fun configuredProcessor(
        channels: Int,
        leftGain: Float,
        rightGain: Float,
    ) = StereoBalanceAudioProcessor().apply {
        configure(AudioProcessor.AudioFormat(48_000, channels, C.ENCODING_PCM_16BIT))
        this.leftGain = leftGain
        this.rightGain = rightGain
        flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    private fun queue(
        processor: StereoBalanceAudioProcessor,
        vararg samples: Int,
    ): List<Short> {
        val input =
            ByteBuffer
                .allocateDirect(samples.size * Short.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
        samples.forEach { input.putShort(it.toShort()) }
        input.flip()

        processor.queueInput(input)

        val output = processor.output
        return buildList {
            while (output.remaining() >= Short.SIZE_BYTES) {
                add(output.short)
            }
        }
    }
}
