package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.LlsdBinary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

/** Alpha modes of the glTF 2.0 material spec (the viewer's AlphaMode enum, `LLMaterialTable`). */
enum class AlphaMode { OPAQUE, MASK, BLEND }

/** The slots a glTF material can texture (a subset of the full glTF spec — the ones the viewer reads). */
enum class TextureSlot { BASE_COLOR, NORMAL, METALLIC_ROUGHNESS, EMISSIVE, OCCLUSION }

/** The KHR_texture_transform of one texture info block (defaults are the glTF spec's). */
data class TextureTransform(
    val offsetU: Float = 0f, val offsetV: Float = 0f,
    val scaleU: Float = 1f, val scaleV: Float = 1f,
    val rotation: Float = 0f,
)

/** One parsed glTF 2.0 material (a prim.mat asset, model index 0 only). */
data class GltfMaterial(
    val baseColor: FloatArray = floatArrayOf(1f, 1f, 1f, 1f),
    val metallicFactor: Float = 1f, val roughnessFactor: Float = 1f,
    val emissive: FloatArray = floatArrayOf(0f, 0f, 0f),
    val alphaMode: AlphaMode = AlphaMode.OPAQUE, val alphaCutoff: Float = 0.5f,
    val doubleSided: Boolean = false,
    val textures: Map<TextureSlot, Uuid> = emptyMap(),
    val transforms: Map<TextureSlot, TextureTransform> = emptyMap(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GltfMaterial) return false
        return baseColor.contentEquals(other.baseColor) && metallicFactor == other.metallicFactor &&
            roughnessFactor == other.roughnessFactor && emissive.contentEquals(other.emissive) &&
            alphaMode == other.alphaMode && alphaCutoff == other.alphaCutoff &&
            doubleSided == other.doubleSided && textures == other.textures && transforms == other.transforms
    }

    override fun hashCode(): Int {
        var r = baseColor.contentHashCode()
        r = 31 * r + metallicFactor.hashCode(); r = 31 * r + roughnessFactor.hashCode()
        r = 31 * r + emissive.contentHashCode(); r = 31 * r + alphaMode.hashCode()
        r = 31 * r + alphaCutoff.hashCode(); r = 31 * r + doubleSided.hashCode()
        r = 31 * r + textures.hashCode(); r = 31 * r + transforms.hashCode()
        return r
    }

    /**
     * The inverse of [parseGltf]: emit the material as glTF JSON (a single
     * material at index 0, with the texture and image tables the slots
     * reference). Defaults are omitted, so a default material round-trips
     * to the empty object.
     */
    fun toGltfJson(): String {
        val mats = ArrayList<JsonElement>()
        val texList = ArrayList<JsonElement>()
        val imgList = ArrayList<JsonElement>()
        val texIndex = HashMap<TextureSlot, Int>()
        for (slot in TextureSlot.entries) {
            textures[slot]?.let { id ->
                texIndex[slot] = texList.size
                texList += JsonObject(mapOf("source" to JsonPrimitive(imgList.size)))
                imgList += JsonObject(mapOf("uri" to JsonPrimitive(id.toString())))
            }
        }
        fun slotTex(slot: TextureSlot, pbrKey: String): Pair<String, JsonObject>? {
            val i = texIndex[slot] ?: return null
            val map = HashMap<String, JsonElement>()
            map["index"] = JsonPrimitive(i)
            transforms[slot]?.let { xf ->
                if (xf != TextureTransform()) map["extensions"] = JsonObject(mapOf(
                    "KHR_texture_transform" to JsonObject(mapOf(
                        "offset" to JsonArray(listOf(JsonPrimitive(xf.offsetU), JsonPrimitive(xf.offsetV))),
                        "scale" to JsonArray(listOf(JsonPrimitive(xf.scaleU), JsonPrimitive(xf.scaleV))),
                        "rotation" to JsonPrimitive(xf.rotation),
                    )),
                ))
            }
            return pbrKey to JsonObject(map)
        }
        val pbr = HashMap<String, JsonElement>()
        if (!baseColor.contentEquals(floatArrayOf(1f, 1f, 1f, 1f))) pbr["baseColorFactor"] = JsonArray(baseColor.map { JsonPrimitive(it) })
        if (metallicFactor != 1f) pbr["metallicFactor"] = JsonPrimitive(metallicFactor)
        if (roughnessFactor != 1f) pbr["roughnessFactor"] = JsonPrimitive(roughnessFactor)
        slotTex(TextureSlot.BASE_COLOR, "baseColorTexture")?.let { pbr[it.first] = it.second }
        slotTex(TextureSlot.METALLIC_ROUGHNESS, "metallicRoughnessTexture")?.let { pbr[it.first] = it.second }
        val mat = HashMap<String, JsonElement>()
        if (pbr.isNotEmpty()) mat["pbrMetallicRoughness"] = JsonObject(pbr)
        slotTex(TextureSlot.NORMAL, "normalTexture")?.let { mat[it.first] = it.second }
        slotTex(TextureSlot.OCCLUSION, "occlusionTexture")?.let { mat[it.first] = it.second }
        slotTex(TextureSlot.EMISSIVE, "emissiveTexture")?.let { mat[it.first] = it.second }
        if (!emissive.contentEquals(floatArrayOf(0f, 0f, 0f))) mat["emissiveFactor"] = JsonArray(emissive.map { JsonPrimitive(it) })
        if (alphaMode != AlphaMode.OPAQUE) mat["alphaMode"] = JsonPrimitive(alphaMode.name)
        if (alphaCutoff != 0.5f) mat["alphaCutoff"] = JsonPrimitive(alphaCutoff)
        if (doubleSided) mat["doubleSided"] = JsonPrimitive(true)
        mats += JsonObject(mat)
        val root = HashMap<String, JsonElement>()
        root["asset"] = JsonObject(mapOf("version" to JsonPrimitive("2.0")))
        root["materials"] = JsonArray(mats)
        if (texList.isNotEmpty()) root["textures"] = JsonArray(texList)
        if (imgList.isNotEmpty()) root["images"] = JsonArray(imgList)
        return JsonObject(root).toString()
    }

    companion object {
        /** The asset type of a prim.mat material (`LLAssetType::AT_MATERIAL`, 57). */
        const val AT_MATERIAL = 57

        private val json = Json { ignoreUnknownKeys = true }

        private fun JsonElement?.f(default: Float): Float = (this as? JsonPrimitive)?.floatOrNull ?: default
        private fun JsonElement?.d(default: Double): Double = (this as? JsonPrimitive)?.doubleOrNull ?: default
        private fun JsonElement?.b(default: Boolean): Boolean = (this as? JsonPrimitive)?.booleanOrNull ?: default
        private fun JsonElement?.s(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
        private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
        private fun JsonElement?.floats(n: Int): FloatArray? {
            val a = arr() ?: return null
            if (a.size < n) return null
            return FloatArray(n) { i -> a[i].f(0f) }
        }

        /** Parse a glTF material asset: the LLSD envelope a ViewerAsset fetch returns. */
        fun parseAsset(bytes: ByteArray): GltfMaterial {
            val root = LlsdBinary.parse(bytes).value as? Map<*, *>
                ?: throw IllegalArgumentException("material asset is not an LLSD map")
            val version = root["version"] as? String
                ?: throw IllegalArgumentException("material asset has no version")
            require(version == "1.0" || version == "1.1") { "unsupported material asset version $version" }
            require((root["type"] as? String) == "GLTF 2.0") { "material asset is not glTF" }
            val data = root["data"] as? String ?: throw IllegalArgumentException("material asset has no data")
            return parseGltf(data)
        }

        /** Parse glTF JSON; only model index 0 is ever read (`setFromModel(model, 0)`). */
        fun parseGltf(data: String): GltfMaterial {
            val root = json.parseToJsonElement(data).jsonObject
            val models = root["materials"]?.jsonArray ?: throw IllegalArgumentException("glTF has no materials array")
            val m = models[0].jsonObject
            val pbr = m["pbrMetallicRoughness"]?.jsonObject ?: JsonObject(emptyMap())
            // Texture slots resolve index -> textures[].source -> images[].uri (a UUID).
            val images = root["images"]?.jsonArray
            val textures = root["textures"]?.jsonArray
            fun imageUuid(texInfo: JsonObject?): Uuid? {
                val idx = texInfo?.get("index")?.jsonPrimitive?.floatOrNull?.toInt() ?: return null
                val source = textures?.getOrNull(idx)?.jsonObject?.get("source")?.jsonPrimitive?.floatOrNull?.toInt() ?: return null
                val uri = images?.getOrNull(source)?.jsonObject?.get("uri")?.jsonPrimitive?.content ?: return null
                return runCatching { Uuid.fromString(uri) }.getOrNull()
            }
            fun transformOf(texInfo: JsonObject?): TextureTransform {
                val ext = texInfo?.get("extensions")?.jsonObject?.get("KHR_texture_transform")?.jsonObject ?: return TextureTransform()
                val off = ext["offset"]?.floats(2); val sc = ext["scale"]?.floats(2)
                return TextureTransform(off?.get(0) ?: 0f, off?.get(1) ?: 0f, sc?.get(0) ?: 1f, sc?.get(1) ?: 1f, ext["rotation"].f(0f))
            }
            fun slot(texInfo: JsonObject?): Pair<Uuid?, TextureTransform> = imageUuid(texInfo) to transformOf(texInfo)
            val tex = HashMap<TextureSlot, Uuid>()
            val xf = HashMap<TextureSlot, TextureTransform>()
            // A transform is recorded for every slot, identity when the slot has no texture (the Android trunk's
            // parseGltf does the same) — shells read transforms[slot] without a null check.
            val (bc, bcXf) = slot(pbr["baseColorTexture"]?.jsonObject); xf[TextureSlot.BASE_COLOR] = bcXf; if (bc != null) tex[TextureSlot.BASE_COLOR] = bc
            val (mr, mrXf) = slot(pbr["metallicRoughnessTexture"]?.jsonObject); xf[TextureSlot.METALLIC_ROUGHNESS] = mrXf; if (mr != null) tex[TextureSlot.METALLIC_ROUGHNESS] = mr
            val (n, nXf) = slot(m["normalTexture"]?.jsonObject); xf[TextureSlot.NORMAL] = nXf; if (n != null) tex[TextureSlot.NORMAL] = n
            val (e, eXf) = slot(m["emissiveTexture"]?.jsonObject); xf[TextureSlot.EMISSIVE] = eXf; if (e != null) tex[TextureSlot.EMISSIVE] = e
            val (o, oXf) = slot(m["occlusionTexture"]?.jsonObject); xf[TextureSlot.OCCLUSION] = oXf; if (o != null) tex[TextureSlot.OCCLUSION] = o
            val bcFactor = pbr["baseColorFactor"]?.floats(4) ?: floatArrayOf(1f, 1f, 1f, 1f)
            return GltfMaterial(
                baseColor = bcFactor, metallicFactor = pbr["metallicFactor"].f(1f).coerceIn(0f, 1f),
                roughnessFactor = pbr["roughnessFactor"].f(1f).coerceIn(0f, 1f),
                emissive = m["emissiveFactor"]?.floats(3) ?: floatArrayOf(0f, 0f, 0f),
                alphaMode = when (m["alphaMode"]?.s()) { "MASK" -> AlphaMode.MASK; "BLEND" -> AlphaMode.BLEND; else -> AlphaMode.OPAQUE },
                alphaCutoff = m["alphaCutoff"].f(0.5f).coerceIn(0f, 1f),
                doubleSided = m["doubleSided"].b(false), textures = tex, transforms = xf,
            )
        }
    }
}

