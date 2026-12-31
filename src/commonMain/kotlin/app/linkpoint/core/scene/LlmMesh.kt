package app.linkpoint.core.scene

/**
 * Decoder for the Linden binary mesh format (`.llm`) — the base avatar meshes and
 * their embedded morph targets. A faithful reimplementation of
 * LLPolyMeshSharedData::loadData + LLPolyMorphData::loadBinary from the official
 * viewer at the avatar-kit pin (cc3888cf; llpolymesh.cpp, llpolymorph.cpp), plus
 * the physics morph clones the loader synthesises (llpolyskeletaldistortion.cpp).
 *
 * Layout (all little-endian): 24-byte header ("Linden Binary Mesh 1.0"), HasWeights
 * U8, HasDetailTexCoords U8, position/rotation(angles + order U8)/scale, U16 vertex
 * count, coords/normals/binormals (3×F32 each), tex coords (2×F32), optional detail
 * tex coords, optional per-vertex weights (F32), U16 face count, faces (3×U16),
 * skin joint names (64-byte strings, only when weighted), then named morph targets
 * until "End Morphs", then the S32 vertex-remap pairs. This is the non-LOD form;
 * LOD files share the base geometry in the viewer and carry no morph data.
 *
 * The morph bytes this decodes are the bundled base-mesh assets governed by Joe's
 * §12.3 option-B decision (bundle-with-notice); the decoder itself is ours.
 */
object LlmMesh {
    private const val HEADER_BINARY = "Linden Binary Mesh 1.0"
    private const val MAX_MORPH_INDEX = 10000
    private const val MORPH_VERTEX_BYTES = 48L

    /** Parse [bytes] as a binary .llm, or return null if the file is not one / is truncated. */
    fun parse(bytes: ByteArray): AvatarBaseMesh? {
        val r = Reader(bytes)
        val header = r.bytes(24) ?: return null
        val magic = HEADER_BINARY.encodeToByteArray()
        for (i in magic.indices) {
            if (header[i] != magic[i]) return null
        }
        val hasWeights = (r.u8() ?: return null) > 0
        val hasDetail = (r.u8() ?: return null) > 0
        val position = r.vec3() ?: return null
        val rotation = r.vec3() ?: return null
        val rotationOrder = r.u8() ?: return null
        val scale = r.vec3() ?: return null

        val numVertices = r.u16() ?: return null
        val coords = r.vec3Array(numVertices) ?: return null
        val normals = r.vec3Array(numVertices) ?: return null
        val binormals = r.vec3Array(numVertices) ?: return null
        val texCoords = r.vec2Array(numVertices) ?: return null
        val detailTexCoords = if (hasDetail) r.vec2Array(numVertices) ?: return null else null
        val weights = if (hasWeights) r.floatArray(numVertices) ?: return null else null

        val numFaces = r.u16() ?: return null
        val faces = IntArray(numFaces * 3)
        for (i in faces.indices) {
            faces[i] = r.u16() ?: return null
        }

        val jointNames = ArrayList<String>()
        if (hasWeights) {
            val numJoints = r.u16() ?: return null
            for (i in 0 until numJoints) {
                jointNames.add(r.name64() ?: return null)
            }
        }

        // Morph section: named targets until "End Morphs" (or the stream runs out).
        val morphs = LinkedHashMap<String, MorphTargetData>()
        while (true) {
            val name = r.name64() ?: break
            if (name == "End Morphs") break
            val data = loadMorph(r, name)
            if (data == null) {
                // The viewer drops the failed morph and keeps reading names from
                // wherever the stream stopped; mirror that.
                continue
            }
            morphs[name] = data
            addPhysicsClones(morphs, data)
        }

        // Vertex remaps (shared verts): an S32 count followed by src/dst pairs.
        val sharedVerts = LinkedHashMap<Int, Int>()
        val numRemaps = r.s32()
        if (numRemaps != null) {
            for (i in 0 until numRemaps) {
                val src = r.s32() ?: break
                val dst = r.s32() ?: break
                sharedVerts[src] = dst
            }
        }

        return AvatarBaseMesh(
            coords = coords,
            normals = normals,
            binormals = binormals,
            texCoords = texCoords,
            detailTexCoords = detailTexCoords,
            weights = weights,
            faces = faces,
            jointNames = jointNames,
            morphs = morphs,
            sharedVerts = sharedVerts,
            position = position,
            rotationAngles = rotation,
            rotationOrder = rotationOrder,
            scale = scale,
        )
    }

