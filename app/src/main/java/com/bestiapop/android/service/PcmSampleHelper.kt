package com.bestiapop.android.service

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Shared PCM sample codec utilities for software DSP [AudioProcessor] stages.
 * Normalizes supported linear PCM encodings into the 16-bit full-scale float domain ([-32767f, 32767f])
 * so filter coefficients and soft-saturation math operate identically across bit depths.
 */
@UnstableApi
internal object PcmSampleHelper {
    private const val FULL_SCALE_16 = 32_767f
    private const val FULL_SCALE_24_D = 8_388_607.0
    private const val MIN_INT_24 = -8_388_608
    private const val MAX_INT_24 = 8_388_607
    private const val SCALE_16_TO_24_D = FULL_SCALE_24_D / 32_767.0
    private const val SCALE_24_TO_16_D = 32_767.0 / FULL_SCALE_24_D
    private const val FULL_SCALE_32_D = 2_147_483_647.0
    private const val FULL_SCALE_16_D = 32_767.0

    fun isSupportedEncoding(encoding: Int): Boolean =
        encoding == C.ENCODING_PCM_16BIT ||
            encoding == C.ENCODING_PCM_24BIT ||
            encoding == C.ENCODING_PCM_32BIT ||
            encoding == C.ENCODING_PCM_FLOAT

    fun bytesPerSample(encoding: Int): Int =
        when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }

    /**
     * Returns the byte count of whole multi-channel PCM frames inside [size], leaving any
     * trailing partial-frame bytes unconsumed in the input buffer for the next call.
     */
    fun alignedConsumableBytes(
        size: Int,
        encoding: Int,
        channels: Int,
    ): Int {
        val sampleBytes = bytesPerSample(encoding)
        if (sampleBytes <= 0) return size
        val frameBytes = sampleBytes * channels.coerceAtLeast(1)
        return (size / frameBytes) * frameBytes
    }

    fun readNormalizedSample(
        buffer: ByteBuffer,
        offset: Int,
        encoding: Int,
    ): Float =
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                buffer.getShort(offset).toFloat()
            }

            C.ENCODING_PCM_24BIT -> {
                val raw24 = readInt24(buffer, offset)
                (raw24.toDouble() * SCALE_24_TO_16_D).toFloat()
            }

            C.ENCODING_PCM_32BIT -> {
                val raw32 = buffer.getInt(offset)
                ((raw32.toDouble() / FULL_SCALE_32_D) * FULL_SCALE_16_D).toFloat()
            }

            C.ENCODING_PCM_FLOAT -> {
                buffer.getFloat(offset) * FULL_SCALE_16
            }

            else -> {
                0f
            }
        }

    fun writeNormalizedSample(
        output: ByteBuffer,
        encoding: Int,
        scaled16Sample: Float,
    ) {
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                output.putShort(
                    scaled16Sample
                        .toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort(),
                )
            }

            C.ENCODING_PCM_24BIT -> {
                val scaled24 =
                    (scaled16Sample.toDouble() * SCALE_16_TO_24_D)
                        .roundToInt()
                        .coerceIn(MIN_INT_24, MAX_INT_24)
                writeInt24(output, scaled24)
            }

            C.ENCODING_PCM_32BIT -> {
                val scaled32 =
                    ((scaled16Sample.toDouble() / FULL_SCALE_16_D) * FULL_SCALE_32_D)
                        .roundToLong()
                        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        .toInt()
                output.putInt(scaled32)
            }

            C.ENCODING_PCM_FLOAT -> {
                output.putFloat((scaled16Sample / FULL_SCALE_16).coerceIn(-1f, 1f))
            }
        }
    }

    fun copyRawSample(
        input: ByteBuffer,
        offset: Int,
        output: ByteBuffer,
        encoding: Int,
    ) {
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                output.putShort(input.getShort(offset))
            }

            C.ENCODING_PCM_24BIT -> {
                output.put(input.get(offset))
                output.put(input.get(offset + 1))
                output.put(input.get(offset + 2))
            }

            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> {
                output.putInt(input.getInt(offset))
            }
        }
    }

    private fun readInt24(
        buffer: ByteBuffer,
        offset: Int,
    ): Int {
        val b0 = buffer.get(offset).toInt()
        val b1 = buffer.get(offset + 1).toInt()
        val b2 = buffer.get(offset + 2).toInt()
        return if (buffer.order() == ByteOrder.LITTLE_ENDIAN) {
            (b0 and 0xFF) or ((b1 and 0xFF) shl 8) or (b2 shl 16)
        } else {
            (b0 shl 16) or ((b1 and 0xFF) shl 8) or (b2 and 0xFF)
        }
    }

    private fun writeInt24(
        output: ByteBuffer,
        value: Int,
    ) {
        if (output.order() == ByteOrder.LITTLE_ENDIAN) {
            output.put((value and 0xFF).toByte())
            output.put(((value ushr 8) and 0xFF).toByte())
            output.put(((value ushr 16) and 0xFF).toByte())
        } else {
            output.put(((value ushr 16) and 0xFF).toByte())
            output.put(((value ushr 8) and 0xFF).toByte())
            output.put((value and 0xFF).toByte())
        }
    }
}