/** The most faces a prim can carry (the viewer's MAX_TES, 45). */
const val MAX_TES = 45

/** The ExtraParams type carrying per-face base material ids (`PARAMS_RENDER_MATERIAL`, 0x80). */
const val PARAMS_RENDER_MATERIAL = 0x80

/**
 * The most material ids one 0x80 block can carry: the viewer's pack caps
 * the entry count at 14 ("limited to 255 bytes, no more than 14 material
 * ids", `LLRenderMaterialParams::pack`).
 */
const val MAX_RENDER_MATERIAL_IDS = 14

/**
 * One face's material override, as carried by the GenericStreamingMessage
 * 0x4175 payload (`LLGLTFMaterialList::applyOverride`): every field is
 * optional — a null field leaves the base material's value alone.
 */
data class MaterialOverride(
    val baseColor: FloatArray? = null,
    val metallicFactor: Float? = null, val roughnessFactor: Float? = null,
    val emissive: FloatArray? = null,
    val alphaMode: AlphaMode? = null, val alphaCutoff: Float? = null,
    val doubleSided: Boolean? = null,
    /** Textures by slot index (0 base colour, 1 normal, 2 metallic-roughness, 3 emissive); a null id clears the slot. */
    val textures: List<Uuid?> = emptyList(),
    val transforms: Map<TextureSlot, TextureTransform> = emptyMap(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MaterialOverride) return false
        return (baseColor?.contentEquals(other.baseColor ?: FloatArray(0)) ?: (other.baseColor == null)) &&
            metallicFactor == other.metallicFactor && roughnessFactor == other.roughnessFactor &&
            (emissive?.contentEquals(other.emissive ?: FloatArray(0)) ?: (other.emissive == null)) &&
            alphaMode == other.alphaMode && alphaCutoff == other.alphaCutoff &&
            doubleSided == other.doubleSided && textures == other.textures && transforms == other.transforms
    }

    override fun hashCode(): Int {
        var r = baseColor?.contentHashCode() ?: 0
        r = 31 * r + (metallicFactor?.hashCode() ?: 0); r = 31 * r + (roughnessFactor?.hashCode() ?: 0)
        r = 31 * r + (emissive?.contentHashCode() ?: 0); r = 31 * r + (alphaMode?.hashCode() ?: 0)
        r = 31 * r + (alphaCutoff?.hashCode() ?: 0); r = 31 * r + (doubleSided?.hashCode() ?: 0)
        r = 31 * r + textures.hashCode(); r = 31 * r + transforms.hashCode()
        return r
    }

    companion object {
        private fun asFloats(v: Any?): FloatArray? {
            val list = v as? List<*> ?: return null
            if (list.isEmpty()) return null
            return FloatArray(list.size) { i -> (list[i] as? Number)?.toFloat() ?: 0f }
        }
        private fun asTransform(v: Any?): TextureTransform? {
            val m = v as? Map<*, *> ?: return null
            val off = asFloats(m["o"]); val sc = asFloats(m["s"])
            return TextureTransform(off?.getOrNull(0) ?: 0f, off?.getOrNull(1) ?: 0f, sc?.getOrNull(0) ?: 1f, sc?.getOrNull(1) ?: 1f, (m["r"] as? Number)?.toFloat() ?: 0f)
        }
        private fun asAlphaMode(v: Any?): AlphaMode? = when (v) {
            // The viewer's enum order (llgltfmaterial.h:84–86): OPAQUE 0, BLEND 1, MASK 2.
            0, "OPAQUE" -> AlphaMode.OPAQUE
            1, "BLEND" -> AlphaMode.BLEND
            2, "MASK" -> AlphaMode.MASK
            else -> null
        }

        /** Parse one face's override map (the `od` array element for that face). */
        fun parse(map: Map<*, *>): MaterialOverride {
            val texRaw = map["tex"] as? List<*> ?: emptyList<Any?>()
            val tiRaw = map["ti"] as? List<*>
            val transforms = HashMap<TextureSlot, TextureTransform>()
            tiRaw?.forEachIndexed { i, raw ->
                val slot = TextureSlot.entries.getOrNull(i) ?: return@forEachIndexed
                asTransform(raw)?.let { transforms[slot] = it }
            }
            return MaterialOverride(
                baseColor = asFloats(map["bc"])?.map { c -> c.coerceIn(0f, 1f) }?.toFloatArray(),
                metallicFactor = (map["mf"] as? Number)?.toFloat()?.coerceIn(0f, 1f),
                roughnessFactor = (map["rf"] as? Number)?.toFloat()?.coerceIn(0f, 1f),
                emissive = asFloats(map["ec"])?.map { c -> c.coerceIn(0f, 1f) }?.toFloatArray(),
                alphaMode = asAlphaMode(map["am"]),
                alphaCutoff = (map["ac"] as? Number)?.toFloat()?.coerceIn(0f, 1f),
                doubleSided = map["ds"] as? Boolean,
                textures = texRaw.map { it as? Uuid },
                transforms = transforms,
            )
        }
    }
}

