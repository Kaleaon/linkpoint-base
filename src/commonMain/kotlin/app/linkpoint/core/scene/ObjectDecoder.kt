package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader

/**
 * Decodes the simulator's object messages into [ObjectChange]s. Layouts follow the official
 * message template and the open-source libopenmetaverse decoder.
 */
object ObjectDecoder {
    private const val CUT = 0.00002f

    val MESSAGE_IDS = setOf(Msg.ObjectUpdate, Msg.ObjectUpdateCompressed, Msg.ObjectUpdateCached, Msg.ImprovedTerseObjectUpdate, Msg.KillObject)

    fun decode(id: Int, body: ByteArray): List<ObjectChange> = try {
        when (id) {
            Msg.ObjectUpdate -> full(body)
            Msg.ObjectUpdateCompressed -> compressed(body)
            Msg.ImprovedTerseObjectUpdate -> terse(body)
            Msg.ObjectUpdateCached -> cached(body)
            Msg.KillObject -> kill(body)
            else -> emptyList()
        }
    } catch (_: IllegalArgumentException) {
        emptyList() // truncated or malformed: drop the message rather than guess
    } catch (_: IndexOutOfBoundsException) {
        emptyList()
    }

    private fun kill(body: ByteArray): List<ObjectChange> {
        val r = WireReader(body)
        return List(r.u8()) { ObjectChange.Killed(r.u32()) }
    }

    private fun cached(body: ByteArray): List<ObjectChange> {
        val r = WireReader(body)
        r.u64(); r.u16()
        val n = r.u8()
        val ids = List(n) { val id = r.u32(); r.u32(); r.u32(); id }
        return if (ids.isEmpty()) emptyList() else listOf(ObjectChange.NeedsFull(ids))
    }

    private fun full(body: ByteArray): List<ObjectChange> {
        val r = WireReader(body)
        r.u64(); r.u16()
        val n = r.u8()
        val out = ArrayList<ObjectChange>(n)
        repeat(n) {
            val localId = r.u32(); val state = r.u8()
            val fullId = r.uuid(); r.u32()
            val pcode = r.u8(); r.u8(); r.u8()
            val scale = Vec3(r.f32(), r.f32(), r.f32())
            val motionLen = r.u8(); val motionStart = r.sliceStart(motionLen)
            val parent = r.u32()
            val flags = r.u32()
            val pathCurve = r.u8(); val profileCurve = r.u8()
            val pathBegin = r.u16(); val pathEnd = r.u16()
            val pathScaleX = r.u8(); val pathScaleY = r.u8()
            val shearX = r.u8().toByte().toInt(); val shearY = r.u8().toByte().toInt()
            val twist = r.u8().toByte().toInt(); val twistBegin = r.u8().toByte().toInt(); val radius = r.u8().toByte().toInt()
            val taperX = r.u8().toByte().toInt(); val taperY = r.u8().toByte().toInt()
            val revolutions = r.u8(); val skew = r.u8().toByte().toInt()
            val profileBegin = r.u16(); val profileEnd = r.u16(); val hollow = r.u16()
            val teLen = r.u16(); val teStart = r.sliceStart(teLen)
            r.skip(r.u8())              // texture animation
            r.skip(r.u16()); r.skip(r.u16()) // name values, data
            val text = r.str1(); r.skip(4); r.skip(r.u8()) // text, text colour, media url
            val psLen = r.u8(); val psStart = r.sliceStart(psLen)
            val extraLen = r.u8(); val extraStart = r.sliceStart(extraLen)
            val soundId = r.uuid(); val soundOwner = r.uuid(); val soundGain = r.f32(); val soundFlags = r.u8(); val soundRadius = r.f32()
            r.u8(); r.skip(24)          // joint

            var pos: Vec3? = null
            var rot: Quat? = null
            if (motionLen == 76 || motionLen == 60) {
                val c = Bytes(body, motionStart, motionStart + motionLen)
                if (motionLen == 76) c.skip(16)
                pos = Vec3(c.f32(), c.f32(), c.f32())
                c.skip(24)
                rot = Quat.fromPacked(c.f32(), c.f32(), c.f32())
            } else if (motionLen == 48 || motionLen == 32) {
                val c = Bytes(body, motionStart, motionStart + motionLen)
                if (motionLen == 48) c.skip(16)
                pos = Vec3(c.u16f(-128f, 384f), c.u16f(-128f, 384f), c.u16f(-256f, 768f))
                c.skip(12)
                rot = Quat(c.u16f(-1f, 1f), c.u16f(-1f, 1f), c.u16f(-1f, 1f), c.u16f(-1f, 1f))
            }
            val ex = if (extraLen == 0) EMPTY_EXTRA else parseExtraAt(Bytes(body, extraStart, extraStart + extraLen))
            out += ObjectChange.Full(
                SimObject(
                    localId = localId, fullId = fullId, parentId = parent, pcode = pcode, state = state, scale = scale,
                    position = pos ?: Vec3.ZERO, rotation = rot ?: Quat.IDENTITY,
                    params = PrimParams(
                        pathCurve, profileCurve,
                        pathBegin * CUT, (50000 - pathEnd) * CUT,
                        (200 - pathScaleX) * 0.01f, (200 - pathScaleY) * 0.01f,
                        shearX * 0.01f, shearY * 0.01f, twist * 0.01f, twistBegin * 0.01f, radius * 0.01f,
                        taperX * 0.01f, taperY * 0.01f, revolutions * 0.015f + 1f, skew * 0.01f,
                        profileBegin * CUT, (50000 - profileEnd) * CUT, hollow * CUT,
                    ),
                    textures = TextureEntry.parse(body, teStart, teLen), materialIds = ex.materialIds, sculpt = ex.sculpt, hasFlexible = ex.flexible,
                    hasLight = ex.hasLight, extendedMeshFlags = ex.extendedMeshFlags,
                    text = text.ifEmpty { null }, particles = if (psLen > 0) ParticleParams.parse(body, psStart, psStart + psLen)?.takeIf { !it.isNull } else null,
                    updateFlags = flags,
                    sound = sound(soundId, soundGain, soundFlags, soundRadius, soundOwner),
                ),
            )
        }
        return out
    }