    /** LLPolyMorphData::loadBinary: S32 count, then per vertex U32 index + 3/3/3/2 F32 deltas. */
    private fun loadMorph(
        r: Reader,
        name: String,
    ): MorphTargetData? {
        val count = r.s32()
        if (count == null || !isValidMorphCount(count, r.remaining())) return null
        val indices = IntArray(count)
        val coords = Array(count) { Vec3.ZERO }
        val normals = Array(count) { Vec3.ZERO }
        val binormals = Array(count) { Vec3.ZERO }
        val texCoords = Array(count) { Vec2.ZERO }
        var valid = true
        for (v in 0 until count) {
            val vertex = readMorphVertex(r)
            if (vertex == null) {
                valid = false
                break
            }
            indices[v] = vertex.index
            coords[v] = vertex.coord
            normals[v] = vertex.normal
            binormals[v] = vertex.binormal
            texCoords[v] = vertex.texCoord
        }
        return if (valid) MorphTargetData(name, indices, coords, normals, binormals, texCoords) else null
    }

    private fun isValidMorphCount(
        count: Int,
        remainingBytes: Int,
    ): Boolean =
        count in 0..(MAX_MORPH_INDEX + 1) &&
            count.toLong() * MORPH_VERTEX_BYTES <= remainingBytes.toLong()

    private class MorphVertex(
        val index: Int,
        val coord: Vec3,
        val normal: Vec3,
        val binormal: Vec3,
        val texCoord: Vec2,
    )

    private fun readMorphVertex(r: Reader): MorphVertex? {
        val index = r.u32()?.takeIf { it <= MAX_MORPH_INDEX }
        val coord = if (index != null) r.vec3() else null
        val normal = if (coord != null) r.vec3() else null
        if (index == null || coord == null || normal == null) return null
        val binormal = r.vec3()
        val texCoord = if (binormal != null) r.vec2() else null
        return if (binormal != null && texCoord != null) {
            MorphVertex(index.toInt(), coord, normal, binormal, texCoord)
        } else {
            null
        }
    }

    /**
     * The loader's synthesised physics morphs (llpolymesh.cpp loadData, clone
     * functions in llpolyskeletaldistortion.cpp). Clones carry the source's
     * distortion stats verbatim, as the viewer's copy constructor does.
     */
    private fun addPhysicsClones(
        morphs: MutableMap<String, MorphTargetData>,
        src: MorphTargetData,
    ) {
        when (src.name) {
            "Breast_Female_Cleavage" -> {
                morphs["Breast_Physics_LeftRight_Driven"] = cloneCleavage(src, 0.75f, "Breast_Physics_LeftRight_Driven")
                morphs["Breast_Physics_InOut_Driven"] = cloneDuplicate(src, "Breast_Physics_InOut_Driven")
            }
            "Breast_Gravity" -> {
                morphs["Breast_Physics_UpDown_Driven"] = cloneDuplicate(src, "Breast_Physics_UpDown_Driven")
            }
            "Big_Belly_Torso" -> {
                morphs["Belly_Physics_Torso_UpDown_Driven"] =
                    cloneDirection(src, Vec3(0f, 0f, 0.05f), "Belly_Physics_Torso_UpDown_Driven")
            }
            "Big_Belly_Legs" -> {
                morphs["Belly_Physics_Legs_UpDown_Driven"] =
                    cloneDirection(src, Vec3(0f, 0f, 0.05f), "Belly_Physics_Legs_UpDown_Driven")
            }
            "skirt_belly" -> {
                morphs["Belly_Physics_Skirt_UpDown_Driven"] =
                    cloneDirection(src, Vec3(0f, 0f, 0.05f), "Belly_Physics_Skirt_UpDown_Driven")
            }
            "Small_Butt" -> {
                morphs["Butt_Physics_UpDown_Driven"] =
                    cloneDirection(src, Vec3(0f, 0f, 0.05f), "Butt_Physics_UpDown_Driven")
                morphs["Butt_Physics_LeftRight_Driven"] =
                    cloneDirection(src, Vec3(0f, 0.03f, 0f), "Butt_Physics_LeftRight_Driven")
            }
        }
    }

