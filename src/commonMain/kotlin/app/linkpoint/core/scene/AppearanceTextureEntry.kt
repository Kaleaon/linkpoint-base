package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.io.ByteArrayBuilder

/**
 * One avatar's textures, decoded from the appearance TextureEntry block:
 * a texture id per [TextureIndex], with the block's default face as the
 * fallback for every slot the block does not name (the viewer's
 * getTextureID(default) rule).
 *
 * A zero UUID on the wire means "no texture": [texture] answers null for
 * it, and an explicit zero entry overrides the block default rather than
 * falling back to it (the viewer's has-attribute rule). [defaultTextureId]
 * keeps the block's raw default (zero included) for callers that need the
 * wire value.
 */
data class AppearanceTextures(
    val defaultTextureId: Uuid?,
    /** The explicitly named slots, raw (zero entries included — they override the default). */
    val faces: Map<TextureIndex, Uuid>,
) {
    /** The texture for one slot: its own entry, else the block default, else null. */
    fun texture(index: TextureIndex): Uuid? =
        (if (index in faces) faces[index] else defaultTextureId)?.takeUnless { it == ZERO }

    /** The slots the block names explicitly (zero entries normalised out). */
    val explicitTextures: Map<TextureIndex, Uuid> get() = faces.filterValues { it != ZERO }

    /** This avatar's baked texture for [bake], or null when it has none (yet). */
    fun baked(bake: BakedTexture): Uuid? = texture(bake.textureIndex)

    /** Every bake channel with a texture, keyed by channel. */
    val bakedTextures: Map<BakedTexture, Uuid>
        get() = BakedTexture.entries.mapNotNull { bake -> baked(bake)?.let { bake to it } }.toMap()

    /**
     * The avatar-side half of `LLViewerObject::getBakedTextureForMagicId`:
     * a placeholder (IMG_USE_BAKED_*) id resolves to this avatar's baked
     * texture for the matching channel, or to [IMG_DEFAULT] when this
     * avatar has none; any other id resolves to itself. (The object-side
     * branches — HUD attachments and animated-object roots fetch the
     * placeholder itself — are the caller's side, as in the viewer.)
     */
    fun resolveBakedTextureId(id: Uuid): Uuid {
        val bake = BakedTexture.forMagicId(id) ?: return id
        return baked(bake) ?: IMG_DEFAULT
    }

    companion object {
        private val ZERO: Uuid = Uuid.ZERO

        val EMPTY = AppearanceTextures(null, emptyMap())

        /** Build from a positional face list (e.g. the central-bake reply's texture array). */
        fun fromFaceList(ids: List<Uuid>): AppearanceTextures {
            val faces = LinkedHashMap<TextureIndex, Uuid>()
            ids.forEachIndexed { i, id ->
                val index = TextureIndex.fromIndex(i) ?: return@forEachIndexed
                faces[index] = id
            }
            return AppearanceTextures(null, faces)
        }
    }
}

/**
 * The reader for the AvatarAppearance TextureEntry block — a NEW reader,
 * written for this block; the prim [TextureEntry.parse] is a different
 * face model (prim faces with colour/repeat/rotation semantics) and must
 * NOT be reused for it (avatar-kit trap 3: silent corruption).
 *
 * The appearance block names textures only: one texture UUID per
 * [TextureIndex] (0–44), as a default face followed by (face bitfield,
 * UUID) exceptions, the section terminated by a zero bitfield — the
 * framing Lumiya's production parser reads the same block with. The
 * sections that follow in the blob (colour, repeats, offsets, rotation,
 * material, media, glow) are prim attributes with no meaning for an
 * avatar's baked channels and are not read.
 *
 * Failure rules, chosen so a bad block can never half-decode: a block
 * shorter than one UUID, or an exception whose UUID is truncated, makes
 * the whole entry [AppearanceTextures.EMPTY]. Running out of bytes at a
 * bitfield boundary simply ends the section with what was decoded (the
 * production parser's exhaustion rule). Exception bits at or above
 * [TextureIndex.NUM_INDICES] are consumed but not recorded — they are
 * not texture indices.
 */
object AppearanceTextureEntry {

    private val ZERO_UUID: Uuid = Uuid.ZERO

    /**
     * The writer counterpart of [parse] (AV-6): the default UUID, then one
     * (bitfield, UUID) exception per distinct texture among the explicit
     * faces — faces grouped by texture, in slot order — then the zero
     * bitfield terminator. A null default packs as the zero UUID, which
     * [parse] reads back as "no default" through the zero rule. Only the
     * texture section is written: it is the only section this block's
     * readers (the appearance handler, the sim's relay) consume.
     */
    fun pack(textures: AppearanceTextures): ByteArray {
        val out = ByteArrayBuilder()
        writeUuid(out, textures.defaultTextureId ?: ZERO_UUID)
        val byTexture = LinkedHashMap<Uuid, MutableList<Int>>()
        for ((index, id) in textures.faces.entries.sortedBy { it.key.index }) {
            byTexture.getOrPut(id) { mutableListOf() }.add(index.index)
        }
        for ((id, slots) in byTexture) {
            writeFaceBitfield(out, slots)
            writeUuid(out, id)
        }
        out.writeByte(0) // the zero bitfield terminates the texture section
        return out.toByteArray()
    }

    private fun writeUuid(out: ByteArrayBuilder, id: Uuid) {
        for (s in 56 downTo 0 step 8) out.writeByte(((id.mostSignificantBits ushr s) and 0xFF).toInt())
        for (s in 56 downTo 0 step 8) out.writeByte(((id.leastSignificantBits ushr s) and 0xFF).toInt())
    }

    /** The [parse] varint framing inverted: 7-bit groups, most significant first, high bit = continuation. */
    private fun writeFaceBitfield(out: ByteArrayBuilder, slots: List<Int>) {
        var mask = 0L
        for (slot in slots) mask = mask or (1L shl slot)
        val highest = 63 - mask.countLeadingZeroBits()
        val groups = maxOf(1, (highest + 7) / 7)
        for (g in groups - 1 downTo 0) {
            val group = ((mask ushr (7 * g)) and 0x7F).toInt()
            out.writeByte(if (g == 0) group else group or 0x80)
        }
    }

    fun parse(data: ByteArray): AppearanceTextures {
        if (data.size < 16) return AppearanceTextures.EMPTY
        var pos = 0
        fun uuidAt(p: Int): Uuid {
            var msb = 0L; var lsb = 0L
            for (i in 0 until 8) msb = (msb shl 8) or (data[p + i].toLong() and 0xFF)
            for (i in 8 until 16) lsb = (lsb shl 8) or (data[p + i].toLong() and 0xFF)
            return Uuid(msb, lsb)
        }

        val default = uuidAt(0)
        pos = 16
        val faces = LinkedHashMap<TextureIndex, Uuid>()
        while (true) {
            // Face bitfield: 7-bit groups, high bit = continuation.
            var bits = 0L; var count = 0; var terminated = false
            while (pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                bits = (bits shl 7) or (b and 0x7F).toLong(); count += 7
                if (b and 0x80 == 0) { terminated = true; break }
            }
            if (!terminated || bits == 0L) break // exhausted or the zero terminator
            if (pos + 16 > data.size) return AppearanceTextures.EMPTY // truncated exception UUID
            val id = uuidAt(pos); pos += 16
            for (face in 0 until minOf(count, 63)) {
                if (bits and (1L shl face) == 0L) continue
                val index = TextureIndex.fromIndex(face) ?: continue
                faces[index] = id
            }
        }
        return AppearanceTextures(default, faces)
    }
}
