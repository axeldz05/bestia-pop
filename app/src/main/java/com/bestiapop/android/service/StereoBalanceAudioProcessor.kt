package com.bestiapop.android.service

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.sqrt

/**
 * Scales left/right PCM channels independently and provides warm soft-knee saturation
 * boost for loudness amplification. Gains are read per buffer so settings changes
 * apply immediately without flushing the sink.
 */
@UnstableApi
class StereoBalanceAudioProcessor : BaseAudioProcessor() {
    companion object {
        /**
         * Linear threshold for 16-bit PCM boost (~73% of full scale).
         * Amplitudes below this threshold are scaled 100% linearly for pure clarity.
         */
        private const val SOFT_SATURATION_THRESHOLD = 24_000f

        /**
         * Headroom between threshold and maximum 16-bit short value (32767 - 24000 = 8767).
         */
        internal const val SOFT_SATURATION_CAPACITY = 32_767f - SOFT_SATURATION_THRESHOLD

        /**
         * Continuous Padé [7/8] rational soft saturator for positive [x] (approximating tanh).
         * Evaluates purely with algebraic FPU arithmetic (no libm transcendental calls, no double conversions),
         * preserving C1 continuity, monotonicity, and bounded saturation to [0.0, 1.0].
         */
        internal fun fastTanh(x: Float): Float {
            if (x.isNaN() || x <= 0f) return 0f
            if (x >= 5.0f) return 1.0f
            val x2 = x * x
            val x4 = x2 * x2
            val x6 = x4 * x2
            val num = x * (135_135.0f + 17_325.0f * x2 + 378.0f * x4 + x6)
            val den = 135_135.0f + 62_370.0f * x2 + 3_150.0f * x4 + 28.0f * x6
            val r = num / den
            return if (r > 1.0f) 1.0f else r
        }

        /**
         * Resolves the required soft saturation capacity for a given [gain] (> 1.0f).
         * Dynamic expansion of capacity ensures that full-scale peaks reach 32767 without attenuation
         * while maintaining strict C1 continuity and monotonicity across all boost levels.
         * As [gain] increases, capacity smoothly converges to [SOFT_SATURATION_CAPACITY].
         */
        internal fun computeCapacity(gain: Float): Float {
            if (gain.isNaN() || gain <= 1.001f || gain.isInfinite()) return SOFT_SATURATION_CAPACITY
            // Headroom with rounding fraction so truncated integer samples reach full-scale 32767
            val targetCapacity = 32_767.5f - SOFT_SATURATION_THRESHOLD
            val excessMax = gain * 32_767f - SOFT_SATURATION_THRESHOLD
            if (excessMax <= targetCapacity) return targetCapacity
            val target = targetCapacity / excessMax
            if (target <= 0.001f) return targetCapacity
            val initial = sqrt((3.0f * (1.0f - target)).coerceAtLeast(0.0f)) / target
            var z = initial
            // 3 Halley iterations for rapid, exact algebraic convergence
            for (i in 0 until 3) {
                val th = fastTanh(z)
                val f = th - target * z
                val df = (1.0f - th * th) - target
                val d2f = -2.0f * th * (1.0f - th * th)
                val den = 2.0f * df * df - f * d2f
                if (den != 0f) {
                    z -= (2.0f * f * df) / den
                }
            }
            if (z <= 0f) return targetCapacity
            val raw = excessMax / z
            return if (raw < SOFT_SATURATION_CAPACITY) SOFT_SATURATION_CAPACITY else raw
        }
    }

    @Volatile
    var leftGain: Float = 1f

    @Volatile
    var rightGain: Float = 1f

    @Volatile
    var boostGain: Float = 1f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    override fun isActive(): Boolean = super.isActive()

    override fun queueInput(inputBuffer: ByteBuffer) {
        val position = inputBuffer.position()
        val limit = inputBuffer.limit()
        val size = limit - position
        if (size == 0) return

        val effLeft = leftGain * boostGain
        val effRight = rightGain * boostGain

        if (effLeft >= 0.999f && effLeft <= 1.001f && effRight >= 0.999f && effRight <= 1.001f) {
            val output = replaceOutputBuffer(size)
            output.put(inputBuffer)
            output.flip()
            return
        }

        val output = replaceOutputBuffer(size)
        val channels = inputAudioFormat.channelCount

        when (channels) {
            1 -> {
                val monoGain = (effLeft + effRight) * 0.5f
                val monoCap = computeCapacity(monoGain)
                while (inputBuffer.hasRemaining()) {
                    val sample = inputBuffer.short
                    output.putShort(scaleSample(sample, monoGain, monoCap))
                }
            }

            2 -> {
                val capL = computeCapacity(effLeft)
                val capR = computeCapacity(effRight)
                while (inputBuffer.hasRemaining()) {
                    val sampleL = inputBuffer.short
                    val sampleR = inputBuffer.short
                    output.putShort(scaleSample(sampleL, effLeft, capL))
                    output.putShort(scaleSample(sampleR, effRight, capR))
                }
            }

            else -> {
                // Interleaved multi-channel (> 2 channels): process stereo pair L and R, pass through remaining channels.
                val capL = computeCapacity(effLeft)
                val capR = computeCapacity(effRight)
                var i = position
                var channel = 0
                while (i < limit) {
                    val sample = inputBuffer.getShort(i)
                    val outSample =
                        when (channel % channels) {
                            0 -> scaleSample(sample, effLeft, capL)
                            1 -> scaleSample(sample, effRight, capR)
                            else -> sample
                        }
                    output.putShort(outSample)
                    i += 2
                    channel++
                }
                inputBuffer.position(limit)
            }
        }

        output.flip()
    }

    internal fun scaleSample(
        sample: Short,
        gain: Float,
        capacity: Float = computeCapacity(gain),
    ): Short {
        if (gain >= 0.999f && gain <= 1.001f) return sample
        if (gain <= 0.001f) return 0
        if (gain < 1.0f) {
            return (sample * gain).toInt().toShort()
        }

        // Soft-knee saturation for boost (gain > 1.0f).
        // Amplifies low/medium signals linearly and softly compresses peaks to avoid hard clipping.
        val multiplied = sample * gain
        val absVal = if (multiplied < 0f) -multiplied else multiplied

        if (absVal <= SOFT_SATURATION_THRESHOLD) {
            return multiplied.toInt().toShort()
        }

        val excess = absVal - SOFT_SATURATION_THRESHOLD
        val compressed =
            SOFT_SATURATION_THRESHOLD +
                capacity * fastTanh(excess / capacity)
        val result = if (multiplied < 0f) -compressed else compressed
        return result.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