    private fun cloneDuplicate(
        src: MorphTargetData,
        name: String,
    ): MorphTargetData =
        MorphTargetData(
            name,
            src.vertexIndices.copyOf(),
            src.coords.copyOf(),
            src.normals.copyOf(),
            src.binormals.copyOf(),
            src.texCoords.copyOf(),
            src.statsTriple(),
        )

    private fun cloneDirection(
        src: MorphTargetData,
        direction: Vec3,
        name: String,
    ): MorphTargetData =
        MorphTargetData(
            name,
            src.vertexIndices.copyOf(),
            Array(src.numIndices) { direction },
            Array(src.numIndices) { Vec3.ZERO },
            Array(src.numIndices) { Vec3.ZERO },
            src.texCoords.copyOf(),
            src.statsTriple(),
        )

    private fun cloneCleavage(
        src: MorphTargetData,
        scale: Float,
        name: String,
    ): MorphTargetData {
        val posScale = Vec3(scale, scale, scale)
        val negScale = Vec3(scale, -scale, scale)

        fun scaleVec(
            v: Vec3,
            s: Vec3,
        ) = Vec3(v.x * s.x, v.y * s.y, v.z * s.z)
        val coords =
            Array(src.numIndices) { i ->
                scaleVec(
                    src.coords[i],
                    if (src.coords[i].y <
                        0f
                    ) {
                        negScale
                    } else {
                        posScale
                    },
                )
            }
        val normals =
            Array(src.numIndices) { i ->
                scaleVec(
                    src.normals[i],
                    if (src.coords[i].y <
                        0f
                    ) {
                        negScale
                    } else {
                        posScale
                    },
                )
            }
        val binormals =
            Array(src.numIndices) { i ->
                scaleVec(
                    src.binormals[i],
                    if (src.coords[i].y <
                        0f
                    ) {
                        negScale
                    } else {
                        posScale
                    },
                )
            }
        return MorphTargetData(
            name,
            src.vertexIndices.copyOf(),
            coords,
            normals,
            binormals,
            src.texCoords.copyOf(),
            src.statsTriple(),
        )
    }

    /** Little-endian cursor over the file bytes; every read returns null past the end. */
    private class Reader(
        private val bytes: ByteArray,
    ) {
        private var pos = 0

        fun remaining(): Int = bytes.size - pos

        fun bytes(n: Int): ByteArray? {
            if (pos + n > bytes.size) return null
            val out = bytes.copyOfRange(pos, pos + n)
            pos += n
            return out
        }

        fun u8(): Int? {
            if (pos + 1 > bytes.size) return null
            return bytes[pos++].toInt() and 0xFF
        }

        fun u16(): Int? {
            if (pos + 2 > bytes.size) return null
            val v = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2
            return v
        }

        fun u32(): Long? {
            if (pos + 4 > bytes.size) return null
            var v = 0L
            for (i in 0 until 4) v = v or ((bytes[pos + i].toLong() and 0xFF) shl (8 * i))
            pos += 4
            return v
        }

        fun s32(): Int? = u32()?.toInt()

        fun f32(): Float? {
            val bits = u32() ?: return null
            return Float.fromBits(bits.toInt())
        }

        fun vec3(): Vec3? {
            val x = f32() ?: return null
            val y = f32() ?: return null
            val z = f32() ?: return null
            return Vec3(x, y, z)
        }

        fun vec2(): Vec2? {
            val x = f32() ?: return null
            val y = f32() ?: return null
            return Vec2(x, y)
        }

        fun vec3Array(n: Int): Array<Vec3>? {
            val out = Array(n) { Vec3.ZERO }
            for (i in 0 until n) out[i] = vec3() ?: return null
            return out
        }

        fun vec2Array(n: Int): Array<Vec2>? {
            val out = Array(n) { Vec2.ZERO }
            for (i in 0 until n) out[i] = vec2() ?: return null
            return out
        }

        fun floatArray(n: Int): FloatArray? {
            val out = FloatArray(n)
            for (i in 0 until n) out[i] = f32() ?: return null
            return out
        }

        /** A 64-byte fixed-width name field, NUL-terminated (the viewer's char[64] reads). */
        fun name64(): String? {
            val raw = bytes(64) ?: return null
            val end = raw.indexOf(0)
            val len = if (end >= 0) end else raw.size
            return raw.decodeToString(0, len)
        }
    }
}
