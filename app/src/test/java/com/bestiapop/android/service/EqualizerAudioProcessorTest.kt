package com.bestiapop.android.service

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@UnstableApi
class EqualizerAudioProcessorTest {
    @Test
    fun disabledEqualizer_passesAudioThroughDirectly() {
        val processor = configuredProcessor(channels = 2, enabled = false)
        processor.updateBands(listOf(60, 250, 1000, 4000, 16000), listOf(6f, 6f, 6f, 6f, 6f))

        val inputSamples = listOf<Short>(1000, 2000, -3000, 4000)
        val output = queue(processor, inputSamples)

        assertEquals(inputSamples, output)
    }

    @Test
    fun allZeroGain_passesAudioThroughDirectly() {
        val processor = configuredProcessor(channels = 2, enabled = true)
        processor.updateBands(listOf(60, 250, 1000, 4000, 16000), listOf(0f, 0f, 0f, 0f, 0f))

        val inputSamples = listOf<Short>(1500, -1500, 800, -800)
        val output = queue(processor, inputSamples)

        assertEquals(inputSamples, output)
    }

    @Test
    fun enabledWithBoost_modifiesOutputAudio() {
        val processor = configuredProcessor(channels = 2, enabled = true)
        processor.updateBands(
            listOf(60, 250, 1000, 4000, 16000),
            listOf(6f, 6f, 6f, 6f, 6f),
        )

        // Generate a 1 kHz sine-like pulse to see filtering effect
        val inputSamples =
            List(64) { i ->
                (10_000.0 * kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0)).toInt().toShort()
            }
        val output = queue(processor, inputSamples)