/** One decoded 0x4175 override message: the object and its per-face overrides, in face order. */
data class MaterialOverridePayload(val localId: Int, val faces: List<Pair<Int, MaterialOverride>>)

/**
 * Decode a GenericStreamingMessage 0x4175 payload (LLSD Notation or binary):
 * `{id, te: [face indices], od: [override maps]}`. Faces past [MAX_TES]
 * are dropped, as the viewer drops them.
 */
fun parseOverridePayload(data: ByteArray): MaterialOverridePayload {
    val map = LlsdBinary.parse(data).value as? Map<*, *>
        ?: throw IllegalArgumentException("material override payload is not an LLSD map")
    val localId = (map["id"] as? Number)?.toInt() ?: throw IllegalArgumentException("override payload has no id")
    val te = map["te"] as? List<*> ?: throw IllegalArgumentException("override payload has no te")
    val od = map["od"] as? List<*> ?: throw IllegalArgumentException("override payload has no od")
    val faces = ArrayList<Pair<Int, MaterialOverride>>()
    for (i in te.indices) {
        val face = (te[i] as? Number)?.toInt() ?: continue
        if (face < 0 || face >= MAX_TES) continue
        val om = od.getOrNull(i) as? Map<*, *> ?: continue
        faces += face to MaterialOverride.parse(om)
    }
    return MaterialOverridePayload(localId, faces)
}

