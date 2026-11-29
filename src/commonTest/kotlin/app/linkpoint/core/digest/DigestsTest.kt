package app.linkpoint.core.digest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Seam #5 known-answer tests (docs/MESSAGE-DIGEST-SEAM-DESIGN.md §6).
 * Every expected value is a published constant — the RFC 1321 test
 * suite, the FIPS 180-4 examples — or a wire value of this core,
 * cross-checked with `md5sum` / `sha256sum` on the exact input bytes.
 * None was produced by the implementation under test.
 */
class DigestsTest {

    @Test
    fun md5MatchesRfc1321TestSuite() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", Digests.md5Hex(""))
        assertEquals("0cc175b9c0f1b6a831c399e269772661", Digests.md5Hex("a"))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", Digests.md5Hex("abc"))
        assertEquals("f96b697d7cb7938d525a2f31aaf161d0", Digests.md5Hex("message digest"))
        assertEquals("c3fcd3d76192e4007dfb496cca67e13b", Digests.md5Hex("abcdefghijklmnopqrstuvwxyz"))
        assertEquals(
            "d174ab98d277d9f5a5611c2c9f419d9f",
            Digests.md5Hex("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"),
        )
        assertEquals(
            "57edf4a22be3c955ac49da2e2107b67a",
            Digests.md5Hex("1234567890".repeat(8)),
        )
    }

    @Test
    fun md5MatchesRfc1321MillionA() {
        // The RFC's multi-block exercise: one million 'a' bytes.
        val input = ByteArray(1_000_000) { 'a'.code.toByte() }
        with(Digests) {
            assertEquals("7707d6ae4e027c70eea2a935c2296f21", Digests.md5(input).toHex())
        }
    }

    @Test
    fun sha256MatchesFips1804Examples() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Digests.sha256Hex(""),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Digests.sha256Hex("abc"),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Digests.sha256Hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        )
    }

    @Test
    fun sha256MatchesFips1804MillionA() {
        val input = ByteArray(1_000_000) { 'a'.code.toByte() }
        with(Digests) {
            assertEquals(
                "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
                Digests.sha256(input).toHex(),
            )
        }
    }

    @Test
    fun paddingBoundaryVectors() {
        // Design §6: the 56-byte input forces the length field into a
        // second block; the 64-byte input is exactly one full block.
        // These are the vectors that catch a padding slip.
        val a56 = "a".repeat(56)
        val a64 = "a".repeat(64)
        assertEquals("3b0c8ac703f828b04c6c197006d17218", Digests.md5Hex(a56))
        assertEquals(
            "b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a",
            Digests.sha256Hex(a56),
        )
        assertEquals("014842d480b571495a4a0363793f7367", Digests.md5Hex(a64))
        assertEquals(
            "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb",
            Digests.sha256Hex(a64),
        )
    }

    @Test
    fun wireVectors() {
        // The core's own login values (design §6), pinned so the
        // LoginClient re-point onto Digests cannot drift the wire.
        assertEquals("9dd4e461268c8034f5c8564e155c67a6", Digests.md5Hex("x"))
        assertEquals("1a6fd60a34f639eee11bf9e6b9689441", Digests.md5Hex("dev-1"))
        assertEquals("9421e53f0d2ee3c32f5081d447911d98", Digests.md5Hex("dev-1:mac"))
    }

    @Test
    fun passwordHashCrossChecks() {
        // The password fix's pinned vectors: the whole 17-char
        // OpenSim test password, and its first 16 chars — the form
        // Second Life reads and OpenSim rejected with reason "key".
        assertEquals("097a1d489af583af9dddce3bc6933add", Digests.md5Hex("LinkpointTest2026"))
        assertEquals("a7e79b5614ca4c76745ea6b4153e91e2", Digests.md5Hex("LinkpointTest202"))
        assertNotEquals(Digests.md5Hex("LinkpointTest2026"), Digests.md5Hex("LinkpointTest202"))
        // The SL truncation vector: md5 of the first 16 of a longer password.
        assertEquals("4032af8d61035123906e58e067140cc5", Digests.md5Hex("0123456789abcdef"))
    }

    @Test
    fun accountKeyStorageVector() {
        // AccountKey.of("agni", "Test Resident") hashes exactly this
        // string; pinned so a digest change cannot silently re-key
        // every stored account (design §6).
        assertEquals(
            "35e7e6f135b438fbb728d4d7475427f6836ea6ec7eddcd9813d64296f2408dd1",
            Digests.sha256Hex("agni\ntest resident"),
        )
    }

    @Test
    fun hexKeepsLeadingZeros() {
        with(Digests) {
            assertEquals("000fff10", byteArrayOf(0x00, 0x0f, 0xff.toByte(), 0x10).toHex())
            assertEquals("", byteArrayOf().toHex())
        }
        // md5("a") begins with a zero nibble pair — the RFC vector
        // above already proves it, this names the property.
        assertEquals("0c", Digests.md5Hex("a").substring(0, 2))
    }

    @Test
    fun rawBytesAndTextAgree() {
        val text = "Linkpoint"
        with(Digests) {
            assertEquals(Digests.md5Hex(text), Digests.md5(text.encodeToByteArray()).toHex())
            assertEquals(Digests.sha256Hex(text), Digests.sha256(text.encodeToByteArray()).toHex())
        }
        assertEquals(16, Digests.md5(byteArrayOf()).size)
        assertEquals(32, Digests.sha256(byteArrayOf()).size)
    }
}
