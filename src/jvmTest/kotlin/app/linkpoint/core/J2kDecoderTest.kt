package app.linkpoint.core

import app.linkpoint.core.image.J2kDecoder
import app.linkpoint.core.image.J2kException
import app.linkpoint.core.image.J2kHeader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Every .j2k under resources/j2k was written by OpenJPEG (see tools/j2k/make-fixtures.sh) next to
 * the PNM that OpenJPEG itself decodes it to. Our decoder must reproduce that output.
 */
class J2kDecoderTest {
    private val dir = File(javaClass.getResource("/j2k")!!.toURI())

    private class Pnm(
        val w: Int,
        val h: Int,
        val c: Int,
        val d: ByteArray,
    )

    private fun readPnm(f: File): Pnm {
        val b = f.readBytes()
        var p = 0

        fun token(): String {
            while (b[p].toInt().toChar().isWhitespace()) p++
            val s = p
            while (!b[p].toInt().toChar().isWhitespace()) p++
            return String(
                b,
                s,
                p - s,
            )
        }
        val magic = token()
        val w = token().toInt()
        val h = token().toInt()
        token()
        p++
        return Pnm(w, h, if (magic == "P6") 3 else 1, b.copyOfRange(p, b.size))
    }

    private fun reference(
        name: String,
        suffix: String = "",
    ): File? = listOf("ppm", "pgm").map { File(dir, "$name$suffix.$it") }.firstOrNull { it.exists() }

    /** Max absolute and mean absolute difference between two same-size images. */
    private fun diff(
        a: ByteArray,
        b: ByteArray,
    ): Pair<Int, Double> {
        var max = 0
        var sum = 0L
        for (i in a.indices) {
            val d = Math.abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
            if (d >
                max
            ) {
                max = d
            }
            sum += d
        }
        return max to sum.toDouble() / a.size
    }

    private val lossy =
        setOf(
            "irrev5",
            "irrev_gray",
            "lvl1",
            "tiles_irrev",
            "mode_all_irrev",
            "layers_irrev",
            "offset_irrev",
            "tiny_irrev",
            "col",
        )

    private fun check(
        name: String,
        suffix: String = "",
        discard: Int = 0,
    ) {
        val ref = readPnm(reference(name, suffix) ?: error("no reference for $name$suffix"))
        val img = J2kDecoder.decode(File(dir, "$name.j2k").readBytes(), discard)
        assertEquals("$name width", ref.w, img.width)
        assertEquals("$name height", ref.h, img.height)
        assertEquals("$name components", ref.c, img.components)
        val (max, mean) = diff(img.data, ref.d)
        println(
            "J2K %-20s %3dx%-3d x%d  max diff %d  mean %.4f".format(
                name + suffix,
                img.width,
                img.height,
                img.components,
                max,
                mean,
            ),
        )
        // Reversible streams must match exactly. Irreversible ones differ only by float rounding.
        if (name in lossy) {
            assertTrue("$name$suffix: max diff $max mean $mean", max <= 3 && mean < 0.5)
        } else if (suffix.isNotEmpty()) {
            assertTrue("$name$suffix: max diff $max mean $mean", max <= 3 && mean < 0.6)
        } else {
            assertEquals("$name$suffix: max diff $max mean $mean", 0, max)
        }
    }