/**
 * Encode per-face base material ids as the LLRenderMaterialParams
 * payload (`LLRenderMaterialParams::pack`,
 * llprimitive.cpp:2336–2362, pinned cf58687): a U8 count (at most
 * [MAX_RENDER_MATERIAL_IDS]), then one (U8 te_idx, UUID) pair per
 * entry, in face order. The entries are sparse — a face with no entry
 * has no material — and a null id is never encoded (an absent entry
 * is the "no material" form).
 */
fun renderMaterialPayload(entries: Map<Int, Uuid>): ByteArray {
    require(entries.size <= MAX_RENDER_MATERIAL_IDS) { "at most $MAX_RENDER_MATERIAL_IDS material ids per block" }
    val out = ByteArray(1 + entries.size * 17)
    out[0] = entries.size.toByte()
    var at = 1
    for ((face, id) in entries.entries.sortedBy { it.key }) {
        require(face in 0..255) { "face index $face does not fit a U8 te_idx" }
        out[at++] = face.toByte()
        val msb = id.mostSignificantBits; val lsb = id.leastSignificantBits
        for (b in 0 until 8) out[at++] = ((msb ushr (56 - 8 * b)) and 0xFF).toByte()
        for (b in 0 until 8) out[at++] = ((lsb ushr (56 - 8 * b)) and 0xFF).toByte()
    }
    return out
}