        assertEquals(inputSamples.size, output.size)
        // With 6 dB boost, output values should differ from input
        assertNotEquals(inputSamples, output)
    }

    @Test
    fun supports12Bands() {
        val processor = configuredProcessor(channels = 2, enabled = true)
        val freqs12 = listOf(32, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 11000, 13000, 16000)
        val gains12 = listOf(3f, 3f, 2f, 1f, 0f, -1f, -2f, 0f, 2f, 3f, 4f, 4f)

        processor.updateBands(freqs12, gains12)

        val inputSamples = List(48) { (it * 500).toShort() }
        val output = queue(processor, inputSamples)

        assertEquals(inputSamples.size, output.size)
    }

    @Test
    fun monoInput_processedCorrectly() {
        val processor = configuredProcessor(channels = 1, enabled = true)
        processor.updateBands(listOf(60, 250, 1000, 4000, 16000), listOf(4f, 0f, -4f, 0f, 4f))

        val inputSamples = List(32) { (it * 300).toShort() }
        val output = queue(processor, inputSamples)

        assertEquals(inputSamples.size, output.size)
    }

    @Test
    fun softSaturation_preventsHardClippingAndWrapping() {
        val processor = EqualizerAudioProcessor()

        // Test softSaturate function directly
        val linear = processor.softSaturate(15_000f)
        assertEquals(15_000.toShort(), linear)

        val boosted = processor.softSaturate(30_000f)
        assertTrue("Boosted sample should be <= 32767", boosted <= 32767)
        assertTrue("Boosted sample should be > 21400", boosted > 21400)

        val extreme = processor.softSaturate(100_000f)
        assertTrue("Extreme sample should not wrap around or exceed max Short", extreme <= 32767 && extreme > 0)

        val negativeExtreme = processor.softSaturate(-100_000f)
        assertTrue("Negative extreme should be negative and >= Short.MIN_VALUE", negativeExtreme >= -32768 && negativeExtreme < 0)
    }

    @Test
    fun positiveGain_appliesAutoPreamp_toPreventClipping() {
        val processor = configuredProcessor(channels = 2, enabled = true)
        // Bass boost preset-like gains
        processor.updateBands(listOf(60, 250, 1000, 4000, 16000), listOf(6f, 4f, 0f, 0f, 0f))

        // Auto-preamp should be < 1.0f (approximately 10^(-6/20) ~ 0.5f)
        assertTrue("Auto-preamp should attenuate when gains > 0", processor.autoPreampGain < 1.0f)
        assertTrue("Auto-preamp should be greater than 0.3", processor.autoPreampGain > 0.3f)

        // Queue near-full-scale 60 Hz audio samples
        val inputSamples =
            List(64) { i ->
                (30_000.0 * kotlin.math.sin(2.0 * Math.PI * 60.0 * i / 48000.0)).toInt().toShort()
            }
        val output = queue(processor, inputSamples)

        val maxPeak = output.maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Output peak should be <= Short.MAX_VALUE", maxPeak <= Short.MAX_VALUE)
    }

    @Test
    fun flatOrCutGain_keepsAutoPreampAtUnity() {
        val processor = configuredProcessor(channels = 2, enabled = true)
        // Cut only
        processor.updateBands(listOf(60, 250, 1000, 4000, 16000), listOf(-3f, -2f, 0f, -4f, -6f))

        assertEquals(1.0f, processor.autoPreampGain, 0.001f)
    }

    @Test
    fun supportsPcmFloat24BitAnd32BitEncodings_modifiesAudioWithoutBypass() {
        val freqs = listOf(60, 250, 1000, 4000, 16000)
        val gains = listOf(6f, 4f, 0f, 3f, 6f)

        // PCM Float
        val floatProc =
            EqualizerAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
                isEnabled = true
                flush(AudioProcessor.StreamMetadata.DEFAULT)
                updateBands(freqs, gains)
            }
        val floatInput = List(32) { i -> (0.4 * kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0)).toFloat() }
        val floatInBuf =
            ByteBuffer.allocateDirect(floatInput.size * 4).order(ByteOrder.nativeOrder()).apply {
                floatInput.forEach { putFloat(it) }
                flip()
            }
        floatProc.queueInput(floatInBuf)
        val floatOutBuf = floatProc.output
        val floatOutput =
            buildList {
                while (floatOutBuf.remaining() >= 4) add(floatOutBuf.float)
            }
        assertEquals(floatInput.size, floatOutput.size)
        assertTrue(floatOutput.all { it.isFinite() && it in -1f..1f })
        assertNotEquals(floatInput, floatOutput)

        // PCM 24-bit
        val proc24 =
            EqualizerAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_24BIT))
                isEnabled = true
                flush(AudioProcessor.StreamMetadata.DEFAULT)
                updateBands(freqs, gains)
            }
        val samples24 = List(24) { i -> (4_000_000.0 * kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0)).toInt() }
        val in24 =
            ByteBuffer.allocateDirect(samples24.size * 3).order(ByteOrder.LITTLE_ENDIAN).apply {
                samples24.forEach { v ->
                    put((v and 0xFF).toByte())
                    put(((v ushr 8) and 0xFF).toByte())
                    put(((v ushr 16) and 0xFF).toByte())
                }
                flip()
            }
        proc24.queueInput(in24)
        val out24 = proc24.output
        assertEquals(samples24.size * 3, out24.remaining())

        // PCM 32-bit
        val proc32 =
            EqualizerAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_32BIT))
                isEnabled = true
                flush(AudioProcessor.StreamMetadata.DEFAULT)
                updateBands(freqs, gains)
            }
        val samples32 = List(24) { i -> (900_000_000.0 * kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0)).toInt() }
        val in32 =
            ByteBuffer.allocateDirect(samples32.size * 4).order(ByteOrder.nativeOrder()).apply {
                samples32.forEach { putInt(it) }
                flip()
            }
        proc32.queueInput(in32)
        val out32 = proc32.output
        val decoded32 =
            buildList {
                while (out32.remaining() >= 4) add(out32.int)
            }
        assertEquals(samples32.size, decoded32.size)
        assertNotEquals(samples32, decoded32)
    }

    @Test
    fun concurrentUpdateBandsOnConfigureAndQueueInput_remainsThreadSafe() {
        val processor = configuredProcessor(channels = 2, enabled = true)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val running =
            java.util.concurrent.atomic
                .AtomicBoolean(true)

        val writer =
            Thread {
                try {
                    val freqs5 = listOf(60, 250, 1000, 4000, 16000)
                    val freqs10 = listOf(32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
                    for (iter in 0 until 200) {
                        if (iter % 2 == 0) {
                            processor.updateBands(freqs5, listOf(5f, 2f, 0f, -2f, 4f))
                        } else {
                            processor.updateBands(freqs10, List(10) { (it % 5).toFloat() })
                        }
                        if (iter % 15 == 0) {
                            processor.isEnabled = false
                            processor.isEnabled = true
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    running.set(false)
                }
            }

        val reader =
            Thread {
                try {
                    val samples = List(64) { i -> ((i - 32) * 400).toShort() }
                    var step = 0
                    while (running.get()) {
                        if (step % 25 == 0) {
                            val sr = if (step % 50 == 0) 44_100 else 48_000
                            processor.configure(AudioProcessor.AudioFormat(sr, 2, C.ENCODING_PCM_16BIT))
                            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
                        }
                        val out = queue(processor, samples)
                        assertEquals(samples.size, out.size)
                        step++
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }

        writer.start()
        reader.start()
        writer.join(10_000)
        running.set(false)
        reader.join(10_000)

        assertTrue("Expected zero concurrency errors, got $errors", errors.isEmpty())
    }

    @Test
    fun partialPcm16Frames_doNotThrowAndLeaveRemainderUnconsumed() {
        val processor =
            configuredProcessor(channels = 2, enabled = true).apply {
                updateBands(listOf(60, 250, 1000, 4000, 16000), listOf(3f, 0f, 0f, 0f, 0f))
            }
        val input =
            ByteBuffer
                .allocateDirect(5)
                .order(ByteOrder.nativeOrder())
                .apply {
                    putShort(1_000)
                    putShort(2_000)
                    put(0x42.toByte())
                    flip()
                }

        processor.queueInput(input)

        assertEquals(4, processor.output.remaining())
        assertEquals(1, input.remaining())
    }

    @Test
    fun partialMultiEncodingFrames_leaveRemainderUnconsumedAndKeepChannelAlignment() {
        val processor =
            EqualizerAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
                isEnabled = true
                updateBands(listOf(60, 250, 1000, 4000, 16000), listOf(3f, 0f, 0f, 0f, 0f))
                flush(AudioProcessor.StreamMetadata.DEFAULT)
            }
        // 1 complete stereo float frame (8 bytes) + 1 trailing float sample (4 bytes, incomplete frame)
        val input =
            ByteBuffer
                .allocateDirect(12)
                .order(ByteOrder.nativeOrder())
                .apply {
                    putFloat(0.25f)
                    putFloat(-0.25f)
                    putFloat(0.50f)
                    flip()
                }

        processor.queueInput(input)

        assertEquals(8, processor.output.remaining())
        assertEquals(4, input.remaining())
    }

    @Test
    fun lowSampleRate_treatsBandsAboveNyquistCutoffAsPassThrough() {
        val processor =
            EqualizerAudioProcessor().apply {
                configure(AudioProcessor.AudioFormat(22_050, 2, C.ENCODING_PCM_16BIT))
                isEnabled = true
                flush(AudioProcessor.StreamMetadata.DEFAULT)
                updateBands(
                    listOf(60, 250, 1000, 12_000, 16_000),
                    listOf(0f, 0f, 0f, 12f, 12f),
                )
            }
        assertEquals(1.0f, processor.autoPreampGain, 0.001f)
        val inputSamples = listOf<Short>(1000, -1000, 2000, -2000)
        assertEquals(inputSamples, queue(processor, inputSamples))
    }

    @Test
    fun geometryChange_clearsFilterHistoryBetweenModes() {
        val processor = configuredProcessor(channels = 1, enabled = true)
        processor.updateBands(listOf(60, 250, 1000, 4000, 16000), listOf(12f, 0f, 0f, 0f, 0f))
        queue(processor, List(16) { 20_000.toShort() })

        // Reconfigure to 6 bands (all 0 dB except 16 kHz = 6 dB): prior 60 Hz tail must be cleared.
        processor.updateBands(
            listOf(60, 250, 1000, 4000, 8000, 16000),
            listOf(0f, 0f, 0f, 0f, 0f, 6f),
        )
        val zeroTail = queue(processor, listOf(0, 0, 0, 0))
        assertEquals(listOf<Short>(0, 0, 0, 0), zeroTail)
    }

    @Test
    fun multichannelAudio_filtersSurroundChannelsUniformly() {
        val processor = configuredProcessor(channels = 6, enabled = true)
        processor.updateBands(
            listOf(60, 250, 1000, 4000, 16000),
            listOf(-12f, -12f, -12f, -12f, -12f),
        )
        // One 6-channel frame with identical sample on L, R, C, LFE, Ls, Rs
        val output = queue(processor, List(6) { 10_000.toShort() })
        assertEquals(6, output.size)
        // Surround channels (index 2..5) must also be attenuated, not left raw at 10_000
        assertEquals(output[0], output[2])
        assertEquals(output[0], output[5])
        assertTrue(output[2] < 9_000)
    }

    private fun configuredProcessor(
        channels: Int,
        enabled: Boolean,
    ) = EqualizerAudioProcessor().apply {
        configure(AudioProcessor.AudioFormat(48_000, channels, C.ENCODING_PCM_16BIT))
        this.isEnabled = enabled
        flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    private fun queue(
        processor: EqualizerAudioProcessor,
        samples: List<Short>,
    ): List<Short> {
        val input =
            ByteBuffer
                .allocateDirect(samples.size * Short.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
        samples.forEach { input.putShort(it) }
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