    private fun terse(body: ByteArray): List<ObjectChange> {
        val r = WireReader(body)
        r.u64(); r.u16()
        val n = r.u8()
        val out = ArrayList<ObjectChange>(n)
        repeat(n) {
            val dLen = r.u8(); val dStart = r.sliceStart(dLen)
            val teLen = r.u16(); val teStart = r.sliceStart(teLen)
            val c = Bytes(body, dStart, dStart + dLen)
            val localId = c.u32(); c.u8()
            val avatar = c.u8() != 0
            if (avatar) c.skip(16)
            val pos = Vec3(c.f32(), c.f32(), c.f32())
            c.skip(6) // velocity: 3 x u16 compressed
            val rot = Quat(c.u16f(-1f, 1f), c.u16f(-1f, 1f), c.u16f(-1f, 1f), c.u16f(-1f, 1f))
            val tex = if (teLen > 4) TextureEntry.parse(body, teStart + 4, teLen - 4) else null
            out += ObjectChange.Motion(localId, pos, rot, avatar, tex)
        }
        return out
    }

    private fun compressed(body: ByteArray): List<ObjectChange> {
        val r = WireReader(body)
        r.u64(); r.u16()
        val n = r.u8()
        val out = ArrayList<ObjectChange>(n)
        repeat(n) {
            val updateFlags = r.u32()
            val dataLen = r.u16(); val dataStart = r.sliceStart(dataLen)
            parseCompressed(body, dataStart, dataStart + dataLen, updateFlags)?.let { out += ObjectChange.Full(it) }
        }
        return out
    }

