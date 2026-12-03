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

    @Test
    fun supportsPcmFloat24BitAnd32BitEncodings_scalesAndSaturatesCleanly() {
        // PCM Float stereo balance + boost
        val floatProc =
            StereoBalanceAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
                leftGain = 0.5f
                rightGain = 1f
                boostGain = 1.5f
                flush(AudioProcessor.StreamMetadata.DEFAULT)
            }
        val floatIn =
            ByteBuffer.allocateDirect(2 * 4).order(ByteOrder.nativeOrder()).apply {
                putFloat(0.4f) // L * 0.75 = 0.30
                putFloat(0.2f) // R * 1.5 = 0.30
                flip()
            }
        floatProc.queueInput(floatIn)
        val floatOut = floatProc.output
        assertEquals(0.30f, floatOut.float, 0.005f)
        assertEquals(0.30f, floatOut.float, 0.005f)

        // PCM 24-bit attenuation
        val proc24 =
            StereoBalanceAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_24BIT))
                leftGain = 0.5f
                rightGain = 0.25f
                flush(AudioProcessor.StreamMetadata.DEFAULT)
            }
        val sample24 = 4_000_000
        val in24 =
            ByteBuffer.allocateDirect(6).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(2) {
                    put((sample24 and 0xFF).toByte())
                    put(((sample24 ushr 8) and 0xFF).toByte())
                    put(((sample24 ushr 16) and 0xFF).toByte())
                }
                flip()
            }
        proc24.queueInput(in24)
        val out24 = proc24.output

        fun readSigned24(): Int {
            val b0 = out24.get().toInt()
            val b1 = out24.get().toInt()
            val b2 = out24.get().toInt()
            return (b0 and 0xFF) or ((b1 and 0xFF) shl 8) or (b2 shl 16)
        }
        assertEquals(2_000_000.0, readSigned24().toDouble(), 4.0)
        assertEquals(1_000_000.0, readSigned24().toDouble(), 4.0)

        // PCM 32-bit attenuation
        val proc32 =
            StereoBalanceAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_32BIT))
                leftGain = 0.5f
                rightGain = 0.25f
                flush(AudioProcessor.StreamMetadata.DEFAULT)
            }
        val in32 =
            ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).apply {
                putInt(1_000_000_000)
                putInt(-1_000_000_000)
                flip()
            }
        proc32.queueInput(in32)
        val out32 = proc32.output
        assertEquals(500_000_000.0, out32.int.toDouble(), 64.0)
        assertEquals(-250_000_000.0, out32.int.toDouble(), 64.0)
    }

    @Test
    fun partialPcm16Frames_doNotThrowAndLeaveRemainderUnconsumed() {
        val processor = configuredProcessor(channels = 2, leftGain = 0.5f, rightGain = 0.5f)
        val input =
            ByteBuffer
                .allocateDirect(5)
                .order(ByteOrder.nativeOrder())
                .apply {
                    putShort(1_000)
                    putShort(2_000)
                    put(0x7F.toByte())
                    flip()
                }

        processor.queueInput(input)

        assertEquals(4, processor.output.remaining())
        assertEquals(1, input.remaining())
    }

    @Test
    fun partialMultiEncodingFrames_leaveRemainderUnconsumedAndKeepChannelAlignment() {
        val processor =
            StereoBalanceAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
                leftGain = 0.5f
                rightGain = 0.25f
                flush(AudioProcessor.StreamMetadata.DEFAULT)
            }
        // 1 complete stereo float frame (8 bytes) + 1 trailing float sample (4 bytes, incomplete frame)
        val input =
            ByteBuffer
                .allocateDirect(12)
                .order(ByteOrder.nativeOrder())
                .apply {
                    putFloat(0.4f)
                    putFloat(0.8f)
                    putFloat(0.9f)
                    flip()
                }

        processor.queueInput(input)

        val out = processor.output
        assertEquals(8, out.remaining())
        assertEquals(4, input.remaining())
        assertEquals(0.2f, out.float, 0.01f)
        assertEquals(0.2f, out.float, 0.01f)
    }

    @Test
    fun multichannelInput_appliesBoostAcrossSurroundChannels() {
        val processor =
            configuredProcessor(channels = 6, leftGain = 1f, rightGain = 1f).apply {
                boostGain = 1.5f
            }

        val output = queue(processor, 10_000, 10_000, 10_000, 10_000, 10_000, 10_000)
        assertEquals(listOf(15_000, 15_000, 15_000, 15_000, 15_000, 15_000).map(Int::toShort), output)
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
