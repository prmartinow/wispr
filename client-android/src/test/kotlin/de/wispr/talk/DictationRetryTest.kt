package de.wispr.talk

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationRetryTest {
    private fun wav(samples: Int, amplitude: (Int) -> Int): ByteArray {
        val pcm = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { pcm.putShort(amplitude(it).toShort()) }
        return DictationWav.encode(pcm.array(), pcm.capacity())
    }

    @Test
    fun silentAndVeryQuietClipsStayLocalUntilExplicitRetry() = runBlocking {
        for (amplitude in listOf(0, 1, 16, 32)) {
            val original = wav(48_000) { if (it % 2 == 0) -amplitude else amplitude }
            assertNull(requestTranscript(original, retry = false) { error("Unexpected upload") })
            val result = requestTranscript(original, retry = true) {
                assertSame(original, it)
                "  OK  "
            }
            assertEquals("OK", result)
        }
    }

    @Test
    fun anyAudibleFrameSendsTheWholeOriginalClip() = runBlocking {
        val clips = listOf(
            wav(960) { 33 },
            wav(960) { if (it == 480) -4_096 else 0 },
            wav(48_000) { if (it in 12_480 until 13_440) -512 else 0 },
            wav(961) { if (it == 960) 40 else 0 },
            wav(960) { -32_768 },
        )
        for (original in clips) {
            val result = requestTranscript(original, retry = false) {
                assertSame(original, it)
                "OK"
            }
            assertEquals("OK", result)
        }
    }

    @Test
    fun usesFrameEnergyAndDoesNotClassifyIncompleteSamplesAsSilence() {
        assertTrue(DictationWav.isQuiet(wav(960) { if (it == 0) 256 else 0 }))
        assertTrue(DictationWav.isQuiet(wav(961) { 2 }))
        assertFalse(DictationWav.isQuiet(ByteArray(44)))
        assertFalse(DictationWav.isQuiet(wav(10) { 0 }.copyOf(63)))
    }

    @Test
    fun blankTranscriptFailsOnceWithoutAutomaticRetry() {
        val original = wav(960) { 128 }
        var requests = 0
        val error = assertThrows(TalkFailure::class.java) {
            runBlocking {
                requestTranscript(original, retry = false) {
                    requests++
                    assertSame(original, it)
                    " \n"
                }
            }
        }
        assertEquals(NO_TRANSCRIPT, error.hint)
        assertEquals(1, requests)
    }

    @Test
    fun missingDictationResponsesHaveAnActionableError() {
        for (code in listOf(504, 200)) {
            val response = Response.Builder()
                .request(Request.Builder().url("https://example.invalid/").build())
                .protocol(Protocol.HTTP_1_1).code(code).message("").body("  ".toResponseBody()).build()
            val error = assertThrows(TalkFailure::class.java) {
                response.use { TalkApi.readResult(it, "dictate") }
            }
            assertEquals("No transcript came back. Retry this recording.", error.hint)
        }
    }
}
