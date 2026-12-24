package np.com.nepalikeyboard.tlm

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TlmWeightsGgufValidationTest {

    @Test
    fun rejectsEmptyAndShortBuffersWithBadGgufMagic() {
        for (bytes in listOf(ByteArray(0), byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte()))) {
            try {
                TlmWeights(bytes)
                fail("Expected IllegalArgumentException for ${bytes.size}-byte buffer")
            } catch (e: IllegalArgumentException) {
                assertTrue(
                    "Expected 'bad GGUF magic' error, got: ${e.message}",
                    e.message?.contains("bad GGUF magic") == true,
                )
            }
        }
    }

    @Test
    fun rejectsNonGgufMagicHeaders() {
        val legacyMagic = byteArrayOf(
            'T'.code.toByte(),
            'L'.code.toByte(),
            'W'.code.toByte(),
            '1'.code.toByte(),
            0, 0, 0, 0,
        )
        try {
            TlmWeights(legacyMagic)
            fail("Expected IllegalArgumentException for non-GGUF buffer")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "Expected 'bad GGUF magic' error, got: ${e.message}",
                e.message?.contains("bad GGUF magic") == true,
            )
        }
    }
}
