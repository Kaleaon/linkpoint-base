package app.linkpoint.core.scene
import kotlin.concurrent.Volatile

import app.linkpoint.core.net.Incoming
import app.linkpoint.base.Uuid
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * One agent's appearance as last accepted from AvatarAppearance: decoded
 * visual-param weights (param id -> weight, via [VisualParams]), the raw
 * baked TextureEntry block (kept for AV-6's repack) and its AV-4 decoding
 * into per-slot texture IDs ([textures], via [AppearanceTextureEntry] —
 * the prim TextureEntry parser is a different face model and is never
 * used for this block), the worn attachment list, the hover offset, and
 * the version data the gate resolved. Flags are read-and-ignore, exactly
 * as the viewer treats them (its read is commented out; no bit semantics
 * exist to implement).
 */
data class AvatarAppearanceState(
    val agentId: Uuid,
    val isTrial: Boolean,
    val weights: Map<Int, Float>,
    val textureEntry: ByteArray,
    /** [textureEntry] decoded: texture IDs per [TextureIndex], baked channels included. */
    val textures: AppearanceTextures,
    /** (attachment object id, attachment point) pairs. */
    val attachments: List<Pair<Uuid, Int>>,
    /** The AppearanceHover block's vector, when the message carried one. */
    val hoverOffset: FloatArray?,
    val appearanceVersion: Int,
    val cofVersion: Int?,
)

/** One agent's signaled animations from AvatarAnimation: AnimID -> AnimSequenceID, plus the source objects. */
data class AvatarAnimationState(
    val agentId: Uuid,
    val signaled: Map<Uuid, Int>,
    val sourceObjects: List<Uuid>,
)

/**
 * Per-agent appearance + animation state, fed by the AV-1 parse arms.
 *
 * The appearance version gate is the viewer's (`resolve_appearance_version`
 * + `processAvatarAppearance` in llvoavatar.cpp), enforced before any
 * state changes:
 *  - a message with <= 1 visual param is discarded ("no reliable basis
 *    for knowing appearance version");
 *  - the version comes from the AppearanceData block, or from the
 *    AppearanceMessage_Version param (id 11000) when the block is
 *    absent; if neither exists, discard;
 *  - block and param versions must agree, and the resolved version
 *    must satisfy 0 < v <= 1, else discard;
 *  - for our own avatar, a CofVersion older than the last accepted one
 *    is stale and dropped; an accepted self message advances it.
 *
 * Animation messages replace the agent's signaled set wholesale (the
 * viewer clears mSignaledAnimations per message). PhysicalAvatarEventList
 * TypeData stays raw in the parsed message and is not interpreted here —
 * neither viewer reads it on receipt.
 */
class AvatarAppearanceStore(private val selfId: () -> Uuid?) {

    private val _appearances = MutableStateFlow<Map<Uuid, AvatarAppearanceState>>(emptyMap())
    val appearances: StateFlow<Map<Uuid, AvatarAppearanceState>> = _appearances

    private val _animations = MutableStateFlow<Map<Uuid, AvatarAnimationState>>(emptyMap())
    val animations: StateFlow<Map<Uuid, AvatarAnimationState>> = _animations

    /** The newest CofVersion accepted from our own avatar's appearance messages. */
    @Volatile
    private var lastSelfCofVersion: Int? = null

    /** The newest CofVersion accepted for our own avatar (the central-bake guard's "last received"). */
    val selfCofVersion: Int? get() = lastSelfCofVersion

    fun appearance(agentId: Uuid): AvatarAppearanceState? = _appearances.value[agentId]
    fun animation(agentId: Uuid): AvatarAnimationState? = _animations.value[agentId]

    /** Apply one AvatarAppearance. Returns true when the gate accepted it and state changed. */
    fun apply(message: Incoming.AvatarAppearance): Boolean {
        if (message.visualParams.size <= 1) return false
        val weights = VisualParams.decodeWeights(message.visualParams)
        val block = message.appearanceData.firstOrNull()
        val blockVersion = block?.version
        // The param version exists only when the sender supplied that wire slot (index 251).
        val paramVersion = if (message.visualParams.size > APPEARANCE_VERSION_PARAM_WIRE_INDEX) {
            weights[APPEARANCE_VERSION_PARAM_ID]?.roundToInt()
        } else {
            null
        }
        if (blockVersion == null && paramVersion == null) return false
        if (blockVersion != null && paramVersion != null && blockVersion != paramVersion) return false
        val version = blockVersion ?: paramVersion!!
        if (version < 1 || version > 1) return false

        val cof = block?.cofVersion
        if (message.agentId == selfId() && cof != null) {
            val last = lastSelfCofVersion
            if (last != null && cof < last) return false // stale COF: the viewer drops it
            lastSelfCofVersion = cof
        }

        val state = AvatarAppearanceState(
            agentId = message.agentId,
            isTrial = message.isTrial,
            weights = weights,
            textureEntry = message.textureEntry,
            textures = AppearanceTextureEntry.parse(message.textureEntry),
            attachments = message.attachments,
            hoverOffset = message.hoverHeights.firstOrNull(),
            appearanceVersion = version,
            cofVersion = cof,
        )
        _appearances.update { it + (message.agentId to state) }
        return true
    }

    /** Apply one AvatarAnimation: the signaled set is replaced, not merged. */
    fun apply(message: Incoming.AvatarAnimation) {
        val state = AvatarAnimationState(
            agentId = message.agentId,
            signaled = message.animations.associate { it.animId to it.sequenceId },
            sourceObjects = message.sourceObjects,
        )
        _animations.update { it + (message.agentId to state) }
    }

    fun clear() {
        _appearances.value = emptyMap()
        _animations.value = emptyMap()
        lastSelfCofVersion = null
    }

    companion object {
        /** Param id 11000, AppearanceMessage_Version. */
        const val APPEARANCE_VERSION_PARAM_ID: Int = 11000

        /** Its wire index in the transmitted table. */
        const val APPEARANCE_VERSION_PARAM_WIRE_INDEX: Int = 251
    }
}
