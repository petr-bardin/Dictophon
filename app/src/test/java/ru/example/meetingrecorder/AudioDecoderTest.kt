package ru.example.meetingrecorder

import android.media.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioDecoderTest {
    private fun bytes(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder())

    @Test fun stereo16UsesBufferOffsetAndKeepsChannelOrder() {
        val batch = PcmBatch(8_000, 2, AudioFormat.ENCODING_PCM_16BIT)
        val data = bytes(12)
        data.putShort(123).putShort(Short.MIN_VALUE).putShort(Short.MAX_VALUE)
        data.putShort(0).putShort(16_384).putShort(456)
        batch.append(data, 2, 8)
        batch.emit(false) { _, _ -> error("Short block emitted early") }
        var calls = 0
        repeat(2) {
            batch.emit(true) { samples, us ->
                calls++
                assertArrayEquals(floatArrayOf(-1f, 32767f / 32768, 0f, .5f), samples, 0f)
                assertEquals(250L, us)
            }
        }
        assertEquals(1, calls)
    }

    @Test fun normalizesFloatAndFlushesTrailingPartialSecond() {
        val batch = PcmBatch(8_000, 1, AudioFormat.ENCODING_PCM_FLOAT)
        val halfSecond = bytes(4 * 4_000)
        val positions = mutableListOf<Long>()
        repeat(2) {
            batch.append(halfSecond, 0, halfSecond.capacity())
            batch.emit(false) { samples, us ->
                assertEquals(8_000, samples.size)
                positions.add(us)
            }
        }
        val tail = bytes(16).putFloat(4f).putFloat(-2f).putFloat(Float.NaN).putFloat(.25f)
        batch.append(tail, 0, 16)
        batch.emit(true) { samples, us ->
            assertArrayEquals(floatArrayOf(1f, -1f, 0f, .25f), samples, 0f)
            positions.add(us)
        }
        assertEquals(listOf(1_000_000L, 1_000_500L), positions)
    }

    @Test fun refusesTruncatedFrames() {
        val batch = PcmBatch(44_100, 2, AudioFormat.ENCODING_PCM_16BIT)
        assertThrows(IllegalArgumentException::class.java) { batch.append(bytes(6), 0, 6) }
    }
}
