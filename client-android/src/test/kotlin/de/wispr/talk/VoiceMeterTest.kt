package de.wispr.talk

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceMeterTest {
    @Test
    fun silenceAndClippingStayInRange() {
        val samples = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0f, pcmLevel(samples, 2048), 0f)
        repeat(2048) { samples.putShort(Short.MIN_VALUE) }
        samples.flip()
        assertEquals(1f, pcmLevel(samples, 2048), 0f)
        assertEquals(0f, pcmLevel(samples, 0), 0f)
    }

    @Test
    fun readsOnlyTheRequestedLittleEndianFramesAndPreservesTheBuffer() {
        val samples = ByteBuffer.allocateDirect(9).order(ByteOrder.LITTLE_ENDIAN)
        samples.putShort(Short.MAX_VALUE).putShort(1024).putShort(-1024).putShort(0)
        samples.position(2)
        val level = pcmLevel(samples, 2)
        assertEquals(.569f, level, .002f)
        samples.order(ByteOrder.BIG_ENDIAN)
        assertEquals(level, pcmLevel(samples, 2), 0f)
        // The extra silence lowers RMS. Ignore the final incomplete byte.
        assertTrue(pcmLevel(samples, 50) < level)
        assertEquals(2, samples.position())
        assertEquals(9, samples.limit())
        assertEquals(ByteOrder.BIG_ENDIAN, samples.order())
    }
}