    private fun parseCompressed(d: ByteArray, start: Int, end: Int, updateFlags: Long): SimObject? {
        val c = Bytes(d, start, end)
        try {
            val fullId = c.uuid()
            val localId = c.u32()
            val pcode = c.u8()
            val state = c.u8(); c.skip(4); c.u8(); c.u8() // crc, material, click action
            val scale = Vec3(c.f32(), c.f32(), c.f32())
            val pos = Vec3(c.f32(), c.f32(), c.f32())
            val rot = Quat.fromPacked(c.f32(), c.f32(), c.f32())
            val flags = c.u32()
            c.skip(16) // owner
            if (flags and 0x80 != 0L) c.skip(12)
            val parent = if (flags and 0x20 != 0L) c.u32() else 0L
            if (flags and 0x02 != 0L) c.skip(1) else if (flags and 0x01 != 0L) c.skip(c.u8())
            var text: String? = null
            if (flags and 0x04 != 0L) { text = c.cstring(); c.skip(4) }
            if (flags and 0x200 != 0L) c.cstring()
            var particles: ParticleParams? = null
            if (flags and 0x08 != 0L) {
                // The legacy particle form: always the bare 86-byte block.
                if (ParticleParams.LEGACY_SIZE > end - c.pos) throw IndexOutOfBoundsException()
                particles = ParticleParams.parse(d, c.pos, c.pos + ParticleParams.LEGACY_SIZE)?.takeIf { !it.isNull }
                c.skip(ParticleParams.LEGACY_SIZE)
            }
            val ex = parseExtraAt(c)
            var sound: ObjectSound? = null
            if (flags and 0x10 != 0L) { val sid = c.uuid(); val g = c.f32(); val f = c.u8(); val rad = c.f32(); sound = sound(sid, g, f, rad, null) }
            if (flags and 0x100 != 0L) c.cstring()
            val pathCurve = c.u8()
            val pathBegin = c.u16(); val pathEnd = c.u16()
            val sx = c.u8(); val sy = c.u8()
            val shx = c.s8(); val shy = c.s8()
            val tw = c.s8(); val twb = c.s8(); val ro = c.s8()
            val tx = c.s8(); val ty = c.s8()
            val rev = c.u8(); val sk = c.s8()
            val profileCurve = c.u8()
            val pb = c.u16(); val pe = c.u16(); val ph = c.u16()
            val teLen = c.u32().toInt()
            if (teLen < 0 || teLen > end - c.pos) throw IndexOutOfBoundsException()
            val te = TextureEntry.parse(d, c.pos, teLen)
            c.skip(teLen)
            // The texture-animation block (never decoded in this core) sits
            // between the texture entry and the newer particle form.
            if (flags and 0x40 != 0L) { val animLen = c.u32().toInt(); c.skip(animLen) }
            if (flags and 0x400 != 0L) {
                // The newer particle form: S32 system size, the system
                // block, S32 data size, the data block — the extended
                // PSBlock layout, sized by its own two size fields. It
                // replaces the legacy form when both are sent.
                val psStart = c.pos
                val sysSize = c.u32().toInt()
                if (sysSize == ParticleParams.SYS_SIZE && psStart + 4 + sysSize + 4 <= end) {
                    val dataSize = c.s32At(psStart + 4 + sysSize)
                    val total = 4 + sysSize + 4 + dataSize
                    if (dataSize >= 0 && total <= ParticleParams.MAX_SIZE && psStart + total <= end) {
                        ParticleParams.parse(d, psStart, psStart + total)?.takeIf { !it.isNull }?.let { particles = it }
                    }
                }
            }
            return SimObject(
                localId = localId, fullId = fullId, parentId = parent, pcode = pcode, state = state, scale = scale, position = pos, rotation = rot,
                params = PrimParams(
                    pathCurve, profileCurve, pathBegin * CUT, (50000 - pathEnd) * CUT,
                    (200 - sx) * 0.01f, (200 - sy) * 0.01f, shx * 0.01f, shy * 0.01f, tw * 0.01f, twb * 0.01f, ro * 0.01f,
                    tx * 0.01f, ty * 0.01f, rev * 0.015f + 1f, sk * 0.01f, pb * CUT, (50000 - pe) * CUT, ph * CUT,
                ),
                textures = te, materialIds = ex.materialIds, sculpt = ex.sculpt, hasFlexible = ex.flexible, text = text?.ifEmpty { null },
                hasLight = ex.hasLight, extendedMeshFlags = ex.extendedMeshFlags,
                particles = particles, updateFlags = updateFlags, sound = sound,
            )
        } catch (_: IndexOutOfBoundsException) {
            return null
        }
    }

    /** A sound is only present when the simulator names one (a nil id means "no sound"). */
    private fun sound(id: Uuid, gain: Float, flags: Int, radius: Float, owner: Uuid?): ObjectSound? =
        if (id.mostSignificantBits == 0L && id.leastSignificantBits == 0L) null
        else ObjectSound(id, gain.coerceIn(0f, 1f), flags, radius.coerceAtLeast(0f), owner)

    private class Extra(
        val sculpt: SculptInfo?,
        val flexible: Boolean,
        val materialIds: Map<Int, Uuid> = emptyMap(),
        /** The object carries a light extra param (0x20); the light adds 500 to its render cost. */
        val hasLight: Boolean = false,
        /** The object's extended-mesh flags (ExtraParams 0x70, U-58); 0 when no 0x70 block arrived. */
        val extendedMeshFlags: Long = 0,
    )

    private val EMPTY_EXTRA = Extra(null, false)

