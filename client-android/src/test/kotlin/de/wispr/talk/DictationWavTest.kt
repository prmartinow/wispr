package de.wispr.talk

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DictationWavTest {
    @Test
    fun headerAndPayloadMatchTheBatchContract() {
        val pcm = byteArrayOf(1, 2, -3, -4, 99, 99)
        val wav = DictationWav.encode(pcm, 4)
        val view = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(48, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(wav.size - 8, view.getInt(4))
        assertEquals("WAVEfmt ", String(wav, 8, 8))
        assertEquals(16, view.getInt(16))
        assertEquals(1, view.getShort(20).toInt())
        assertEquals(1, view.getShort(22).toInt())
        assertEquals(48_000, view.getInt(24))
        assertEquals(96_000, view.getInt(28))
        assertEquals(2, view.getShort(32).toInt())
        assertEquals(16, view.getShort(34).toInt())
        assertEquals("data", String(wav, 36, 4))
        assertEquals(4, view.getInt(40))
        assertArrayEquals(pcm.copyOf(4), wav.copyOfRange(44, wav.size))
    }

    @Test
    fun acceptsExactlyNinetySecondsAndRejectsInvalidSizes() {
        val max = 90 * 48_000 * 2
        val pcm = ByteArray(max + 2)
        assertEquals(90_000L, DictationWav.MAX_MS)
        assertEquals(max + 44, DictationWav.encode(pcm, max).size)
        for (size in listOf(0, 3, max + 2)) {
            assertThrows(IllegalArgumentException::class.java) { DictationWav.encode(pcm, size) }
        }
        assertThrows(IllegalArgumentException::class.java) { DictationWav.encode(ByteArray(2), 4) }
    }
}