/**
 * Decode an LLRenderMaterialParams payload: a U8 count, then that many
 * (U8 te_idx, UUID) pairs. Returns the sparse face → material map; a
 * face with no entry has no material. Throws on a short payload, a
 * count over [MAX_RENDER_MATERIAL_IDS], or a count claiming more pairs
 * than the bytes hold — the decoder drops such a block. A repeated
 * te_idx keeps its first entry, matching the viewer's `getMaterial`
 * linear scan (first match wins).
 */
fun parseRenderMaterialParams(data: ByteArray): Map<Int, Uuid> {
    require(data.isNotEmpty()) { "render material params need a 1-byte count" }
    val count = data[0].toInt() and 0xFF
    require(count <= MAX_RENDER_MATERIAL_IDS) { "render material params count $count exceeds $MAX_RENDER_MATERIAL_IDS" }
    require(data.size >= 1 + count * 17) { "render material params truncated: count $count, ${data.size} bytes" }
    val out = LinkedHashMap<Int, Uuid>()
    for (i in 0 until count) {
        val face = data[1 + i * 17].toInt() and 0xFF
        var msb = 0L; var lsb = 0L
        for (b in 0 until 8) msb = (msb shl 8) or (data[1 + i * 17 + 1 + b].toLong() and 0xFF)
        for (b in 0 until 8) lsb = (lsb shl 8) or (data[1 + i * 17 + 9 + b].toLong() and 0xFF)
        if (!out.containsKey(face)) out[face] = Uuid(msb, lsb)
    }
    return out
}