    private fun parseExtraAt(c: Bytes): Extra {
        var sculpt: SculptInfo? = null
        var flexible = false
        var hasLight = false
        var extendedMeshFlags = 0L
        var materialIds: Map<Int, Uuid> = emptyMap()
        val count = c.u8()
        repeat(count) {
            val type = c.u16()
            val len = c.u32().toInt()
            val remaining = c.end - c.pos
            when (type) {
                0x10 -> flexible = true
                // ExtraParamType.Light (LibreMetaverse EnumsPrimitive.cs):
                // a light block is present; its contents are not decoded
                // (the light's parameters live in the block), only the
                // presence, which is what the render-cost path needs.
                0x20 -> hasLight = true
                0x30, 0x60 -> if (len >= 17 && len <= remaining) { val at = c.pos; sculpt = SculptInfo(c.uuidAt(at), c.byteAt(at + 16)) }
                // Extended-mesh params (U-58, `LLExtendedMeshParams`,
                // llprimitive.cpp @ cf586871:2273-2285): a single U32
                // "flags", packed little-endian (`htolememcpy`,
                // lldatapacker.cpp:446-469). Bit 0 is the animesh flag.
                // A short or lying payload drops the block, not the object.
                0x70 -> if (len >= 4 && len <= remaining) { extendedMeshFlags = c.u32At(c.pos) }
                // Per-face base material ids (LLRenderMaterialParams:
                // U8 count + sparse (U8 te_idx, UUID) pairs, max 14).
                // A short or lying payload drops the block, not the object.
                0x80 -> if (len >= 1 && len <= remaining) {
                    materialIds = runCatching { parseRenderMaterialParams(c.d.copyOfRange(c.pos, c.pos + len)) }.getOrElse { emptyMap() }
                }
            }
            // A lying length must drop the block, not the object:
            // clamp the skip to the section's remaining bytes (a
            // short length skips exactly its payload; a lying or
            // negative one abandons the rest of the section).
            c.skip(if (len < 0 || len > remaining) remaining else len)
        }
        return Extra(sculpt, flexible, materialIds, hasLight, extendedMeshFlags)
    }

    /** Little-endian cursor over a bounded slice `[start, end)` of a byte array. */
    private class Bytes(val d: ByteArray, start: Int = 0, val end: Int = d.size) {
        var pos = start
        fun u8(): Int {
            if (pos >= end) throw IndexOutOfBoundsException()
            return d[pos++].toInt() and 0xFF
        }
        fun s8(): Int {
            if (pos >= end) throw IndexOutOfBoundsException()
            return d[pos++].toInt()
        }
        fun byteAt(i: Int): Int {
            if (i < 0 || i >= end) throw IndexOutOfBoundsException()
            return d[i].toInt() and 0xFF
        }
        fun u16(): Int = u8() or (u8() shl 8)
        fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
        /** Little-endian U32 at an absolute position (the 0x70 branch reads without moving the cursor). */
        fun u32At(p: Int): Long = (byteAt(p).toLong() or (byteAt(p + 1).toLong() shl 8) or (byteAt(p + 2).toLong() shl 16) or (byteAt(p + 3).toLong() shl 24))
        fun s32At(p: Int): Int = (byteAt(p) or (byteAt(p + 1) shl 8) or (byteAt(p + 2) shl 16) or (byteAt(p + 3) shl 24))
        fun f32(): Float = Float.fromBits(u32().toInt())
        fun skip(n: Int) { if (n < 0 || n > end - pos) throw IndexOutOfBoundsException(); pos += n }
        fun u16f(lo: Float, hi: Float): Float = u16() / 65535f * (hi - lo) + lo
        fun uuid(): Uuid { val u = uuidAt(pos); pos += 16; return u }
        fun uuidAt(p: Int): Uuid {
            if (p < 0 || p > end - 16) throw IndexOutOfBoundsException()
            var msb = 0L; var lsb = 0L
            for (i in 0 until 8) msb = (msb shl 8) or (d[p + i].toLong() and 0xFF)
            for (i in 8 until 16) lsb = (lsb shl 8) or (d[p + i].toLong() and 0xFF)
            return Uuid(msb, lsb)
        }
        fun cstring(): String {
            val start = pos
            while (pos < end && d[pos].toInt() != 0) pos++
            if (pos >= end) throw IndexOutOfBoundsException()
            val s = d.decodeToString(start, pos)
            pos++
            return s
        }
    }
}