    @Test fun everyFixtureMatchesOpenJpeg() {
        val names = dir.listFiles { f -> f.name.endsWith(".j2k") }!!.map { it.name.removeSuffix(".j2k") }.sorted()
        assertTrue("fixtures missing", names.size >= 30)
        val failures = ArrayList<String>()
        for (n in names) {
            try {
                check(n)
            } catch (e: Throwable) {
                failures += "$n: ${e.message ?: e::class.simpleName}"
            }
        }
        assertTrue("decoder disagrees with OpenJPEG:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun reducedResolutionMatchesOpenJpeg() {
        val failures = ArrayList<String>()
        for (n in listOf("rev5", "irrev5", "tiles", "prog_rpcl")) {
            for (d in 1..2) {
                try {
                    check(n, ".reduce$d", d)
                } catch (e: Throwable) {
                    failures +=
                        "$n reduce$d: ${e.message ?: e::class.simpleName}"
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun jp2WrapperIsAccepted() {
        val cs = File(dir, "rev5.j2k").readBytes()

        fun box(
            type: String,
            payload: ByteArray,
        ): ByteArray {
            val len = payload.size + 8
            return byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte()) +
                type.toByteArray() +
                payload
        }
        val jp2 =
            box(
                "jP  ",
                byteArrayOf(0x0d, 0x0a, 0x87.toByte(), 0x0a),
            ) + box("ftyp", "jp2 ".toByteArray() + ByteArray(8)) +
                box("jp2c", cs)
        val a = J2kDecoder.decode(jp2)
        val b = J2kDecoder.decode(cs)
        assertArrayEquals(b.data, a.data)
    }

    @Test fun damagedStreamsFailCleanly() {
        val good = File(dir, "rev5.j2k").readBytes()
        assertThrows(J2kException::class.java) { J2kDecoder.decode(ByteArray(3)) }
        assertThrows(J2kException::class.java) { J2kDecoder.decode(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9)) }
        // Truncation and random damage must never hang or throw anything but J2kException (or produce a partial image).
        for (cut in listOf(40, 100, good.size / 3, good.size / 2, good.size - 7)) {
            try {
                J2kDecoder.decode(good.copyOf(cut))
            } catch (_: J2kException) {
            }
        }
        val rnd = java.util.Random(5)
        repeat(60) {
            val bad = good.copyOf()
            repeat(4) { bad[100 + rnd.nextInt(bad.size - 100)] = rnd.nextInt(256).toByte() }
            try {
                J2kDecoder.decode(bad)
            } catch (_: J2kException) {
            }
        }
    }

    private fun ByteArrayOutputStream.u16(v: Int) {
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.u32(v: Int) {
        u16(v ushr 16)
        u16(v)
    }

    private fun buildCodestream(
        w: Int,
        h: Int,
        precincts: Boolean = false,
        levels: Int = 0,
        ppx: Int = 15,
        ppy: Int = 15,
        psot: Int = 0,
        includeCodQcd: Boolean = true,
        includeSodEoc: Boolean = true,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.u16(0xFF4F) // SOC
        // SIZ (1 component, 8-bit unsigned)
        out.u16(0xFF51)
        out.u16(38 + 3)
        out.u16(0) // Rsiz
        out.u32(w)
        out.u32(h) // Xsiz, Ysiz
        out.u32(0)
        out.u32(0) // XOsiz, YOsiz
        out.u32(w)
        out.u32(h) // XTsiz, YTsiz
        out.u32(0)
        out.u32(0) // XTOsiz, YTOsiz
        out.u16(1) // Csiz
        out.write(7)
        out.write(1)
        out.write(1) // 8-bit unsigned, xr=1, yr=1
        if (includeCodQcd) {
            // COD
            out.u16(0xFF52)
            out.u16(12 + if (precincts) levels + 1 else 0)
            out.write(if (precincts) 1 else 0) // Scod
            out.write(0) // LRCP
            out.u16(1) // layers
            out.write(0) // mct
            out.write(levels)
            out.write(4)
            out.write(4) // xcb, ycb
            out.write(0) // style
            out.write(1) // reversible 5/3
            if (precincts) repeat(levels + 1) { out.write(((ppy and 0xF) shl 4) or (ppx and 0xF)) }
            // QCD
            out.u16(0xFF5C)
            out.u16(4)
            out.write(0x40) // style 0, 2 guard bits
            out.write(0x40) // epsilon 8
        }
        // SOT
        out.u16(0xFF90)
        out.u16(10)
        out.u16(0) // tile 0
        out.u32(psot)
        out.write(0)
        out.write(1) // tpIndex=0, numParts=1
        if (includeSodEoc) {
            out.u16(0xFF93) // SOD
            out.u16(0xFFD9) // EOC
        }
        return out.toByteArray()
    }

    @Test(timeout = 3000)
    fun malformedJp2ExtendedBoxLengthIsRejected() {
        // 16-byte JP2 box with LBox=1, TBox='jP  ', XLBox=0x00000001_00000000 (len.toInt() == 0)
        val jp2Loop =
            byteArrayOf(
                0x00,
                0x00,
                0x00,
                0x01,
                0x6A,
                0x50,
                0x20,
                0x20,
                0x00,
                0x00,
                0x00,
                0x01,
                0x00,
                0x00,
                0x00,
                0x00,
            )
        assertThrows(J2kException::class.java) { J2kDecoder.decode(jp2Loop, 0) }
        assertNull(J2kHeader.size(jp2Loop))

        // Truncated extended-length box header (< 16 bytes)
        val truncatedExt =
            byteArrayOf(
                0x00,
                0x00,
                0x00,
                0x01,
                0x6A,
                0x50,
                0x20,
                0x20,
                0x00,
                0x00,
                0x00,
                0x00,
            )
        assertThrows(J2kException::class.java) { J2kDecoder.decode(truncatedExt, 0) }
        assertNull(J2kHeader.size(truncatedExt))

        // LBox == 0 (extends to EOF) on jp2c remains supported
        val cs = File(dir, "rev5.j2k").readBytes()
        val jp2ZeroLen = byteArrayOf(0, 0, 0, 0) + "jp2c".toByteArray() + cs
        assertEquals(61 to 37, J2kHeader.size(jp2ZeroLen))
        assertArrayEquals(J2kDecoder.decode(cs).data, J2kDecoder.decode(jp2ZeroLen).data)
    }

    @Test(timeout = 3000)
    fun malformedSotPsotIsRejected() {
        // SOT with psot = -45 jumping partEnd back to SOC (offset 0)
        val sotNegativePsot = buildCodestream(w = 8, h = 8, psot = -45, includeCodQcd = false, includeSodEoc = false)
        assertThrows(J2kException::class.java) { J2kDecoder.decode(sotNegativePsot, 0) }

        // SOT with psot = -45 after full main header
        val sotNegativeAfterHeader =
            buildCodestream(w = 8, h = 8, psot = -45, includeCodQcd = true, includeSodEoc = true)
        assertThrows(J2kException::class.java) { J2kDecoder.decode(sotNegativeAfterHeader, 0) }

        // SOT with non-zero psot smaller than SOT marker segment (Lsot + 2 = 12)
        val sotTooShort = buildCodestream(w = 8, h = 8, psot = 4, includeCodQcd = true, includeSodEoc = true)
        assertThrows(J2kException::class.java) { J2kDecoder.decode(sotTooShort, 0) }
    }

    @Test(timeout = 3000)
    fun excessivePrecinctCountThrowsJ2kExceptionInsteadOfOom() {
        // 4096x4096 SIZ + COD (precincts=true, levels=0, ppx=0, ppy=0 -> 16,777,216 precincts)
        val precinctOom = buildCodestream(w = 4096, h = 4096, precincts = true, levels = 0, ppx = 0, ppy = 0, psot = 0)
        assertThrows(J2kException::class.java) { J2kDecoder.decode(precinctOom, 0) }
    }

    private fun buildCustomSizCodestream(
        imageSize: Pair<Int, Int>,
        imageOrigin: Pair<Int, Int>,
        tileSize: Pair<Int, Int>,
        tileOrigin: Pair<Int, Int>,
        csiz: Int = 1,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.u16(0xFF4F) // SOC
        out.u16(0xFF51) // SIZ
        out.u16(38 + csiz * 3)
        out.u16(0) // Rsiz
        out.u32(imageSize.first)
        out.u32(imageSize.second)
        out.u32(imageOrigin.first)
        out.u32(imageOrigin.second)
        out.u32(tileSize.first)
        out.u32(tileSize.second)
        out.u32(tileOrigin.first)
        out.u32(tileOrigin.second)
        out.u16(csiz)
        repeat(csiz) {
            out.write(7)
            out.write(1)
            out.write(1)
        }
        out.u16(0xFF52) // COD
        out.u16(12)
        out.write(0)
        out.write(0)
        out.u16(1)
        out.write(0)
        out.write(0)
        out.write(4)
        out.write(4)
        out.write(0)
        out.write(1)
        out.u16(0xFF5C) // QCD
        out.u16(4)
        out.write(0x40)
        out.write(0x40)
        out.u16(0xFF90) // SOT
        out.u16(10)
        out.u16(0)
        out.u32(0)
        out.write(0)
        out.write(1)
        out.u16(0xFF93) // SOD
        out.u16(0xFFD9) // EOC
        return out.toByteArray()
    }

    @Test(timeout = 3000)
    fun overflowingSizDimensionsThrowJ2kExceptionInsteadOfOom() {
        // 81-byte crafted codestream: xsiz=0x53724E00 (1_400_000_000), xosiz=0xAC8DB200 (-1_400_000_000 as signed Int)
        val crafted =
            buildCustomSizCodestream(
                imageSize = 0x53724E00 to 2,
                imageOrigin = 0xAC8DB200.toInt() to 0,
                tileSize = 1 to 1,
                tileOrigin = 0 to 0,
            )
        assertEquals(81, crafted.size)
        assertThrows(J2kException::class.java) { J2kDecoder.decode(crafted, 0) }
        assertNull(J2kHeader.size(crafted))

        // High-bit-set (negative signed Int) yosiz
        val negativeYosiz =
            buildCustomSizCodestream(
                imageSize = 2 to 0x53724E00,
                imageOrigin = 0 to 0xAC8DB200.toInt(),
                tileSize = 1 to 1,
                tileOrigin = 0 to 0,
            )
        assertThrows(J2kException::class.java) { J2kDecoder.decode(negativeYosiz, 0) }
        assertNull(J2kHeader.size(negativeYosiz))

        // Unsigned xsiz exceeding Int.MAX_VALUE with xosiz = 0
        val unsignedXsizTooLarge =
            buildCustomSizCodestream(
                imageSize = 0x80000001.toInt() to 1,
                imageOrigin = 0 to 0,
                tileSize = 1 to 1,
                tileOrigin = 0 to 0,
            )
        assertThrows(J2kException::class.java) { J2kDecoder.decode(unsignedXsizTooLarge, 0) }
        assertNull(J2kHeader.size(unsignedXsizTooLarge))
    }

    @Test(timeout = 3000)
    fun oversizedAndInvalidTileSizGeometryThrowsJ2kException() {
        // Non-zero offset whose width * height exceeds 16M pixels (4097 * 4096)
        val oversizedWithOffset =
            buildCustomSizCodestream(
                imageSize = 4197 to 4196,
                imageOrigin = 100 to 100,
                tileSize = 4097 to 4096,
                tileOrigin = 100 to 100,
                csiz = 4,
            )
        assertThrows(J2kException::class.java) { J2kDecoder.decode(oversizedWithOffset, 0) }
        assertEquals(4097 to 4096, J2kHeader.size(oversizedWithOffset))

        // Invalid tile origin (xtosiz + xtsiz <= xosiz)
        val badTileOrigin =
            buildCustomSizCodestream(
                imageSize = 32 to 32,
                imageOrigin = 16 to 0,
                tileSize = 8 to 32,
                tileOrigin = 0 to 0,
            )
        assertThrows(J2kException::class.java) { J2kDecoder.decode(badTileOrigin, 0) }
    }

    @Test(timeout = 3000)
    fun boundaryCoordinatesNearIntMaxValueDoNotOverflow() {
        // Valid 4x4 image positioned at Int.MAX_VALUE - 4..Int.MAX_VALUE
        val nearMax =
            buildCustomSizCodestream(
                imageSize = Int.MAX_VALUE to 4,
                imageOrigin = (Int.MAX_VALUE - 4) to 0,
                tileSize = 4 to 4,
                tileOrigin = (Int.MAX_VALUE - 4) to 0,
            )
        assertEquals(4 to 4, J2kHeader.size(nearMax))
        val img = J2kDecoder.decode(nearMax, 0)
        assertEquals(4, img.width)
        assertEquals(4, img.height)
    }

    @Test fun varyingCodeBlockSizesBackToBackMatchReferences() {
        val fixtures = listOf("cblk64x16", "cblk16", "rev5", "cblk64x16", "cblk16", "tiles")
        val decoded =
            fixtures.map { name ->
                val ref = readPnm(reference(name) ?: error("no reference for $name"))
                val img = J2kDecoder.decode(File(dir, "$name.j2k").readBytes())
                assertEquals("$name width", ref.w, img.width)
                assertEquals("$name height", ref.h, img.height)
                assertEquals("$name components", ref.c, img.components)
                assertArrayEquals("$name pixel data", ref.d, img.data)
                name to img.data
            }
        // Repeated decodes of the same fixture interleaved with different code-block sizes must be bit-identical.
        assertArrayEquals(decoded[0].second, decoded[3].second)
        assertArrayEquals(decoded[1].second, decoded[4].second)
    }

    @Test fun oddWidthAndNonZeroOriginTilesMatchOpenJpeg() {
        val fixtures = listOf("offset", "offset_irrev", "tiny", "tiny_irrev")
        for (name in fixtures) {
            check(name)
            // Repeat decode to ensure reusable DWT/packet/segment buffers carry no stale state.
            val bytes = File(dir, "$name.j2k").readBytes()
            val first = J2kDecoder.decode(bytes)
            val second = J2kDecoder.decode(bytes)
            assertArrayEquals("$name repeated decode must be bit-identical", first.data, second.data)
        }
    }
}
