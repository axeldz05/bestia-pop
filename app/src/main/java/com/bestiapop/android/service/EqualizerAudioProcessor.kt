package com.bestiapop.android.service

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Multi-band parametric/peaking IIR equalizer audio processor for Media3 ExoPlayer.
 * Supports arbitrary band counts from 5 up to 12 bands using Direct Form II Transposed biquad filters.
 * Pure software implementation ensures identical audio behavior across all Android versions and OEMs.
 */
@UnstableApi
class EqualizerAudioProcessor : BaseAudioProcessor() {
    companion object {
        private const val SOFT_SATURATION_THRESHOLD = 30_000f
        private const val SOFT_SATURATION_CAPACITY = 32_767f - SOFT_SATURATION_THRESHOLD
        private const val DENORMAL_THRESHOLD = 1e-15f
        private const val MAX_SUPPORTED_CHANNELS = 8
        private const val NYQUIST_CUTOFF_RATIO = 0.48f
        const val MAX_SUPPORTED_BANDS = 12
    }

    class BiquadCoefficients(
        val b0: Float,
        val b1: Float,
        val b2: Float,
        val a1: Float,
        val a2: Float,
        val isPassThrough: Boolean,
    )

    private class CompiledBiquadBank(
        val activeCount: Int,
        val b0: FloatArray,
        val b1: FloatArray,
        val b2: FloatArray,
        val a1: FloatArray,
        val a2: FloatArray,
        val stateIndices: IntArray,
        val hasActiveFilters: Boolean,
        val autoPreampGain: Float,
    )

    @Volatile
    var isEnabled: Boolean = false
        set(value) {
            synchronized(stateLock) {
                val changed = field != value
                field = value
                if (changed) {
                    clearFilterStatesLocked()
                }
            }
        }

    val autoPreampGain: Float
        get() = synchronized(stateLock) { compiledBank?.autoPreampGain ?: 1f }

    @Volatile
    private var compiledBank: CompiledBiquadBank? = null

    private var currentSampleRate: Int = 44_100
    private var currentChannelCount: Int = 2

    private val stateLock = Any()
    private val channelState1 = Array(MAX_SUPPORTED_CHANNELS) { FloatArray(MAX_SUPPORTED_BANDS) }
    private val channelState2 = Array(MAX_SUPPORTED_CHANNELS) { FloatArray(MAX_SUPPORTED_BANDS) }

