package app.linkpoint.core

import app.linkpoint.core.llsd.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * The XML seam's byte-parity evidence for the common [Base64] codec: on
 * the JVM it must agree with `java.util.Base64` — the encoder it
 * replaces and the MIME decoder it replaces — on every input in this
 * battery, including the malformed ones (both throw, or neither does).
 * The battery was first probed against the JDK to pin the semantics;
 * see docs/XML-SEAM-DESIGN.md's landing note.
 */
class Base64ParityTest {

    @Test fun encodeMatchesJava() {
        val inputs = listOf(
            ByteArray(0), byteArrayOf(65), byteArrayOf(65, 66), byteArrayOf(65, 66, 67),
            "foobar".toByteArray(), ByteArray(256) { it.toByte() },
        )
        for (data in inputs) {
            assertEquals(java.util.Base64.getEncoder().encodeToString(data), Base64.encode(data))
        }
    }

    @Test fun decodeMatchesJavaMimeDecoder() {
        val inputs = listOf(
            "QQ==", "QQ", "Zm9v", "Zm9vYg==", "Zm9vYg", "Zm9vYmFy", "",
            "Q Q==\n", "Zm9v\r\nYmFy", "Zm9v!@#YmFy", "QQ===", // tolerated by both
            "QQ=", "Zm9vYg=", "Q", "====", "QQ==QQ==", "Zm9v===", "Zm=v", // rejected by both
        )
        for (input in inputs) {
            val java = runCatching { java.util.Base64.getMimeDecoder().decode(input) }
            val common = runCatching { Base64.decode(input) }
            assertEquals("throw agreement for <$input>", java.isFailure, common.isFailure)
            if (java.isSuccess) assertArrayEquals("bytes for <$input>", java.getOrThrow(), common.getOrThrow())
        }
    }

    @Test fun roundTripOverRandomData() {
        val rnd = kotlin.random.Random(42)
        repeat(200) { n ->
            val data = ByteArray(n % 65) { rnd.nextInt(256).toByte() }
            assertArrayEquals(data, Base64.decode(Base64.encode(data)))
        }
        try {
            Base64.decode("====")
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}
