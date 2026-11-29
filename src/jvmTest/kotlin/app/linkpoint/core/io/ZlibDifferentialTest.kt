package app.linkpoint.core.io

import app.linkpoint.core.scene.LlMesh
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam #9 §6 V2 (e)+(f): the pure-Kotlin inflater against the JDK's —
 * byte-for-byte on generated streams across payload shapes and levels,
 * partial-output-identical on truncations, and the LlMesh size cap on
 * a stream that expands past 32 MiB.
 */
class ZlibDifferentialTest {

    private fun deflate(data: ByteArray, level: Int): ByteArray {
        val d = Deflater(level)
        d.setInput(data)
        d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }

    private fun jdkInflate(data: ByteArray): ByteArray {
        val inf = Inflater()
        try {
            inf.setInput(data)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            inf.end()
        }
    }

    private fun commonInflate(data: ByteArray): ByteArray {
        val inf = ZlibInflater()
        inf.setInput(data)
        val out = ByteArrayBuilder()
        val buf = ByteArray(8192)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.writeBytes(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun payloads(): List<Pair<String, ByteArray>> {
        val rnd = Random(0x5EED)
        val text = ("Second Life mesh assets carry zlib-compressed LLSD blocks. ".repeat(200)).toByteArray()
        return listOf(
            "empty" to ByteArray(0),
            "one byte" to byteArrayOf(42),
            "short text" to "hello hello hello".toByteArray(),
            "text 11.8 KB" to text,
            "random 64 KiB" to rnd.nextBytes(65536),
            "zeros 100 KiB" to ByteArray(100 * 1024),
            "iota 256 KiB" to ByteArray(256 * 1024) { (it % 251).toByte() },
            "runs" to ByteArray(50_000) { (it / 97 % 13).toByte() },
        )
    }

    @Test fun differentialAcrossShapesAndLevels() {
        for ((name, payload) in payloads()) {
            for (level in listOf(0, 1, 6, 9)) {
                val stream = deflate(payload, level)
                val expected = jdkInflate(stream)
                assertArrayEquals("JDK sanity ($name, level $level)", payload, expected)
                assertArrayEquals("common inflater ($name, level $level)", expected, commonInflate(stream))
            }
        }
    }

    @Test fun differentialOnTruncations() {
        val payload = payloads().first { it.first == "text 11.8 KB" }.second
        val stream = deflate(payload, 6)
        for (cut in listOf(2, 17, stream.size / 3, stream.size - 5, stream.size - 1)) {
            val truncated = stream.copyOf(cut)
            assertArrayEquals("cut at $cut", jdkInflate(truncated), commonInflate(truncated))
        }
    }

    @Test fun meshBlockExpandingPastTheCapThrows() {
        // A block of 33 MiB of zeros compresses to ~33 KiB; LlMesh's
        // inflate loop must trip its MAX_INFLATED require, unchanged.
        val block = deflate(ByteArray(33 * 1024 * 1024), 6)
        val asset = meshHeader(block.size) + block
        val e = assertThrows(IllegalArgumentException::class.java) { LlMesh.decode(asset) }
        assertEquals("Mesh block is too large", e.message)
        assertTrue(block.size < 1_000_000) // the fixture really is the small stream
    }

    /** The minimal LLSD-binary header Encoders.kt's B builds for a one-LOD mesh. */
    private fun meshHeader(blockSize: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun i32(v: Int) = out.write(ByteBuffer4(v))
        fun key(k: String) {
            out.write('k'.code)
            i32(k.length)
            out.write(k.toByteArray())
        }
        out.write('{'.code)
        i32(1)
        key("high_lod")
        out.write('{'.code)
        i32(2)
        key("offset")
        out.write('i'.code)
        i32(0)
        key("size")
        out.write('i'.code)
        i32(blockSize)
        out.write('}'.code)
        out.write('}'.code)
        return out.toByteArray()
    }

    private fun ByteBuffer4(v: Int): ByteArray =
        java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(v).array()
}