/**
 * One face's fully resolved PBR state: base asset, then override, then the
 * sDefault (design §6 step 3a — the viewer's `LLGLTFMaterialList::applyOverride`
 * resolution, with factors clamped to [0, 1]).
 */
data class ResolvedPbr(
    val baseColor: FloatArray, val metallic: Float, val roughness: Float,
    val emissive: FloatArray, val alphaMode: AlphaMode, val alphaCutoff: Float,
    val doubleSided: Boolean, val textures: Map<TextureSlot, Uuid?>,
    val transforms: Map<TextureSlot, TextureTransform>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ResolvedPbr) return false
        return baseColor.contentEquals(other.baseColor) && metallic == other.metallic &&
            roughness == other.roughness && emissive.contentEquals(other.emissive) &&
            alphaMode == other.alphaMode && alphaCutoff == other.alphaCutoff &&
            doubleSided == other.doubleSided && textures == other.textures && transforms == other.transforms
    }

    override fun hashCode(): Int {
        var r = baseColor.contentHashCode()
        r = 31 * r + metallic.hashCode(); r = 31 * r + roughness.hashCode()
        r = 31 * r + emissive.contentHashCode(); r = 31 * r + alphaMode.hashCode()
        r = 31 * r + alphaCutoff.hashCode(); r = 31 * r + doubleSided.hashCode()
        r = 31 * r + textures.hashCode(); r = 31 * r + transforms.hashCode()
        return r
    }

    companion object {
        /** Resolve one face: the override wins field by field, the base asset fills the rest, the sDefault fills what's left. */
        fun resolve(base: GltfMaterial?, override: MaterialOverride?): ResolvedPbr {
            val textures = HashMap<TextureSlot, Uuid?>()
            for (slot in TextureSlot.entries) textures[slot] = base?.textures?.get(slot)
            override?.textures?.forEachIndexed { i, id -> TextureSlot.entries.getOrNull(i)?.let { textures[it] = id } }
            val transforms = HashMap<TextureSlot, TextureTransform>()
            for (slot in TextureSlot.entries) transforms[slot] = base?.transforms?.get(slot) ?: TextureTransform()
            override?.transforms?.forEach { (slot, xf) -> transforms[slot] = xf }
            val emissive = override?.emissive ?: base?.emissive ?: floatArrayOf(0f, 0f, 0f)
            return ResolvedPbr(
                baseColor = override?.baseColor ?: base?.baseColor ?: floatArrayOf(1f, 1f, 1f, 1f),
                metallic = (override?.metallicFactor ?: base?.metallicFactor ?: 1f).coerceIn(0f, 1f),
                roughness = (override?.roughnessFactor ?: base?.roughnessFactor ?: 1f).coerceIn(0f, 1f),
                emissive = emissive, alphaMode = override?.alphaMode ?: base?.alphaMode ?: AlphaMode.OPAQUE,
                alphaCutoff = (override?.alphaCutoff ?: base?.alphaCutoff ?: 0.5f).coerceIn(0f, 1f),
                doubleSided = override?.doubleSided ?: base?.doubleSided ?: false,
                textures = textures, transforms = transforms,
            )
        }

        /**
         * The face's effective base-colour texture (design §6 step 4):
         * the material texture wins, the TextureEntry face texture is
         * the fallback, and a media texture wins over both.
         */
        fun effectiveBaseColorTexture(resolved: ResolvedPbr, faceTexture: Uuid?, mediaTexture: Uuid?): Uuid? =
            mediaTexture ?: resolved.textures[TextureSlot.BASE_COLOR] ?: faceTexture

        /**
         * The face's effective texture for a non-base-colour slot
         * (design §6 step 5): the material texture, or a media texture
         * when one is playing — never the face texture.
         */
        fun effectiveSlotTexture(resolved: ResolvedPbr, slot: TextureSlot, mediaTexture: Uuid?): Uuid? =
            mediaTexture ?: resolved.textures[slot]
    }
}