    // Stored band frequencies and gains to recompute when sample rate changes
    private var cachedFrequencies: List<Int> = emptyList()
    private var cachedGainsDb: List<Float> = emptyList()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (!PcmSampleHelper.isSupportedEncoding(inputAudioFormat.encoding)) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        synchronized(stateLock) {
            val newSampleRate = inputAudioFormat.sampleRate
            val newChannels = inputAudioFormat.channelCount
            if (newSampleRate != currentSampleRate || newChannels != currentChannelCount) {
                currentSampleRate = newSampleRate
                currentChannelCount = newChannels
                clearFilterStatesLocked()
                recomputeCoefficientsLocked(cachedFrequencies, cachedGainsDb)
            }
        }
        return inputAudioFormat
    }

    override fun isActive(): Boolean = super.isActive()

    fun updateBands(
        frequencies: List<Int>,
        gainsDb: List<Float>,
    ) {
        synchronized(stateLock) {
            val freqSnapshot = frequencies.toList()
            val gainSnapshot = gainsDb.toList()
            val geometryChanged = cachedFrequencies != freqSnapshot
            cachedFrequencies = freqSnapshot
            cachedGainsDb = gainSnapshot
            if (geometryChanged) {
                clearFilterStatesLocked()
            }
            recomputeCoefficientsLocked(freqSnapshot, gainSnapshot)
        }
    }

    private fun recomputeCoefficientsLocked(
        frequencies: List<Int>,
        gainsDb: List<Float>,
    ) {
        val count = minOf(frequencies.size, gainsDb.size, MAX_SUPPORTED_BANDS)
        if (count == 0) {
            compiledBank = null
            clearFilterStatesLocked()
            return
        }

        val rate = currentSampleRate.toFloat().coerceAtLeast(8000f)
        val q = 1.0f + (count - 5).coerceAtLeast(0) * 0.12f
        var activeCount = 0
        val tempB0 = FloatArray(count)
        val tempB1 = FloatArray(count)
        val tempB2 = FloatArray(count)
        val tempA1 = FloatArray(count)
        val tempA2 = FloatArray(count)
        val tempIndices = IntArray(count)

        if (count < MAX_SUPPORTED_BANDS) {
            for (ch in 0 until MAX_SUPPORTED_CHANNELS) {
                channelState1[ch].fill(0f, count, MAX_SUPPORTED_BANDS)
                channelState2[ch].fill(0f, count, MAX_SUPPORTED_BANDS)
            }
        }

        for (i in 0 until count) {
            val freq = frequencies[i].toFloat()
            val gain = gainsDb[i]
            val coeff = calculatePeakingBiquad(gain, freq, rate, q)
            if (coeff.isPassThrough) {
                for (ch in 0 until MAX_SUPPORTED_CHANNELS) {
                    channelState1[ch][i] = 0f
                    channelState2[ch][i] = 0f
                }
            } else {
                tempB0[activeCount] = coeff.b0
                tempB1[activeCount] = coeff.b1
                tempB2[activeCount] = coeff.b2
                tempA1[activeCount] = coeff.a1
                tempA2[activeCount] = coeff.a2
                tempIndices[activeCount] = i
                activeCount++
            }
        }

        compiledBank =
            if (activeCount == 0) {
                null
            } else {
                val peakGainDb =
                    calculateCascadePeakGainDb(
                        activeCount = activeCount,
                        b0 = tempB0,
                        b1 = tempB1,
                        b2 = tempB2,
                        a1 = tempA1,
                        a2 = tempA2,
                        frequencies = frequencies.take(count),
                        sampleRate = rate,
                    )
                val autoPreampGain =
                    if (peakGainDb > 0.05f) {
                        10f.pow(-peakGainDb / 20f)
                    } else {
                        1f
                    }
                CompiledBiquadBank(
                    activeCount = activeCount,
                    b0 = tempB0.copyOf(activeCount),
                    b1 = tempB1.copyOf(activeCount),
                    b2 = tempB2.copyOf(activeCount),
                    a1 = tempA1.copyOf(activeCount),
                    a2 = tempA2.copyOf(activeCount),
                    stateIndices = tempIndices.copyOf(activeCount),
                    hasActiveFilters = true,
                    autoPreampGain = autoPreampGain,
                )
            }
    }

    private fun calculateCascadePeakGainDb(
        activeCount: Int,
        b0: FloatArray,
        b1: FloatArray,
        b2: FloatArray,
        a1: FloatArray,
        a2: FloatArray,
        frequencies: List<Int>,
        sampleRate: Float,
    ): Float {
        if (activeCount == 0) return 0f

        val maxValidFreq = sampleRate * NYQUIST_CUTOFF_RATIO
        val testFreqs = ArrayList<Float>(frequencies.size * 2 + 2)
        testFreqs.add(20f)
        for (i in frequencies.indices) {
            val f = frequencies[i].toFloat()
            if (f >= maxValidFreq) continue
            testFreqs.add(f)
            if (i < frequencies.size - 1) {
                val nextF = frequencies[i + 1].toFloat()
                if (nextF < maxValidFreq) {
                    testFreqs.add(sqrt(f * nextF))
                }
            }
        }
        testFreqs.add(sampleRate * 0.45f)

        var maxGainSq = 1f
        for (f in testFreqs) {
            val clampedF = f.coerceIn(20f, sampleRate * 0.45f)
            val w = 2.0 * Math.PI * clampedF / sampleRate
            val c1 = cos(w).toFloat()
            val s1 = (-sin(w)).toFloat()
            val c2 = cos(2.0 * w).toFloat()
            val s2 = (-sin(2.0 * w)).toFloat()

            var totalMagSq = 1f
            for (b in 0 until activeCount) {
                val nr = b0[b] + b1[b] * c1 + b2[b] * c2
                val ni = b1[b] * s1 + b2[b] * s2
                val dr = 1f + a1[b] * c1 + a2[b] * c2
                val di = a1[b] * s1 + a2[b] * s2
                val denMagSq = (dr * dr + di * di).coerceAtLeast(1e-12f)
                val magSq = (nr * nr + ni * ni) / denMagSq
                totalMagSq *= magSq
            }
            if (totalMagSq > maxGainSq) {
                maxGainSq = totalMagSq
            }
        }

        return if (maxGainSq > 1f) (10f * log10(maxGainSq)) else 0f
    }

    private fun calculatePeakingBiquad(
        gainDb: Float,
        frequencyHz: Float,
        sampleRate: Float,
        q: Float,
    ): BiquadCoefficients {
        if (kotlin.math.abs(gainDb) < 0.05f || frequencyHz >= sampleRate * NYQUIST_CUTOFF_RATIO) {
            return BiquadCoefficients(1f, 0f, 0f, 0f, 0f, isPassThrough = true)
        }

        val clampedFreq = frequencyHz.coerceIn(20f, sampleRate * 0.45f)
        val aVal = 10f.pow(gainDb / 40f)
        val w0 = (2.0 * Math.PI * clampedFreq / sampleRate).toFloat()
        val alpha = (sin(w0.toDouble()) / (2.0 * q)).toFloat()
        val cosW0 = cos(w0.toDouble()).toFloat()

        val b0 = 1f + alpha * aVal
        val b1 = -2f * cosW0
        val b2 = 1f - alpha * aVal
        val a0 = 1f + alpha / aVal
        val a1 = -2f * cosW0
        val a2 = 1f - alpha / aVal

        val invA0 = 1f / a0
        return BiquadCoefficients(
            b0 = b0 * invA0,
            b1 = b1 * invA0,
            b2 = b2 * invA0,
            a1 = a1 * invA0,
            a2 = a2 * invA0,
            isPassThrough = false,
        )
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val position = inputBuffer.position()
        val limit = inputBuffer.limit()
        val size = limit - position
        if (size == 0) return

        synchronized(stateLock) {
            val bank = compiledBank
            if (!isEnabled || bank == null || !bank.hasActiveFilters || bank.activeCount == 0) {
                val output = replaceOutputBuffer(size)
                output.put(inputBuffer)
                output.flip()
                return
            }

            val encoding = inputAudioFormat.encoding
            val channels = inputAudioFormat.channelCount
            val consumableBytes = PcmSampleHelper.alignedConsumableBytes(size, encoding, channels)
            if (consumableBytes == 0) return
            val alignedLimit = position + consumableBytes
            val output = replaceOutputBuffer(consumableBytes)

            if (encoding == C.ENCODING_PCM_16BIT) {
                processPcm16Locked(inputBuffer, output, position, alignedLimit, channels, bank)
            } else {
                processMultiEncodingLocked(inputBuffer, output, position, alignedLimit, encoding, channels, bank)
            }
            inputBuffer.position(alignedLimit)
            output.flip()
        }
    }

    private fun filterChannelSampleLocked(
        rawSample: Float,
        bank: CompiledBiquadBank,
        state1: FloatArray,
        state2: FloatArray,
    ): Float =
        runBiquadCascade(
            sample = rawSample * bank.autoPreampGain,
            activeCount = bank.activeCount,
            b0 = bank.b0,
            b1 = bank.b1,
            b2 = bank.b2,
            a1 = bank.a1,
            a2 = bank.a2,
            stateIndices = bank.stateIndices,
            state1 = state1,
            state2 = state2,
        )

    private fun processPcm16Locked(
        inputBuffer: ByteBuffer,
        output: ByteBuffer,
        position: Int,
        limit: Int,
        channels: Int,
        bank: CompiledBiquadBank,
    ) {
        when (channels) {
            1 -> {
                val state1 = channelState1[0]
                val state2 = channelState2[0]
                var i = position
                while (i + 2 <= limit) {
                    val sample = filterChannelSampleLocked(inputBuffer.getShort(i).toFloat(), bank, state1, state2)
                    output.putShort(softSaturate(sample))
                    i += 2
                }
            }

            2 -> {
                val stateL1 = channelState1[0]
                val stateL2 = channelState2[0]
                val stateR1 = channelState1[1]
                val stateR2 = channelState2[1]
                var i = position
                while (i + 4 <= limit) {
                    val outL = filterChannelSampleLocked(inputBuffer.getShort(i).toFloat(), bank, stateL1, stateL2)
                    val outR = filterChannelSampleLocked(inputBuffer.getShort(i + 2).toFloat(), bank, stateR1, stateR2)
                    output.putShort(softSaturate(outL))
                    output.putShort(softSaturate(outR))
                    i += 4
                }
            }

            else -> {
                // Multi-channel (> 2): filter every channel up to MAX_SUPPORTED_CHANNELS; apply autoPreampGain beyond.
                var i = position
                var channel = 0
                while (i + 2 <= limit) {
                    val rawSample = inputBuffer.getShort(i).toFloat()
                    val chIdx = channel % channels
                    val filtered =
                        if (chIdx < MAX_SUPPORTED_CHANNELS) {
                            filterChannelSampleLocked(rawSample, bank, channelState1[chIdx], channelState2[chIdx])
                        } else {
                            rawSample * bank.autoPreampGain
                        }
                    output.putShort(softSaturate(filtered))
                    i += 2
                    channel++
                }
            }
        }
    }

    private fun processMultiEncodingLocked(
        inputBuffer: ByteBuffer,
        output: ByteBuffer,
        position: Int,
        limit: Int,
        encoding: Int,
        channels: Int,
        bank: CompiledBiquadBank,
    ) {
        val sampleBytes = PcmSampleHelper.bytesPerSample(encoding)
        if (sampleBytes <= 0) {
            output.put(inputBuffer)
            return
        }
        var i = position
        var channel = 0
        while (i + sampleBytes <= limit) {
            val chIdx = if (channels <= 1) 0 else channel % channels
            val raw = PcmSampleHelper.readNormalizedSample(inputBuffer, i, encoding)
            val processed =
                if (chIdx < MAX_SUPPORTED_CHANNELS) {
                    filterChannelSampleLocked(raw, bank, channelState1[chIdx], channelState2[chIdx])
                } else {
                    raw * bank.autoPreampGain
                }
            PcmSampleHelper.writeNormalizedSample(output, encoding, softSaturateNormalized(processed))
            if (channels > 1) {
                channel++
            }
            i += sampleBytes
        }
    }

    private fun runBiquadCascade(
        sample: Float,
        activeCount: Int,
        b0: FloatArray,
        b1: FloatArray,
        b2: FloatArray,
        a1: FloatArray,
        a2: FloatArray,
        stateIndices: IntArray,
        state1: FloatArray,
        state2: FloatArray,
    ): Float {
        var current = sample
        for (b in 0 until activeCount) {
            val idx = stateIndices[b]
            val out = b0[b] * current + state1[idx]
            var next1 = b1[b] * current - a1[b] * out + state2[idx]
            var next2 = b2[b] * current - a2[b] * out
            if (next1 >= -DENORMAL_THRESHOLD && next1 <= DENORMAL_THRESHOLD) next1 = 0f
            if (next2 >= -DENORMAL_THRESHOLD && next2 <= DENORMAL_THRESHOLD) next2 = 0f
            state1[idx] = next1
            state2[idx] = next2
            current = out
        }
        return current
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        super.onFlush(streamMetadata)
        clearFilterStates()
    }

    override fun onReset() {
        clearFilterStates()
    }

    private fun clearFilterStates() {
        synchronized(stateLock) {
            clearFilterStatesLocked()
        }
    }

    private fun clearFilterStatesLocked() {
        for (ch in 0 until MAX_SUPPORTED_CHANNELS) {
            channelState1[ch].fill(0f)
            channelState2[ch].fill(0f)
        }
    }

    internal fun softSaturateNormalized(value: Float): Float {
        val absVal = if (value < 0f) -value else value
        if (absVal <= SOFT_SATURATION_THRESHOLD) {
            return value
        }
        val excess = absVal - SOFT_SATURATION_THRESHOLD
        val compressed =
            SOFT_SATURATION_THRESHOLD +
                SOFT_SATURATION_CAPACITY * tanh((excess / SOFT_SATURATION_CAPACITY).toDouble()).toFloat()
        return if (value < 0f) -compressed else compressed
    }

    internal fun softSaturate(value: Float): Short =
        softSaturateNormalized(value)
            .toInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()
}
